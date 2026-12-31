# Streaming and recovery

```mermaid
sequenceDiagram
    participant UI
    participant SDK
    participant API
    UI->>SDK: Collect stream once
    SDK->>SDK: Check session, grants and expiry
    SDK->>API: POST /v1/responses with stream true and store false
    loop text deltas
        API-->>SDK: SSE data
        SDK-->>UI: TextDelta
    end
    alt explicit success
        API-->>SDK: response.completed
        SDK-->>UI: Completed
    else failure or early EOF
        SDK-->>UI: ChatGPTException
    else user cancellation
        UI->>SDK: Cancel Job
        SDK->>API: Cancel HTTP call
    end
```

`create` aggregates the same stream. A missing terminal event is an error, even if a
[DONE] marker appeared. Comments and future event types are ignored. CR, LF and CRLF,
multiline data, UTF-8 fragments and optional initial BOM are handled. Limits are 1 MiB
per line and 4 MiB per event. Regular JSON bodies are limited to 2 MiB. The aggregate
answer grows with output size. Prefer streaming when displaying large results.

The transport matches `text/event-stream` case-insensitively. If the media type is
missing or different, it checks for an initial SSE field or comment after an optional
UTF-8 BOM. It still requires `response.completed`. JSON error envelopes can identify
a service failure. A regular JSON answer cannot complete the stream. For a format
failure, report only the SDK's `networkStep` and `networkReason` when available.

| Error or recovery | Application action |
|---|---|
| AuthorizationDenied, AuthenticationCancelled | Restore idle controls. Let the user decide whether to restart. |
| InvalidSession, SessionExpired | Check local state, sign out a remaining session, then reauthorize the saved registration. |
| PermissionDenied | Explain workspace or consent restrictions. Ask for consent again only on explicit request. |
| UsageLimitExceeded | Offer [Manage usage](https://chatgpt.com/settings/usage). The limit can apply to one app. |
| RateLimitExceeded | Honor retryAfterSeconds, including HTTP dates. Never infer a reset time. |
| NetworkError, TimeoutError, ServerError | Offer a manual retry after checking for partial consumption. |
| ModelUnavailable, InvalidRequest, UnsupportedFeature | Refresh catalog or correct configuration and request input. |
| StorageError, Busy, Closed | Recover damaged storage explicitly, wait for the other operation, or create a fresh client. |
| SerializationError, StreamingError, UnknownError | Mark incomplete output, stop and investigate with sanitized diagnostics. |

`kind.recovery` is a UI hint. Never retry a generation automatically, even after HTTP
503 or a connection loss. Do not log prompts, headers, raw exceptions from other libraries
or private response bodies. Cancellation propagates as a coroutine cancellation.
