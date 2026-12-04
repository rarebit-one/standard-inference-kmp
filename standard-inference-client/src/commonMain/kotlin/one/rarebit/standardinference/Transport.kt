package one.rarebit.standardinference

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.appendPathSegments
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.encodedPath
import io.ktor.http.isSuccess
import kotlinx.coroutines.delay
import kotlinx.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

internal val json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

/** The response could not be read as the contract says; the outcome is unknown. */
internal class MalformedResponse(message: String, cause: Throwable? = null) : Exception(message, cause)

internal class Call(
    val method: HttpMethod,
    val path: List<String>,
    val query: List<Pair<String, String>> = emptyList(),
    val body: ByteArray? = null,
    val contentType: ContentType? = null,
    val headers: Map<String, String> = emptyMap(),
    /** Set on POSTs that create work; reused unchanged on every retry of this call. */
    val idempotencyKey: String? = null,
    val streaming: Boolean = false,
    /** For a refused chat call, kept on [InferenceException.LocalBusy] for a consent retry. */
    val chatOptions: ChatOptions? = null,
)

/**
 * Sends [Call]s with the contract's retry rules:
 * - a timeout, dropped connection, malformed response or non-contract 5xx is an unknown
 *   outcome: retry with the SAME idempotency key, up to [InferenceConfig.maxUncertainRetries];
 * - a contract error is final and thrown as its [InferenceException];
 * - `401` lets the signer refresh once.
 */
internal class Transport(
    httpClient: HttpClient,
    private val config: InferenceConfig,
    private val signer: RequestSigner,
) {
    val http: HttpClient = httpClient.config {
        expectSuccess = false
        install(HttpTimeout) {
            connectTimeoutMillis = config.connectTimeoutMs
            socketTimeoutMillis = config.socketTimeoutMs
        }
    }

    private val base = Url(config.baseUrl.trimEnd('/'))

    /**
     * Runs [call] and hands a successful response to [onSuccess]. [onSuccess] may throw
     * [MalformedResponse] (or a serialization error) to mark the outcome unknown. [mayRetry] is
     * asked before each uncertain retry; a stream that has already emitted output says no.
     */
    suspend fun <T> exchange(
        call: Call,
        mayRetry: () -> Boolean = { true },
        onSuccess: suspend (HttpResponse, requestId: String) -> T,
    ): T {
        var uncertainAttempts = 0
        var refreshedAuth = false
        while (true) {
            val requestId = config.newId()
            try {
                return send(call, requestId, onSuccess)
            } catch (e: InferenceException.Unauthenticated) {
                if (!refreshedAuth && signer.onUnauthenticated()) {
                    refreshedAuth = true
                    continue
                }
                throw e
            } catch (e: Throwable) {
                if (!isUncertain(e)) throw e
                if (!mayRetry()) {
                    throw InferenceException.OutcomeUnknown(call.idempotencyKey, requestId, "stream broke after output began", e)
                }
                if (uncertainAttempts >= config.maxUncertainRetries) {
                    throw InferenceException.OutcomeUnknown(call.idempotencyKey, requestId, e.message ?: "outcome unknown", e)
                }
                delay(config.backoff(uncertainAttempts))
                uncertainAttempts++
            }
        }
    }

    private suspend fun <T> send(
        call: Call,
        requestId: String,
        onSuccess: suspend (HttpResponse, String) -> T,
    ): T {
        val target = URLBuilder(base).apply {
            appendPathSegments(call.path)
            call.query.forEach { (k, v) -> parameters.append(k, v) }
        }.build()
        val body = call.body ?: ByteArray(0)
        val auth = signer.sign(
            SigningRequest(
                method = call.method.value,
                url = target.toString(),
                path = target.encodedPath,
                origin = originOf(target),
                body = body,
            ),
        )
        return http.prepareRequest {
            url(target)
            method = call.method
            if (!call.streaming) timeout { requestTimeoutMillis = config.requestTimeoutMs }
            header(InferenceHeaders.CONTRACT, InferenceHeaders.CONTRACT_VERSION)
            header(InferenceHeaders.REQUEST_ID, requestId)
            call.idempotencyKey?.let { header(InferenceHeaders.IDEMPOTENCY_KEY, it) }
            if (call.streaming) header(HttpHeaders.Accept, "text/event-stream")
            call.headers.forEach { (k, v) -> header(k, v) }
            auth.forEach { (k, v) -> header(k, v) }
            if (call.body != null) setBody(ByteArrayContent(call.body, call.contentType ?: ContentType.Application.Json))
        }.execute { response ->
            if (response.status.isSuccess()) {
                try {
                    onSuccess(response, requestId)
                } catch (e: SerializationException) {
                    throw MalformedResponse("unreadable ${response.status.value} response", e)
                } catch (e: IllegalArgumentException) {
                    throw MalformedResponse("unreadable ${response.status.value} response", e)
                }
            } else {
                throw errorOf(response, requestId, call)
            }
        }
    }

    private suspend fun errorOf(response: HttpResponse, requestId: String, call: Call): Throwable {
        val status = response.status.value
        val echoed = response.headers[InferenceHeaders.REQUEST_ID] ?: requestId
        val error = parseErrorBody(response.bodyAsBytes())
            // A proxy page or empty body on a 5xx: we cannot tell whether the work started.
            ?: return if (status >= 500) {
                MalformedResponse("non-contract $status response")
            } else {
                InferenceException.Unexpected(status, InferenceError(type = "http_$status"), echoed)
            }
        return mapError(status, error, echoed, chatBody = call.body.takeIf { call.chatOptions != null }, chatOptions = call.chatOptions)
    }

    private fun isUncertain(e: Throwable): Boolean = e is IOException || e is MalformedResponse
}

/** `scheme://host[:port]`, with the port only when it is not the scheme's default. */
internal fun originOf(url: Url): String {
    val port = if (url.port == url.protocol.defaultPort) "" else ":${url.port}"
    return "${url.protocol.name}://${url.host}$port"
}

/** Reads `{"error": {...}}`; null when the body is not a contract error. */
internal fun parseErrorBody(bytes: ByteArray): InferenceError? = try {
    val root = json.parseToJsonElement(bytes.decodeToString()).jsonObject
    val e = root["error"] as? JsonObject ?: return null
    json.decodeFromJsonElement(InferenceError.serializer(), e)
} catch (_: SerializationException) {
    null
} catch (_: IllegalArgumentException) {
    null
}
