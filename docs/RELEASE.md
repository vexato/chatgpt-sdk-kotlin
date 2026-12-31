# Release checklist

This snapshot has no remote repository configuration for Maven uploads. CI uses
only the runner's Maven Local. No automatic release, tagging or external signing.

1. Resolve the Android eligibility, brand and privacy gates in [feasibility](FEASIBILITY.md).
   Confirm the project name and artifact identifier are permitted. Review third-party
   notices, Git author identity, issue reporting channel and [Central requirements](https://central.sonatype.org/publish/requirements/).
2. Confirm control of the namespace through the Central Portal. Complete developer
   details in the POM using verified information. Review the public Kotlin API and
   the generated Dokka pages. Apply SemVer 2.0.0 and move Unreleased entries to a dated
   release only after approval. No stable compatibility guarantee exists before 1.0.
3. Run all [checks](TESTING.md) and build a second Android project against the local
   publication. Inspect the release AAR, sources, Javadoc JAR, POM and Gradle metadata.
   Verify the wrapper JAR and pinned distribution SHA-256. Keep a clean build log
   without secrets.
4. With explicit release authorization and an externally configured GPG agent,
   use `-PsignRelease=true` to enable the signing plugin. Validate detached signatures
   and Central-required checksums for the final non-snapshot bundle. On Windows,
   `Get-FileHash -Algorithm SHA256 <artifact>` creates a verification digest.
   No publishing credentials belong in the repository or PR environment.
5. A maintainer must separately configure and validate an upload to Central. Obtain
   explicit approval before pushing, tagging or releasing. Document the immutable
   version and verified coordinates only after distribution.

The wrapper version is checked in CI. Update its URL pattern, checksum and wrapper
files together. Review new actions and pin their commit SHAs.
