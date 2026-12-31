# Feasibility review · 2026-12-31

## Documented contracts

[Quickstart](https://developers.openai.com/siwc/quickstart) separates identity from inference.
The [native guide](https://developers.openai.com/siwc/native-mobile) describes reviewed public
clients, a registered exact HTTPS Android App Link, an external browser and code exchange
with PKCE, or backend exchange. This requires a client, domain and application association.
A client with a secret belongs on a backend. Neither an identity grant nor a Plus subscription
alone enables inference. No registered mobile client or verified domain was supplied.

The [local OSS guide](https://developers.openai.com/siwc/token-sharing-open-source)
and [Cookbook](https://developers.openai.com/cookbook/articles/sign-in-with-chatgpt)
describe eligible open-source and personal local tools. Eligible Plus and Pro accounts can
consent to plan usage. Availability, workspace policy, credits, app limits and model access
are determined by OpenAI. Plus usage is shared across participating apps over a five-hour
window according to the [session guide](https://developers.openai.com/siwc/token-sharing-open-source/profiles-and-sessions).
No guarantee of additional usage, model access or access to conversation history.

* [Registration](https://developers.openai.com/siwc/token-sharing-open-source/sign-in)
  uses an installation UUID URI, actual application name, dynamic_agent_client for the
  initial request, a per-registration issued client ID thereafter and a loopback callback
  at 127.0.0.1 with the same path and a variable port. This is provider-specific registration.
  It cannot be mixed with a mobile App Link. Authorization and token endpoints are
  https://auth.openai.com/api/accounts/authorize and https://auth.openai.com/api/accounts/oauth/token.
* [Token contract](https://developers.openai.com/siwc/token-sharing-open-source/token-reference)
  and [recovery](https://developers.openai.com/siwc/token-sharing-open-source/errors-and-recovery)
  require checking grants independently of identity and safely rotating refresh tokens.
* [Models and inference](https://developers.openai.com/siwc/token-sharing-open-source/models-and-inference)
  document GET /v1/models and POST /v1/responses at api.openai.com with bearer authorization.
  Only listed models are shown. Requests carry array input, stream=true and store=false.
  [Preview constraints](https://developers.openai.com/siwc/token-sharing-open-source/preview-limitations)
  rule out assuming ordinary API feature parity.
* [UI guidance](https://developers.openai.com/siwc/ui-ux-guidelines) covers consent, first-use
  confirmation and [usage settings](https://chatgpt.com/settings/usage).

## Experimental evidence and open questions

The public [discovery document](https://auth.openai.com/.well-known/openid-configuration)
and signing keys were reachable from this workstation. The issuer, RS256 signing keys,
JWKS and revocation URL matched the expected origin. This involved no user credentials.
On one OPPO Find X9 Ultra running Android 17, Orbit completed browser sign-in with
the loopback callback, displayed the plan grant and loaded the live model catalog.
It restored the session after an in-place update. The tester confirmed receiving
the requested short reply through the sample's streaming UI. A one-word answer
does not test the timing of multiple deltas. The original format error was not
traced to a specific header or payload. See [testing](TESTING.md) for coverage.

[RFC 8252 §7.3](https://www.rfc-editor.org/rfc/rfc8252#section-7.3) describes loopback
on capable platforms. The OSS guide does not explicitly certify this combination on
Android. A [community question](https://community.openai.com/t/1422874) also highlights
the uncertainty. The local OSS implementation is an opt-in experiment for eligible hosts.
Browser policy and process suspension can vary across devices. A successful account
test does not establish platform approval or production readiness.
The reviewed HTTPS route is outside this prototype. No WebView, invented redirect,
borrowed client, cookie, secret, API key fallback or private endpoint is used.

## Distribution gates

Review the [SIWC terms](https://openai.com/policies/sign-in-with-chatgpt-terms/),
[usage policies](https://openai.com/policies/usage-policies/) and
[brand rules](https://openai.com/brand/) before deployment. Use the actual host's name.
Provide privacy information before processing, consent, user-controlled local storage,
and free access to the integration. No pooling, resale, unrelated proxy access or
background consumption without explicit authorization. Paid or remotely managed
offerings need separate review. A library license grants no provider rights or trademark
license. Confirm naming and branding before distribution. The repository name and
proposed Maven coordinates are working identifiers. This is an independent implementation,
with no copied SIWC application or DevKit code. See [notices](../NOTICE.md).
