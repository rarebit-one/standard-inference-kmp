package one.rarebit.standardinference

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/**
 * The body of a contract error (§3), as the router sent it.
 *
 * @property admitted `false` means the work was definitely not dispatched, so a retry may use
 *   a new idempotency key. `null` means the router did not say, which the client treats as
 *   unknown.
 */
@Serializable
public data class InferenceError(
    val type: String,
    val message: String = "",
    val retryable: Boolean = false,
    val admitted: Boolean? = null,
    @SerialName("retry_after_ms") val retryAfterMs: Long? = null,
    val details: JsonObject = JsonObject(emptyMap()),
)

/**
 * A failed call. Each contract error type maps to one subclass; the original `type` string,
 * `admitted` and `retry_after_ms` are kept on [error].
 *
 * The rule for retries: only when [admitted] is `false` may the caller retry with a new
 * idempotency key (a fresh call does that). When the outcome is unknown the client has
 * already retried with the same key; [OutcomeUnknown] carries that key so the caller can try
 * again later with it.
 */
public sealed class InferenceException(
    /** The HTTP status, or `null` when no contract response was received. */
    public val status: Int?,
    public val error: InferenceError,
    /** The `X-Request-ID` of the attempt that failed. */
    public val requestId: String?,
    cause: Throwable? = null,
) : Exception("${error.type}${status?.let { " ($it)" } ?: ""}: ${error.message}", cause) {

    public val type: String get() = error.type
    public val retryable: Boolean get() = error.retryable
    public val admitted: Boolean? get() = error.admitted
    public val retryAfterMs: Long? get() = error.retryAfterMs

    /** True when the work was definitely not dispatched, so a fresh call is safe. */
    public val safeToRetryWithNewKey: Boolean get() = error.admitted == false

    /** 400: `invalid_request`, `contract_unsupported`, `model_unknown`, `workflow_unknown`, `lora_not_allowed`. */
    public class InvalidRequest(status: Int, error: InferenceError, requestId: String?) :
        InferenceException(status, error, requestId)

    /** 401: missing or invalid credential. */
    public class Unauthenticated(status: Int, error: InferenceError, requestId: String?) :
        InferenceException(status, error, requestId)

    /** 403: `forbidden` or `hosted_not_allowed`. */
    public class Forbidden(status: Int, error: InferenceError, requestId: String?) :
        InferenceException(status, error, requestId)

    /** 404: unknown job, upload or output, or not the caller's. */
    public class NotFound(status: Int, error: InferenceError, requestId: String?) :
        InferenceException(status, error, requestId)

    /** 409: `idempotency_conflict` or `job_not_cancellable`. */
    public class Conflict(status: Int, error: InferenceError, requestId: String?) :
        InferenceException(status, error, requestId)

    /** 413: upload or context over the limit. */
    public class TooLarge(status: Int, error: InferenceError, requestId: String?) :
        InferenceException(status, error, requestId)

    /** 429: the person's job cap is reached. */
    public class QueueFull(status: Int, error: InferenceError, requestId: String?) :
        InferenceException(status, error, requestId)

    /**
     * 503 `local_busy`: no local text slot freed in time. When the person's policy allows,
     * [hostedOffer] is set and the app can offer **Wait** (call again later) or **Use hosted**
     * ([InferenceClient.retryWithHostedConsent]).
     */
    public class LocalBusy internal constructor(
        status: Int,
        error: InferenceError,
        requestId: String?,
        /** The exact chat body that was refused; a consent retry must resend it unchanged. */
        internal val chatBody: ByteArray?,
        internal val chatOptions: ChatOptions?,
    ) : InferenceException(status, error, requestId) {
        /** The router's estimate of the local wait, if given. */
        public val queueEstimateMs: Long? =
            (error.details["queue_estimate_ms"] as? JsonPrimitive)?.longOrNull

        /** The single-use offer to send this request to the hosted provider, if any. */
        public val hostedOffer: HostedOffer? = parseOffer(error.details)
    }

    /** 503 `inference_deferred`: the engine is loading or reserved; see [retryAfterMs]. */
    public class InferenceDeferred(status: Int, error: InferenceError, requestId: String?) :
        InferenceException(status, error, requestId)

    /** 503 `local_unavailable`: the engine is offline. For personal-data work this is final. */
    public class LocalUnavailable(status: Int, error: InferenceError, requestId: String?) :
        InferenceException(status, error, requestId)

    /** A well-formed error whose type or status is not in this contract version. */
    public class Unexpected(status: Int, error: InferenceError, requestId: String?) :
        InferenceException(status, error, requestId)

    /**
     * The outcome is unknown: a timeout, a dropped connection or a malformed response, and the
     * retries with the same key ran out (or a stream broke after output had started, where a
     * retry would repeat it). Retry later with [idempotencyKey], never a new key.
     */
    public class OutcomeUnknown internal constructor(
        /** The key every attempt used; `null` for calls that create nothing. */
        public val idempotencyKey: String?,
        requestId: String?,
        reason: String,
        cause: Throwable?,
    ) : InferenceException(
        status = null,
        error = InferenceError(type = OUTCOME_UNKNOWN, message = reason, retryable = true, admitted = null),
        requestId = requestId,
        cause = cause,
    )

    public companion object {
        /** The client-side type of [OutcomeUnknown]; never sent by the router. */
        public const val OUTCOME_UNKNOWN: String = "outcome_unknown"
    }
}

/**
 * A single-use offer to run a refused chat request on the hosted provider. The token is bound
 * to the person and the body, works once, and expires at [expiresAt] (RFC 3339).
 */
@Serializable
public data class HostedOffer(
    val token: String,
    val model: String,
    @SerialName("expires_at") val expiresAt: String,
)

private fun parseOffer(details: JsonObject): HostedOffer? {
    val o = runCatching { details["hosted_offer"]?.jsonObject }.getOrNull() ?: return null
    val token = (o["token"] as? JsonPrimitive)?.contentOrNull ?: return null
    return HostedOffer(
        token = token,
        model = (o["model"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
        expiresAt = (o["expires_at"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
    )
}

/** Maps a contract error to its subclass. Unknown types fall back on the HTTP status. */
internal fun mapError(
    status: Int,
    error: InferenceError,
    requestId: String?,
    chatBody: ByteArray? = null,
    chatOptions: ChatOptions? = null,
): InferenceException = when (error.type) {
    "invalid_request", "contract_unsupported", "model_unknown", "workflow_unknown", "lora_not_allowed" ->
        InferenceException.InvalidRequest(status, error, requestId)
    "unauthenticated" -> InferenceException.Unauthenticated(status, error, requestId)
    "forbidden", "hosted_not_allowed" -> InferenceException.Forbidden(status, error, requestId)
    "not_found" -> InferenceException.NotFound(status, error, requestId)
    "idempotency_conflict", "job_not_cancellable" -> InferenceException.Conflict(status, error, requestId)
    "too_large" -> InferenceException.TooLarge(status, error, requestId)
    "queue_full" -> InferenceException.QueueFull(status, error, requestId)
    "local_busy" -> InferenceException.LocalBusy(status, error, requestId, chatBody, chatOptions)
    "inference_deferred" -> InferenceException.InferenceDeferred(status, error, requestId)
    "local_unavailable" -> InferenceException.LocalUnavailable(status, error, requestId)
    else -> when (status) {
        400 -> InferenceException.InvalidRequest(status, error, requestId)
        401 -> InferenceException.Unauthenticated(status, error, requestId)
        403 -> InferenceException.Forbidden(status, error, requestId)
        404 -> InferenceException.NotFound(status, error, requestId)
        409 -> InferenceException.Conflict(status, error, requestId)
        413 -> InferenceException.TooLarge(status, error, requestId)
        429 -> InferenceException.QueueFull(status, error, requestId)
        else -> InferenceException.Unexpected(status, error, requestId)
    }
}
