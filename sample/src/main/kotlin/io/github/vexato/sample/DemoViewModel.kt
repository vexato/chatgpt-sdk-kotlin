package io.github.vexato.sample

import android.app.Activity
import android.app.Application
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.vexato.chatgpt.*
import java.lang.ref.WeakReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal enum class Work {
    Restore,
    Login,
    Models,
    Stream,
    Logout,
    Forget,
}

internal data class Screen(
    val live: Boolean = false,
    val session: Session? = null,
    val accounts: List<Account> = emptyList(),
    val selected: Account? = null,
    val models: List<ChatGPTModel> = emptyList(),
    val model: ChatGPTModel? = null,
    val prompt: String = "",
    val answer: String = "",
    val message: String? = null,
    val work: Work? = null,
    val welcome: Boolean = false,
    val consent: Boolean = false,
)

internal class DemoViewModel(application: Application) : AndroidViewModel(application) {
    private var client = ChatGPTClient.demo()
    private val mutable = MutableStateFlow(Screen())
    val state = mutable.asStateFlow()
    private val notices = application.getSharedPreferences("onboarding", 0)
    private var job: Job? = null

    fun mode(live: Boolean) {
        if (state.value.work != null || state.value.live == live) return
        client.close()
        client =
            if (live) ChatGPTClient.create(getApplication(), ChatGPTConfig("Orbit Sample"))
            else ChatGPTClient.demo()
        mutable.value = Screen(live = live)
        if (live)
            run(Work.Restore) {
                val accounts = client.auth.accounts()
                mutable.update { it.copy(accounts = accounts, selected = accounts.firstOrNull()) }
                connected(client.auth.restore())
            }
    }

    private fun run(work: Work, action: suspend () -> Unit) {
        if (state.value.work != null) return
        mutable.update { it.copy(work = work, message = null) }
        job =
            viewModelScope.launch {
                try {
                    action()
                } catch (e: CancellationException) {
                    mutable.update {
                        it.copy(message = "Cancelled. A sent request can still count toward usage.")
                    }
                    throw e
                } catch (e: ChatGPTException) {
                    if (client.auth.state.value == AuthState.Unauthenticated) {
                        mutable.update {
                            Screen(
                                live = it.live,
                                accounts = it.accounts,
                                selected = it.selected,
                                work = work,
                            )
                        }
                    }
                    val diagnostic =
                        e.networkStep?.let { " [$it · ${e.networkReason}]" }
                            ?: e.status?.let { " [HTTP $it]" }.orEmpty()
                    report((e.message ?: "Operation failed.") + diagnostic)
                } finally {
                    mutable.update { it.copy(work = null) }
                }
            }
    }

    fun signIn(activity: Activity) {
        val host = WeakReference(activity)
        run(Work.Login) {
            val session =
                try {
                    client.auth.signIn(
                        host.get() ?: return@run,
                        state.value.selected,
                        state.value.consent,
                    )
                } catch (e: ChatGPTException) {
                    if (state.value.live) {
                        val accounts = client.auth.accounts()
                        mutable.update {
                            it.copy(
                                accounts = accounts,
                                selected = it.selected ?: accounts.lastOrNull(),
                            )
                        }
                    }
                    throw e
                }
            connected(session)
        }
    }

    private suspend fun connected(session: Session?) {
        if (session == null) return
        val show = session.planEnabled && !notices.getBoolean("plan-welcome", false)
        mutable.update { it.copy(session = session, selected = session.account, welcome = show) }
        if (!state.value.live || session.planEnabled) loadModels()
    }

    fun dismissWelcome() {
        notices.edit { putBoolean("plan-welcome", true) }
        mutable.update { it.copy(welcome = false) }
    }

    private suspend fun loadModels() {
        mutable.update { it.copy(work = Work.Models) }
        val models = client.models.list()
        mutable.update {
            it.copy(
                models = models,
                model = models.firstOrNull(),
                message = if (models.isEmpty()) "No visible models." else null,
            )
        }
    }

    fun reload() = run(Work.Models) { loadModels() }

    fun selectAccount(item: Account?) = mutable.update { it.copy(selected = item, consent = false) }

    fun consent(enabled: Boolean) = mutable.update { it.copy(consent = enabled) }

    fun selectModel(item: ChatGPTModel) = mutable.update { it.copy(model = item) }

    fun prompt(text: String) = mutable.update { it.copy(prompt = text) }

    fun report(text: String) = mutable.update { it.copy(message = text) }

    fun send() =
        run(Work.Stream) {
            val screen = state.value
            val model = screen.model ?: return@run
            mutable.update { it.copy(answer = "") }
            client.responses.stream(model.id, screen.prompt).collect { event ->
                when (event) {
                    is ResponseEvent.TextDelta ->
                        mutable.update { it.copy(answer = it.answer + event.text) }
                    ResponseEvent.Completed ->
                        if (state.value.answer.isEmpty()) report("Completed without text.")
                }
            }
        }

    fun cancel() {
        job?.cancel()
    }

    fun signOut() =
        run(Work.Logout) {
            val confirmed = client.auth.signOut()
            mutable.update {
                Screen(live = it.live, work = Work.Logout, selected = it.session?.account)
            }
            val accounts = if (state.value.live) client.auth.accounts() else emptyList()
            mutable.update {
                it.copy(
                    accounts = accounts,
                    message =
                        if (confirmed) null
                        else
                            "Signed out locally. Revocation unconfirmed. Disconnect in ChatGPT settings.",
                )
            }
        }

    fun forget() =
        run(Work.Forget) {
            client.auth.forgetAll()
            mutable.value = Screen(live = true)
        }

    override fun onCleared() {
        client.close()
    }
}
