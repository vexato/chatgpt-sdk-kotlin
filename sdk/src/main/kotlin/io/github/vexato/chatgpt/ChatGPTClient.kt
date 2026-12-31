package io.github.vexato.chatgpt

import android.app.Activity
import android.content.Context
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*

/**
 * Entry point. Own one instance per application, restore it once, and close it when done. Closing
 * releases resources without signing the user out.
 */
public class ChatGPTClient
private constructor(
    /** Local registration and session management. */
    public val auth: AuthClient,
    /** Model catalog for the selected account. */
    public val models: ModelsClient,
    /** Text responses for the selected account. */
    public val responses: ResponsesClient,
    private val release: () -> Unit,
) : Closeable {
    /** Stop active network calls and pending authorization. Idempotent. */
    override fun close(): Unit = release()

    /** Explicitly choose a transport. */
    public companion object {
        /** Open in a system browser so users can manage allowance and access. */
        public const val USAGE_URL: String = "https://chatgpt.com/settings/usage"

        /**
         * Opt into the local OSS flow for an eligible application. Android loopback support is
         * experimental. Use your own app name and obtain user consent before connecting.
         */
        public fun create(context: Context, config: ChatGPTConfig): ChatGPTClient {
            val app = context.applicationContext
            val http = Transport(config.timeoutSeconds)
            val sessions =
                Sessions(
                    config,
                    AndroidVault(app),
                    http,
                    File(app.noBackupFilesDir, "vexato-siwc.lock"),
                )
            val models =
                object : ModelsClient {
                    override suspend fun list() = sessions.request { http.models(it) }
                }
            val responses =
                object : ResponsesClient {
                    override fun stream(model: String, input: String, instructions: String?) =
                        channelFlow {
                            validate(model, input)
                            sessions.request { token ->
                                http.stream(token, model, input, instructions).collect { send(it) }
                            }
                        }
                }
            return ChatGPTClient(sessions, models, responses, sessions::close)
        }

        /** In-memory simulator. Makes no HTTP requests and never restores real credentials. */
        public fun demo(): ChatGPTClient {
            val demo = Demo()
            return ChatGPTClient(demo, demo, demo, demo::close)
        }
    }
}

private fun validate(model: String, input: String) {
    if (model.isBlank() || input.isBlank()) throw ChatGPTException(ErrorKind.InvalidRequest)
}

internal class Demo : AuthClient, ModelsClient, ResponsesClient {
    private val mutable = MutableStateFlow<AuthState>(AuthState.Unauthenticated)
    override val state = mutable.asStateFlow()
    private val account = Account("local", "Offline demo")
    private val catalog =
        listOf(ChatGPTModel("echo", "Echo"), ChatGPTModel("count", "Word counter"))

    private fun checkOpen() {
        if (state.value == AuthState.Closed) throw ChatGPTException(ErrorKind.Closed)
    }

    override suspend fun accounts(): List<Account> {
        checkOpen()
        return listOf(account)
    }

    override suspend fun restore(): Session? {
        checkOpen()
        return (state.value as? AuthState.Authenticated)?.session
    }

    override suspend fun signIn(activity: Activity, account: Account?, requestConsent: Boolean) =
        connect()

    fun connect(): Session {
        val session = Session(account, false)
        mutable.update {
            if (it == AuthState.Closed) throw ChatGPTException(ErrorKind.Closed)
            else AuthState.Authenticated(session)
        }
        return session
    }

    override suspend fun signOut(): Boolean {
        mutable.update {
            if (it == AuthState.Closed) throw ChatGPTException(ErrorKind.Closed)
            else AuthState.Unauthenticated
        }
        return true
    }

    override suspend fun forgetAll() {
        signOut()
    }

    override suspend fun list(): List<ChatGPTModel> {
        restore() ?: throw ChatGPTException(ErrorKind.SessionExpired)
        return catalog.toList()
    }

    override fun stream(model: String, input: String, instructions: String?) = flow {
        validate(model, input)
        val session = restore() ?: throw ChatGPTException(ErrorKind.SessionExpired)
        val result =
            when (model) {
                "echo" -> "Offline echo · $input"
                "count" -> "Offline count · ${input.trim().split(Regex("\\s+")).size} words"
                else -> throw ChatGPTException(ErrorKind.ModelUnavailable)
            }
        for (part in result.chunked(3)) {
            delay(65)
            if (session !== restore()) throw ChatGPTException(ErrorKind.SessionExpired)
            emit(ResponseEvent.TextDelta(part))
        }
        emit(ResponseEvent.Completed)
    }

    fun close() {
        mutable.value = AuthState.Closed
    }
}
