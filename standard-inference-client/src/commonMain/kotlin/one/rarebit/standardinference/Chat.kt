package one.rarebit.standardinference

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * An OpenAI Chat Completions request (contract §5). The client always streams, so `stream` is
 * set for you. [extra] carries any other OpenAI fields (`top_p`, `tools`, `response_format` …)
 * and wins over the typed fields on a clash.
 */
public data class ChatRequest(
    val model: String,
    val messages: List<ChatMessage>,
    val temperature: Double? = null,
    val maxTokens: Int? = null,
    val extra: JsonObject = JsonObject(emptyMap()),
) {
    internal fun toJson(): JsonObject = buildJsonObject {
        put("model", model)
        put("messages", JsonArray(messages.map { it.toJson() }))
        temperature?.let { put("temperature", it) }
        maxTokens?.let { put("max_tokens", it) }
        put("stream", true)
        put("stream_options", buildJsonObject { put("include_usage", true) })
        for ((k, v) in extra) put(k, v)
    }
}

/** One chat message. A message with a single text part is sent as a plain string. */
public data class ChatMessage(val role: String, val content: List<ContentPart>) {
    public constructor(role: String, text: String) : this(role, listOf(ContentPart.Text(text)))

    internal fun toJson(): JsonObject = buildJsonObject {
        put("role", role)
        val single = content.singleOrNull()
        if (single is ContentPart.Text) {
            put("content", single.text)
        } else {
            put("content", buildJsonArray { content.forEach { add(it.toJson()) } })
        }
    }

    public companion object {
        public fun system(text: String): ChatMessage = ChatMessage("system", text)
        public fun user(text: String): ChatMessage = ChatMessage("user", text)
        public fun assistant(text: String): ChatMessage = ChatMessage("assistant", text)
    }
}

/** A part of a message's content. */
public sealed class ContentPart {
    internal abstract fun toJson(): JsonObject

    public data class Text(val text: String) : ContentPart() {
        override fun toJson(): JsonObject = buildJsonObject {
            put("type", "text")
            put("text", text)
        }
    }

    /** An image, as a `data:` URL or an `upload://<id>` reference ([Upload.ref]). */
    public data class Image(val url: String) : ContentPart() {
        override fun toJson(): JsonObject = buildJsonObject {
            put("type", "image_url")
            put("image_url", buildJsonObject { put("url", url) })
        }
    }
}

/** How sensitive a request is. `personal` work never goes to the hosted provider. */
public enum class DataClass(public val wire: String) { GENERAL("general"), PERSONAL("personal") }

/**
 * Per-call chat settings.
 *
 * @property dataClass sent as `Inference-Data-Class`; the person's policy default when null.
 * @property maxWaitMs how long the router may wait for a local slot, 0 to 30000; router default
 *   (5000) when null.
 * @property idempotencyKey reuse the key of an earlier attempt whose outcome was unknown
 *   ([InferenceException.OutcomeUnknown.idempotencyKey]); a fresh key when null.
 */
public data class ChatOptions(
    val dataClass: DataClass? = null,
    val maxWaitMs: Int? = null,
    val idempotencyKey: String? = null,
) {
    init {
        require(maxWaitMs == null || maxWaitMs in 0..30_000) { "maxWaitMs must be 0 to 30000" }
    }
}

/** Where a chat answer came from, from `Inference-Served-By`. */
public data class ServedBy(val raw: String) {
    /** True for `hosted:<provider>/<model>`: label the answer as hosted. */
    val isHosted: Boolean get() = raw.startsWith("hosted:")

    /** The part after `local:` or `hosted:`. */
    val target: String get() = raw.substringAfter(':', raw)
}

/** An item of a streamed chat answer. */
public sealed class ChatEvent {
    /** The router admitted the request and the stream began. */
    public data class Started(val servedBy: ServedBy?, val requestId: String?) : ChatEvent()

    /**
     * One streamed chunk for choice [index]. [content] is the new text, if any; [raw] is the
     * whole OpenAI chunk for anything else (tool calls, reasoning text, logprobs).
     */
    public data class Delta(
        val index: Int,
        val content: String?,
        val role: String?,
        val finishReason: String?,
        val raw: JsonObject,
    ) : ChatEvent()

    /** Token counts, when the server reports them (usually just before [Done]). */
    public data class Usage(val promptTokens: Int?, val completionTokens: Int?) : ChatEvent()

    /** The stream ended normally. */
    public data object Done : ChatEvent()
}

internal fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.content?.toIntOrNull()

internal fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
