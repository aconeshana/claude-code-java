# Build, Native Packaging & Startup Smoke

Common Gradle, test, formal-verification, and WebUI commands live in [`CLAUDE.md`](../CLAUDE.md#quick-reference). This guide covers non-obvious build mechanics, native assets, and process-level smoke harnesses.

## Tag-Derived Versioning

No file in the repository hardcodes a version string. `buildSrc/src/main/kotlin/ProjectVersion.kt` derives `Implementation-Version` (read at runtime by `VersionInfo`) from `-Pversion=` in CI release builds or `git describe --tags` locally (`v0.2.5` → `0.2.5`, 5 commits ahead → `0.2.5-5-g...`, suffixed `-rc*` tags skipped, untagged fallback `0.1.0-SNAPSHOT`). Pushing a `v<major>.<minor>.<patch>` tag cuts a release.

## Local Lanterna Fork Iteration

The TUI uses [`com.github.aconeshana:lanterna`](https://github.com/aconeshana/lanterna) from JitPack (version pinned in `gradle/libs.versions.toml`) for Escape+Enter, horizontal wheel, OSC 8, and CJK rendering fixes. To test local Lanterna changes before publishing:

```bash
# In the Lanterna fork checkout: ./mvnw install -DskipTests
./gradlew build -PlanternaLocal
```

## Platform Distributions & Bundled Native Assets

JAR and GraalVM native distributions verify and bundle platform-specific binaries pinned by SHA-256 in `gradle/native-assets.properties`:
- **ripgrep**: bundled for `darwin-arm64`, `darwin-amd64`, `linux-arm64`, `linux-amd64`, `windows-arm64`, and `windows-amd64`.
- **cc-connect**: Session Host IM sidecar bundled for macOS and Linux targets (omitted on Windows).

Override target or test an unpublished `cc-connect` archive directory via:

```bash
./gradlew :claude-code-app:shadowJar -PdistributionTarget=windows-amd64
./gradlew :claude-code-app:shadowJar -PccConnectAssetDir=/path/to/cc-connect-release-assets
```

GraalVM outputs write to `claude-code-app/build/native/nativeQuickCompile/` (`-Ob`), `nativeCompile/` (`-O2`), and `nativeReleaseCompile/` (`-Os`). Owned reflection reachability metadata is generated and audited by `GenerateOwnedNativeMetadataTask`, `NativeReachabilityMetadataTest`, and `:claude-code-app:verifyNativeAgentMetadata`.

## Web UI Bundling & Scoped Tailwind

`:claude-code-app:buildWebui` runs `pnpm install && pnpm build` inside `webui/` (falling back to a plain notice page when `pnpm` is absent on `PATH`) and embeds `webui/dist` under `/webui/**`.

Tailwind v4 (`@tailwindcss/vite`) is strictly isolated to `webui/vendor/dsh-context/`: `vendor/dsh-context/styles/tailwind.css` sets `@tailwind utilities source(none)` and `@source "../client"` with no preflight, keeping app CSS Modules and `--dsw-*` design tokens untouched (enforced by `GuideOwnershipTest` and `staticAndVendorInvariants.test.ts`).

## Two-Level CLI Flag Verification

1. **L1 Parse Matrix (`gradle/cli-flag-matrix.json`)**: `ClaudeCodeCliFlagMatrixTest` runs in `./gradlew test` and verifies every root CLI option maps to its launch-request field delta.
2. **L2 Process Smoke (`gradle/cli-flag-smoke.json`)**: spawns packaged JAR and/or native binaries against a real socket and mock Anthropic server in an isolated temp workspace (`java.io.tmpdir/claude-code-flag-smoke`, override `-Dsmoke.root`) to catch reflection, resource, and init-order bugs:

```bash
./gradlew :claude-code-app:flagStartupSmoke
./gradlew :claude-code-app:flagStartupSmoke -PsmokeTargets=jar
./gradlew :claude-code-app:flagStartupSmoke -PsmokeRequireNative=true
```

## Gateway Port & Redacted Token Rules

- **Single-instance port `19845`**: `claude web` intentionally fails fast if port `19845` is busy rather than probing upward and creating orphan daemons. `CLAUDE_WEB_PORT` exists solely for automated test isolation.
- **Token redaction**: `claude web status` redacts the live launch token so terminal logs remain safe to paste; pass `claude web status --show-url` to print the full authenticated URL.
