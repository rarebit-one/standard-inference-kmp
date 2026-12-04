package one.rarebit.standardinference

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel

/** A request the fake router received, with its body read out. */
class Seen(val data: HttpRequestData, val body: ByteArray) {
    val path: String get() = data.url.encodedPath
    fun header(name: String): String? = data.headers[name]
    val contentType: String? get() = data.body.contentType?.toString()
    val bodyText: String get() = body.decodeToString()
}

/**
 * A scripted router on Ktor's MockEngine: each request is answered by the next handler in
 * [script] (the last one repeats). Every request is recorded in [seen].
 */
class FakeRouter(vararg script: suspend MockRequestHandleScope.(Seen) -> HttpResponseData) {
    private val handlers = script.toList()
    val seen = mutableListOf<Seen>()

    val engine = MockEngine { request ->
        val s = Seen(request, request.body.toByteArray())
        seen += s
        val h = handlers[(seen.size - 1).coerceAtMost(handlers.size - 1)]
        h(this, s)
    }

    val signer = CountingSigner()

    fun client(config: InferenceConfig = testConfig()): InferenceClient =
        InferenceClient(HttpClient(engine), config, signer)
}

class CountingSigner(var refreshes: Boolean = true) : RequestSigner {
    var signed = 0
    var refreshed = 0
    val requests = mutableListOf<SigningRequest>()

    override suspend fun sign(request: SigningRequest): Map<String, String> {
        signed++
        requests += request
        return mapOf(HttpHeaders.Authorization to "Test proof-$signed")
    }

    override suspend fun onUnauthenticated(): Boolean {
        refreshed++
        return refreshes
    }
}

private var idCounter = 0

fun testConfig(maxUncertainRetries: Int = 2): InferenceConfig = InferenceConfig(
    baseUrl = "https://router.test/v1",
    maxUncertainRetries = maxUncertainRetries,
    retryBackoffMs = listOf(10),
    newId = { "00000000-0000-4000-8000-${(++idCounter).toString().padStart(12, '0')}" },
)

fun MockRequestHandleScope.json(body: String, status: HttpStatusCode = HttpStatusCode.OK, vararg extra: Pair<String, String>) =
    respond(
        content = ByteReadChannel(body),
        status = status,
        headers = headersOf(
            *(listOf(HttpHeaders.ContentType to listOf("application/json")) + extra.map { it.first to listOf(it.second) }).toTypedArray(),
        ),
    )

fun MockRequestHandleScope.sse(body: String, vararg extra: Pair<String, String>) = respond(
    content = ByteReadChannel(body),
    status = HttpStatusCode.OK,
    headers = headersOf(
        *(listOf(HttpHeaders.ContentType to listOf("text/event-stream")) + extra.map { it.first to listOf(it.second) }).toTypedArray(),
    ),
)

fun errorBody(type: String, admitted: Boolean? = false, retryAfterMs: Long? = null, details: String = "{}"): String =
    buildString {
        append("""{"error":{"type":"$type","message":"m","retryable":true""")
        if (admitted != null) append(""","admitted":$admitted""")
        if (retryAfterMs != null) append(""","retry_after_ms":$retryAfterMs""")
        append(""","details":$details}}""")
    }

fun chunk(text: String): String =
    """data: {"id":"c1","object":"chat.completion.chunk","choices":[{"index":0,"delta":{"content":"$text"},"finish_reason":null}]}""" + "\n\n"
