package io.github.vexato.chatgpt

import android.app.Activity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Settings for the local open-source protocol. Use the actual host application name. */
public class ChatGPTConfig(
    /** Name displayed during initial registration. */
    public val appName: String,
    /** Maximum time for one HTTP call including stream consumption. */
    public val timeoutSeconds: Long = 120,
    /** Time to wait for the user to finish in the external browser. */
    public val signInSeconds: Long = 300,
) {
    init {
        require(appName.isNotBlank() && appName.length <= 100 && appName.none { it.isISOControl() })
        require(timeoutSeconds in 1..900 && signInSeconds in 10..900)
    }
}

/**
 * A local registration. [id] is an opaque local identifier and [label] distinguishes workspaces.
 */
@ConsistentCopyVisibility
public data class Account internal constructor(val id: String, val label: String)

/**
 * A verified or explicitly simulated [account]. [planEnabled] describes grants, never remaining
 * quota.
 */
@ConsistentCopyVisibility
public data class Session internal constructor(val account: Account, val planEnabled: Boolean)

/** One visible model. Use [id] on the wire and [name] in the picker. */
public data class ChatGPTModel(val id: String, val name: String)

/** State of the active registration, independent of other remembered accounts. */
public sealed interface AuthState {
    /** Call [AuthClient.restore] to read saved credentials. */
    public data object Uninitialized : AuthState

    /** No active local session. */
    public data object Unauthenticated : AuthState

    /** The [session] has been established. Credentials are checked before use. */
    public data class Authenticated(val session: Session) : AuthState

    /** The client has released its resources. */
    public data object Closed : AuthState
}

/** Session operations are serialized. Cancellation of sign-in stops the local listener. */
public interface AuthClient {
    /** Observable local state. Never contains bearer tokens. */
    public val state: StateFlow<AuthState>

    /** True when a session is selected. Does not check remote revocation. */
    public fun isAuthenticated(): Boolean = state.value is AuthState.Authenticated

    /** Read registrations, including signed-out accounts that may reauthorize. */
    public suspend fun accounts(): List<Account>

    /** Load the active session and renew near expiry, if possible. */
    public suspend fun restore(): Session?

    /**
     * Launch a new registration or reauthorize [account] via a Custom Tab. Set [requestConsent]
     * only after the user explicitly asks to review permissions.
     */
    public suspend fun signIn(
        activity: Activity,
        account: Account? = null,
        requestConsent: Boolean = false,
    ): Session

    /** Clear active credentials. False means remote revocation could not be confirmed. */
    public suspend fun signOut(): Boolean

    /** Erase all local records after signing out. Does not revoke remote grants. */
    public suspend fun forgetAll()
}

/** Discover the current account's model catalog. */
public interface ModelsClient {
    /** Preserves the order of models visible to the user. */
    public suspend fun list(): List<ChatGPTModel>
}

/** Incremental response data. Errors are thrown by the flow. */
public sealed interface ResponseEvent {
    /** Append [text] once to the current answer. */
    public data class TextDelta(val text: String) : ResponseEvent {
        override fun toString(): String = "TextDelta(redacted)"
    }

    /** The server explicitly completed the response. */
    public data object Completed : ResponseEvent
}

/** A successfully completed answer. [text] is the concatenation of all text deltas. */
public class ResponseResult internal constructor(public val text: String)

/** Text generation. Each collection is a separate potentially billable operation. */
public interface ResponsesClient {
    /** Start a cold stream. Cancel its collecting job to interrupt the call. */
    public fun stream(
        model: String,
        input: String,
        instructions: String? = null,
    ): Flow<ResponseEvent>

    /** Collect a single stream to completion, discarding partial output on failure. */
    public suspend fun create(
        model: String,
        input: String,
        instructions: String? = null,
    ): ResponseResult {
        val text = StringBuilder()
        stream(model, input, instructions).collect {
            if (it is ResponseEvent.TextDelta) text.append(it.text)
        }
        return ResponseResult(text.toString())
    }
}

internal interface Vault {
    fun read(): String?

    fun write(value: String)

    fun clear()
}
