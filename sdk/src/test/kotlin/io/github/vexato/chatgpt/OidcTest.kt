// OidcTest.kt
package io.github.vexato.chatgpt

import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.*
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class OidcTest {
    private val primaryKey = generateRsaKeyPair(2048)
    private val secondaryKey = generateRsaKeyPair(2048)
    private val weakKey = generateRsaKeyPair(1024)
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val now = 1_700_000_000L
    private val clientId = "client-123"

    @Test
    fun validTokenReturnsSub() {
        val jwks = buildJwks(jwk(primaryKey, kid = "key-1"))
        val jwt =
            signJwt(
                header = defaultHeader("key-1"),
                payload = defaultPayload(nonce = "nonce-abc", nbf = now - 5),
                keyPair = primaryKey,
            )

        val sub = verifyIdentity(jwt, jwks, clientId, nonce = "nonce-abc", now = now)
        assertEquals("user-1", sub)
    }

    @Test
    fun validTokenWithArrayAudAzpAndNoExpectedNonce() {
        val jwks = buildJwks(jwk(primaryKey, kid = "key-1"), jwk(secondaryKey, kid = "key-2"))
        val payload = buildJsonObject {
            put("iss", "https://auth.openai.com")
            put("sub", "user-2")
            put(
                "aud",
                buildJsonArray {
                    add(JsonPrimitive("other"))
                    add(JsonPrimitive(clientId))
                },
            )
            put("azp", clientId)
            put("iat", now - 10)
            put("exp", now + 60)
        }
        val jwt = signJwt(defaultHeader("key-1"), payload, primaryKey)

        val sub = verifyIdentity(jwt, jwks, clientId, nonce = null, now = now)
        assertEquals("user-2", sub)
    }

    @Test
    fun rejectsTamperedPayload() {
        val jwks = buildJwks(jwk(primaryKey, kid = "key-1"))
        val jwt = signJwt(defaultHeader("key-1"), defaultPayload(), primaryKey)
        val parts = jwt.split('.')
        val tamperedPayload =
            encoder.encodeToString(
                defaultPayload(sub = "attacker").toString().toByteArray(Charsets.UTF_8)
            )
        assertInvalidSession {
            verifyIdentity("${parts[0]}.$tamperedPayload.${parts[2]}", jwks, clientId, "n", now)
        }
    }

    @Test
    fun rejectsWrongSignatureKey() {
        val jwks = buildJwks(jwk(primaryKey, kid = "key-1"))
        val jwt = signJwt(defaultHeader("key-1"), defaultPayload(), secondaryKey)
        assertInvalidSession { verifyIdentity(jwt, jwks, clientId, "n", now) }
    }

    @Test
    fun rejectsUnsupportedAndNoneAlgorithms() {
        val jwks = buildJwks(jwk(primaryKey, kid = "key-1"))
        for (alg in listOf("none", "HS256", "RS384")) {
            val header = buildJsonObject {
                put("alg", alg)
                put("kid", "key-1")
                put("typ", "JWT")
            }
            val jwt = signJwt(header, defaultPayload(), primaryKey)
            assertInvalidSession { verifyIdentity(jwt, jwks, clientId, "n", now) }
        }
    }

    @Test
    fun rejectsForbiddenHeadersAndInvalidTyp() {
        val jwks = buildJwks(jwk(primaryKey, kid = "key-1"))
        val withCrit = buildJsonObject {
            put("alg", "RS256")
            put("kid", "key-1")
            put("crit", buildJsonArray { add(JsonPrimitive("exp")) })
        }
        val withEmbeddedJwk = buildJsonObject {
            put("alg", "RS256")
            put("kid", "key-1")
            put("jwk", jwk(primaryKey, "key-1"))
        }
        val withWrongTyp = defaultHeader("key-1", typ = "at+jwt")

        for (header in listOf(withCrit, withEmbeddedJwk, withWrongTyp)) {
            val jwt = signJwt(header, defaultPayload(), primaryKey)
            assertInvalidSession { verifyIdentity(jwt, jwks, clientId, "n", now) }
        }
    }

    @Test
    fun rejectsMalformedJwtAndPaddedBase64Url() {
        val jwks = buildJwks(jwk(primaryKey, kid = "key-1"))
        val valid = signJwt(defaultHeader("key-1"), defaultPayload(), primaryKey)
        val padded = valid.split('.').joinToString(".") { "$it=" }

        assertInvalidSession { verifyIdentity("a.b", jwks, clientId, "n", now) }
        assertInvalidSession { verifyIdentity("a.b.c.d", jwks, clientId, "n", now) }
        assertInvalidSession { verifyIdentity(padded, jwks, clientId, "n", now) }
    }

    @Test
    fun rejectsInvalidJwksKeySelection() {
        val jwt = signJwt(defaultHeader("key-1"), defaultPayload(), primaryKey)
        val weakJwt = signJwt(defaultHeader("weak"), defaultPayload(), weakKey)
        val invalidJwksList =
            listOf(
                buildJwks(jwk(primaryKey, kid = "other")),
                buildJwks(jwk(primaryKey, kid = "key-1"), jwk(primaryKey, kid = "key-1")),
                buildJwks(jwk(primaryKey, kid = "key-1", kty = "EC")),
                buildJwks(jwk(primaryKey, kid = "key-1", use = "enc")),
                buildJwks(jwk(primaryKey, kid = "key-1", use = null)),
                buildJwks(jwk(primaryKey, kid = "key-1", alg = "RS384")),
                buildJwks(jwk(primaryKey, kid = "key-1", alg = null)),
                buildJwks(jwk(primaryKey, kid = "key-1", keyOps = listOf("encrypt"))),
            )

        for (jwks in invalidJwksList) {
            assertInvalidSession { verifyIdentity(jwt, jwks, clientId, "n", now) }
        }
        assertInvalidSession {
            verifyIdentity(weakJwt, buildJwks(jwk(weakKey, kid = "weak")), clientId, "n", now)
        }
    }

    @Test
    fun rejectsInvalidIssuerAudienceAzpAndSub() {
        val jwks = buildJwks(jwk(primaryKey, kid = "key-1"))
        val multiAudNoAzp = buildJsonObject {
            put("iss", "https://auth.openai.com")
            put("sub", "user-1")
            put(
                "aud",
                buildJsonArray {
                    add(JsonPrimitive(clientId))
                    add(JsonPrimitive("other"))
                },
            )
            put("iat", now - 10)
            put("exp", now + 60)
            put("nonce", "n")
        }
        val payloads =
            listOf(
                defaultPayload(iss = "https://auth.openai.com/"),
                defaultPayload(sub = " "),
                defaultPayload(aud = "other-client"),
                defaultPayload(azp = "other-client"),
                multiAudNoAzp,
            )

        for (payload in payloads) {
            val jwt = signJwt(defaultHeader("key-1"), payload, primaryKey)
            assertInvalidSession { verifyIdentity(jwt, jwks, clientId, "n", now) }
        }
        val validJwt = signJwt(defaultHeader("key-1"), defaultPayload(), primaryKey)
        assertInvalidSession {
            verifyIdentity(validJwt, jwks, clientId = " ", nonce = "n", now = now)
        }
    }

    @Test
    fun rejectsInvalidTimestampsAndTypes() {
        val jwks = buildJwks(jwk(primaryKey, kid = "key-1"))
        val stringExp = buildJsonObject {
            put("iss", "https://auth.openai.com")
            put("sub", "user-1")
            put("aud", clientId)
            put("iat", now - 10)
            put("exp", (now + 60).toString())
            put("nonce", "n")
        }
        val nullNbf = buildJsonObject {
            put("iss", "https://auth.openai.com")
            put("sub", "user-1")
            put("aud", clientId)
            put("iat", now - 10)
            put("exp", now + 60)
            put("nbf", JsonNull)
            put("nonce", "n")
        }
        val payloads =
            listOf(
                defaultPayload(exp = now),
                defaultPayload(exp = now - 1),
                defaultPayload(iat = now + 1),
                defaultPayload(iat = now + 10, exp = now + 10),
                defaultPayload(nbf = now + 1),
                stringExp,
                nullNbf,
            )

        for (payload in payloads) {
            val jwt = signJwt(defaultHeader("key-1"), payload, primaryKey)
            assertInvalidSession { verifyIdentity(jwt, jwks, clientId, "n", now) }
        }
    }

    @Test
    fun rejectsMissingMismatchedOrEmptyExpectedNonce() {
        val jwks = buildJwks(jwk(primaryKey, kid = "key-1"))
        val withNonce =
            signJwt(defaultHeader("key-1"), defaultPayload(nonce = "expected"), primaryKey)
        val withoutNonce = signJwt(defaultHeader("key-1"), defaultPayload(nonce = null), primaryKey)

        assertInvalidSession {
            verifyIdentity(withNonce, jwks, clientId, nonce = "other", now = now)
        }
        assertInvalidSession { verifyIdentity(withNonce, jwks, clientId, nonce = "", now = now) }
        assertInvalidSession {
            verifyIdentity(withoutNonce, jwks, clientId, nonce = "expected", now = now)
        }
    }

    @Test
    fun completeLocalExchangeWithSignedIdentity() = runBlocking {
        val server = MockWebServer()
        val base = server.url("/").toString().trimEnd('/')
        val session =
            Sessions(ChatGPTConfig("Orbit Sample"), Memory(), Transport(4, base, base)) { now }
        try {
            var redirect = ""
            val result =
                session.authorize(null) { url ->
                    val request = url.toHttpUrl()
                    redirect = request.queryParameter("redirect_uri")!!
                    val jwt =
                        signJwt(
                            defaultHeader("key-1"),
                            defaultPayload(nonce = request.queryParameter("nonce")),
                            primaryKey,
                        )
                    server.enqueue(
                        MockResponse()
                            .setBody(
                                """{"access_token":"local","refresh_token":"rotation","expires_in":3600,"token_type":"Bearer","id_token":"$jwt","scope":"openid resource.invoke chatgpt.tokens.use.direct offline_access"}"""
                            )
                    )
                    server.enqueue(
                        MockResponse().setBody("""{"issuer":"$base","jwks_uri":"$base/keys"}""")
                    )
                    server.enqueue(
                        MockResponse().setBody(buildJwks(jwk(primaryKey, "key-1")).toString())
                    )
                    launch(Dispatchers.IO) { callback(redirect, request.queryParameter("state")!!) }
                }
            assertEquals(true, result.planEnabled)
            assertEquals("local", session.access())
            val form = java.net.URLDecoder.decode(server.takeRequest().body.readUtf8(), "UTF-8")
            assertEquals(true, form.contains("redirect_uri=$redirect"))
            assertEquals(true, form.contains("client_id=client-123"))
            assertEquals(true, form.contains("code_verifier="))
        } finally {
            session.close()
            server.shutdown()
        }
    }

    private fun assertInvalidSession(block: () -> Unit) {
        try {
            block()
            fail("Expected ChatGPTException(ErrorKind.InvalidSession)")
        } catch (e: ChatGPTException) {
            assertEquals(ErrorKind.InvalidSession, e.kind)
            assertEquals(ErrorKind.InvalidSession.detail, e.message)
        }
    }

    private fun defaultHeader(kid: String, typ: String? = "JWT"): JsonObject = buildJsonObject {
        put("alg", "RS256")
        put("kid", kid)
        if (typ != null) put("typ", typ)
    }

    private fun defaultPayload(
        iss: String = "https://auth.openai.com",
        sub: String = "user-1",
        aud: String = clientId,
        azp: String? = clientId,
        iat: Long = now - 10,
        exp: Long = now + 60,
        nbf: Long? = null,
        nonce: String? = "n",
    ): JsonObject = buildJsonObject {
        put("iss", iss)
        put("sub", sub)
        put("aud", aud)
        if (azp != null) put("azp", azp)
        put("iat", iat)
        put("exp", exp)
        if (nbf != null) put("nbf", nbf)
        if (nonce != null) put("nonce", nonce)
    }

    private fun signJwt(header: JsonObject, payload: JsonObject, keyPair: KeyPair): String {
        val encodedHeader = encoder.encodeToString(header.toString().toByteArray(Charsets.UTF_8))
        val encodedPayload = encoder.encodeToString(payload.toString().toByteArray(Charsets.UTF_8))
        val signedInput = "$encodedHeader.$encodedPayload"
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(keyPair.private)
        signer.update(signedInput.toByteArray(Charsets.US_ASCII))
        val sig = encoder.encodeToString(signer.sign())
        return "$signedInput.$sig"
    }

    private fun buildJwks(vararg keys: JsonObject): JsonObject = buildJsonObject {
        put("keys", JsonArray(keys.toList()))
    }

    private fun jwk(
        keyPair: KeyPair,
        kid: String,
        kty: String = "RSA",
        use: String? = "sig",
        alg: String? = "RS256",
        keyOps: List<String>? = null,
    ): JsonObject {
        val pub = keyPair.public as RSAPublicKey
        return buildJsonObject {
            put("kty", kty)
            put("kid", kid)
            if (use != null) put("use", use)
            if (alg != null) put("alg", alg)
            if (keyOps != null)
                put("key_ops", buildJsonArray { keyOps.forEach { add(JsonPrimitive(it)) } })
            put("n", pub.modulus.toBase64UrlUnsigned())
            put("e", pub.publicExponent.toBase64UrlUnsigned())
        }
    }

    private fun BigInteger.toBase64UrlUnsigned(): String {
        val raw = toByteArray()
        val unsigned =
            if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
        return encoder.encodeToString(unsigned)
    }

    private fun generateRsaKeyPair(bits: Int): KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(bits) }.generateKeyPair()
}
