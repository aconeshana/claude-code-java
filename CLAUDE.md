# Claude Code Java — Development Guide

A terminal and web-enabled coding agent implemented in Java 25. It supports Anthropic endpoints as
well as user-defined Anthropic-compatible, OpenAI-compatible (`chat` / `responses`), and Google
Gemini (`gemini`) model endpoints, with an in-process HTTP+SSE Web UI gateway and optional LAN
multi-protocol model relay.

## Quick Reference

| Task | Command |
|------|---------|
| Build / Test | `./gradlew build` / `./gradlew test` |
| Single module | `./gradlew :claude-code-core:build` |
| Package JAR | `./gradlew :claude-code-app:shadowJar` (`java -jar claude-code-app/build/libs/poco-*.jar`) |
| Native quick image | `./gradlew :claude-code-app:nativeQuickCompile` |
| Native reflection audit | `./gradlew :claude-code-app:verifyNativeAgentMetadata` |
| Commit-time quality gates | `./gradlew --no-configuration-cache --no-parallel preCommitQuality` |
| Formal proofs & conformance | `(cd formal && lake build) && FORMAL_REQUIRE_VERIFIER=true ./gradlew :claude-code-runtime:test --tests "*QueryLoopConformanceTest" :claude-code-api:test --tests "*ProtocolMatrixAndGrammarConformanceTest"` |
| WebUI typecheck / test / build | `pnpm --dir webui exec tsc -b && pnpm --dir webui test && pnpm --dir webui build` |
