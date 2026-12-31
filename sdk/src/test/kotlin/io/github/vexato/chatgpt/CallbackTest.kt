package io.github.vexato.chatgpt

import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CallbackTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    @Test
    fun bindsLoopbackEphemeralCallbackPath() {
        Callback().use { callback ->
            val uri = URI(callback.redirect)
            assertEquals("http", uri.scheme)
            assertEquals("127.0.0.1", uri.host)
            assertTrue(uri.port in 1..65535)
            assertEquals("/auth/callback", uri.path)
            assertNull(uri.query)
        }
    }

    @Test
    fun initialFlowReturnsDecodedGrantAndDoesNotReflectSecrets() = runBlocking {
        kotlinx.coroutines.supervisorScope {
            Callback().use { callback ->
                val waiting = async(Dispatchers.IO) { callback.await("st&a=te", null) }
                val response =
                    get(
                        callback,
                        "/auth/callback?code=co%26de%3D1&state=st%26a%3Dte&client_id=issued-1",
                    )
                val grant = waiting.await()
                assertEquals("co&de=1", grant.code)
                assertEquals("issued-1", grant.clientId)
                assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"))
                assertFalse(response.contains("co&de"))
                assertFalse(response.contains("st&a=te"))
                assertFalse(response.contains("issued-1"))
            }
        }
    }

    @Test
    fun returningFlowAcceptsMatchingOrOmittedClientId() = runBlocking {
        kotlinx.coroutines.supervisorScope {
            Callback().use { callback ->
                val waiting = async(Dispatchers.IO) { callback.await("s1", "client-a") }
                assertTrue(
                    get(callback, "/auth/callback?code=c1&state=s1&client_id=client-a")
                        .startsWith("HTTP/1.1 200 ")
                )
                assertEquals("client-a", waiting.await().clientId)
            }
            Callback().use { callback ->
                val waiting = async(Dispatchers.IO) { callback.await("s2", "client-b") }
                assertTrue(
                    get(callback, "/auth/callback?code=c2&state=s2").startsWith("HTTP/1.1 200 ")
                )
                val grant = waiting.await()
                assertEquals("c2", grant.code)
                assertEquals("client-b", grant.clientId)
            }
        }
    }

    @Test
    fun validatesInitialAndReturningClientIds() = runBlocking {
        kotlinx.coroutines.supervisorScope {
            val badInitial =
                listOf(
                    "/auth/callback?code=c1&state=s1",
                    "/auth/callback?code=c1&state=s1&client_id=%20",
                    "/auth/callback?code=c1&state=s1&client_id=dynamic_agent_client",
                )
            for (target in badInitial) {
                Callback().use { callback ->
                    val waiting = async(Dispatchers.IO) { callback.await("s1", null) }
                    assertTrue(get(callback, target).startsWith("HTTP/1.1 400 "))
                    assertError(ErrorKind.InvalidSession) { waiting.await() }
                }
            }
            Callback().use { callback ->
                val waiting = async(Dispatchers.IO) { callback.await("s1", "expected-id") }
                assertTrue(
                    get(callback, "/auth/callback?code=c1&state=s1&client_id=wrong-id")
                        .startsWith("HTTP/1.1 400 ")
                )
                assertError(ErrorKind.InvalidSession) { waiting.await() }
            }
            Callback().use { callback ->
                assertError(ErrorKind.InvalidSession) {
                    callback.await("s1", "dynamic_agent_client")
                }
                assertError(ErrorKind.InvalidSession) { callback.await(" ", null) }
            }
        }
    }

    @Test
    fun validatesStateIncludingAccessDenied() = runBlocking {
        kotlinx.coroutines.supervisorScope {
            Callback().use { callback ->
                val waiting = async(Dispatchers.IO) { callback.await("expected", null) }
                val response = get(callback, "/auth/callback?error=access_denied&state=expected")
                assertTrue(response.startsWith("HTTP/1.1 200 "))
                assertFalse(response.contains("access_denied"))
                assertError(ErrorKind.AuthorizationDenied) { waiting.await() }
            }
            for (target in
                listOf(
                    "/auth/callback?error=access_denied&state=wrong",
                    "/auth/callback?error=access_denied",
                    "/auth/callback?error=access_denied&code=c1&state=expected",
                    "/auth/callback?error=server_error&state=expected",
                    "/auth/callback?code=c1&state=wrong",
                    "/auth/callback?code=c1",
                )) {
                Callback().use { callback ->
                    val waiting = async(Dispatchers.IO) { callback.await("expected", null) }
                    assertTrue(get(callback, target).startsWith("HTTP/1.1 400 "))
                    assertError(ErrorKind.InvalidSession) { waiting.await() }
                }
            }
        }
    }

    @Test
    fun rejectsDuplicateAndMalformedQueryParams() = runBlocking {
        kotlinx.coroutines.supervisorScope {
            val queries =
                listOf(
                    "code=a&code=b&state=s&client_id=c",
                    "code=a&state=s&%73tate=s&client_id=c",
                    "code=a&state=s&client_id=c1&client_id=c2",
                    "code=a&state=s&client_id=c&x=1&x=2",
                    "code=a&&state=s&client_id=c",
                    "code&state=s&client_id=c",
                    "code=%ZZ&state=s&client_id=c",
                    "code=%2&state=s&client_id=c",
                    "code=%FF&state=s&client_id=c",
                    "code=a%00b&state=s&client_id=c",
                )
            for (query in queries) {
                Callback().use { callback ->
                    val waiting = async(Dispatchers.IO) { callback.await("s", null) }
                    assertTrue(get(callback, "/auth/callback?$query").startsWith("HTTP/1.1 400 "))
                    assertError(ErrorKind.InvalidSession) { waiting.await() }
                }
            }
        }
    }

    @Test
    fun ignoresStrayFaviconWrongHostAndBadHttpThenAcceptsValidCallback() = runBlocking {
        kotlinx.coroutines.supervisorScope {
            Callback().use { callback ->
                val port = URI(callback.redirect).port
                val host = "127.0.0.1:$port"
                val waiting = async(Dispatchers.IO) { callback.await("s1", null) }

                assertTrue(get(callback, "/favicon.ico").startsWith("HTTP/1.1 404 "))
                assertTrue(get(callback, "/auth/callback/").startsWith("HTTP/1.1 404 "))
                assertTrue(
                    get(callback, "/auth/CALLBACK?code=c&state=s1&client_id=i")
                        .startsWith("HTTP/1.1 404 ")
                )
                assertTrue(
                    get(callback, "/auth/callback?code=c&state=s1&client_id=i", method = "POST")
                        .startsWith("HTTP/1.1 405 ")
                )
                assertTrue(
                    get(
                            callback,
                            "/auth/callback?code=c&state=s1&client_id=i",
                            host = "localhost:$port",
                        )
                        .startsWith("HTTP/1.1 400 ")
                )
                assertTrue(
                    send(port, "GET /auth/callback?code=c&state=s1&client_id=i HTTP/1.1\r\n\r\n")
                        .startsWith("HTTP/1.1 400 ")
                )
                assertTrue(
                    get(
                            callback,
                            "/auth/callback?code=c&state=s1&client_id=i",
                            extraHeaders = "Host: $host\r\n",
                        )
                        .startsWith("HTTP/1.1 400 ")
                )
                assertTrue(
                    get(
                            callback,
                            "/auth/callback?code=c&state=s1&client_id=i",
                            extraHeaders = "Transfer-Encoding: chunked\r\n",
                        )
                        .startsWith("HTTP/1.1 400 ")
                )
                assertTrue(
                    get(
                            callback,
                            "/auth/callback?code=c&state=s1&client_id=i",
                            extraHeaders = "Content-Length: 5\r\n",
                        )
                        .startsWith("HTTP/1.1 400 ")
                )
                assertTrue(
                    get(callback, "http://$host/auth/callback?code=c&state=s1&client_id=i")
                        .startsWith("HTTP/1.1 400 ")
                )
                assertTrue(
                    get(callback, "/auth/callback?code=c&state=s1&client_id=i#frag")
                        .startsWith("HTTP/1.1 400 ")
                )
                assertTrue(
                    get(
                            callback,
                            "/auth/callback?code=c&state=s1&client_id=i",
                            version = "HTTP/1.0",
                        )
                        .startsWith("HTTP/1.1 400 ")
                )
                assertTrue(
                    send(
                            port,
                            "GET /auth/callback?code=c&state=s1&client_id=i HTTP/1.1\nHost: $host\n\n",
                        )
                        .startsWith("HTTP/1.1 400 ")
                )
                assertTrue(
                    get(callback, "/auth/callback?code=" + "a".repeat(8200))
                        .startsWith("HTTP/1.1 400 ")
                )
                assertTrue(
                    get(
                            callback,
                            "/auth/callback",
                            extraHeaders = "X-Big: " + "a".repeat(4100) + "\r\n",
                        )
                        .startsWith("HTTP/1.1 400 ")
                )
                val manyHeaders = (1..65).joinToString("") { "X-H$it: v\r\n" }
                assertTrue(
                    get(callback, "/auth/callback", extraHeaders = manyHeaders)
                        .startsWith("HTTP/1.1 400 ")
                )
                assertEquals("", send(port, ""))

                assertTrue(
                    get(callback, "/auth/callback?code=ok&state=s1&client_id=issued")
                        .startsWith("HTTP/1.1 200 ")
                )
                val grant = waiting.await()
                assertEquals("ok", grant.code)
                assertEquals("issued", grant.clientId)
            }
        }
    }

    @Test
    fun cancellationAndTimeoutCloseSocketPromptly() = runBlocking {
        kotlinx.coroutines.supervisorScope {
            Callback().use { callback ->
                val port = URI(callback.redirect).port
                try {
                    withTimeout(150) { callback.await("s1", null) }
                    fail("Expected TimeoutCancellationException")
                } catch (_: TimeoutCancellationException) {}
                assertPortClosed(port)
            }
            Callback().use { callback ->
                val port = URI(callback.redirect).port
                val waiting = async(Dispatchers.IO) { callback.await("s1", null) }
                Socket(loopback, port).use { silent ->
                    delay(50)
                    waiting.cancel()
                    try {
                        withTimeout(1_000) { waiting.await() }
                        fail("Expected CancellationException")
                    } catch (_: CancellationException) {}
                    assertTrue(silent.isConnected)
                }
                assertPortClosed(port)
            }
        }
    }

    @Test
    fun closeAndReuseBehavior() = runBlocking {
        kotlinx.coroutines.supervisorScope {
            val callback = Callback()
            val port = URI(callback.redirect).port
            callback.close()
            callback.close()
            assertPortClosed(port)
            assertError(ErrorKind.NetworkError) { callback.await("s1", null) }

            Callback().use { active ->
                val activePort = URI(active.redirect).port
                val waiting = async(Dispatchers.IO) { active.await("s1", null) }
                Socket(loopback, activePort).use {
                    delay(50)
                    active.close()
                    assertError(ErrorKind.NetworkError) { withTimeout(1_000) { waiting.await() } }
                }
            }
            Callback().use { once ->
                val first = async(Dispatchers.IO) { once.await("s1", null) }
                delay(50)
                assertError(ErrorKind.InvalidSession) { once.await("s1", null) }
                assertTrue(
                    get(once, "/auth/callback?code=c&state=s1&client_id=i")
                        .startsWith("HTTP/1.1 200 ")
                )
                assertEquals("c", first.await().code)
            }
        }
    }

    private fun get(
        callback: Callback,
        target: String,
        host: String = "127.0.0.1:${URI(callback.redirect).port}",
        method: String = "GET",
        version: String = "HTTP/1.1",
        extraHeaders: String = "",
    ): String {
        val port = URI(callback.redirect).port
        return send(
            port,
            "$method $target $version\r\nHost: $host\r\n${extraHeaders}Connection: close\r\n\r\n",
        )
    }

    private fun send(port: Int, raw: String): String =
        Socket(loopback, port).use { socket ->
            socket.soTimeout = 3_000
            socket.getOutputStream().apply {
                write(raw.toByteArray(Charsets.ISO_8859_1))
                flush()
            }
            if (raw.isEmpty()) socket.shutdownOutput()
            String(socket.getInputStream().readBytes(), Charsets.UTF_8)
        }

    private fun assertPortClosed(port: Int) {
        try {
            Socket(loopback, port).use {}
            fail("Expected loopback port to be closed")
        } catch (_: IOException) {}
    }

    private suspend fun assertError(expected: ErrorKind, block: suspend () -> Unit) {
        try {
            block()
            fail("Expected ChatGPTException($expected)")
        } catch (e: ChatGPTException) {
            assertEquals(expected, e.kind)
            assertEquals(expected.detail, e.message)
        }
    }
}
