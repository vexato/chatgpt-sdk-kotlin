package io.github.vexato.chatgpt

import java.io.IOException
import java.io.InterruptedIOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink

internal const val ORIGIN = "https://auth.openai.com"
internal const val RESOURCE = "https://api.openai.com/v1"
internal const val TOKEN = "/api/accounts/oauth/token"

internal fun JsonObject.string(key: String) =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun malformed(): Nothing = throw ChatGPTException(ErrorKind.SerializationError)

private fun Response.json(): JsonObject {
    val source = body?.source() ?: malformed()
    if (source.request(2_097_153)) malformed()
    return Json.parseToJsonElement(source.readUtf8()) as? JsonObject ?: malformed()
}

private fun Response.failure(): ChatGPTException {
    val delay =
        header("Retry-After")?.let {
            it.toLongOrNull()?.takeIf { seconds -> seconds >= 0 }
                ?: runCatching {
                        (ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME)
                                .toEpochSecond() - System.currentTimeMillis() / 1000)
                            .coerceAtLeast(0)
                    }
                    .getOrNull()
        }
    val error =
        try {
            json()["error"]
        } catch (_: Exception) {
            null
        }
    return serviceError(
        code,
        (error as? JsonObject)?.string("code") ?: (error as? JsonPrimitive)?.content,
        delay,
    )
}

// Even a server's 503 Retry-After: 0 must never replay a generation or a rotating grant.
private class SingleUse(private val body: RequestBody) : RequestBody() {
    override fun contentType() = body.contentType()

    override fun contentLength() = body.contentLength()

    override fun writeTo(sink: BufferedSink) = body.writeTo(sink)

    override fun isOneShot() = true
}

internal fun networkFailure(step: NetworkStep, error: IOException): ChatGPTException {
    val reason =
        when (error) {
            is InterruptedIOException -> "Timeout"
            is java.net.UnknownHostException -> "DNS"
            is javax.net.ssl.SSLPeerUnverifiedException -> "TLS identity"
            is javax.net.ssl.SSLHandshakeException -> "TLS handshake"
            is javax.net.ssl.SSLException -> "TLS"
            is java.net.NoRouteToHostException -> "No route"
            is java.net.ConnectException -> "Connect"
            is java.net.SocketException -> "Socket"
            is java.net.ProtocolException -> "HTTP protocol"
            is java.io.EOFException -> "Unexpected EOF"
            else -> "I/O"
        }
    return ChatGPTException(
        if (error is InterruptedIOException) ErrorKind.TimeoutError else ErrorKind.NetworkError,
        networkStep = step,
        networkReason = reason,
    )
}

internal class Transport(
    seconds: Long,
    private val auth: String = ORIGIN,
    private val api: String = RESOURCE,
) {
    private val client =
        OkHttpClient.Builder()
            .callTimeout(seconds, TimeUnit.SECONDS)
            .connectTimeout(minOf(15L, seconds), TimeUnit.SECONDS)
            .readTimeout(seconds, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

    private val active = mutableSetOf<Call>()
    @Volatile private var closed = false

    fun close() {
        synchronized(active) {
            closed = true
            active.forEach { it.cancel() }
        }
        client.connectionPool.evictAll()
    }

    private suspend fun <T> call(step: NetworkStep, request: Request, parse: (Response) -> T): T =
        withContext(Dispatchers.IO) {
            val call = client.newCall(request)
            synchronized(active) {
                if (closed) throw ChatGPTException(ErrorKind.Closed)
                active.add(call)
            }
            val watcher =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        call.cancel()
                    }
                }
            try {
                runInterruptible {
                    call.execute().use {
                        if (it.code != 200) throw it.failure()
                        parse(it)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                if (closed) throw ChatGPTException(ErrorKind.Closed)
                when (e) {
                    is ChatGPTException -> throw e
                    is IOException -> throw networkFailure(step, e)
                    is InterruptedException -> throw CancellationException()
                    is kotlinx.serialization.SerializationException ->
                        throw ChatGPTException(
                            ErrorKind.SerializationError,
                            networkStep = step,
                            networkReason = "JSON",
                        )
                    else ->
                        throw ChatGPTException(
                            ErrorKind.UnknownError,
                            networkStep = step,
                            networkReason =
                                when (e) {
                                    is IllegalArgumentException -> "Invalid argument"
                                    is IllegalStateException -> "Invalid state"
                                    else -> "Transport"
                                },
                        )
                }
            } finally {
                watcher.cancel()
                synchronized(active) { active.remove(call) }
            }
        }

    suspend fun exchange(fields: Map<String, String>): JsonObject {
        val form =
            FormBody.Builder()
                .apply {
                    fields.forEach { (k, v) -> add(k, v) }
                    add("resource", RESOURCE)
                }
                .build()
        val step =
            if (fields["grant_type"] == "refresh_token") NetworkStep.Refresh
            else NetworkStep.CodeExchange
        return call(step, Request.Builder().url(auth + TOKEN).post(SingleUse(form)).build()) {
            it.json()
        }
    }

    private suspend fun endpoint(key: String): String {
        val discovery =
            call(
                NetworkStep.Discovery,
                Request.Builder().url("$auth/.well-known/openid-configuration").build(),
            ) {
                it.json()
            }
        val url = discovery.string(key)?.toHttpUrl() ?: malformed()
        val base = auth.toHttpUrl()
        if (
            discovery.string("issuer") != auth ||
                url.scheme != base.scheme ||
                url.host != base.host ||
                url.port != base.port ||
                url.username.isNotEmpty() ||
                url.password.isNotEmpty() ||
                url.fragment != null ||
                url.query != null
        )
            throw ChatGPTException(ErrorKind.InvalidSession)
        return url.toString()
    }

    suspend fun keys(): JsonObject =
        call(NetworkStep.SigningKeys, Request.Builder().url(endpoint("jwks_uri")).build()) {
            it.json()
        }

    suspend fun revoke(clientId: String, refresh: String) {
        val form =
            FormBody.Builder()
                .add("client_id", clientId)
                .add("token", refresh)
                .add("token_type_hint", "refresh_token")
                .build()
        call(
            NetworkStep.Revocation,
            Request.Builder().url(endpoint("revocation_endpoint")).post(SingleUse(form)).build(),
        ) {
            Unit
        }
    }

    suspend fun models(access: String): List<ChatGPTModel> =
        call(
            NetworkStep.Models,
            Request.Builder().url("$api/models").header("Authorization", "Bearer $access").build(),
        ) {
            val catalog = it.json()["models"] as? JsonArray ?: malformed()
            catalog.mapNotNull { item ->
                val row = item as? JsonObject ?: malformed()
                if (row.string("visibility") != "list") null
                else
                    ChatGPTModel(
                        row.string("slug")?.takeIf(String::isNotBlank) ?: malformed(),
                        row.string("display_name")?.takeIf(String::isNotBlank) ?: malformed(),
                    )
            }
        }

    fun stream(
        access: String,
        model: String,
        input: String,
        instructions: String?,
    ): Flow<ResponseEvent> = channelFlow {
        val body =
            buildJsonObject {
                    put("model", model)
                    put("store", false)
                    put("stream", true)
                    instructions?.let { put("instructions", it) }
                    putJsonArray("input") {
                        addJsonObject {
                            put("role", "user")
                            put("content", input)
                        }
                    }
                }
                .toString()
                .toRequestBody("application/json".toMediaType())
        val request =
            Request.Builder()
                .url("$api/responses")
                .header("Authorization", "Bearer $access")
                .header("Accept", "text/event-stream")
                .post(SingleUse(body))
                .build()
        call(NetworkStep.Response, request) { response ->
            val source = response.body?.source() ?: badStream("No body")
            val media = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
            if (media != "text/event-stream" && !hasEventFraming(source)) {
                if (media == "application/json" || media?.endsWith("+json") == true) {
                    val error = response.json()["error"] as? JsonObject
                    if (error != null) throw serviceError(0, error.string("code"))
                    badStream("JSON instead of SSE")
                }
                badStream(if (media == null) "No content type" else "Not SSE")
            }
            readEvents(source) { if (trySendBlocking(it).isFailure) throw CancellationException() }
        }
    }
}
