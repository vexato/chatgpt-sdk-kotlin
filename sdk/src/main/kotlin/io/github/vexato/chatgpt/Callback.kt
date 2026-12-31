package io.github.vexato.chatgpt

import java.io.*
import java.net.*
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*

private const val CALLBACK_PATH = "/auth/callback"
private const val DYNAMIC_CLIENT_ID = "dynamic_agent_client"
private const val MAX_REQUEST_LINE = 8192
private const val MAX_HEADER_LINE = 4096
private const val MAX_HEADER_BYTES = 16_384
private const val MAX_HEADERS = 64
private const val MAX_PARAMS = 32
private const val CLIENT_SO_TIMEOUT_MS = 3_000
private val LOOPBACK = byteArrayOf(127, 0, 0, 1)

internal class Grant(val code: String, val clientId: String)

internal class Callback : Closeable {
    private val server = bindLoopback()
    private val expectedHost = "127.0.0.1:${server.localPort}"
    val redirect: String = "http://$expectedHost$CALLBACK_PATH"
    private val closed = AtomicBoolean(false)
    private val awaited = AtomicBoolean(false)
    @Volatile private var activeClient: Socket? = null

    suspend fun await(state: String, clientId: String?): Grant {
        if (
            state.isBlank() ||
                (clientId != null && (clientId.isBlank() || clientId == DYNAMIC_CLIENT_ID))
        )
            invalidSession()
        if (!awaited.compareAndSet(false, true)) invalidSession()
        if (closed.get()) throw ChatGPTException(ErrorKind.NetworkError)
        return withContext(Dispatchers.IO) {
            val handle =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        close()
                    }
                }
            try {
                var result: Grant? = null
                while (result == null) {
                    coroutineContext.ensureActive()
                    val client =
                        try {
                            server.accept()
                        } catch (_: IOException) {
                            coroutineContext.ensureActive()
                            throw ChatGPTException(ErrorKind.NetworkError)
                        }
                    activeClient = client
                    try {
                        if (closed.get()) {
                            coroutineContext.ensureActive()
                            throw ChatGPTException(ErrorKind.NetworkError)
                        }
                        client.soTimeout = CLIENT_SO_TIMEOUT_MS
                        result = handleClient(client, state, clientId)
                    } finally {
                        activeClient = null
                        runCatching { client.close() }
                    }
                }
                result
            } finally {
                handle.cancel()
                close()
            }
        }
    }

    override fun close() {
        closed.set(true)
        runCatching { activeClient?.close() }
        runCatching { server.close() }
    }

    private suspend fun handleClient(client: Socket, state: String, clientId: String?): Grant? {
        val rawQuery =
            try {
                readCallbackQuery(BufferedInputStream(client.getInputStream(), 1024), expectedHost)
                    ?: return null
            } catch (e: HttpReject) {
                writeResponse(client, e.status, e.reason, e.reason, e.extra)
                return null
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
                if (closed.get()) throw ChatGPTException(ErrorKind.NetworkError)
                return null
            }
        return try {
            val grant = validateCallback(rawQuery, state, clientId)
            writeResponse(
                client,
                200,
                "OK",
                "Callback received. Close this tab and return to the app now to finish signing in.",
            )
            grant
        } catch (e: ChatGPTException) {
            val denied = e.kind == ErrorKind.AuthorizationDenied
            writeResponse(
                client,
                if (denied) 200 else 400,
                if (denied) "OK" else "Bad Request",
                if (denied) "Authorization cancelled. You may close this tab."
                else "Invalid callback.",
            )
            throw e
        }
    }
}

private class HttpReject(val status: Int, val reason: String, val extra: String = "") :
    Exception(null, null, false, false)

private fun bindLoopback(): ServerSocket =
    ServerSocket().let { s ->
        try {
            s.reuseAddress = false
            s.bind(InetSocketAddress(InetAddress.getByAddress(LOOPBACK), 0), 8)
            s
        } catch (_: IOException) {
            runCatching { s.close() }
            throw ChatGPTException(ErrorKind.NetworkError)
        } catch (_: SecurityException) {
            runCatching { s.close() }
            throw ChatGPTException(ErrorKind.NetworkError)
        }
    }

private fun readCallbackQuery(input: InputStream, expectedHost: String): String? {
    val parts = (readAsciiLine(input, MAX_REQUEST_LINE, false) ?: return null).split(' ')
    if (parts.size != 3 || parts[2] != "HTTP/1.1") throw HttpReject(400, "Bad Request")
    val (method, target) = parts
    if (!target.startsWith('/') || target.startsWith("//") || '#' in target)
        throw HttpReject(400, "Bad Request")
    var host: String? = null
    var hasCl = false
    var count = 0
    var bytes = 0
    while (true) {
        val h = readAsciiLine(input, MAX_HEADER_LINE, true) ?: throw HttpReject(400, "Bad Request")
        if (h.isEmpty()) break
        bytes += h.length + 2
        if (++count > MAX_HEADERS || bytes > MAX_HEADER_BYTES) throw HttpReject(400, "Bad Request")
        val colon = h.indexOf(':')
        val name = if (colon > 0) h.substring(0, colon) else throw HttpReject(400, "Bad Request")
        if (name.any { !isTokenChar(it) }) throw HttpReject(400, "Bad Request")
        val value = h.substring(colon + 1).trim { it == ' ' || it == '\t' }
        when (name.lowercase()) {
            "host" -> if (host != null) throw HttpReject(400, "Bad Request") else host = value
            "transfer-encoding" -> throw HttpReject(400, "Bad Request")
            "content-length" ->
                if (hasCl || value != "0") throw HttpReject(400, "Bad Request") else hasCl = true
        }
    }
    if (host != expectedHost) throw HttpReject(400, "Bad Request")
    if (method != "GET") throw HttpReject(405, "Method Not Allowed", "Allow: GET\r\n")
    val q = target.indexOf('?')
    if ((if (q == -1) target else target.substring(0, q)) != CALLBACK_PATH)
        throw HttpReject(404, "Not Found")
    return if (q == -1) "" else target.substring(q + 1)
}

private fun readAsciiLine(input: InputStream, maxBytes: Int, allowObs: Boolean): String? {
    val out = ByteArrayOutputStream()
    while (true) {
        val b = input.read()
        if (b == -1) return if (out.size() == 0) null else throw HttpReject(400, "Bad Request")
        if (b == '\r'.code) {
            if (input.read() != '\n'.code) throw HttpReject(400, "Bad Request")
            return String(out.toByteArray(), Charsets.ISO_8859_1)
        }
        val ok =
            if (allowObs) b == '\t'.code || b in 0x20..0x7E || b in 0x80..0xFF else b in 0x20..0x7E
        if (!ok || out.size() >= maxBytes) throw HttpReject(400, "Bad Request")
        out.write(b)
    }
}

private fun validateCallback(
    rawQuery: String,
    expectedState: String,
    expectedClientId: String?,
): Grant {
    val params = LinkedHashMap<String, String>()
    if (rawQuery.isNotEmpty())
        for (pair in rawQuery.split('&')) {
            val eq = pair.indexOf('=')
            if (pair.isEmpty() || eq <= 0) invalidSession()
            val key = decodeComponent(pair.substring(0, eq))
            val value = decodeComponent(pair.substring(eq + 1))
            if (params.size >= MAX_PARAMS || params.put(key, value) != null) invalidSession()
        }
    if (!same(expectedState, params["state"] ?: invalidSession())) invalidSession()
    params["error"]?.let {
        if (it == "access_denied" && !params.containsKey("code"))
            throw ChatGPTException(ErrorKind.AuthorizationDenied)
        invalidSession()
    }
    val code = params["code"]?.takeIf { it.isNotBlank() } ?: invalidSession()
    val returnedId = params["client_id"]
    val clientId =
        when {
            expectedClientId == null ->
                returnedId?.takeIf { it.isNotBlank() && it != DYNAMIC_CLIENT_ID }
                    ?: invalidSession()
            returnedId != null && !same(expectedClientId, returnedId) -> invalidSession()
            else -> expectedClientId
        }
    return Grant(code, clientId)
}

private fun decodeComponent(raw: String): String {
    val out = ByteArrayOutputStream(raw.length)
    var i = 0
    while (i < raw.length) when (val c = raw[i++]) {
        '+' -> out.write(' '.code)
        '%' ->
            if (i + 1 >= raw.length) invalidSession()
            else out.write((hex(raw[i++]) shl 4) or hex(raw[i++]))
        else -> if (c.code in 0x21..0x7E) out.write(c.code) else invalidSession()
    }
    val s =
        try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(out.toByteArray()))
                .toString()
        } catch (_: CharacterCodingException) {
            invalidSession()
        }
    return if (s.any { it.code < 0x20 || it.code == 0x7F }) invalidSession() else s
}

private fun writeResponse(
    client: Socket,
    status: Int,
    reason: String,
    body: String,
    extra: String = "",
) {
    val bytes = body.toByteArray(Charsets.UTF_8)
    val head =
        "HTTP/1.1 $status $reason\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\n${extra}Connection: close\r\n\r\n"
    runCatching {
        client.getOutputStream().apply {
            write(head.toByteArray(Charsets.ISO_8859_1))
            write(bytes)
            flush()
        }
    }
}

private fun same(a: String, b: String) =
    MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

private fun hex(c: Char) =
    when (c) {
        in '0'..'9' -> c - '0'
        in 'A'..'F' -> c - 'A' + 10
        in 'a'..'f' -> c - 'a' + 10
        else -> invalidSession()
    }

private fun isTokenChar(c: Char) =
    c in '0'..'9' || c in 'A'..'Z' || c in 'a'..'z' || c in "!#$%&'*+-.^_`|~"

private fun invalidSession(): Nothing = throw ChatGPTException(ErrorKind.InvalidSession)
