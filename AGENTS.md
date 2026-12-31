# Maintainer guide

Use English for code, docs and Conventional Commits. Report to the requester in French.
Work locally on a feature branch. Never publish or push without explicit permission.
Use Gemini Helium via the T3 catalog for routine work when available, with isolated
worktrees for concurrent edits. Review each diff, test it, and integrate locally.
Reserve Codex subagents for unusually complex problems. Never share credentials.

Keep a single Android library and a Compose sample that uses only its public API.
Check current official SIWC documentation before changing the protocol. Keep
simulation explicit, deny missing permissions and never fall back to API keys.
No browser automation, private endpoints, hardcoded model availability, logging of
sensitive material or retries of generation. Keep tokens local and out of backups.
Report simulation, mock transport, device and live account results separately.

Use JDK 21, API 36 and the Gradle wrapper. Run testDebugUnitTest, lintDebug,
assembleDebug, :sdk:assembleRelease and formatting before handoff. Keep both
READMEs, public KDoc and feasibility notes aligned with tested behavior.
