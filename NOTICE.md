# Third-party notices and service boundaries

This repository's original code is provided under Apache License 2.0. It is independent
of OpenAI. The Android library depends on Maven artifacts instead of vendoring source.

Primary POM license metadata inspected on 2026-12-31

| Component | License and role |
|---|---|
| Kotlin stdlib 2.3.21, kotlinx.coroutines 1.10.2, kotlinx.serialization JSON 1.9.0 | Apache-2.0, runtime |
| OkHttp 4.12.0 and Okio JVM 3.6.0 | Apache-2.0, networking |
| AndroidX Browser 1.9.0 | Apache-2.0, browser launch |
| AndroidX Activity Compose 1.12.4, Lifecycle 2.10.0, Material 3 1.4.0 | Apache-2.0, sample |
| MockWebServer 4.12.0 | Apache-2.0, JVM tests |
| JUnit 4.13.2 | EPL-1.0, test scope only |

The Gradle wrapper is distributed by [Gradle](https://github.com/gradle/gradle/blob/master/LICENSE).
Preserve upstream license files and notices. This inventory covers principal artifacts.
Before binary redistribution inspect the complete resolved graph, AndroidX test packages,
embedded notices and any changed versions. No license clearance is implied.

The [OpenAI DevKit license](https://github.com/openai/sign-in-with-chatgpt-devkit/blob/main/LICENSE)
limits its grant to noncommercial purposes and imposes redistribution conditions.
No DevKit code, logo or assets are included. The Apache license on this project does
not relicense that work or grant service, brand or partner rights. Apply the
[SIWC terms](https://openai.com/policies/sign-in-with-chatgpt-terms/) separately.
