package one.rarebit.standardinference

import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Settings for an [InferenceClient].
 *
 * @property baseUrl the router's versioned base, for example `https://router.example/v1`.
 * @property maxUncertainRetries how many times a request whose outcome is unknown (timeout,
 *   dropped connection, malformed response) is retried with the same idempotency key before
 *   [InferenceException.OutcomeUnknown] is thrown.
 * @property retryBackoffMs the wait before each of those retries; the last value repeats.
 * @property connectTimeoutMs time allowed to open a connection.
 * @property socketTimeoutMs the longest silence allowed between bytes, streams included.
 * @property requestTimeoutMs the whole-request limit for non-streaming calls. Streams have none.
 * @property newId generates request IDs and idempotency keys. Must return a fresh UUID per call.
 */
public data class InferenceConfig(
    val baseUrl: String,
    val maxUncertainRetries: Int = 2,
    val retryBackoffMs: List<Long> = listOf(250, 1_000, 4_000),
    val connectTimeoutMs: Long = 10_000,
    val socketTimeoutMs: Long = 60_000,
    val requestTimeoutMs: Long = 120_000,
    val newId: () -> String = ::randomUuid,
) {
    init {
        require(baseUrl.startsWith("https://") || baseUrl.startsWith("http://")) { "baseUrl must be an http(s) URL" }
        require(maxUncertainRetries >= 0) { "maxUncertainRetries must not be negative" }
        require(retryBackoffMs.isNotEmpty()) { "retryBackoffMs needs at least one value" }
    }

    internal fun backoff(attempt: Int): Long = retryBackoffMs[attempt.coerceAtMost(retryBackoffMs.size - 1)]
}

@OptIn(ExperimentalUuidApi::class)
private fun randomUuid(): String = Uuid.random().toString()
