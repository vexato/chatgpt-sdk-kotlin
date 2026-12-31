package io.github.vexato.chatgpt

import android.app.Activity
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import java.io.File
import java.io.RandomAccessFile
import java.lang.ref.WeakReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

internal class Sessions(
    config: ChatGPTConfig,
    private val vault: Vault,
    private val http: Transport,
    private val lockFile: File? = null,
    now: () -> Long = { System.currentTimeMillis() / 1000 },
) : AuthClient {
    private val oauth = OAuth(config, http, now)
    private val mutex = Mutex()
    private val lifetime = Job()
    @Volatile private var generation = Job()

    suspend fun <T> request(block: suspend (String) -> T): T = coroutineScope {
        if (!lifetime.isActive) throw ChatGPTException(ErrorKind.Closed)
        val owner = generation
        val job = coroutineContext.job
        val hook = owner.invokeOnCompletion { job.cancel() }
        try {
            val token = access()
            ensureActive()
            block(token)
        } finally {
            hook.dispose()
        }
    }

    private val mutable = MutableStateFlow<AuthState>(AuthState.Uninitialized)
    override val state = mutable.asStateFlow()

    private inline fun <T> storage(action: () -> T): T =
        try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ChatGPTException) {
            throw e
        } catch (_: Exception) {
            throw ChatGPTException(ErrorKind.StorageError)
        }

    private fun load() = storage {
        vault.read()?.let { Json.decodeFromString<Records>(it) } ?: Records().also(::save)
    }

    private fun save(records: Records) = storage { vault.write(Json.encodeToString(records)) }

    private fun publish(session: Session?): Session? {
        mutable.update {
            if (it == AuthState.Closed) it
            else session?.let { s -> AuthState.Authenticated(s) } ?: AuthState.Unauthenticated
        }
        return session
    }

    private fun Records.session() =
        selected()?.let { Session(it.account(), tokens?.planEnabled == true) }

    private suspend fun <T> locked(action: suspend () -> T): T =
        withContext(Dispatchers.IO) {
            if (!lifetime.isActive) throw ChatGPTException(ErrorKind.Closed)
            val current = coroutineContext.job
            val handle = lifetime.invokeOnCompletion { current.cancel() }
            try {
                mutex.withLock {
                    current.ensureActive()
                    val file = storage { lockFile?.let { RandomAccessFile(it, "rw") } }
                    file.use {
                        if (file != null) {
                            val lock =
                                try {
                                    file.channel.tryLock()
                                } catch (_: java.nio.channels.OverlappingFileLockException) {
                                    null
                                }
                            if (lock == null) throw ChatGPTException(ErrorKind.Busy)
                        }
                        action()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ChatGPTException) {
                throw e
            } catch (_: java.io.IOException) {
                throw ChatGPTException(ErrorKind.StorageError)
            } catch (_: Exception) {
                throw ChatGPTException(ErrorKind.UnknownError)
            } finally {
                handle.dispose()
            }
        }

    override suspend fun accounts() = locked { load().registrations.map { it.account() } }

    private suspend fun current(): Records {
        val records = load()
        val updated =
            try {
                oauth.refresh(records, ::save)
            } catch (e: CancellationException) {
                try {
                    if (load().active == null) publish(null)
                } catch (_: ChatGPTException) {
                    publish(null)
                }
                throw e
            } catch (e: ChatGPTException) {
                if (load().active == null) publish(null)
                if (e.kind == ErrorKind.SessionExpired || e.kind == ErrorKind.InvalidSession) {
                    publish(null)
                    save(Records(records.host, records.registrations))
                }
                throw e
            }
        if (updated !== records) save(updated)
        publish(updated.session())
        return updated
    }

    override suspend fun restore(): Session? = locked { current().session() }

    suspend fun access(): String = locked {
        val expected =
            (state.value as? AuthState.Authenticated)?.session
                ?: throw ChatGPTException(ErrorKind.SessionExpired)
        val records = current()
        if (records.active != expected.account.id) throw ChatGPTException(ErrorKind.SessionExpired)
        val token = records.tokens ?: throw ChatGPTException(ErrorKind.SessionExpired)
        if (!token.planEnabled) throw ChatGPTException(ErrorKind.PermissionDenied)
        token.access
    }

    override suspend fun signIn(
        activity: Activity,
        account: Account?,
        requestConsent: Boolean,
    ): Session = start(account, WeakReference(activity), requestConsent)

    private suspend fun start(
        account: Account?,
        activity: WeakReference<Activity>,
        requestConsent: Boolean,
    ) =
        BrowserReturn.observe(activity) { browser ->
            authorize(account, requestConsent, browser::awaitResume) { url ->
                withContext(Dispatchers.Main.immediate) {
                    val host =
                        activity.get()?.takeUnless { it.isFinishing || it.isDestroyed }
                            ?: throw ChatGPTException(ErrorKind.AuthenticationCancelled)
                    try {
                        CustomTabsIntent.Builder()
                            .setShowTitle(true)
                            .build()
                            .launchUrl(host, Uri.parse(url))
                    } catch (_: android.content.ActivityNotFoundException) {
                        throw ChatGPTException(ErrorKind.UnsupportedFeature)
                    }
                }
            }
        }

    internal suspend fun authorize(
        account: Account?,
        requestConsent: Boolean = false,
        awaitReturn: suspend () -> Unit = {},
        launch: suspend (String) -> Unit,
    ): Session = locked {
        val data = load()
        if (data.active != null) throw ChatGPTException(ErrorKind.Busy)
        val selected =
            account?.let { a ->
                data.registrations.singleOrNull { it.id == a.id }
                    ?: throw ChatGPTException(ErrorKind.InvalidSession)
            }
        val result = oauth.authorize(data, selected, launch, ::save, requestConsent, awaitReturn)
        save(result)
        publish(result.session()) ?: throw ChatGPTException(ErrorKind.InvalidSession)
    }

    override suspend fun signOut(): Boolean = locked {
        val data = load()
        val registration = data.selected()
        val refresh = data.tokens?.refresh
        generation.cancel()
        generation = Job()
        publish(null)
        try {
            if (registration == null) return@locked true
            if (refresh == null) return@locked false
            for (attempt in 0..1) {
                try {
                    http.revoke(registration.client, refresh)
                    return@locked true
                } catch (e: ChatGPTException) {
                    if (
                        attempt == 1 ||
                            e.kind !in
                                setOf(
                                    ErrorKind.NetworkError,
                                    ErrorKind.ServerError,
                                    ErrorKind.TimeoutError,
                                )
                    )
                        break
                    delay(500)
                }
            }
            false
        } finally {
            try {
                save(Records(data.host, data.registrations))
            } catch (e: ChatGPTException) {
                storage { vault.clear() }
                throw e
            }
        }
    }

    override suspend fun forgetAll(): Unit = locked {
        val saved =
            try {
                load()
            } catch (e: ChatGPTException) {
                if (e.kind != ErrorKind.StorageError) throw e
                null // Explicit recovery for a corrupt or invalidated vault.
            }
        if (saved?.active != null || state.value is AuthState.Authenticated)
            throw ChatGPTException(ErrorKind.Busy)
        storage { vault.clear() }
        publish(null)
        Unit
    }

    fun close() {
        mutable.value = AuthState.Closed
        lifetime.cancel()
        generation.cancel()
        http.close()
    }
}
