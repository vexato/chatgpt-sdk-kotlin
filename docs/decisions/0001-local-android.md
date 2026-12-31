# ADR 1 · Local Android implementation

Accepted for a development snapshot, 2026-12-31. Revisit after device and provider validation.

| Problem and alternatives | Decision and reason | Consequences and limits |
|---|---|---|
| A separate common multiplatform module or one Android library | Keep pure Kotlin parsing, contracts and token rules inside one AAR. Add only a sample app. | JVM tests are fast. Android Context, Keystore and browser launch need adapters for other targets. |
| AGP 9 migration or supported AGP 8 line | Use [AGP 8.13.2](https://developer.android.com/build/releases/agp-8-13-0-release-notes), [Kotlin 2.3.21](https://kotlinlang.org/docs/gradle-configure-project.html), Gradle 8.14.3 and JDK 21 with JVM 17 output. | Matches installed API 36 toolchain. Lint reports available upgrades. Review them as a compatible set before release, particularly the built-in Kotlin migration. API 26 enables platform Base64, java.time and modern Keystore without consumer desugaring. |
| Registered App Links via AppAuth vs dynamic local registration | Select only the published local protocol for eligible hosts, with Custom Tabs. The issued client ID arrives at callback time. A fixed client and App Link would require separate registration and [domain verification](https://developer.android.com/training/app-links/verify-android-applinks). | A small single-use listener and explicit JCA signature checks are security-sensitive. Requires device and independent security review. No claim of Android endorsement. |
| OkHttp or Ktor | OkHttp exposes one-shot requests, independent call cancellation and Okio for SSE. Kotlin serialization handles bounded JSON. | Android/JVM focus. HTTP redirects and automatic connection retries disabled. No arbitrary production base URL. |
| Plain preferences, deprecated encryption helpers or Keystore | Non-exportable AES key and AtomicFile in noBackupFilesDir. | Device-bound records. Invalidation requires user recovery. Test tampering on actual devices. |
| Generic event callbacks or cold Flow | Ordered, bounded parser with explicit completion. Flow provides coroutine cancellation. | Slow collectors apply backpressure on IO workers. Every collection initiates a request. |
