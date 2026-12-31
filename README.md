# Orbit · Kotlin SDK for Sign in with ChatGPT

[Français](README.fr.md) · [Feasibility](docs/FEASIBILITY.md) · [Android integration](docs/GETTING_STARTED.md) · [Security](docs/SECURITY.md)

Independent Android library. **Unaffiliated with, unendorsed by and not maintained by OpenAI.**
Repository identifier: `chatgpt-sdk-kotlin`. Development version `0.1.0-SNAPSHOT`.
Local builds only. No Maven Central release or reserved coordinates are claimed.

**Start offline.** The sample has two local tools, Echo and Word counter. The separate
experimental integration implements the [local open-source protocol](https://developers.openai.com/siwc/token-sharing-open-source)
with browser consent. On one OPPO Find X9 Ultra running Android 17, sign-in, session
restoration, model discovery and a short live text response worked. This single-device
test does not establish general Android support or production readiness. No API key fallback.

| Component | Compatibility |
|---|---|
| SDK | Android 8.0+ (API 26), compile SDK 36, Java bytecode 17 |
| Host UI | Compose or Views. No UI toolkit or DI framework required by the AAR |
| Build | JDK 21, Gradle 8.14.3, AGP 8.13.2, Kotlin 2.3.21, Build Tools 36.0.0 |
| Sample | Material 3, target 36, light and dark themes |
| Real sign-in | Eligible local OSS hosts only, external browser, IPv4 loopback experiment |
| Excluded | Partner HTTPS callbacks, browser session scraping, general API access, hosted relays |

## Install locally

Set `JAVA_HOME` and `ANDROID_HOME`. Open the repository root in Android Studio or use
the wrapper. On Windows substitute `.\gradlew.bat` for `./gradlew`.

```sh
./gradlew :sample:assembleDebug :sdk:assembleRelease :sdk:publishToMavenLocal
```

In the consuming project's `dependencyResolutionManagement.repositories` add the first
line below alongside Google and Maven Central. Add the dependency in the app module.

```kotlin
mavenLocal { content { includeModule("io.github.vexato", "chatgpt-sdk-kotlin") } }
```

```kotlin
dependencies {
    implementation("io.github.vexato:chatgpt-sdk-kotlin:0.1.0-SNAPSHOT")
}
```

Use local Maven metadata so transitive dependencies resolve. Re-publish after editing the SDK.

## Quick start

Inside a coroutine started by a user action, with `activity` of type `android.app.Activity`.
Import `io.github.vexato.chatgpt.*`. Retain the client in a lifecycle owner, as in
[DemoViewModel](sample/src/main/kotlin/io/github/vexato/sample/DemoViewModel.kt).

```kotlin
val client = ChatGPTClient.demo()
val session = client.auth.signIn(activity)
val model = client.models.list().firstOrNull()
if (model != null) {
    val result = client.responses.create(model.id, "Hello")
    val answer = result.text
    // Render answer in your UI.
}
```

For an eligible local integration, read the [terms](https://openai.com/policies/sign-in-with-chatgpt-terms/),
provide a privacy notice and obtain consent. Replace the demo construction with
`ChatGPTClient.create(activity.applicationContext, ChatGPTConfig("Your actual app name"))`.
Call `auth.restore()` once before offering sign-in. Offer `auth.accounts()` as returning
registrations. Use `auth.signIn(activity, account)` or omit the account to create a new one.
When the browser confirms callback receipt, close the tab and return to the initiating
activity within 60 seconds. Orbit waits for that activity to resume before exchanging
the code, since Android can restrict background networking. On transport errors,
`networkStep` and `networkReason` identify the operation and a sanitized category. After process death restart
pending authorization. Check `session.planEnabled` before listing models or generating
in live mode. A valid identity alone gives no plan access.

## Stream instead of collecting a complete answer

```kotlin
suspend fun render(client: ChatGPTClient, model: ChatGPTModel, append: (String) -> Unit) {
    client.responses.stream(
        model = model.id,
        input = "Explain structured concurrency",
        instructions = "Give one example."
    ).collect { event ->
        when (event) {
            is ResponseEvent.TextDelta -> append(event.text)
            ResponseEvent.Completed -> Unit
        }
    }
}
```

Every collection sends a new request. Keep the collecting Job and call `cancel()` to stop.
Partial output may already have consumed usage. Avoid automatic retries. Catch
`ChatGPTException` and use `kind.recovery`, `status` and `retryAfterSeconds`. Leave
coroutine cancellation alone. See [streaming and errors](docs/STREAMING.md).

## Sessions and plan limits

Observe `auth.state`. Sign out before choosing a different account. If `auth.signOut()`
returns false, tell the user to disconnect in ChatGPT settings. Sign-out retains encrypted
registration metadata for reauthorization. `auth.forgetAll()` erases it after logout.
`client.close()` cancels work without intentionally signing out. Use one client per app.

Eligible Plus and Pro users may authorize usage of their plan or credits, subject to app
and account limits. Show [Manage usage](https://chatgpt.com/settings/usage) near the
composer. No promised models, extra quota, chat history or automatic background use.
OpenAI's [quickstart](https://developers.openai.com/siwc/quickstart) and
[mobile guide](https://developers.openai.com/siwc/native-mobile) describe separate paths.

## Development

* [Architecture, OAuth and sessions](docs/ARCHITECTURE.md) · [Decisions](docs/decisions/0001-local-android.md)
* [Sample and setup](docs/GETTING_STARTED.md) · [Testing and troubleshooting](docs/TESTING.md)
* [Security model](docs/SECURITY.md) · [Contributing](CONTRIBUTING.md) · [Releases](docs/RELEASE.md)
* `./gradlew spotlessCheck testDebugUnitTest lintDebug :sdk:dokkaGeneratePublicationHtml`
* Roadmap: confirm platform eligibility, test more device and browser combinations,
  validate multi-account recovery, review branding and public ABI, then evaluate an approved
  HTTPS integration. See the [changelog](CHANGELOG.md).

[Apache License 2.0](LICENSE) for this project's original code. [Third-party notices](NOTICE.md).
No rights to OpenAI services or trademarks are conveyed.
