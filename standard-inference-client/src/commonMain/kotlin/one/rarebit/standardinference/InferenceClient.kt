package one.rarebit.standardinference

import io.ktor.client.HttpClient
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * The client for a standard-inference router (contract v0.1).
 *
 * Pass an [HttpClient] built with the platform engine you already use (OkHttp, CIO, Darwin);
 * the client derives its own configuration from it and never closes the engine. Every call
 * that creates work gets a fresh idempotency key, which is reused on retries when the outcome
 * is unknown. Failures are thrown as [InferenceException] subclasses.
 */
public class InferenceClient(
    httpClient: HttpClient,
    private val config: InferenceConfig,
    signer: RequestSigner,
) : AutoCloseable {
    private val transport = Transport(httpClient, config, signer)

    // --- Discovery and status (§4) -------------------------------------------------------

    /** `GET /v1/me`: the caller's person, delegate and policy summary. */
    public suspend fun me(): Me = getJson(listOf("me"), Me.serializer())

    /** `GET /v1/models`: the models this person may use. Listing never loads a model. */
    public suspend fun models(): List<ModelInfo> = getJson(listOf("models"), ModelList.serializer()).data

    /** `GET /v1/status`: each model's state, free slots, queue depth and wait estimate. */
    public suspend fun status(): List<ModelStatus> = getJson(listOf("status"), StatusReport.serializer()).models

    // --- Text (§5) -----------------------------------------------------------------------

    /**
     * `POST /v1/chat/completions`, streamed. Emits [ChatEvent.Started], then deltas, then
     * [ChatEvent.Done].
     *
     * When no local slot frees in time the flow throws [InferenceException.LocalBusy]. If it
     * carries a [InferenceException.LocalBusy.hostedOffer], the app may show **Wait** (collect
     * [chat] again later, which uses a new key) or **Use hosted** ([retryWithHostedConsent]).
     *
     * A connection that breaks before output starts is retried with the same key. One that
     * breaks after output began throws [InferenceException.OutcomeUnknown] rather than repeat
     * text the caller has already shown.
     */
    public fun chat(request: ChatRequest, options: ChatOptions = ChatOptions()): Flow<ChatEvent> {
        val body = json.encodeToString(JsonObject.serializer(), request.toJson()).encodeToByteArray()
        return chatFlow(body, options, consentToken = null)
    }

    /**
     * Resends the chat request that [busy] refused to the hosted provider, using its offer:
     * the same body, a new idempotency key (the refused attempt was not admitted) and
     * `Inference-Hosted-Consent`. The offer works once and expires after about two minutes.
     */
    public fun retryWithHostedConsent(busy: InferenceException.LocalBusy): Flow<ChatEvent> {
        val offer = checkNotNull(busy.hostedOffer) { "this local_busy reply carries no hosted offer" }
        val body = checkNotNull(busy.chatBody) { "this local_busy did not come from chat()" }
        val options = (busy.chatOptions ?: ChatOptions()).copy(idempotencyKey = null)
        return chatFlow(body, options, consentToken = offer.token)
    }

    private fun chatFlow(body: ByteArray, options: ChatOptions, consentToken: String?): Flow<ChatEvent> = flow {
        val headers = buildMap {
            options.dataClass?.let { put(InferenceHeaders.DATA_CLASS, it.wire) }
            options.maxWaitMs?.let { put(InferenceHeaders.MAX_WAIT_MS, it.toString()) }
            consentToken?.let { put(InferenceHeaders.HOSTED_CONSENT, it) }
        }
        val call = Call(
            method = HttpMethod.Post,
            path = listOf("chat", "completions"),
            body = body,
            headers = headers,
            idempotencyKey = options.idempotencyKey ?: config.newId(),
            streaming = true,
            chatOptions = options,
        )
        // `started` survives retries so Started is emitted once; `emitted` stops retries once
        // text has reached the caller.
        var started = false
        var emitted = false
        transport.exchange(call, mayRetry = { !emitted }) { response, requestId ->
            emitChatStream(response, requestId, alreadyStarted = started, onStarted = { started = true }) { emitted = true }
        }
    }

    private suspend fun FlowCollector<ChatEvent>.emitChatStream(
        response: HttpResponse,
        requestId: String,
        alreadyStarted: Boolean,
        onStarted: () -> Unit,
        onFirstOutput: () -> Unit,
    ) {
        val servedBy = response.headers[InferenceHeaders.SERVED_BY]?.let(::ServedBy)
        val echoed = response.headers[InferenceHeaders.REQUEST_ID] ?: requestId
        var started = alreadyStarted
        var done = false
        readSse(response.bodyAsChannel()) { ev ->
            if (!started) {
                started = true
                onStarted()
                emit(ChatEvent.Started(servedBy, echoed))
            }
            if (ev.data == "[DONE]") {
                done = true
                return@readSse false
            }
            val chunk = json.parseToJsonElement(ev.data).jsonObject
            (chunk["error"] as? JsonObject)?.let { err ->
                val e = json.decodeFromJsonElement(InferenceError.serializer(), err)
                throw mapError(response.status.value, e, echoed)
            }
            onFirstOutput()
            for (choice in (chunk["choices"] as? JsonArray).orEmpty()) {
                val c = choice as? JsonObject ?: continue
                val delta = c["delta"] as? JsonObject
                emit(
                    ChatEvent.Delta(
                        index = c.int("index") ?: 0,
                        content = delta?.str("content"),
                        role = delta?.str("role"),
                        finishReason = c.str("finish_reason"),
                        raw = chunk,
                    ),
                )
            }
            (chunk["usage"] as? JsonObject)?.let {
                emit(ChatEvent.Usage(it.int("prompt_tokens"), it.int("completion_tokens")))
            }
            true
        }
        if (!done) throw MalformedResponse("chat stream ended without [DONE]")
        emit(ChatEvent.Done)
    }

    // --- Uploads (§6) --------------------------------------------------------------------

    /**
     * `POST /v1/uploads`: stores [bytes] for use in jobs and chat ([Upload.ref]).
     * [contentType] is `image/png`, `image/jpeg`, `image/webp` or an `audio/` type.
     */
    public suspend fun upload(bytes: ByteArray, contentType: String, idempotencyKey: String? = null): Upload {
        val type = ContentType.parse(contentType)
        require(type.match(ContentType.Image.PNG) || type.match(ContentType.Image.JPEG) ||
            type.match(ContentType("image", "webp")) || type.contentType == "audio") {
            "uploads take image/png, image/jpeg, image/webp or audio/*, not $contentType"
        }
        val call = Call(
            method = HttpMethod.Post,
            path = listOf("uploads"),
            body = bytes,
            contentType = type,
            idempotencyKey = idempotencyKey ?: config.newId(),
        )
        return transport.exchange(call) { r, _ -> decode(r, Upload.serializer()) }
    }

    // --- Jobs (§7) -----------------------------------------------------------------------

    /** `POST /v1/jobs`. Checks the type's required inputs first ([JobRequest.validate]). */
    public suspend fun submitJob(request: JobRequest, idempotencyKey: String? = null): JobAccepted {
        request.validate()
        val call = Call(
            method = HttpMethod.Post,
            path = listOf("jobs"),
            body = json.encodeToString(JobRequest.serializer(), request).encodeToByteArray(),
            idempotencyKey = idempotencyKey ?: config.newId(),
        )
        return transport.exchange(call) { r, _ -> decode(r, JobAccepted.serializer()) }
    }

    /** `GET /v1/jobs/{id}`. */
    public suspend fun job(id: String): Job = getJson(listOf("jobs", id), Job.serializer())

    /** `GET /v1/jobs`: the caller's own jobs, optionally filtered by [state]. */
    public suspend fun jobs(state: String? = null, limit: Int? = null): List<Job> {
        val query = buildList {
            state?.let { add("state" to it) }
            limit?.let { add("limit" to it.toString()) }
        }
        return transport.exchange(Call(HttpMethod.Get, listOf("jobs"), query)) { r, _ ->
            decode(r, JobList.serializer())
        }.jobs
    }

    /**
     * `GET /v1/jobs/{id}/events`: the job's state changes and queue positions as they happen.
     * The flow completes after the first terminal state ([Job.isTerminal]). A dropped stream
     * is reopened (it only reads), up to [InferenceConfig.maxUncertainRetries] times in a row.
     */
    public fun jobEvents(id: String): Flow<JobEvent> = flow {
        var reconnects = 0
        while (true) {
            val terminal = transport.exchange(Call(HttpMethod.Get, listOf("jobs", id, "events"), streaming = true)) { r, _ ->
                var finished = false
                readSse(r.bodyAsChannel()) { ev ->
                    when (ev.event) {
                        "state" -> {
                            val job = json.decodeFromString(Job.serializer(), ev.data)
                            emit(JobEvent.State(job))
                            finished = job.isTerminal
                        }
                        "position" -> {
                            val p = json.decodeFromString(PositionPayload.serializer(), ev.data)
                            emit(JobEvent.Position(p.position, p.estimateMs))
                        }
                    }
                    reconnects = 0
                    !finished
                }
                finished
            }
            if (terminal) return@flow
            if (reconnects >= config.maxUncertainRetries) {
                throw InferenceException.OutcomeUnknown(null, null, "job event stream kept closing before a final state", null)
            }
            delay(config.backoff(reconnects))
            reconnects++
        }
    }

    /** `DELETE /v1/jobs/{id}`. A finished job throws [InferenceException.Conflict]. */
    public suspend fun cancel(id: String): CancelResult =
        transport.exchange(Call(HttpMethod.Delete, listOf("jobs", id))) { r, _ ->
            if (r.status.value == 202) CancelResult.CANCEL_REQUESTED else CancelResult.CANCELLED
        }

    /** `GET /v1/jobs/{id}/outputs/{outputId}`: the output's bytes. Outputs expire after 7 days. */
    public suspend fun output(jobId: String, outputId: String): ByteArray =
        transport.exchange(Call(HttpMethod.Get, listOf("jobs", jobId, "outputs", outputId))) { r, _ -> r.bodyAsBytes() }

    /** [output] for an entry of [Job.outputs]. */
    public suspend fun output(jobId: String, output: JobOutput): ByteArray = output(jobId, output.outputId)

    /** Releases the client's derived configuration. The engine you passed in stays open. */
    override fun close() {
        transport.http.close()
    }

    // -------------------------------------------------------------------------------------

    private suspend fun <T> getJson(path: List<String>, serializer: DeserializationStrategy<T>): T =
        transport.exchange(Call(HttpMethod.Get, path)) { r, _ -> decode(r, serializer) }

    private suspend fun <T> decode(response: HttpResponse, serializer: DeserializationStrategy<T>): T =
        json.decodeFromString(serializer, response.bodyAsBytes().decodeToString())
}
