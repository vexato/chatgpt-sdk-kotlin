# Integrate the Android library

Install a JDK 21 distribution and Android SDK Platform 36, Build Tools 36.0.0 and
Platform Tools using Android Studio. Set JAVA_HOME and ANDROID_HOME in your shell.
Use the repository's wrapper. PowerShell users can invoke `.\gradlew.bat`.

1. Run `./gradlew :sdk:publishToMavenLocal` from this repository.
2. In your host's `settings.gradle.kts`, keep your repositories and add a restricted local lookup.

```kotlin
dependencyResolutionManagement {
    repositories {
        mavenLocal { content { includeModule("io.github.vexato", "chatgpt-sdk-kotlin") } }
        google()
        mavenCentral()
    }
}
```

3. Use minSdk 26 or higher, compileSdk 36 and a compatible Kotlin toolchain. Enable AndroidX.
   In the app module add the dependency below. Local snapshots may require a Gradle sync
   after a rebuild. Remove the local lookup when you stop using the snapshot.

```kotlin
dependencies {
    implementation("io.github.vexato:chatgpt-sdk-kotlin:0.1.0-SNAPSHOT")
}
```

4. Open [the sample](../sample/src/main/kotlin/io/github/vexato/sample/MainActivity.kt).
   Follow [its ViewModel](../sample/src/main/kotlin/io/github/vexato/sample/DemoViewModel.kt)
   for a complete example. Use the offline client before opting into real account access.

## In Compose or Views

Create the client in a ViewModel that survives rotation. Never put an Activity in a
long-lived field. Pass it only for launch. Close the client from `onCleared` when this
owner owns it. Compose can observe `val auth by client.auth.state.collectAsStateWithLifecycle()`
with lifecycle-runtime-compose. Avoid collecting generation from recomposition. Run
`responses.stream` once from a button action in viewModelScope and expose UI state.

In a Views Activity, use lifecycle-runtime-ktx and observe the hot authentication state
while started. Here `renderAuth` is your own renderer.

```kotlin
lifecycleScope.launch {
    repeatOnLifecycle(Lifecycle.State.STARTED) {
        client.auth.state.collect { renderAuth(it) }
    }
}
```

Do not start a cold response stream inside repeatOnLifecycle. Restarting observation
would submit the same prompt again. Keep prompts and tokens out of saved instance state.

## Local OSS configuration

Set the real application name consistently. The defaults are 120 seconds per HTTP call
and 300 seconds for browser interaction. Custom values are seconds, bounded to 1–900 and
10–900 respectively. Neither public endpoints nor TLS validation are configurable.
The browser listener binds to the device only. No global cleartext exception is needed.

After restoring, a null session means that sign-in is required. Let the user choose a
remembered registration or create a new one. On deliberate reconsideration of a denied
grant, sign out, select the registration and use
`client.auth.signIn(activity, account, requestConsent = true)`. Never force consent
routinely. The [official recovery guide](https://developers.openai.com/siwc/token-sharing-open-source/errors-and-recovery)
describes the consent prompt. Use the live catalog, handle an empty list and refresh
after switching. Check the [protocol boundaries](FEASIBILITY.md) first.
