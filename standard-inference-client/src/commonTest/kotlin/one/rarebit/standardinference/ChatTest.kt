package one.rarebit.standardinference

import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.writeStringUtf8
import io.ktor.utils.io.writer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatTest {
    private val request = ChatRequest(
        model = "text-small",
        messages = listOf(ChatMessage.system("Be brief."), ChatMessage.user("Hi")),
    )

    @Test
    fun streamsDeltasWithHeaders() = runTest {
        val router = FakeRouter({
            sse(
                chunk("Hello") + chunk(" world") +
                    "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":2}}\n\n" +
                    "data: [DONE]\n\n",
                InferenceHeaders.SERVED_BY to "local:gpu-a",
            )
        })
        val events = router.client().chat(request, ChatOptions(dataClass = DataClass.PERSONAL, maxWaitMs = 2000)).toList()

        val started = assertIs<ChatEvent.Started>(events.first())
        assertEquals(false, started.servedBy?.isHosted)
        assertEquals("gpu-a", started.servedBy?.target)
        assertEquals("Hello world", events.filterIsInstance<ChatEvent.Delta>().joinToString("") { it.content.orEmpty() })
        assertEquals(ChatEvent.Usage(7, 2), events.filterIsInstance<ChatEvent.Usage>().single())
        assertEquals(ChatEvent.Done, events.last())

        val sent = router.seen.single()
        assertEquals("/v1/chat/completions", sent.path)
        assertEquals("0.1", sent.header(InferenceHeaders.CONTRACT))
        assertNotNull(sent.header(InferenceHeaders.IDEMPOTENCY_KEY))
        assertNotNull(sent.header(InferenceHeaders.REQUEST_ID))
        assertEquals("personal", sent.header(InferenceHeaders.DATA_CLASS))
        assertEquals("2000", sent.header(InferenceHeaders.MAX_WAIT_MS))
        assertEquals("Test proof-1", sent.header("Authorization"))
        val body = Json.parseToJsonElement(sent.bodyText).jsonObject
        assertEquals("true", body["stream"]?.jsonPrimitive?.content)
        assertEquals("Hi", body["messages"]!!.jsonArray[1].jsonObject["content"]!!.jsonPrimitive.content)

        // The signer saw the exact bytes sent, the path and the audience.
        val signed = router.signer.requests.single()
        assertContentEquals(sent.body, signed.body)
        assertEquals("/v1/chat/completions", signed.path)
        assertEquals("https://router.test", signed.origin)
    }

    @Test
    fun localBusyThenHostedConsent() = runTest {
        val offer = """{"queue_estimate_ms":45000,"hosted_offer":{"token":"offer-1","model":"hosted/text","expires_at":"2026-12-04T00:02:00Z"}}"""
        val router = FakeRouter(
            { json(errorBody("local_busy", admitted = false, retryAfterMs = 8000, details = offer), HttpStatusCode.ServiceUnavailable) },
            { sse(chunk("from hosted") + "data: [DONE]\n\n", InferenceHeaders.SERVED_BY to "hosted:openrouter/hosted/text") },
        )
        val client = router.client()

        val busy = assertFailsWith<InferenceException.LocalBusy> { client.chat(request).collect() }
        assertEquals(503, busy.status)
        assertEquals(false, busy.admitted)
        assertTrue(busy.safeToRetryWithNewKey)
        assertEquals(8000, busy.retryAfterMs)
        assertEquals(45000, busy.queueEstimateMs)
        assertEquals(HostedOffer("offer-1", "hosted/text", "2026-12-04T00:02:00Z"), busy.hostedOffer)

        val events = client.retryWithHostedConsent(busy).toList()
        assertTrue(assertIs<ChatEvent.Started>(events.first()).servedBy!!.isHosted)
        assertEquals("from hosted", events.filterIsInstance<ChatEvent.Delta>().single().content)

        val (first, second) = router.seen
        assertNull(first.header(InferenceHeaders.HOSTED_CONSENT))
        assertEquals("offer-1", second.header(InferenceHeaders.HOSTED_CONSENT))
        // Not admitted, so the consent retry uses a NEW key, with the identical body.
        assertNotEquals(first.header(InferenceHeaders.IDEMPOTENCY_KEY), second.header(InferenceHeaders.IDEMPOTENCY_KEY))
        assertContentEquals(first.body, second.body)
    }

    @Test
    fun localBusyWithoutOfferCannotGoHosted() = runTest {
        val router = FakeRouter({ json(errorBody("local_busy", admitted = false), HttpStatusCode.ServiceUnavailable) })
        val busy = assertFailsWith<InferenceException.LocalBusy> { router.client().chat(request).collect() }
        assertNull(busy.hostedOffer)
        assertFailsWith<IllegalStateException> { router.client().retryWithHostedConsent(busy) }
    }

    @Test
    fun retriesWithSameKeyWhenConnectionDropsBeforeOutput() = runTest {
        val router = FakeRouter(
            { throw IOException("connection reset") },
            { sse(chunk("ok") + "data: [DONE]\n\n") },
        )
        val events = router.client().chat(request).toList()
        assertEquals("ok", events.filterIsInstance<ChatEvent.Delta>().single().content)
        assertEquals(2, router.seen.size)
        assertEquals(router.seen[0].header(InferenceHeaders.IDEMPOTENCY_KEY), router.seen[1].header(InferenceHeaders.IDEMPOTENCY_KEY))
        assertEquals(2, router.signer.signed, "each attempt is signed afresh")
    }

    @Test
    fun streamBreakingAfterOutputIsOutcomeUnknownWithoutRetry() = runTest {
        // The stream drops only after the caller has seen output.
        val shown = CompletableDeferred<Unit>()
        val router = FakeRouter({
            val channel = CoroutineScope(Dispatchers.Unconfined).writer {
                channel.writeStringUtf8(chunk("partial"))
                channel.flush()
                shown.await()
                throw IOException("dropped")
            }.channel
            respond(channel, HttpStatusCode.OK, headersOf("Content-Type", "text/event-stream"))
        })
        val got = mutableListOf<ChatEvent>()
        var failure: Throwable? = null
        router.client().chat(request)
            .catch { failure = it }
            .collect {
                got += it
                if (it is ChatEvent.Delta) shown.complete(Unit)
            }
        val unknown = assertIs<InferenceException.OutcomeUnknown>(failure)
        assertEquals(router.seen.single().header(InferenceHeaders.IDEMPOTENCY_KEY), unknown.idempotencyKey)
        assertEquals("partial", got.filterIsInstance<ChatEvent.Delta>().single().content)
    }

    @Test
    fun streamWithoutDoneIsRetriedWhenNothingWasEmitted() = runTest {
        val router = FakeRouter(
            { sse("") },
            { sse(chunk("second") + "data: [DONE]\n\n") },
        )
        val deltas = router.client().chat(request).toList().filterIsInstance<ChatEvent.Delta>()
        assertEquals("second", deltas.single().content)
        assertEquals(router.seen[0].header(InferenceHeaders.IDEMPOTENCY_KEY), router.seen[1].header(InferenceHeaders.IDEMPOTENCY_KEY))
    }

    @Test
    fun malformedFirstChunkIsRetriedAndStartedIsEmittedOnce() = runTest {
        val router = FakeRouter(
            { sse("data: {not json\n\n") },
            { sse(chunk("fine") + "data: [DONE]\n\n") },
        )
        val events = router.client().chat(request).toList()
        assertEquals(1, events.filterIsInstance<ChatEvent.Started>().size)
        assertEquals("fine", events.filterIsInstance<ChatEvent.Delta>().single().content)
        assertEquals(2, router.seen.size)
    }

    @Test
    fun singleTextPartIsAPlainStringAndImagesAreParts() {
        val m = ChatMessage("user", listOf(ContentPart.Text("what is this?"), ContentPart.Image("upload://u1")))
        val j = m.toJson()
        val parts = j["content"]!!.jsonArray
        assertEquals("image_url", parts[1].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("upload://u1", parts[1].jsonObject["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content)
        assertEquals("hello", ChatMessage.user("hello").toJson()["content"]!!.jsonPrimitive.content)
    }
}
