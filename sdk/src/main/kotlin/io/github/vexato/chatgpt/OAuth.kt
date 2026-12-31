package io.github.vexato.chatgpt

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl

private const val SCOPES =
    "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct"
private val PLAN = setOf("resource.invoke", "chatgpt.tokens.use.direct")

@Serializable
internal class Credentials(
    val access: String,
    val refresh: String?,
    val expires: Long,
    val scopes: Set<String>,
    val earliest: Long = 0,
) {
    val planEnabled
        get() = scopes.containsAll(PLAN)
}

@Serializable
internal data class Registration(
    val client: String,
    val label: String,
    val id: String = UUID.randomUUID().toString(),
    val subject: String? = null,
) {
    fun account() = Account(id, label)
}

@Serializable
internal class Records(
    val host: String = "urn:uuid:${UUID.randomUUID()}",
    val registrations: List<Registration> = emptyList(),
    val active: String? = null,
    val tokens: Credentials? = null,
    val pendingIdentity: String? = null,
) {
    fun selected() = registrations.singleOrNull { it.id == active }

    fun update(item: Registration, tokens: Credentials? = null): Records {
        val all =
            if (registrations.any { it.id == item.id })
                registrations.map { if (it.id == item.id) item else it }
            else registrations + item
        return Records(host, all, if (tokens == null) null else item.id, tokens)
    }
}

internal class Attempt {
    private val random = SecureRandom()

    private fun encode(bytes: ByteArray) =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun fresh() = encode(ByteArray(32).also(random::nextBytes))

    val state = fresh()
    val nonce = fresh()
    val verifier = fresh()

    fun url(
        app: String,
        host: String,
        redirect: String,
        client: String?,
        requestConsent: Boolean = false,
    ): String =
        "$ORIGIN/api/accounts/authorize"
            .toHttpUrl()
            .newBuilder()
            .apply {
                addQueryParameter("response_type", "code")
                if (requestConsent) addQueryParameter("prompt", "consent")
                addQueryParameter("client_id", client ?: "dynamic_agent_client")
                if (client == null) addQueryParameter("agent_name_hint", app)
                addQueryParameter("ext_agent_host_id", host)
                addQueryParameter("redirect_uri", redirect)
                addQueryParameter("scope", SCOPES)
                addQueryParameter("resource", RESOURCE)
                addQueryParameter("nonce", nonce)
                addQueryParameter("state", state)
                addQueryParameter("code_challenge_method", "S256")
                addQueryParameter(
                    "code_challenge",
                    encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())),
                )
            }
            .build()
            .toString()
}

internal fun JsonObject.credentials(now: Long, previous: Credentials? = null): Credentials {
    val scopes =
        if ("scope" in this)
            string("scope")?.split(" ")?.filter(String::isNotEmpty)?.toSet() ?: malformed()
        else previous?.scopes ?: malformed()
    if ("openid" !in scopes || (previous != null && !previous.scopes.containsAll(scopes)))
        throw ChatGPTException(ErrorKind.InvalidSession)
    val expires =
        (get("expires_in") as? JsonPrimitive)
            ?.takeUnless { it.isString }
            ?.longOrNull
            ?.takeIf { it in 1..86400 } ?: malformed()
    val access =
        string("access_token")?.takeIf { it.isNotBlank() && it.all { c -> c.code in 33..126 } }
            ?: malformed()
    if (!string("token_type").equals("Bearer", true)) malformed()
    val refresh = string("refresh_token")?.takeIf { it.isNotBlank() }
    if ("offline_access" in scopes && refresh == null) malformed()
    val earliest =
        if ("earliest_refresh_at" in this) {
            (get("earliest_refresh_at") as? JsonPrimitive)
                ?.takeUnless { it.isString }
                ?.longOrNull
                ?.takeIf { it >= 0 } ?: malformed()
        } else 0L
    return Credentials(access, refresh, now + expires, scopes, earliest)
}

internal class OAuth(
    private val config: ChatGPTConfig,
    private val http: Transport,
    private val now: () -> Long,
) {
    suspend fun authorize(
        data: Records,
        selected: Registration?,
        launch: suspend (String) -> Unit,
        save: (Records) -> Unit,
        requestConsent: Boolean,
        awaitReturn: suspend () -> Unit,
    ): Records {
        val attempt = Attempt()
        val (redirect, grant) =
            Callback().use { listener ->
                launch(
                    attempt.url(
                        config.appName,
                        data.host,
                        listener.redirect,
                        selected?.client,
                        requestConsent,
                    )
                )
                listener.redirect to
                    (withTimeoutOrNull(config.signInSeconds * 1000) {
                        listener.await(attempt.state, selected?.client)
                    } ?: throw ChatGPTException(ErrorKind.AuthenticationCancelled))
            }
        if (selected == null && data.registrations.any { it.client == grant.clientId })
            throw ChatGPTException(ErrorKind.InvalidSession)
        val registration =
            selected ?: Registration(grant.clientId, "Connection ${data.registrations.size + 1}")
        // Preserve the issued ID even when a short-lived authorization code expires.
        if (selected == null) save(data.update(registration))
        withTimeoutOrNull(60_000L) { awaitReturn() }
            ?: throw ChatGPTException(ErrorKind.AuthenticationCancelled)
        val response =
            http.exchange(
                mapOf(
                    "client_id" to registration.client,
                    "grant_type" to "authorization_code",
                    "code" to grant.code,
                    "redirect_uri" to redirect,
                    "code_verifier" to attempt.verifier,
                )
            )
        val tokens = response.credentials(now())
        val sub =
            verifyIdentity(
                response.string("id_token") ?: malformed(),
                http.keys(),
                registration.client,
                attempt.nonce,
                now(),
            )
        if (registration.subject != null && registration.subject != sub)
            throw ChatGPTException(ErrorKind.InvalidSession)
        return data.update(registration.copy(subject = sub), tokens)
    }

    private suspend fun validateRotation(data: Records): Records {
        val pending = data.pendingIdentity ?: return data
        val registration = data.selected() ?: malformed()
        val sub = verifyIdentity(pending, http.keys(), registration.client, null, now())
        if (registration.subject != sub) throw ChatGPTException(ErrorKind.InvalidSession)
        return data.update(registration, data.tokens)
    }

    suspend fun refresh(stored: Records, save: (Records) -> Unit): Records {
        val data = validateRotation(stored)
        val registration = data.selected() ?: return data
        val old = data.tokens ?: malformed()
        val time = now()
        if (
            time < old.expires - 60 ||
                (time < old.expires && (old.refresh == null || time < old.earliest))
        )
            return data
        if (old.refresh == null) throw ChatGPTException(ErrorKind.SessionExpired)
        if (time < old.earliest)
            throw ChatGPTException(
                ErrorKind.RateLimitExceeded,
                retryAfterSeconds = old.earliest - time,
            )
        // A rotating credential is single-use. After an ambiguous interruption require
        // new consent rather than replaying a possibly consumed refresh token.
        save(Records(data.host, data.registrations))
        val response =
            try {
                http.exchange(
                    mapOf(
                        "client_id" to registration.client,
                        "grant_type" to "refresh_token",
                        "refresh_token" to old.refresh,
                    )
                )
            } catch (e: ChatGPTException) {
                if (e.kind == ErrorKind.RateLimitExceeded || e.kind == ErrorKind.ServerError)
                    save(data)
                throw e
            }
        val rotated = response.credentials(now(), old)
        val pending =
            if ("id_token" in response) response.string("id_token") ?: malformed() else null
        val updated = Records(data.host, data.registrations, data.active, rotated, pending)
        // Never expose or refresh a staged grant until the new identity matches.
        save(updated)
        return validateRotation(updated)
    }
}
