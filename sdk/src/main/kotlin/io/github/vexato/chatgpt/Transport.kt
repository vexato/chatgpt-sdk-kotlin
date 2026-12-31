package io.github.vexato.chatgpt

import java.io.IOException
import java.io.InterruptedIOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.suspendCancellableCoroutine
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

    fun close() {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
    }

    private suspend fun <T> call(request: Request, parse: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : okhttp3.Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        continuation.resumeWithException(
                            ChatGPTException(
                                if (e is InterruptedIOException) ErrorKind.TimeoutError
                                else ErrorKind.NetworkError
                            )
                        )
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val result =
                            try {
                                response.use {
                                    if (it.code != 200) throw it.failure()
                                    parse(it)
                                }
                            } catch (e: CancellationException) {
                                continuation.cancel(e)
                                return
                            } catch (e: ChatGPTException) {
                                continuation.resumeWithException(e)
                                return
                            } catch (e: IOException) {
                                onFailure(call, e)
                                return
                            } catch (_: Exception) {
                                continuation.resumeWithException(
                                    ChatGPTException(ErrorKind.SerializationError)
                                )
                                return
                            }
                        continuation.resume(result)
                    }
                }
            )
        }

    suspend fun exchange(fields: Map<String, String>): JsonObject {
        val form =
            FormBody.Builder()
                .apply {
                    fields.forEach { (k, v) -> add(k, v) }
                    add("resource", RESOURCE)
                }
                .build()
        return call(Request.Builder().url(auth + TOKEN).post(SingleUse(form)).build()) { it.json() }
    }

    private suspend fun endpoint(key: String): String {
        val discovery =
            call(Request.Builder().url("$auth/.well-known/openid-configuration").build()) {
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
        call(Request.Builder().url(endpoint("jwks_uri")).build()) { it.json() }

    suspend fun revoke(clientId: String, refresh: String) {
        val form =
            FormBody.Builder()
                .add("client_id", clientId)
                .add("token", refresh)
                .add("token_type_hint", "refresh_token")
                .build()
        call(Request.Builder().url(endpoint("revocation_endpoint")).post(SingleUse(form)).build()) {
            Unit
        }
    }

    suspend fun models(access: String): List<ChatGPTModel> =
        call(
            Request.Builder().url("$api/models").header("Authorization", "Bearer $access").build()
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
        call(request) { response ->
            if (
                response.header("Content-Type")?.substringBefore(';')?.trim() != "text/event-stream"
            )
                malformed()
            readEvents(response.body?.source() ?: malformed()) {
                if (trySendBlocking(it).isFailure) throw CancellationException()
            }
        }
    }
}
