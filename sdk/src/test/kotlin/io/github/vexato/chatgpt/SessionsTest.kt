package io.github.vexato.chatgpt

import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*

internal class Memory : Vault {
    var data: String? = null

    override fun read() = data

    override fun write(value: String) {
        data = value
    }

    override fun clear() {
        data = null
    }
}

class SessionsTest {
    private val vault = Memory()
    private val server = MockWebServer()
    private val base = server.url("/").toString().trimEnd('/')
    private val http = Transport(4, base, base)
    private val sessions = Sessions(ChatGPTConfig("Orbit Sample"), vault, http) { 1000L }
    private val registration = Registration("issued", "First", subject = "user")
    private val scopes =
        setOf("openid", "resource.invoke", "chatgpt.tokens.use.direct", "offline_access")

    @Test
    fun priorProcessSessionCannotBeForgottenBeforeSignOut() = runBlocking {
        seed(2000)
        assertEquals(ErrorKind.Busy, failure { sessions.forgetAll() }.kind)
        assertTrue(sessions.restore()!!.planEnabled)
    }

    @Test
    fun stagedIdentityIsNeverUsedOrRotatedDuringKeyOutage() = runBlocking {
        seed()
        server.enqueue(
            MockResponse()
                .setBody(
                    """{"access_token":"trial","refresh_token":"new","expires_in":3600,"token_type":"Bearer","id_token":"unchecked"}"""
                )
        )
        repeat(2) { server.enqueue(MockResponse().setResponseCode(503)) }
        repeat(2) { assertEquals(ErrorKind.ServerError, failure { sessions.restore() }.kind) }
        val record = Json.decodeFromString<Records>(vault.data!!)
        assertEquals("new", record.tokens?.refresh)
        assertEquals("unchecked", record.pendingIdentity)
        assertEquals(TOKEN, server.takeRequest().path)
        repeat(2) { assertEquals("/.well-known/openid-configuration", server.takeRequest().path) }
        assertFalse(sessions.isAuthenticated())
    }

    @Test
    fun interruptionNeverReusesAnAmbiguousRotation() = runBlocking {
        seed()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val job = launch(Dispatchers.IO) { sessions.restore() }
        assertNotNull(server.takeRequest(3, java.util.concurrent.TimeUnit.SECONDS))
        withTimeout(2000) { job.cancelAndJoin() }
        assertNull(sessions.restore())
        assertEquals(1, server.requestCount)
        assertEquals(registration.account(), sessions.accounts().single())
    }

    @Test
    fun signOutCancelsActiveCalls() = runBlocking {
        seed(2000)
        sessions.restore()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val job = launch(Dispatchers.IO) { sessions.request { http.models(it) } }
        assertNotNull(server.takeRequest(3, java.util.concurrent.TimeUnit.SECONDS))
        server.enqueue(discovery())
        server.enqueue(MockResponse())
        assertTrue(sessions.signOut())
        withTimeout(2000) { job.join() }
        assertTrue(job.isCancelled)
    }

    @Test
    fun refreshWindowIsRespectedAfterExpiry() = runBlocking {
        vault.write(
            Json.encodeToString(
                Records().update(registration, Credentials("old", "rotate", 900, scopes, 1100))
            )
        )
        assertEquals(100L, failure { sessions.restore() }.retryAfterSeconds)
        assertNotNull(Json.decodeFromString<Records>(vault.data!!).tokens)
        assertEquals(0, server.requestCount)
    }

    private fun seed(expiry: Long = 1010, grants: Set<String> = scopes) {
        vault.write(
            Json.encodeToString(
                Records().update(registration, Credentials("old", "rotate", expiry, grants))
            )
        )
    }

    private fun discovery(url: String = "$base/revoke") =
        MockResponse().setBody("""{"issuer":"$base","revocation_endpoint":"$url"}""")

    @After
    fun close() {
        sessions.close()
        server.shutdown()
    }

    @Test
    fun expiredGrantRefreshesOnceAndStoresRotation() = runBlocking {
        seed()
        server.enqueue(
            MockResponse()
                .setBody(
                    """{"access_token":"new","refresh_token":"next","expires_in":3600,"token_type":"Bearer"}"""
                )
        )
        val results = List(12) { async { sessions.restore() } }.awaitAll()
        assertTrue(results.all { it?.planEnabled == true })
        assertEquals(1, server.requestCount)
        assertEquals("new", sessions.access())
        assertEquals("next", Json.decodeFromString<Records>(vault.data!!).tokens?.refresh)
        val form = server.takeRequest().body.readUtf8()
        assertTrue(form.contains("client_id=issued"))
        assertTrue(form.contains("grant_type=refresh_token"))
        assertFalse(form.contains("scope="))
    }

    @Test
    fun invalidGrantClearsCredentialsAndRetainsRegistration() = runBlocking {
        seed(900)
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"invalid_grant"}"""))
        assertEquals(ErrorKind.SessionExpired, failure { sessions.restore() }.kind)
        assertEquals(listOf(registration.account()), sessions.accounts())
        assertNull(sessions.restore())
        assertFalse(sessions.isAuthenticated())
    }

    @Test
    fun permissionIsSeparateFromIdentity() = runBlocking {
        seed(2000, setOf("openid"))
        assertFalse(sessions.restore()!!.planEnabled)
        assertEquals(ErrorKind.PermissionDenied, failure { sessions.access() }.kind)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun signOutRevokesAndRetainsOnlyRegistration() = runBlocking {
        seed(2000)
        val host = Json.decodeFromString<Records>(vault.data!!).host
        sessions.restore()
        server.enqueue(discovery())
        server.enqueue(MockResponse())
        assertTrue(sessions.signOut())
        server.takeRequest()
        val post = server.takeRequest()
        assertEquals("/revoke", post.path)
        assertTrue(post.body.readUtf8().contains("token_type_hint=refresh_token"))
        val saved = Json.decodeFromString<Records>(vault.data!!)
        assertNull(saved.tokens)
        assertEquals(host, saved.host)
        assertFalse(sessions.isAuthenticated())
        sessions.forgetAll()
        assertNull(vault.data)
    }

    @Test
    fun foreignRevocationOriginReceivesNoCredential() = runBlocking {
        seed(2000)
        server.enqueue(discovery("https://example.invalid/revoke"))
        assertFalse(sessions.signOut())
        assertNull(sessions.restore())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun returningRequestsUseNewPkceAndStableHost() {
        val first = Attempt()
        val next = Attempt()
        val redirect = "http://127.0.0.1:23456/auth/callback"
        val initial = first.url("Orbit Sample", "opaque", redirect, null).toHttpUrl()
        val returning = next.url("Orbit Sample", "opaque", redirect, "issued").toHttpUrl()
        assertEquals("dynamic_agent_client", initial.queryParameter("client_id"))
        assertEquals("Orbit Sample", initial.queryParameter("agent_name_hint"))
        assertNull(returning.queryParameter("agent_name_hint"))
        assertEquals("issued", returning.queryParameter("client_id"))
        assertEquals("opaque", returning.queryParameter("ext_agent_host_id"))
        for (key in listOf("nonce", "state", "code_challenge")) assertNotEquals(
            initial.queryParameter(key),
            returning.queryParameter(key),
        )
        assertEquals("S256", initial.queryParameter("code_challenge_method"))
        val digest = MessageDigest.getInstance("SHA-256").digest(first.verifier.toByteArray())
        assertEquals(
            Base64.getUrlEncoder().withoutPadding().encodeToString(digest),
            initial.queryParameter("code_challenge"),
        )
        assertFalse(initial.toString().contains(first.verifier))
    }

    @Test
    fun waitsForForegroundBeforeConsumingBrowserCode() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"invalid_grant"}"""))
        val waiting = CompletableDeferred<Unit>()
        val resumed = CompletableDeferred<Unit>()
        val attempt = async {
            failure {
                sessions.authorize(
                    null,
                    awaitReturn = {
                        waiting.complete(Unit)
                        resumed.await()
                    },
                ) { url ->
                    val auth = url.toHttpUrl()
                    launch(Dispatchers.IO) {
                        callback(
                            auth.queryParameter("redirect_uri")!!,
                            auth.queryParameter("state")!!,
                        )
                    }
                }
            }
        }
        withTimeout(4000) { waiting.await() }
        assertEquals(0, server.requestCount)
        resumed.complete(Unit)
        assertEquals(ErrorKind.SessionExpired, attempt.await().kind)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun failedExchangeRetainsIssuedIdAndNeverCreatesSession() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"invalid_grant"}"""))
        coroutineScope {
            val error = failure {
                sessions.authorize(null) { url ->
                    val auth = url.toHttpUrl()
                    launch(Dispatchers.IO) {
                        callback(
                            auth.queryParameter("redirect_uri")!!,
                            auth.queryParameter("state")!!,
                        )
                    }
                }
            }
            assertEquals(ErrorKind.SessionExpired, error.kind)
        }
        val record = Json.decodeFromString<Records>(vault.data!!)
        assertNull(record.tokens)
        assertEquals("client-123", record.registrations.single().client)
        assertNull(record.registrations.single().subject)
    }

    @Test
    fun damagedVaultAndClosedClientFailSafely() = runBlocking {
        vault.write("unexpected input")
        assertEquals(ErrorKind.StorageError, failure { sessions.restore() }.kind)
        sessions.close()
        assertEquals(ErrorKind.Closed, failure { sessions.restore() }.kind)
        assertEquals(AuthState.Closed, sessions.state.value)
    }

    @Test
    fun demoStreamingCancellationAndLogout() = runBlocking {
        val demo = Demo()
        assertEquals(ErrorKind.SessionExpired, failure { demo.list() }.kind)
        demo.connect()
        val model = demo.list().first().id
        assertEquals("Offline echo · hi", demo.create(model, "hi").text)
        assertTrue(demo.stream(model, "long answer").first() is ResponseEvent.TextDelta)
        demo.signOut()
        assertNull(demo.restore())
        demo.close()
        assertEquals(ErrorKind.Closed, failure { demo.list() }.kind)
    }

    @Test
    fun invalidConfigurationAndInput() = runBlocking {
        assertThrows(IllegalArgumentException::class.java) { ChatGPTConfig(" ") }
        assertThrows(IllegalArgumentException::class.java) { ChatGPTConfig("Orbit", 0) }
        val demo = Demo()
        demo.connect()
        assertEquals(ErrorKind.InvalidRequest, failure { demo.create("echo", "") }.kind)
        assertEquals(ErrorKind.ModelUnavailable, failure { demo.create("other", "hi") }.kind)
    }
}

internal fun callback(redirect: String, state: String) {
    val uri = URI(redirect)
    Socket(uri.host, uri.port).use { socket ->
        socket.soTimeout = 4000
        socket
            .getOutputStream()
            .write(
                ("GET ${uri.path}?client_id=client-123&state=$state&code=sample HTTP/1.1\r\nHost: ${uri.authority}\r\n\r\n")
                    .toByteArray()
            )
        assertTrue(socket.getInputStream().bufferedReader().readLine().startsWith("HTTP/1.1 200"))
    }
}
