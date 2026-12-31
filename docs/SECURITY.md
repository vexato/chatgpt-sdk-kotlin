# Security model

## Boundaries

The host app and its process are trusted. Use one client in one process. A compromised
device, malicious browser, hostile code running under the same UID or compromised trust
store is out of scope. The SDK has no logging interceptor, analytics, passwords, API keys
or embedded client secrets. The Android INTERNET permission is merged into the host.
Only the browser contacts the local cleartext listener. SDK provider calls use platform
TLS and fixed HTTPS origins. Redirects are disabled. Discovery validates issuer and
endpoint origin before transmitting credentials.

Fresh random state, nonce and verifier are kept in memory per attempt. S256 and
constant-time state comparison bind the code. Loopback accepts only bounded GET requests
to the exact IPv4 host, port and path. Local processes could still deny service. Do not
log authorization URLs, callbacks or the code. The success page only acknowledges receipt.
A new attempt is required after process death. Custom Tabs shares browser authentication
state. SDK logout does not clear the browser's OpenAI session.

The RS256 verifier selects exactly one compatible key from OpenAI's JWKS and checks
issuer, audience, authorized party, timestamps, nonce on initial sign-in and subject.
It accepts only a narrow subset of token formats. The original ID token is discarded
after validation. Optional identity hints are deliberately omitted. The account picker
uses local labels. Inference requires resource.invoke and chatgpt.tokens.use.direct.
No application should trust an unchecked token payload.

## At rest and in transit

[Android Keystore](https://developer.android.com/privacy-and-security/keystore)
protects an AES-256 key. Hardware backing depends on the device. The vault uses GCM
with a fresh provider-generated IV, authenticated metadata and atomic replacement.
It resides in [noBackupFilesDir](https://developer.android.com/identity/data/autobackup).
Do not copy this directory into custom backups, analytics or support archives.
Java strings and OkHttp buffers can retain data in memory. Secure deletion of every
physical copy cannot be guaranteed.

Renewal uses a mutex and file lock. The old renewable set is removed before exchange to
avoid replay after an ambiguous interruption. A definite rate limit or server rejection
can restore it. A replacement awaiting identity verification is encrypted and unusable
until verified. Transient key failures can resume validation. Loss of connectivity,
process death during exchange or key invalidation may require reauthorization.
No user content is persisted by the SDK. Provider-side data handling remains subject
to the applicable service terms.

Sign-out cancels active calls and attempts revocation, with one delayed retry for
connectivity and service failures. Local credentials are removed even if revocation
fails. Surface false to the user. Sign-out retains registration IDs, subjects, labels
and host ID. Forgetting removes all records and the key and ends the installation
identity. A damaged vault can be explicitly reset after sign-out or on a fresh instance.
Disconnect independently in ChatGPT settings when remote status is uncertain.

## Release boundary

Live account testing covers a single Android device. The preview has not undergone
an independent professional security audit.
Hosts must provide adequate privacy notices, handle consent and protect their own UI,
screenshots, accessibility, saved state and logs. See [reporting](../SECURITY.md).
