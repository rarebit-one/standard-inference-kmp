package one.rarebit.standardinference

import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class ErrorsTest {
    private val job = JobRequest(JobType.IMAGE_GENERATE, "image-small")

    private val table: List<Triple<Int, String, KClass<out InferenceException>>> = listOf(
        Triple(400, "invalid_request", InferenceException.InvalidRequest::class),
        Triple(400, "contract_unsupported", InferenceException.InvalidRequest::class),
        Triple(400, "model_unknown", InferenceException.InvalidRequest::class),
        Triple(400, "workflow_unknown", InferenceException.InvalidRequest::class),
        Triple(400, "lora_not_allowed", InferenceException.InvalidRequest::class),
        Triple(401, "unauthenticated", InferenceException.Unauthenticated::class),
        Triple(403, "forbidden", InferenceException.Forbidden::class),
        Triple(403, "hosted_not_allowed", InferenceException.Forbidden::class),
        Triple(404, "not_found", InferenceException.NotFound::class),
        Triple(409, "idempotency_conflict", InferenceException.Conflict::class),
        Triple(409, "job_not_cancellable", InferenceException.Conflict::class),
        Triple(413, "too_large", InferenceException.TooLarge::class),
        Triple(429, "queue_full", InferenceException.QueueFull::class),
        Triple(503, "local_busy", InferenceException.LocalBusy::class),
        Triple(503, "inference_deferred", InferenceException.InferenceDeferred::class),
        Triple(503, "local_unavailable", InferenceException.LocalUnavailable::class),
        Triple(418, "something_new", InferenceException.Unexpected::class),
        Triple(429, "rate_limited_v2", InferenceException.QueueFull::class),
    )

    @Test
    fun everyContractErrorMapsToItsTypeAndKeepsItsFields() = runTest {
        for ((status, type, expected) in table) {
            val router = FakeRouter({ json(errorBody(type, admitted = false, retryAfterMs = 5000), HttpStatusCode.fromValue(status)) })
            router.signer.refreshes = false
            try {
                router.client().submitJob(job)
                fail("$type: expected a failure")
            } catch (e: InferenceException) {
                assertTrue(expected.isInstance(e), "$type ($status) mapped to ${e::class.simpleName}")
                assertEquals(status, e.status)
                assertEquals(type, e.type)
                assertEquals(false, e.admitted)
                assertEquals(5000, e.retryAfterMs)
                assertTrue(e.requestId!!.isNotEmpty())
            }
            assertEquals(1, router.seen.size, "$type: a contract error is final, not retried")
        }
    }

    @Test
    fun absentAdmittedIsUnknownNotFalse() = runTest {
        val router = FakeRouter({ json(errorBody("inference_deferred", admitted = null, retryAfterMs = 3000), HttpStatusCode.ServiceUnavailable) })
        val e = assertFailsWith<InferenceException.InferenceDeferred> { router.client().submitJob(job) }
        assertNull(e.admitted)
        assertEquals(false, e.safeToRetryWithNewKey)
    }

    @Test
    fun timeoutIsRetriedWithTheSameIdempotencyKey() = runTest {
        val router = FakeRouter(
            { throw HttpRequestTimeoutException("https://router.test/v1/jobs", 120_000) },
            { json("""{"job_id":"j1","state":"queued"}""", HttpStatusCode.Accepted) },
        )
        assertEquals("j1", router.client().submitJob(job).jobId)
        val keys = router.seen.map { it.header(InferenceHeaders.IDEMPOTENCY_KEY) }
        assertEquals(2, keys.size)
        assertEquals(keys[0], keys[1])
        val requestIds = router.seen.map { it.header(InferenceHeaders.REQUEST_ID) }
        assertTrue(requestIds[0] != requestIds[1], "each attempt has its own request ID")
    }

    @Test
    fun malformedOrProxyResponsesAreUncertainToo() = runTest {
        val router = FakeRouter(
            { json("<html>bad gateway</html>", HttpStatusCode.BadGateway) },
            { json("""{"job_id": """, HttpStatusCode.Accepted) },
            { json("""{"job_id":"j1","state":"queued"}""", HttpStatusCode.Accepted) },
        )
        assertEquals("j1", router.client().submitJob(job).jobId)
        assertEquals(1, router.seen.map { it.header(InferenceHeaders.IDEMPOTENCY_KEY) }.toSet().size)
    }

    @Test
    fun exhaustedRetriesSurfaceTheKeyForALaterRetry() = runTest {
        val router = FakeRouter(
            { throw IOException("reset") },
            { throw IOException("reset") },
            { throw IOException("reset") },
            { json("""{"job_id":"j1","state":"queued"}""", HttpStatusCode.Accepted) },
        )
        val client = router.client(testConfig(maxUncertainRetries = 2))
        val unknown = assertFailsWith<InferenceException.OutcomeUnknown> { client.submitJob(job) }
        assertNull(unknown.admitted)
        assertEquals(3, router.seen.size)
        val key = router.seen[0].header(InferenceHeaders.IDEMPOTENCY_KEY)
        assertEquals(key, unknown.idempotencyKey)

        // The caller retries later with the same key, never a new one.
        client.submitJob(job, idempotencyKey = unknown.idempotencyKey)
        assertEquals(key, router.seen[3].header(InferenceHeaders.IDEMPOTENCY_KEY))
    }

    @Test
    fun unauthenticatedRefreshesOnceThenGivesUp() = runTest {
        val router = FakeRouter(
            { json(errorBody("unauthenticated"), HttpStatusCode.Unauthorized) },
            { json("""{"person":"alex"}""") },
        )
        assertEquals("alex", router.client().me().person)
        assertEquals(1, router.signer.refreshed)
        assertEquals("Test proof-2", router.seen[1].header("Authorization"))

        val always401 = FakeRouter({ json(errorBody("unauthenticated"), HttpStatusCode.Unauthorized) })
        assertFailsWith<InferenceException.Unauthenticated> { always401.client().me() }
        assertEquals(2, always401.seen.size)
        assertEquals(1, always401.signer.refreshed)
    }

    @Test
    fun nonContract4xxIsUnexpectedAndNotRetried() = runTest {
        val router = FakeRouter({ json("nope", HttpStatusCode.MethodNotAllowed) })
        val e = assertFailsWith<InferenceException.Unexpected> { router.client().me() }
        assertEquals(405, e.status)
        assertEquals(1, router.seen.size)
    }
}
