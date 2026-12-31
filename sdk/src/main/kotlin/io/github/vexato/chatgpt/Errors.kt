package io.github.vexato.chatgpt

/** Suggested recovery. Retry always requires a user decision for inference. */
public enum class Recovery {
    /** Explicitly start a new operation after checking for partial consumption. */
    Retry,
    /** Repeat authorization for the selected registration. */
    SignIn,
    /** User action or settings change is required. */
    UserAction,
    /** Correct configuration or input before trying again. */
    FixRequest,
    /** Stop and investigate. */
    Stop,
}

/** Stable categories. [recovery] suggests how to present the failure. */
public enum class ErrorKind(public val recovery: Recovery, internal val detail: String) {
    /** Consent refused. */
    AuthorizationDenied(Recovery.UserAction, "Access was declined."),
    /** The browser did not complete in time. */
    AuthenticationCancelled(Recovery.UserAction, "Sign-in timed out. Start again."),
    /** Missing or expired credentials. */
    SessionExpired(Recovery.SignIn, "Sign in again to continue."),
    /** Invalid callback or credentials. */
    InvalidSession(Recovery.SignIn, "Session verification failed."),
    /** Operation outside granted permission or account policy. */
    PermissionDenied(Recovery.UserAction, "Check your plan permissions and workspace policy."),
    /** Connectivity failed. */
    NetworkError(Recovery.Retry, "Connection failed. Check your network."),
    /** HTTP deadline reached. */
    TimeoutError(Recovery.Retry, "The request timed out."),
    /** Temporary rate restriction. */
    RateLimitExceeded(Recovery.Retry, "Too many requests. Wait before trying again."),
    /** App or plan allowance exhausted. */
    UsageLimitExceeded(Recovery.UserAction, "Usage limit reached. Review your usage settings."),
    /** Catalog selection no longer available. */
    ModelUnavailable(Recovery.UserAction, "Refresh the model list and select a model."),
    /** Invalid parameters. */
    InvalidRequest(Recovery.FixRequest, "Check the request parameters."),
    /** Upstream failure. */
    ServerError(Recovery.Retry, "The service is temporarily unavailable."),
    /** Malformed response. */
    SerializationError(Recovery.Stop, "Unexpected response format."),
    /** Stream ended without confirmation. */
    StreamingError(Recovery.Stop, "The response was interrupted. Usage may have been counted."),
    /** Unsupported feature or missing browser. */
    UnsupportedFeature(
        Recovery.FixRequest,
        "Feature unavailable. Check your browser or configuration.",
    ),
    /** Local encryption or storage failed. */
    StorageError(Recovery.UserAction, "Secure storage is unavailable or damaged."),
    /** Another operation owns this session. */
    Busy(Recovery.UserAction, "Finish the current operation first."),
    /** Closed instance. */
    Closed(Recovery.Stop, "Client closed."),
    /** Unclassified failure. */
    UnknownError(Recovery.Stop, "Unexpected failure."),
}

/** Fixed network operation labels, safe to show without request URLs or payloads. */
public enum class NetworkStep {
    /** First exchange after the browser returns. */
    CodeExchange,
    /** Session renewal. */
    Refresh,
    /** Retrieve provider metadata. */
    Discovery,
    /** Retrieve the provider's public verification keys. */
    SigningKeys,
    /** Revoke the active session. */
    Revocation,
    /** Fetch the model picker. */
    Models,
    /** Start a text response. */
    Response,
}

/** Sanitized SDK failure with optional HTTP metadata and no raw response body. */
public class ChatGPTException
internal constructor(
    /** Category and suggested recovery. */
    public val kind: ErrorKind,
    /** HTTP status if available. */
    public val status: Int? = null,
    /** Suggested wait in seconds when provided. */
    public val retryAfterSeconds: Long? = null,
    /** Failing operation for transport errors, if known. */
    public val networkStep: NetworkStep? = null,
    /** Fixed diagnostic category without underlying exception text. */
    public val networkReason: String? = null,
) : Exception(kind.detail)

internal fun serviceError(status: Int, code: String?, retry: Long? = null): ChatGPTException {
    val kind =
        when (code) {
            "subscription_sharing_usage_limit_exceeded" -> ErrorKind.UsageLimitExceeded
            "subscription_sharing_unsupported_capability" -> ErrorKind.UnsupportedFeature
            "chatpass_v2_scope_not_authorized",
            "chatpass_v2_invalid_authorization_context" -> ErrorKind.PermissionDenied
            "model_not_found" -> ErrorKind.ModelUnavailable
            "rate_limit_exceeded" -> ErrorKind.RateLimitExceeded
            "invalid_grant",
            "invalid_refresh_token",
            "token_expired",
            "refresh_token_expired",
            "refresh_token_invalidated",
            "refresh_token_reused" -> ErrorKind.SessionExpired
            "invalid_client" -> ErrorKind.InvalidRequest
            else ->
                when (status) {
                    400,
                    422 -> ErrorKind.InvalidRequest
                    401 -> ErrorKind.SessionExpired
                    403 -> ErrorKind.PermissionDenied
                    408,
                    504 -> ErrorKind.TimeoutError
                    429 -> ErrorKind.RateLimitExceeded
                    in 500..599 -> ErrorKind.ServerError
                    0 -> ErrorKind.StreamingError
                    else -> ErrorKind.UnknownError
                }
        }
    return ChatGPTException(kind, status.takeIf { it > 0 }, retry)
}
