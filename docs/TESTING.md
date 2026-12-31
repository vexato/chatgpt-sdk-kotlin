# Verification and troubleshooting

## Reproduce from a clean checkout

Use the [build prerequisites](GETTING_STARTED.md). No account, secret or phone is needed
for these tasks. The first dependency resolution needs network access.

```sh
./gradlew spotlessCheck testDebugUnitTest lintDebug assembleDebug :sdk:assembleRelease
./gradlew :sdk:assembleDebugAndroidTest :sample:assembleDebugAndroidTest
./gradlew :sdk:dokkaGeneratePublicationHtml :sdk:publishToMavenLocal
```

Inspect `sdk/build/reports/tests/testDebugUnitTest/index.html`, both modules'
`build/reports/lint-results-debug.html` and `sdk/build/dokka/html/index.html`.
The JVM suite generates ephemeral signing keys, binds local sockets and uses
MockWebServer with injected origins. No user account or ChatGPT traffic is needed.
A signed local exchange tests the protocol contract only. The demo never opens
the real browser. Android tests cover encrypted storage, tampering, key loss and
sample UI behavior. Compiling test APKs does not run them.

## Results on 2026-12-31

* The SDK test APK passed 11 storage tests and two credential-free connectivity
  checks on one OPPO Find X9 Ultra running Android 17. The sample UI instrumented
  tests were built but were not run on the signed-in phone.
* A manual live test on that device covered browser consent, returning to Orbit,
  plan access, model listing, session restoration after an update and a short reply.
  Multi-delta output, cancellation, refresh and revocation still need live testing.

## OPPO Find X9 Ultra or another Android 8+ device

1. Enable developer options and USB debugging in ColorOS. Connect by data cable,
   unlock the phone, accept the computer fingerprint on the device and check
   `adb devices -l`. If multiple devices appear, select one with ANDROID_SERIAL.
2. Use a test device/profile. Connected test tasks install and may uninstall
   debug apps. Run `./gradlew :sdk:connectedDebugAndroidTest :sample:connectedDebugAndroidTest`
   before adding any account. Reports are under each module's build/reports/androidTests.
3. Run `adb install -r sample/build/outputs/apk/debug/sample-debug.apk`. Open
   Orbit Sample. Choose Start demo. Try Echo with a long sentence, cancel during
   output, then try Word counter. Rotate before and during generation, switch
   system theme, test a large font and sign out. Verify no real prompts are sent.
4. Only after establishing host eligibility and reviewing the terms, select Experimental.
   Confirm the notice, then Continue with ChatGPT. Use the system browser and check
   the actual app name, account and permissions. First try declining. Close the tab
   and cancel in the app if necessary. Repeat with explicit consent if desired.
   Browser redirects to 127.0.0.1 must stay on the same device. Do not copy the URL.
5. Confirm the plan indicator and Manage usage link. A real request can consume
   plan usage or credits. Choose a returned model, send one small prompt and wait
   for completion. Cancel a second request only if comfortable with its cost.
6. Close and reopen the app, opt back into Experimental and check restoration.
   To test a killed pending login use `adb shell am force-stop io.github.vexato.sample`
   during browser interaction. Discard that tab and restart sign-in. Never reuse
   the callback. Test offline logout and check the warning. Confirm disconnection
   separately in ChatGPT settings. Disable USB debugging after testing.

## Optional connectivity check on a test phone

The SDK's separate test APK includes two opt-in checks. They use the actual SDK
transport to fetch public issuer metadata and signing keys, and expect a client
error for an intentionally incomplete authorization grant. They use no credentials,
access no account, and request no inference. Run only on a connected test device
where that network access is intended.

```sh
./gradlew :sdk:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.checkProvider=true
```

## Common failures

* Build configuration error: check `./gradlew --version`, JAVA_HOME, ANDROID_HOME
  and installed SDK packages. Do not commit machine paths.
* A virtual device needs the emulator, a compatible system image and acceleration.
  ADB with an empty list means no device tests have run.
* Browser did not return: the app may have been suspended, killed by battery policy,
  or the redirect may be unsupported. Return to the app and cancel. Restart only
  after checking eligibility. Never use a private endpoint or imported cookie.
* Empty or denied catalog: confirm the selected workspace and permissions. Reauthorize
  only on user action. A 401 does not justify replaying a generation.
* Damaged vault: disconnect remotely first. On a fresh client use Forget local
  accounts to reset storage. This loses the saved registration mapping.
* Signing conflict on install: use the same local debug signing key or a separate
  test profile. Do not uninstall a user's app to resolve it without their approval.
