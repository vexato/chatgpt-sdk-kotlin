package io.github.vexato.chatgpt

import java.io.EOFException
import java.io.IOException
import okio.Buffer
import okio.ByteString.Companion.encodeUtf8
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Test

class SseTest {

    @Test
    fun emitsTextDeltasAndCompletedAndStopsAtCompleted() {
        val stream = buildString {
            append("event: response.created\n")
            append("data: {\"type\":\"response.created\"}\n\n")
            append("event: response.output_text.delta\n")
            append("data: {\"type\":\"response.output_text.delta\",\"delta\":\"Hello, \"}\n\n")
            append("event: response.output_text.delta\n")
            append("data: {\"type\":\"response.output_text.delta\",\"delta\":\"world!\"}\n\n")
            append("event: response.output_text.done\n")
            append("data: {\"type\":\"response.output_text.done\",\"text\":\"Hello, world!\"}\n\n")
            append("event: response.completed\n")
            append("data: {\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\"}}\n\n")
            append("event: response.output_text.delta\n")
            append("data: {malformed-trailing-event\n\n")
        }

        val events = mutableListOf<ResponseEvent>()
        readEvents(bufferOf(stream)) { events.add(it) }

        assertEquals(
            listOf(
                ResponseEvent.TextDelta("Hello, "),
                ResponseEvent.TextDelta("world!"),
                ResponseEvent.Completed,
            ),
            events,
        )
    }

    @Test
    fun supportsMultilineDataAndUtf8() {
        val stream = buildString {
            append("event: response.output_text.delta\n")
            append("data: {\"type\":\"response.output_text.delta\",\n")
            append("data: \"delta\":\"café 🚀\"}\n\n")
            append("data: {\"type\":\"response.completed\"}\n\n")
        }

        val events = mutableListOf<ResponseEvent>()
        readEvents(bufferOf(stream)) { events.add(it) }

        assertEquals(listOf(ResponseEvent.TextDelta("café 🚀"), ResponseEvent.Completed), events)
    }

    @Test
    fun handlesCrlfCrLineEndingsAndLeadingUtf8Bom() {
        val buffer =
            Buffer()
                .write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
                .writeUtf8(": keep-alive\r\n")
                .writeUtf8("event: response.output_text.delta\r")
                .writeUtf8("data: {\"type\":\"response.output_text.delta\",\"delta\":\"a\"}\r\r")
                .writeUtf8("data: {\"type\":\"response.output_text.delta\",\"delta\":\"b\"}\n\n")
                .writeUtf8("event: response.completed\r\n")
                .writeUtf8("data: {\"type\":\"response.completed\"}\r\n\r\n")

        val events = mutableListOf<ResponseEvent>()
        readEvents(buffer) { events.add(it) }

        assertEquals(
            listOf(
                ResponseEvent.TextDelta("a"),
                ResponseEvent.TextDelta("b"),
                ResponseEvent.Completed,
            ),
            events,
        )
    }

    @Test
    fun ignoresCommentsUnknownFieldsUnknownEventsDoneAndEmptyData() {
        val stream = buildString {
            append(": comment line\n\n")
            append("id: 42\n")
            append("retry: 1000\n")
            append("unknown_field: value\n")
            append("event: custom.ping\n")
            append("data: not-json-at-all\n\n")
            append("data:\n\n")
            append("data: {\"type\":\"response.future_event\",\"extra\":123}\n\n")
            append("event: message\n")
            append(
                "data: {\"type\":\"response.output_text.delta\",\"delta\":\"ok\",\"extra\":true}\n\n"
            )
            append("data: [DONE]\n\n")
            append("data:{\"type\":\"response.completed\"}\n\n")
        }

        val events = mutableListOf<ResponseEvent>()
        readEvents(bufferOf(stream)) { events.add(it) }

        assertEquals(listOf(ResponseEvent.TextDelta("ok"), ResponseEvent.Completed), events)
    }

    @Test
    fun skipsEmptyTextDelta() {
        val stream = buildString {
            append("data: {\"type\":\"response.output_text.delta\",\"delta\":\"\"}\n\n")
            append("data: {\"type\":\"response.output_text.delta\",\"delta\":\"hi\"}\n\n")
            append("data: {\"type\":\"response.completed\"}\n\n")
        }

        val events = mutableListOf<ResponseEvent>()
        readEvents(bufferOf(stream)) { events.add(it) }

        assertEquals(listOf(ResponseEvent.TextDelta("hi"), ResponseEvent.Completed), events)
    }

    @Test
    fun readsAcrossOneByteChunks() {
        val stream = buildString {
            append("\uFEFF")
            append("event: response.output_text.delta\r\n")
            append("data: {\"type\":\"response.output_text.delta\",\"delta\":\"héllo\"}\r\n\r\n")
            append("event: response.completed\r")
            append("data: {\"type\":\"response.completed\"}\r\r")
        }
        val bytes = stream.encodeUtf8()
        val delegate = Buffer().write(bytes)
        val oneByteSource =
            object : ForwardingSource(delegate) {
                    override fun read(sink: Buffer, byteCount: Long): Long =
                        super.read(sink, minOf(byteCount, 1L))
                }
                .buffer()

        val events = mutableListOf<ResponseEvent>()
        readEvents(oneByteSource) { events.add(it) }

        assertEquals(listOf(ResponseEvent.TextDelta("héllo"), ResponseEvent.Completed), events)
    }

    @Test
    fun failsOnEmptyStream() {
        val error = captureChatGPTException { readEvents(Buffer()) {} }
        assertEquals(ErrorKind.StreamingError, error.kind)
    }

    @Test
    fun failsOnEarlyEofAfterDeltas() {
        val stream = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"partial\"}\n\n"
        val events = mutableListOf<ResponseEvent>()

        val error = captureChatGPTException { readEvents(bufferOf(stream)) { events.add(it) } }

        assertEquals(ErrorKind.StreamingError, error.kind)
        assertEquals(listOf(ResponseEvent.TextDelta("partial")), events)
    }

    @Test
    fun failsOnEofMidEventWithoutBlankLine() {
        val stream = "event: response.completed\ndata: {\"type\":\"response.completed\"}"

        val error = captureChatGPTException { readEvents(bufferOf(stream)) {} }

        assertEquals(ErrorKind.StreamingError, error.kind)
    }

    @Test
    fun failsWhenOnlyDoneSentinelReceived() {
        val error = captureChatGPTException { readEvents(bufferOf("data: [DONE]\n\n")) {} }
        assertEquals(ErrorKind.StreamingError, error.kind)
    }

    @Test
    fun blankLineClearsStaleEventName() {
        val stream = buildString {
            append("event: response.completed\n\n")
            append("data: {\"type\":\"response.output_text.delta\",\"delta\":\"hi\"}\n\n")
        }
        val events = mutableListOf<ResponseEvent>()

        val error = captureChatGPTException { readEvents(bufferOf(stream)) { events.add(it) } }

        assertEquals(ErrorKind.StreamingError, error.kind)
        assertEquals(listOf(ResponseEvent.TextDelta("hi")), events)
    }

    @Test
    fun failsOnResponseIncomplete() {
        val stream =
            "event: response.incomplete\n" +
                "data: {\"type\":\"response.incomplete\",\"response\":{\"incomplete_details\":{\"reason\":\"max_output_tokens\"}}}\n\n"

        val error = captureChatGPTException { readEvents(bufferOf(stream)) {} }

        assertEquals(ErrorKind.StreamingError, error.kind)
        assertFalse(error.message.orEmpty().contains("max_output_tokens"))
    }

    @Test
    fun wrapsIoAndEofExceptionsWithoutLeakingDetails() {
        for (thrown in listOf(IOException("secret-token-value"), EOFException("secret-eof"))) {
            val failingSource =
                object : ForwardingSource(Buffer()) {
                        override fun read(sink: Buffer, byteCount: Long): Long = throw thrown
                    }
                    .buffer()

            val error = captureChatGPTException { readEvents(failingSource) {} }

            assertEquals(ErrorKind.StreamingError, error.kind)
            assertFalse(error.message.orEmpty().contains("secret-"))
        }
    }

    @Test
    fun acceptsLineAtExactLimitAndRejectsOverLimit() {
        val okLine =
            ":" +
                "a".repeat((MAX_SSE_LINE_BYTES - 1L).toInt()) +
                "\n" +
                "data: {\"type\":\"response.completed\"}\n\n"
        val events = mutableListOf<ResponseEvent>()
        readEvents(bufferOf(okLine)) { events.add(it) }
        assertEquals(listOf(ResponseEvent.Completed), events)

        val tooLongLine =
            ":" +
                "a".repeat(MAX_SSE_LINE_BYTES.toInt()) +
                "\n" +
                "data: {\"type\":\"response.completed\"}\n\n"
        val error = captureChatGPTException { readEvents(bufferOf(tooLongLine)) {} }
        assertEquals(ErrorKind.StreamingError, error.kind)
    }

    @Test
    fun rejectsMultilineEventExceedingMaxEventBytes() {
        val chunkSize = 900_000
        val chunk = "data: " + "x".repeat(chunkSize) + "\n"
        val stream = chunk.repeat(5) + "\n"

        val error = captureChatGPTException { readEvents(bufferOf(stream)) {} }

        assertEquals(ErrorKind.StreamingError, error.kind)
    }

    @Test
    fun rejectsMalformedAndNonObjectJsonWithoutLeakingPayload() {
        val invalidPayloads =
            listOf(
                "{secret-payload",
                "[]",
                "\"secret-payload\"",
                "null",
                "{\"type\":\"response.completed\"} trailing",
            )

        for (payload in invalidPayloads) {
            val error = captureChatGPTException { readEvents(bufferOf("data: $payload\n\n")) {} }
            assertEquals(ErrorKind.SerializationError, error.kind)
            assertFalse(error.message.orEmpty().contains("secret-payload"))
        }
    }

    @Test
    fun rejectsMissingOrNonStringDelta() {
        val payloads =
            listOf(
                "{\"type\":\"response.output_text.delta\"}",
                "{\"type\":\"response.output_text.delta\",\"delta\":123}",
                "{\"type\":\"response.output_text.delta\",\"delta\":null}",
            )

        for (payload in payloads) {
            val error = captureChatGPTException { readEvents(bufferOf("data: $payload\n\n")) {} }
            assertEquals(ErrorKind.SerializationError, error.kind)
        }
    }

    @Test
    fun rejectsMismatchedEventHeaderAndJsonType() {
        val stream =
            "event: response.completed\n" +
                "data: {\"type\":\"response.output_text.delta\",\"delta\":\"x\"}\n\n"

        val error = captureChatGPTException { readEvents(bufferOf(stream)) {} }

        assertEquals(ErrorKind.SerializationError, error.kind)
    }

    @Test
    fun delegatesErrorAndResponseFailedCodesToServiceErrorWithoutLeakingMessage() {
        val cases =
            listOf(
                "event: error\ndata: {\"type\":\"error\",\"code\":\"rate_limit_exceeded\",\"message\":\"secret-detail\"}\n\n" to
                    "rate_limit_exceeded",
                "event: error\ndata: {\"error\":{\"code\":\"insufficient_quota\",\"message\":\"secret-detail\"}}\n\n" to
                    "insufficient_quota",
                "event: error\ndata: {\"type\":\"error\",\"code\":\"   \",\"message\":\"secret-detail\"}\n\n" to
                    null,
                "event: response.failed\ndata: {\"type\":\"response.failed\",\"response\":{\"status\":\"failed\",\"error\":{\"code\":\"server_error\",\"message\":\"secret-detail\"}}}\n\n" to
                    "server_error",
                "event: response.failed\ndata: {\"type\":\"response.failed\",\"response\":{\"status\":\"failed\"}}\n\n" to
                    null,
            )

        for ((stream, expectedCode) in cases) {
            val expected = serviceError(0, expectedCode)
            val actual = captureChatGPTException { readEvents(bufferOf(stream)) {} }
            assertEquals(expected.kind, actual.kind)
            assertFalse(actual.message.orEmpty().contains("secret-detail"))
        }
    }

    private fun bufferOf(content: String): Buffer = Buffer().writeUtf8(content)

    private fun captureChatGPTException(block: () -> Unit): ChatGPTException {
        try {
            block()
        } catch (e: ChatGPTException) {
            return e
        }
        fail("Expected ChatGPTException")
        throw AssertionError("unreachable")
    }
}
