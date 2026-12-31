// Oidc.kt
package io.github.vexato.chatgpt

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val EXPECTED_ISSUER = "https://auth.openai.com"
private const val EXPECTED_ALG = "RS256"
private const val MIN_RSA_MODULUS_BITS = 2048
private const val MAX_JWT_LENGTH = 32_768
private val MIN_RSA_EXPONENT = BigInteger.valueOf(3L)
private val BASE64_URL_REGEX = Regex("^[A-Za-z0-9_-]+$")
private val BASE64_URL_DECODER = Base64.getUrlDecoder()
private val BASE64_URL_ENCODER = Base64.getUrlEncoder().withoutPadding()
private val FORBIDDEN_HEADERS = listOf("crit", "jwk", "jku", "x5u", "x5c")

internal fun verifyIdentity(
    jwt: String,
    jwks: JsonObject,
    clientId: String,
    nonce: String?,
    now: Long,
): String {
    try {
        if (clientId.isBlank() || (nonce != null && nonce.isEmpty())) invalidSession()
        if (jwt.isEmpty() || jwt.length > MAX_JWT_LENGTH) invalidSession()

        val parts = jwt.split('.')
        if (parts.size != 3) invalidSession()

        val header = parseJsonObject(parts[0])
        if (header.requireString("alg") != EXPECTED_ALG) invalidSession()
        val kid = header.requireNonBlankString("kid")
        if (FORBIDDEN_HEADERS.any(header::containsKey)) invalidSession()
        val typ = header.optionalString("typ")
        if (typ != null && !typ.equals("JWT", ignoreCase = true)) invalidSession()

        val publicKey = selectRsaPublicKey(jwks, kid)
        val signatureBytes = decodeBase64Url(parts[2])
        val expectedSignatureLength = (publicKey.modulus.bitLength() + 7) / 8
        if (signatureBytes.size != expectedSignatureLength) invalidSession()

        val signedInput = "${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII)
        val verifier = Signature.getInstance("SHA256withRSA")
        verifier.initVerify(publicKey)
        verifier.update(signedInput)
        if (!verifier.verify(signatureBytes)) invalidSession()

        val payload = parseJsonObject(parts[1])
        if (payload.requireString("iss") != EXPECTED_ISSUER) invalidSession()
        val sub = payload.requireNonBlankString("sub")

        val audiences = payload.requireAudiences()
        if (clientId !in audiences) invalidSession()
        val azp = payload.optionalString("azp")
        if (audiences.size > 1 && azp == null) invalidSession()
        if (azp != null && azp != clientId) invalidSession()

        val exp = payload.requireEpochSeconds("exp")
        val iat = payload.requireEpochSeconds("iat")
        val nbf = payload.optionalEpochSeconds("nbf")
        if (exp <= now || iat > now || exp <= iat) invalidSession()
        if (nbf != null && nbf > now) invalidSession()

        val tokenNonce = payload.optionalString("nonce")
        if (nonce != null) {
            if (tokenNonce == null) invalidSession()
            val expectedBytes = nonce.toByteArray(Charsets.UTF_8)
            val actualBytes = tokenNonce.toByteArray(Charsets.UTF_8)
            if (!MessageDigest.isEqual(expectedBytes, actualBytes)) invalidSession()
        }

        return sub
    } catch (e: ChatGPTException) {
        throw e
    } catch (_: Exception) {
        invalidSession()
    }
}

private fun selectRsaPublicKey(jwks: JsonObject, kid: String): RSAPublicKey {
    val keys = jwks["keys"] as? JsonArray ?: invalidSession()
    val matches =
        keys.filterIsInstance<JsonObject>().filter { key ->
            val keyId = key["kid"] as? JsonPrimitive
            keyId != null && keyId.isString && keyId.content == kid
        }
    if (matches.size != 1) invalidSession()

    val jwk = matches.single()
    if (jwk.requireString("kty") != "RSA") invalidSession()
    if (jwk.requireString("use") != "sig") invalidSession()
    if (jwk.requireString("alg") != EXPECTED_ALG) invalidSession()
    jwk["key_ops"]?.let { ops ->
        val opsArray = ops as? JsonArray ?: invalidSession()
        if (opsArray.any { it !is JsonPrimitive || !it.isString }) invalidSession()
        if (opsArray.none { (it as JsonPrimitive).content == "verify" }) invalidSession()
    }

    val nBytes = decodeBase64Url(jwk.requireNonBlankString("n"))
    val eBytes = decodeBase64Url(jwk.requireNonBlankString("e"))
    if (nBytes[0] == 0.toByte() || eBytes[0] == 0.toByte()) invalidSession()

    val modulus = BigInteger(1, nBytes)
    val exponent = BigInteger(1, eBytes)
    if (modulus.bitLength() < MIN_RSA_MODULUS_BITS) invalidSession()
    if (exponent < MIN_RSA_EXPONENT || !exponent.testBit(0)) invalidSession()

    val keySpec = RSAPublicKeySpec(modulus, exponent)
    val publicKey =
        KeyFactory.getInstance("RSA").generatePublic(keySpec) as? RSAPublicKey ?: invalidSession()
    if (publicKey.modulus.bitLength() < MIN_RSA_MODULUS_BITS) invalidSession()
    return publicKey
}

private fun parseJsonObject(segment: String): JsonObject {
    val json = decodeUtf8(decodeBase64Url(segment))
    return Json.parseToJsonElement(json) as? JsonObject ?: invalidSession()
}

private fun decodeBase64Url(segment: String): ByteArray {
    if (segment.isEmpty() || !BASE64_URL_REGEX.matches(segment)) invalidSession()
    val decoded = BASE64_URL_DECODER.decode(segment)
    if (decoded.isEmpty() || BASE64_URL_ENCODER.encodeToString(decoded) != segment) invalidSession()
    return decoded
}

private fun decodeUtf8(bytes: ByteArray): String =
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()

private fun JsonObject.requireAudiences(): List<String> =
    when (val element = this["aud"]) {
        is JsonPrimitive -> {
            if (!element.isString || element.content.isBlank()) invalidSession()
            listOf(element.content)
        }
        is JsonArray -> {
            if (element.isEmpty()) invalidSession()
            element.map { item ->
                if (item !is JsonPrimitive || !item.isString || item.content.isBlank())
                    invalidSession()
                item.content
            }
        }
        else -> invalidSession()
    }

private fun JsonObject.requireString(key: String): String = optionalString(key) ?: invalidSession()

private fun JsonObject.requireNonBlankString(key: String): String {
    val value = requireString(key)
    if (value.isBlank()) invalidSession()
    return value
}

private fun JsonObject.optionalString(key: String): String? {
    val element = this[key] ?: return null
    if (element !is JsonPrimitive || !element.isString) invalidSession()
    return element.content
}

private fun JsonObject.requireEpochSeconds(key: String): Long =
    optionalEpochSeconds(key) ?: invalidSession()

private fun JsonObject.optionalEpochSeconds(key: String): Long? {
    val element = this[key] ?: return null
    if (element !is JsonPrimitive || element.isString || element === JsonNull) invalidSession()
    val value = element.content.toLongOrNull() ?: invalidSession()
    if (value < 0L) invalidSession()
    return value
}

private fun invalidSession(): Nothing = throw ChatGPTException(ErrorKind.InvalidSession)
