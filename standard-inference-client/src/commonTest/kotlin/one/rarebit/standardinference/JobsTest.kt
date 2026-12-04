package one.rarebit.standardinference

import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JobsTest {
    private val inpaint = JobRequest(
        type = JobType.IMAGE_INPAINT,
        model = "image-small",
        params = buildJsonObject {
            put("prompt", "a red door")
            put("seed", 42)
        },
        inputs = JobInputs(image = "upload://u1", mask = "upload://u2"),
        loras = listOf(LoraRef("portrait-v1", 0.8)),
    )

    @Test
    fun uploadSubmitFollowEventsAndFetchOutput() = runTest {
        val png = byteArrayOf(1, 2, 3, 4)
        val job = """{"job_id":"j1","type":"image.inpaint","model":"image-small""""
        val router = FakeRouter(
            { json("""{"upload_id":"u1","sha256":"ab","size":4,"expires_at":"2026-12-05T00:00:00Z"}""", HttpStatusCode.Created) },
            { json("""{"job_id":"j1","state":"queued","position":3,"estimate_ms":42000}""", HttpStatusCode.Accepted) },
            {
                sse(
                    "event: position\ndata: {\"position\":2,\"estimate_ms\":30000}\n\n" +
                        ": keep-alive\n\n" +
                        "event: state\ndata: $job,\"state\":\"running\"}\n\n" +
                        "event: state\ndata: $job,\"state\":\"succeeded\",\"outputs\":[{\"output_id\":\"o1\",\"media_type\":\"image/png\",\"size\":4,\"width\":1024,\"height\":1024}]}\n\n" +
                        "event: state\ndata: {\"job_id\":\"j1\",\"state\":\"never-read\"}\n\n",
                )
            },
            { respond(ByteReadChannel(png), HttpStatusCode.OK, headersOf("Content-Type", "image/png")) },
        )
        val client = router.client()

        val upload = client.upload(png, "image/png")
        assertEquals("upload://u1", upload.ref)
        assertEquals("image/png", router.seen[0].contentType)
        assertContentEquals(png, router.seen[0].body)
        assertNotNull(router.seen[0].header(InferenceHeaders.IDEMPOTENCY_KEY))

        val accepted = client.submitJob(inpaint)
        assertEquals(JobAccepted("j1", "queued", 3, 42000), accepted)
        val sent = Json.parseToJsonElement(router.seen[1].bodyText).jsonObject
        assertEquals("image.inpaint", sent["type"]!!.jsonPrimitive.content)
        assertEquals("upload://u2", sent["inputs"]!!.jsonObject["mask"]!!.jsonPrimitive.content)
        assertEquals("0.8", sent["loras"]!!.jsonArray[0].jsonObject["strength"]!!.jsonPrimitive.content)
        assertFalse("reply_to" in sent, "null fields are omitted")
        assertTrue(router.seen[0].header(InferenceHeaders.IDEMPOTENCY_KEY) != router.seen[1].header(InferenceHeaders.IDEMPOTENCY_KEY))

        val events = client.jobEvents("j1").toList()
        assertEquals(JobEvent.Position(2, 30000), events[0])
        assertEquals("running", assertIs<JobEvent.State>(events[1]).job.state)
        val done = assertIs<JobEvent.State>(events[2]).job
        assertTrue(done.isTerminal)
        assertEquals(3, events.size, "the flow completes at the first terminal state")
        assertEquals("/v1/jobs/j1/events", router.seen[2].path)
        assertEquals("text/event-stream", router.seen[2].header("Accept"))

        assertContentEquals(png, client.output("j1", done.outputs.single()))
        assertEquals("/v1/jobs/j1/outputs/o1", router.seen[3].path)
    }

    @Test
    fun jobEventsReconnectWhenTheStreamClosesEarly() = runTest {
        val router = FakeRouter(
            { sse("event: state\ndata: {\"job_id\":\"j1\",\"state\":\"running\"}\n\n") },
            { sse("event: state\ndata: {\"job_id\":\"j1\",\"state\":\"failed\",\"error\":{\"reason\":\"oom\"}}\n\n") },
        )
        val states = router.client().jobEvents("j1").toList().map { (it as JobEvent.State).job.state }
        assertEquals(listOf("running", "failed"), states)
        assertEquals(2, router.seen.size)
    }

    @Test
    fun missingInputsAreRefusedBeforeSending() = runTest {
        val router = FakeRouter({ error("must not be called") })
        val client = router.client()
        assertFailsWith<IllegalArgumentException> { client.submitJob(inpaint.copy(inputs = JobInputs(image = "upload://u1"))) }
        assertFailsWith<IllegalArgumentException> { client.submitJob(JobRequest(JobType.IMAGE_EDIT, "image-small")) }
        assertFailsWith<IllegalArgumentException> { client.submitJob(JobRequest(JobType.AUDIO_TRANSCRIBE, "audio")) }
        assertFailsWith<IllegalArgumentException> { client.upload(byteArrayOf(1), "application/pdf") }
        assertEquals(0, router.seen.size)
    }

    @Test
    fun cancelOutcomes() = runTest {
        val router = FakeRouter(
            { json("{}", HttpStatusCode.OK) },
            { json("{}", HttpStatusCode.Accepted) },
            { json(errorBody("job_not_cancellable"), HttpStatusCode.Conflict) },
        )
        val client = router.client()
        assertEquals(CancelResult.CANCELLED, client.cancel("j1"))
        assertEquals(CancelResult.CANCEL_REQUESTED, client.cancel("j2"))
        val e = assertFailsWith<InferenceException.Conflict> { client.cancel("j3") }
        assertEquals("job_not_cancellable", e.type)
        assertEquals(HttpMethod.Delete, router.seen[0].data.method)
    }

    @Test
    fun discoveryAndStatus() = runTest {
        val router = FakeRouter(
            {
                json(
                    """{"person":"alex","delegate":null,"models":["text-small","image-small"],"hosted":"ask",
                       "data_class_default":"general","loras":["portrait-v1"],"queue_cap":20,"priority":"interactive","new_field":1}""",
                )
            },
            {
                json(
                    """{"object":"list","data":[{"id":"text-small","object":"model","owned_by":"router","kind":"text",
                       "machine":"gpu-a","max_context":50000},{"id":"image-small","kind":"image","workflows":["generate","edit","inpaint"]}]}""",
                )
            },
            { json("""{"models":[{"model":"text-small","state":"busy","slots_total":8,"slots_free":0,"queue_depth":2,"estimate_ms":9000}]}""") },
            { json("""{"jobs":[{"job_id":"j1","state":"queued"}]}""") },
        )
        val client = router.client()
        val me = client.me()
        assertEquals("alex", me.person)
        assertEquals(20, me.queueCap)
        val models = client.models()
        assertEquals(50000, models[0].maxContext)
        assertEquals(listOf("generate", "edit", "inpaint"), models[1].workflows)
        assertEquals(ModelStatus("text-small", "busy", 8, 0, 2, 9000), client.status().single())
        assertEquals("j1", client.jobs(state = "queued", limit = 5).single().jobId)
        assertEquals("state=queued&limit=5", router.seen[3].data.url.encodedQuery)
    }
}
