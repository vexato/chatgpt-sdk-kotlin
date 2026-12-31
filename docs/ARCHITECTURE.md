# Android SDK architecture

One app process owns a client. Only the sample depends on Compose. The library separates
domain types from browser launch, OS key storage, token lifecycle and wire parsing.
The demo supplies its own implementations of the same three interfaces.

```mermaid
flowchart TD
    UI[Compose or Views] --> Client[ChatGPTClient]
    Client --> Auth[AuthClient and StateFlow]
    Client --> Catalog[ModelsClient]
    Client --> Text[ResponsesClient]
    Catalog --> Sessions
    Text --> Sessions
    Auth --> Sessions
    Sessions --> Vault[AtomicFile and Android Keystore]
    Sessions --> Browser[Custom Tab and loopback listener]
    Sessions --> HTTP[OkHttp]
    HTTP --> SSE[Bounded SSE parser]
    SSE --> Flow[Flow of ResponseEvent]
    HTTP --> Provider[OpenAI public HTTPS endpoints]
```

## Local authorization

```mermaid
sequenceDiagram
    actor User
    participant App
    participant SDK
    participant Browser
    participant OpenAI
    User->>App: Choose a registration or a new connection
    App->>SDK: signIn
    SDK->>SDK: Persist host, bind loopback, prepare state, nonce and PKCE
    SDK->>Browser: Open authorization URL
    Browser->>OpenAI: Authenticate and review permissions
    OpenAI-->>Browser: Redirect with code or OAuth error
    Browser-->>SDK: GET /auth/callback
    SDK->>SDK: Check request, state, error and client binding
    Browser-->>User: Close this tab and return to the app
    App->>SDK: Initiating activity resumes
    SDK->>OpenAI: Exchange code with verifier and exact redirect
    OpenAI-->>SDK: Identity and granted scopes
    SDK->>OpenAI: Discover issuer and signing keys
    SDK->>SDK: Validate identity, grants and account binding
    SDK-->>App: Publish session without credentials
```

New registrations use `dynamic_agent_client` only at authorization. Returning connections
reuse their issued client ID. A successful callback does not prove a valid identity.
An issued ID saved before exchange can be reused after a failed exchange. A 300-second
default timeout or explicit cancellation closes the listener. Closing the tab alone does
not reliably notify Android. The sample exposes Cancel sign-in. Process death discards
pending state, verifier and nonce. The next launch starts in demo mode.

## One active credential set

```mermaid
stateDiagram-v2
    [*] --> Uninitialized
    Uninitialized --> SignedOut: restore without credentials
    Uninitialized --> Active: restore and refresh if needed
    SignedOut --> Active: verified sign-in
    Active --> Active: rotating renewal
    Active --> SignedOut: sign-out or unusable grant
    Active --> Closed: close
    SignedOut --> Closed: close
    Closed --> [*]
```

SignedOut represents AuthState.Unauthenticated. Registration labels are local ordinals,
not account or workspace claims. Only one registration holds usable credentials. Switch
by signing out, then selecting another registration. A mutex serializes mutations and a
local file lock rejects concurrent writers from other clients. Do not share a client across
processes. Restoration checks expiry, not server-side revocation for an unexpired grant.
There is no background refresh timer. A near-expiry request may refresh once before use.
The critical section spans the browser attempt, so cancel the sign-in Job before sign-out.

The [decisions](decisions/0001-local-android.md) and [threat model](SECURITY.md)
describe tradeoffs. See also the [stream lifecycle](STREAMING.md).
