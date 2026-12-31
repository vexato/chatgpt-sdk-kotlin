package io.github.vexato.chatgpt

import java.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okio.BufferedSource
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString

internal const val MAX_SSE_LINE_BYTES: Long = 1L * 1024L * 1024L
internal const val MAX_SSE_EVENT_BYTES: Long = 4L * 1024L * 1024L

private const val CR: Byte = '\r'.code.toByte()
private const val LF: Byte = '\n'.code.toByte()
private const val UNKNOWN_HTTP_STATUS: Int = 0

private const val EVENT_MESSAGE = "message"
private const val EVENT_ERROR = "error"
private const val EVENT_TEXT_DELTA = "response.output_text.delta"
private const val EVENT_COMPLETED = "response.completed"
private const val EVENT_FAILED = "response.failed"
private const val EVENT_INCOMPLETE = "response.incomplete"
private const val DONE_SENTINEL = "[DONE]"

private val KNOWN_EVENTS =
    setOf(EVENT_ERROR, EVENT_TEXT_DELTA, EVENT_COMPLETED, EVENT_FAILED, EVENT_INCOMPLETE)

private val LINE_TERMINATORS = "\r\n".encodeUtf8()
private val SSE_PREFIXES = listOf("data:", "event:", "id:", "retry:", ":").map { it.encodeUtf8() }

internal fun badStream(reason: String): Nothing =
    throw ChatGPTException(
        ErrorKind.SerializationError,
        networkStep = NetworkStep.Response,
        networkReason = reason,
    )

/** A gateway can omit or relabel the media type. Only accept recognizable SSE framing. */
internal fun hasEventFraming(source: BufferedSource): Boolean {
    val offset = if (source.rangeEquals(0, UTF8_BOM)) UTF8_BOM.size.toLong() else 0L
    return SSE_PREFIXES.any { source.rangeEquals(offset, it) }
}

private val UTF8_BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()).toByteString()

internal fun readEvents(source: BufferedSource, emit: (ResponseEvent) -> Unit) {
    val reader = LineReader(source, MAX_SSE_LINE_BYTES)
    val dataBuilder = StringBuilder()
    var eventName: String? = null
    var hasData = false
    var eventDataBytes = 0L

    try {
        while (true) {
            val line = reader.readLine() ?: throw ChatGPTException(ErrorKind.StreamingError)

            if (line.isEmpty()) {
                val dispatchedCompleted =
                    if (hasData) {
                        val payload = dataBuilder.toString()
                        val currentEvent = eventName
                        eventName = null
                        hasData = false
                        eventDataBytes = 0L
                        dataBuilder.setLength(0)

                        if (payload.isNotEmpty()) {
                            dispatchEvent(currentEvent, payload, emit)
                        } else {
                            false
                        }
                    } else {
                        eventName = null
                        false
                    }

                if (dispatchedCompleted) {
                    return
                }
                continue
            }

            if (line.startsWith(':')) {
                continue
            }

            val colonIndex = line.indexOf(':')
            val field: String
            val value: String
            val valueBytes: Long

            if (colonIndex == -1) {
                field = line
                value = ""
                valueBytes = 0L
            } else {
                field = line.substring(0, colonIndex)
                val valueStart =
                    if (colonIndex + 1 < line.length && line[colonIndex + 1] == ' ') {
                        colonIndex + 2
                    } else {
                        colonIndex + 1
                    }
                value = line.substring(valueStart)
                // Field name, ':', and optional single leading ' ' are all single-byte ASCII.
                valueBytes = reader.lastLineBytes - valueStart
            }

            when (field) {
                "event" -> eventName = value
                "data" -> {
                    val separatorBytes = if (hasData) 1L else 0L
                    val nextSize = eventDataBytes + separatorBytes + valueBytes
                    if (nextSize > MAX_SSE_EVENT_BYTES) {
                        throw ChatGPTException(ErrorKind.StreamingError)
                    }
                    eventDataBytes = nextSize
                    if (hasData) {
                        dataBuilder.append('\n')
                    }
                    dataBuilder.append(value)
                    hasData = true
                }
                else -> Unit // Ignore unknown fields (id, retry, extensions).
            }
        }
    } catch (e: ChatGPTException) {
        throw e
    } catch (_: IOException) {
        throw ChatGPTException(ErrorKind.StreamingError)
    }
}

private fun dispatchEvent(
    rawEventName: String?,
    payload: String,
    emit: (ResponseEvent) -> Unit,
): Boolean {
    val eventName =
        if (rawEventName.isNullOrEmpty() || rawEventName == EVENT_MESSAGE) {
            null
        } else {
            rawEventName
        }

    if (payload.isBlank() || (eventName == null && payload.trim() == DONE_SENTINEL)) {
        return false
    }

    if (eventName != null && eventName !in KNOWN_EVENTS) {
        return false
    }

    val obj = parseJsonObject(payload)
    val jsonType = obj.optionalString("type")

    if (eventName == EVENT_ERROR || (jsonType == null && obj.objectOrNull("error") != null)) {
        throw serviceError(UNKNOWN_HTTP_STATUS, extractErrorCode(obj))
    }

    if (eventName != null && jsonType != null && jsonType != eventName) {
        badStream("SSE type mismatch")
    }

    return when (jsonType ?: eventName) {
        EVENT_TEXT_DELTA -> {
            val delta = obj.requireString("delta")
            if (delta.isNotEmpty()) {
                emit(ResponseEvent.TextDelta(delta))
            }
            false
        }
        EVENT_COMPLETED -> {
            emit(ResponseEvent.Completed)
            true
        }
        EVENT_FAILED -> {
            val code =
                obj.objectOrNull("response")?.objectOrNull("error")?.nonBlankStringOrNull("code")
                    ?: extractErrorCode(obj)
            throw serviceError(UNKNOWN_HTTP_STATUS, code)
        }
        EVENT_INCOMPLETE -> throw ChatGPTException(ErrorKind.StreamingError)
        EVENT_ERROR -> throw serviceError(UNKNOWN_HTTP_STATUS, extractErrorCode(obj))
        else -> false
    }
}

private fun parseJsonObject(payload: String): JsonObject {
    val element =
        try {
            Json.parseToJsonElement(payload)
        } catch (_: SerializationException) {
            badStream("SSE JSON")
        } catch (_: IllegalArgumentException) {
            badStream("SSE JSON")
        }
    return element as? JsonObject ?: badStream("SSE object")
}

private fun extractErrorCode(obj: JsonObject): String? =
    obj.nonBlankStringOrNull("code") ?: obj.objectOrNull("error")?.nonBlankStringOrNull("code")

private fun JsonObject.objectOrNull(key: String): JsonObject? = this[key] as? JsonObject

private fun JsonObject.optionalString(key: String): String? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    if (element !is JsonPrimitive || !element.isString) {
        badStream("SSE type")
    }
    return element.content
}

private fun JsonObject.nonBlankStringOrNull(key: String): String? {
    val element = this[key] ?: return null
    if (element !is JsonPrimitive || !element.isString) return null
    return element.content.takeIf { it.isNotBlank() }
}

private fun JsonObject.requireString(key: String): String {
    val element = this[key] ?: badStream("Missing text delta")
    if (element !is JsonPrimitive || !element.isString) {
        badStream("Invalid text delta")
    }
    return element.content
}

private class LineReader(private val source: BufferedSource, private val maxLineBytes: Long) {
    private val buffer = source.buffer
    private var bomChecked = false
    private var pendingLf = false
    var lastLineBytes: Long = 0L
        private set

    fun readLine(): String? {
        if (!bomChecked) {
            bomChecked = true
            if (source.request(1L) && buffer[0L] == UTF8_BOM[0]) {
                if (source.request(UTF8_BOM.size.toLong()) && buffer.rangeEquals(0L, UTF8_BOM)) {
                    source.skip(UTF8_BOM.size.toLong())
                }
            }
        }

        if (pendingLf) {
            pendingLf = false
            if (source.request(1L) && buffer[0L] == LF) {
                buffer.readByte()
            }
        }

        var scanned = 0L
        while (true) {
            if (buffer.size > scanned) {
                val end = minOf(buffer.size, maxLineBytes + 1L)
                val nlIndex = buffer.indexOfElement(LINE_TERMINATORS, scanned)
                if (nlIndex != -1L && nlIndex < end) {
                    lastLineBytes = nlIndex
                    val line = buffer.readUtf8(nlIndex)
                    if (buffer.readByte() == CR) {
                        pendingLf = true
                    }
                    return line
                }
                scanned = end
                if (scanned > maxLineBytes) {
                    throw ChatGPTException(ErrorKind.StreamingError)
                }
            }

            if (!source.request(scanned + 1L)) {
                if (buffer.size == 0L) {
                    lastLineBytes = 0L
                    return null
                }
                if (buffer.size > maxLineBytes) {
                    throw ChatGPTException(ErrorKind.StreamingError)
                }
                lastLineBytes = buffer.size
                return buffer.readUtf8(buffer.size)
            }
        }
    }
}
