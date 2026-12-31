# Contributing

Start with [feasibility](docs/FEASIBILITY.md), [architecture](docs/ARCHITECTURE.md)
and [verification](docs/TESTING.md). Use one focused branch, English code and docs,
and imperative Conventional Commits such as `fix(auth): reject duplicate state`.
Explain breaking changes and add tests, KDoc and bilingual usage updates.

Run `./gradlew spotlessApply`, inspect the diff and run all checks. Keep simulation
explicit. Document verified platform behavior separately from protocol assumptions.
Submit sanitized reproduction steps and distinguish JVM, device and real provider tests.
Never submit local.properties, private keys, live credentials, callback URLs or prompt logs.

Be kind and specific during review. Discuss risks and evidence. Keep private user data
out of issues and follow [security reporting](SECURITY.md).
