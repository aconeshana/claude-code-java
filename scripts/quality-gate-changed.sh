#!/usr/bin/env bash
# Fast incremental Gradle quality gate for changed modules.
# Runs verifyDependencyConvergence, rewriteDryRun, pmdStrictMain, pmdStrictTest, and javadoc
# only for touched claude-code-* modules (~20-40s instead of ~5m full-repo preCommitQuality),
# escalating to full preCommitQuality only when root build/PMD/recipe configuration changes.
set -euo pipefail

if [[ "${SKIP_QUALITY_GATE:-0}" == "1" ]]; then
  echo "quality-gate: skipped (SKIP_QUALITY_GATE=1)"
  exit 0
fi

repo_root="$(git rev-parse --show-toplevel)"
cd "$repo_root"

mode="${1:---staged}"
shift || true

changed_files=()
case "$mode" in
  --staged)
    while IFS= read -r f; do
      [[ -n "$f" ]] && changed_files+=("$f")
    done < <(git diff --cached --name-only --diff-filter=ACMR)
    ;;
  --push)
    range=""
    if git rev-parse --abbrev-ref --symbolic-full-name '@{u}' >/dev/null 2>&1; then
      range='@{u}..HEAD'
    elif git rev-parse --verify origin/main >/dev/null 2>&1; then
      range='origin/main..HEAD'
    elif git rev-parse --verify HEAD~1 >/dev/null 2>&1; then
      range='HEAD~1..HEAD'
    fi
    if [[ -n "$range" ]]; then
      while IFS= read -r f; do
        [[ -n "$f" ]] && changed_files+=("$f")
      done < <(git diff --name-only --diff-filter=ACMR "$range")
    fi
    ;;
  --files)
    for f in "$@"; do
      [[ -n "$f" ]] && changed_files+=("$f")
    done
    ;;
  *)
    echo "Usage: $0 [--staged | --push | --files <path>...]" >&2
    exit 2
    ;;
esac

if [[ ${#changed_files[@]} -eq 0 ]]; then
  exit 0
fi

full_gate=0
modules=()

add_module() {
  local mod="$1"
  local existing
  for existing in "${modules[@]:-}"; do
    [[ "$existing" == "$mod" ]] && return 0
  done
  modules+=("$mod")
}

for f in "${changed_files[@]}"; do
  case "$f" in
    build.gradle.kts|settings.gradle.kts|gradle.properties|gradle/libs.versions.toml|config/pmd/*|build-recipes/*|buildSrc/*)
      full_gate=1
      ;;
    claude-code-*/*.java|claude-code-*/build.gradle.kts)
      mod="${f%%/*}"
      add_module "$mod"
      ;;
  esac
done

if [[ "$full_gate" -eq 1 ]]; then
  echo "quality-gate: root build/PMD/recipe config changed -> running fastQualityGate (parallel) + :rewriteDryRun"
  ./gradlew fastQualityGate
  exec ./gradlew --no-configuration-cache --no-parallel :rewriteDryRun
fi

if [[ ${#modules[@]} -eq 0 ]]; then
  exit 0
fi

fast_tasks=()
rewrite_tasks=()
for mod in "${modules[@]}"; do
  fast_tasks+=(
    ":${mod}:verifyDependencyConvergence"
    ":${mod}:pmdStrictMain"
    ":${mod}:pmdStrictTest"
    ":${mod}:javadoc"
  )
  rewrite_tasks+=(":${mod}:rewriteDryRun")
done

echo "quality-gate: checking touched module(s): ${modules[*]}"
./gradlew "${fast_tasks[@]}"
exec ./gradlew --no-configuration-cache --no-parallel "${rewrite_tasks[@]}"
