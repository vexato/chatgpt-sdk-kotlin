package io.github.vexato.chatgpt

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*

class TransportTest {
    private val server = MockWebServer()
    private lateinit var http: Transport

    @Before
    fun start() {
        server.start()
        val base = server.url("/").toString().trimEnd('/')
        http = Transport(3, base, base)
    }

    @After
    fun close() {
        http.close()
        server.shutdown()
    }

    private fun response(code: Int = 200, body: String = "") =
        MockResponse().setResponseCode(code).setBody(body)

    private fun events(text: String) =
        MockResponse()
            .setHeader("Content-Type", "text/event-stream; charset=utf-8")
            .setChunkedBody(text, 1)

    @Test
    fun catalogUsesVisibleServerOrder() = runBlocking {
        server.enqueue(
            response(
                body =
                    """{"models":[{"visibility":"hidden"},{"visibility":"list","slug":"b","display_name":"B"},{"visibility":"list","slug":"a","display_name":"A"}]}"""
            )
        )
        assertEquals(listOf("b", "a"), http.models("synthetic").map { it.id })
        val request = server.takeRequest()
        assertEquals("/models", request.path)
        assertEquals("Bearer synthetic", request.getHeader("Authorization"))
    }

    @Test
    fun fragmentedSseAndWireContract() = runBlocking {
        server.enqueue(
            events(
                "data: {\"type\":\"response.output_text.delta\",\"delta\":\"é\"}\n\ndata: {\"type\":\"response.completed\"}\n\n"
            )
        )
        val result = http.stream("synthetic", "one", "hi", "short").toList()
        assertEquals(listOf(ResponseEvent.TextDelta("é"), ResponseEvent.Completed), result)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/responses", request.path)
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals(JsonPrimitive(false), body["store"])
        assertEquals(JsonPrimitive(true), body["stream"])
        assertEquals("short", body.string("instructions"))
        assertEquals("hi", body.getValue("input").jsonArray.single().jsonObject.string("content"))
    }

    @Test
    fun acceptsActualSseWithMixedCaseOrRelabeledMediaType() = runBlocking {
        val text =
            "data: {\"type\":\"response.output_text.delta\",\"delta\":\"ok\"}\n\ndata: {\"type\":\"response.completed\"}\n\n"
        for (type in
            listOf(
                "Text/Event-Stream; charset=utf-8",
                "application/octet-stream",
                "application/json",
                null,
            )) {
            val reply = MockResponse().setChunkedBody(text, 1)
            if (type != null) reply.setHeader("Content-Type", type)
            server.enqueue(reply)
            assertEquals(
                listOf(ResponseEvent.TextDelta("ok"), ResponseEvent.Completed),
                http.stream("x", "one", "hi", null).toList(),
            )
        }
        assertEquals(4, server.requestCount)
    }

    @Test
    fun missingOrIncorrectMediaTypeDoesNotTurnOtherBodiesIntoStreams() = runBlocking {
        server.enqueue(response(body = "<html>private</html>"))
        server.enqueue(response(body = "{}").setHeader("Content-Type", "application/json"))
        for (reason in listOf("No content type", "JSON instead of SSE")) {
            val error = failure { http.stream("x", "one", "hi", null).toList() }
            assertEquals(ErrorKind.SerializationError, error.kind)
            assertEquals(NetworkStep.Response, error.networkStep)
            assertEquals(reason, error.networkReason)
        }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun recognizesBomAndErrorEnvelopeWithoutAnEventName() = runBlocking {
        val body =
            "\uFEFF: ready\n\ndata:  \n\ndata: {\"error\":{\"code\":\"model_not_found\"}}\n\n"
        server.enqueue(MockResponse().setChunkedBody(body, 1))
        val error = failure { http.stream("x", "one", "hi", null).toList() }
        assertEquals(ErrorKind.ModelUnavailable, error.kind)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun jsonErrorIsNotReportedAsAnAnswerOrReplayed() = runBlocking {
        server.enqueue(
            response(
                    body =
                        """{"error":{"code":"subscription_sharing_usage_limit_exceeded","message":"private"}}"""
                )
                .setHeader("Content-Type", "application/json")
        )
        val error = failure { http.stream("x", "one", "hi", null).toList() }
        assertEquals(ErrorKind.UsageLimitExceeded, error.kind)
        assertFalse(error.toString().contains("private"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun invalidEventKeepsOnlySafeFailureStage() = runBlocking {
        server.enqueue(events("data: {private\n\n"))
        val error = failure { http.stream("x", "one", "hi", null).toList() }
        assertEquals(NetworkStep.Response, error.networkStep)
        assertEquals("SSE JSON", error.networkReason)
        assertNull(error.cause)
    }

    @Test
    fun mapsStatusesAndSanitizesBodies() = runBlocking {
        mapOf(
                400 to ErrorKind.InvalidRequest,
                401 to ErrorKind.SessionExpired,
                403 to ErrorKind.PermissionDenied,
                429 to ErrorKind.RateLimitExceeded,
                500 to ErrorKind.ServerError,
                503 to ErrorKind.ServerError,
            )
            .forEach { (status, kind) ->
                server.enqueue(
                    response(status, """{"error":{"message":"private text"}}""")
                        .setHeader("Retry-After", "12")
                )
                val failure = failure { http.models("synthetic") }
                assertEquals(kind, failure.kind)
                assertEquals(status, failure.status)
                assertEquals(12L, failure.retryAfterSeconds)
                assertFalse(failure.toString().contains("private"))
            }
        server.enqueue(
            response(429, """{"error":{"code":"subscription_sharing_usage_limit_exceeded"}}""")
        )
        assertEquals(ErrorKind.UsageLimitExceeded, failure { http.models("x") }.kind)
    }

    @Test
    fun noRetryOrRedirectOfGeneration() = runBlocking {
        server.enqueue(response(503).setHeader("Retry-After", "0"))
        server.enqueue(response(307).setHeader("Location", server.url("/untrusted")))
        repeat(2) { failure { http.stream("x", "one", "hi", null).toList() } }
        assertEquals(2, server.requestCount)
        repeat(2) { assertEquals("/responses", server.takeRequest().path) }
    }

    @Test
    fun malformedJsonAndInterruptedStream() = runBlocking {
        server.enqueue(response(body = "invalid private body"))
        assertEquals(ErrorKind.SerializationError, failure { http.models("x") }.kind)
        server.enqueue(
            events("data: {\"type\":\"response.output_text.delta\",\"delta\":\"partial\"}\n\n")
        )
        val received = mutableListOf<ResponseEvent>()
        assertEquals(
            ErrorKind.StreamingError,
            failure { http.stream("x", "one", "hi", null).toList(received) }.kind,
        )
        assertEquals(listOf(ResponseEvent.TextDelta("partial")), received)
    }

    @Test
    fun sanitizedNetworkDiagnosticIdentifiesStepWithoutUnderlyingMessage() {
        val error =
            networkFailure(NetworkStep.CodeExchange, java.net.UnknownHostException("private value"))
        assertEquals(ErrorKind.NetworkError, error.kind)
        assertEquals(NetworkStep.CodeExchange, error.networkStep)
        assertEquals("DNS", error.networkReason)
        assertNull(error.cause)
        assertFalse(error.toString().contains("private"))
    }

    @Test
    fun deadlineIsTyped() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val timed = Transport(1, api = server.url("/").toString().trimEnd('/'))
        try {
            assertEquals(ErrorKind.TimeoutError, failure { timed.models("x") }.kind)
        } finally {
            timed.close()
        }
    }

    @Test
    fun cancellationInterruptsRead() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val job = launch(Dispatchers.IO) { http.stream("x", "one", "hi", null).collect() }
        assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
        withTimeout(1500) { job.cancelAndJoin() }
        assertTrue(job.isCancelled)
    }

    @Test
    fun disconnectIsNotRetried() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertEquals(
            ErrorKind.NetworkError,
            failure { http.stream("x", "one", "hi", null).toList() }.kind,
        )
        assertEquals(1, server.requestCount)
    }
}

internal suspend fun failure(action: suspend () -> Unit): ChatGPTException {
    try {
        action()
    } catch (e: ChatGPTException) {
        return e
    }
    error("Expected SDK failure")
}
