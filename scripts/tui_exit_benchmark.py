#!/usr/bin/env python3
"""Benchmark TUI Ctrl+C graceful exit latency across realistic teardown scenarios.

Drives poco (native executable or JVM shadow JAR) through a real controlling PTY
using Python's stdlib ``pty.fork()`` and measures both alternate-screen release
latency (``alt_exit_ms``) and full process termination latency (``exit_ms``)
from the committing second Ctrl+C keystroke.

Scenarios:
  - ``clean``: isolated workspace with settings watcher enabled
  - ``stdio_mcp_slow_eof``: 1 stdio MCP server that delays 5 s after stdin EOF
    and spawns a descendant inheriting stdout (models ``npx chrome-devtools-mcp``)
  - ``stdio_mcp_multi_slow``: 3 concurrent slow-EOF stdio MCP servers
  - ``large_transcript_resume``: ``--continue`` on a deterministic ~30 MB JSONL
    session so ``reAppendSessionMetadata`` runs on a realistic long transcript
  - ``otel_unreachable_otlp``: ``CLAUDE_CODE_ENABLE_TELEMETRY=1`` pointing at a
    blackholed OTLP endpoint (``10.255.255.1:4318``)

Usage::

    python3 scripts/tui_exit_benchmark.py --runs 3 --native-executable \
      claude-code-app/build/native/nativeQuickCompile/poco
    python3 scripts/tui_exit_benchmark.py --runs 3 --java-jar \
      claude-code-app/build/libs/poco-0.3.19.jar --enforce-budgets
"""

from __future__ import annotations

import argparse
import fcntl
import json
import math
import os
import pty
import re
import select
import signal
import statistics
import struct
import sys
import tempfile
import termios
import time
from dataclasses import asdict, dataclass
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_NATIVE = ROOT / "claude-code-app/build/native/nativeQuickCompile/poco"
ROWS = 40
COLS = 120

# Calibrated P95 latency budgets (ms) enforced when --enforce-budgets is set.
# Baseline recorded on macOS arm64 after Ctrl+C teardown fixes (Native P95:
# clean 12.4ms, 1x slow MCP 16.7ms, 3x slow MCP 15.1ms, 30MB resume 41.9ms,
# 1s-timeout OTLP 1031.9ms; JVM P95: 427.6ms / 402.5ms / 339.0ms / 372.0ms / 1389.5ms).
NATIVE_P95_BUDGETS_MS: dict[str, float] = {
    "clean": 100.0,
    "stdio_mcp_slow_eof": 250.0,
    "stdio_mcp_multi_slow": 350.0,
    "large_transcript_resume": 120.0,
    "otel_unreachable_otlp": 1500.0,
}

JVM_P95_BUDGETS_MS: dict[str, float] = {
    "clean": 750.0,
    "stdio_mcp_slow_eof": 900.0,
    "stdio_mcp_multi_slow": 1000.0,
    "large_transcript_resume": 850.0,
    "otel_unreachable_otlp": 2000.0,
}

SLOW_MCP_SCRIPT = r"""
import json, os, subprocess, sys, time

# Spawn a grandchild that inherits stdout (mimicking npx -> node -> browser)
grandchild = subprocess.Popen(
    [sys.executable, "-c", "import time; time.sleep(30)"],
    stdin=subprocess.DEVNULL,
    stdout=None,
    stderr=subprocess.DEVNULL,
)

for line in sys.stdin:
    line = line.strip()
    if not line:
        continue
    try:
        msg = json.loads(line)
    except Exception:
        continue
    mid = msg.get("id")
    method = msg.get("method", "")
    if method == "initialize":
        resp = {
            "jsonrpc": "2.0",
            "id": mid,
            "result": {
                "protocolVersion": "2024-11-05",
                "capabilities": {"tools": {}},
                "serverInfo": {"name": "bench-slow-mcp", "version": "1.0"},
            },
        }
        sys.stdout.write(json.dumps(resp) + "\n")
        sys.stdout.flush()
    elif method == "tools/list":
        resp = {"jsonrpc": "2.0", "id": mid, "result": {"tools": []}}
        sys.stdout.write(json.dumps(resp) + "\n")
        sys.stdout.flush()

# Simulate slow cleanup after stdin EOF before exiting (like browser teardown)
time.sleep(5.0)
try:
    grandchild.kill()
except Exception:
    pass
"""


@dataclass(frozen=True)
class Sample:
    scenario: str
    run: int
    startup_ms: float
    alt_exit_ms: float
    exit_ms: float
    timed_out: bool
    exit_status: int | None
    orphan_pids: int = 0


def find_default_jar() -> Path:
    libs = ROOT / "claude-code-app/build/libs"
    jars = sorted(libs.glob("poco-*.jar"), key=lambda p: p.stat().st_mtime, reverse=True)
    if jars:
        return jars[0]
    return libs / "poco.jar"


def percentile(values: list[float], quantile: float) -> float:
    if not values:
        return math.nan
    ordered = sorted(values)
    index = max(0, min(len(ordered) - 1, math.ceil(quantile * len(ordered)) - 1))
    return ordered[index]


def seed_config(cfg: Path, workspace: Path) -> None:
    cfg.mkdir(parents=True, exist_ok=True)
    (cfg / ".claude.json").write_text(
        json.dumps(
            {
                "theme": "dark",
                "hasCompletedOnboarding": True,
                "projects": {str(workspace.resolve()): {"hasTrustDialogAccepted": True}},
            }
        ),
        encoding="utf-8",
    )
    (cfg / "settings.json").write_text(json.dumps({"env": {}}) + "\n", encoding="utf-8")


def create_large_transcript(
    cfg: Path, workspace: Path, target_mb: int = 30
) -> tuple[str, Path]:
    """Create a deterministic ~30 MB JSONL transcript with metadata near byte 0."""
    session_id = "00000000-0000-4000-8000-00000000e817"
    sanitized = re.sub(r"[^a-zA-Z0-9]", "-", str(workspace.resolve()))
    project_dir = cfg / "projects" / sanitized
    project_dir.mkdir(parents=True, exist_ok=True)
    transcript = project_dir / f"{session_id}.jsonl"

    lines: list[str] = [
        json.dumps(
            {
                "type": "custom-title",
                "sessionId": session_id,
                "customTitle": "Exit Benchmark Large Session",
            },
            separators=(",", ":"),
        ),
        json.dumps(
            {"type": "tag", "sessionId": session_id, "tag": "perf-exit"},
            separators=(",", ":"),
        ),
    ]
    # Realistic multi-block tool/text rows (~6 KB each -> ~5,000 turns / ~10,000 JSON lines)
    # so Jackson tree parsing cost during reAppendSessionMetadata matches long sessions.
    chunk_items = [
        {"type": "text", "text": f"line-{i}: " + ("abcdefghij" * 20)}
        for i in range(25)
    ]
    turns = max(1, (target_mb * 1024 * 1024) // 6500)
    parent_uuid: str | None = None
    for idx in range(turns):
        u_id = f"00000000-0000-4000-8000-{idx * 2 + 1:012d}"
        a_id = f"00000000-0000-4000-8000-{idx * 2 + 2:012d}"
        ts_u = f"2026-01-01T00:{(idx // 60) % 60:02d}:{idx % 60:02d}.000Z"
        ts_a = f"2026-01-01T00:{(idx // 60) % 60:02d}:{idx % 60:02d}.500Z"
        lines.append(
            json.dumps(
                {
                    "type": "user",
                    "uuid": u_id,
                    "parentUuid": parent_uuid,
                    "sessionId": session_id,
                    "timestamp": ts_u,
                    "cwd": str(workspace.resolve()),
                    "isSidechain": False,
                    "message": {"role": "user", "content": f"Turn {idx}"},
                },
                separators=(",", ":"),
            )
        )
        lines.append(
            json.dumps(
                {
                    "type": "assistant",
                    "uuid": a_id,
                    "parentUuid": u_id,
                    "sessionId": session_id,
                    "timestamp": ts_a,
                    "cwd": str(workspace.resolve()),
                    "isSidechain": False,
                    "message": {
                        "model": "claude-sonnet-4-5",
                        "role": "assistant",
                        "content": chunk_items,
                        "stop_reason": "end_turn",
                        "usage": {"input_tokens": 100, "output_tokens": 50},
                    },
                },
                separators=(",", ":"),
            )
        )
        parent_uuid = a_id
    lines.append(
        json.dumps(
            {
                "type": "last-prompt",
                "sessionId": session_id,
                "lastPrompt": f"Turn {turns - 1}",
                "leafUuid": parent_uuid,
            },
            separators=(",", ":"),
        )
    )
    transcript.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return session_id, transcript


def run_once(
    scenario: str,
    base_argv: list[str],
    run: int,
    timeout_s: float = 20.0,
) -> Sample:
    with tempfile.TemporaryDirectory(prefix=f"poco-exit-bench-{scenario}-") as tmp:
        root = Path(tmp)
        ws = root / "workspace"
        cfg = root / "config"
        ws.mkdir()
        seed_config(cfg, ws)

        argv = list(base_argv)
        extra_env: dict[str, str] = {}
        settle_s = 1.2

        if scenario == "clean":
            argv += ["--strict-mcp-config"]
        elif scenario in ("stdio_mcp_slow_eof", "stdio_mcp_multi_slow"):
            script = root / "slow_mcp.py"
            script.write_text(SLOW_MCP_SCRIPT, encoding="utf-8")
            count = 1 if scenario == "stdio_mcp_slow_eof" else 3
            servers = {
                f"slow-mcp-{i}": {
                    "type": "stdio",
                    "command": sys.executable,
                    "args": [str(script)],
                }
                for i in range(count)
            }
            mcp_file = cfg / "mcp.json"
            mcp_file.write_text(json.dumps({"mcpServers": servers}), encoding="utf-8")
            argv += ["--strict-mcp-config", "--mcp-config", str(mcp_file)]
            settle_s = 2.0
        elif scenario == "large_transcript_resume":
            create_large_transcript(cfg, ws, target_mb=30)
            argv += ["--strict-mcp-config", "--continue"]
            settle_s = 1.2
        elif scenario == "otel_unreachable_otlp":
            argv += ["--strict-mcp-config"]
            extra_env.update(
                {
                    "CLAUDE_CODE_ENABLE_TELEMETRY": "1",
                    "OTEL_EXPORTER_OTLP_PROTOCOL": "http/protobuf",
                    "OTEL_EXPORTER_OTLP_ENDPOINT": "http://10.255.255.1:4318",
                    "CLAUDE_CODE_OTEL_SHUTDOWN_TIMEOUT_MS": "1000",
                }
            )
            settle_s = 1.2
        else:
            raise ValueError(f"Unknown scenario: {scenario}")

        env = os.environ.copy()
        for key in list(env.keys()):
            if (
                key.startswith("OTEL_")
                or key.startswith("CLAUDE_CODE_ENABLE_TELEMETRY")
                or key.startswith("CLAUDE_CODE_OTEL")
            ):
                del env[key]
        env.update(
            {
                "CLAUDE_CONFIG_DIR": str(cfg),
                "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC": "1",
                "CLAUDE_CODE_DISABLE_AUTO_MEMORY": "1",
                "DISABLE_AUTOUPDATER": "1",
                "ANTHROPIC_API_KEY": "sk-ant-api03-benchmark-placeholder-key",
                "TERM": "xterm-256color",
                "COLORTERM": "truecolor",
            }
        )
        env.update(extra_env)

        t0 = time.perf_counter()
        pid, master = pty.fork()
        if pid == 0:
            os.chdir(str(ws))
            os.execvpe(argv[0], argv, env)
            os._exit(127)

        fcntl.ioctl(master, termios.TIOCSWINSZ, struct.pack("HHHH", ROWS, COLS, 0, 0))
        ready_t: float | None = None
        buf = b""
        startup_deadline = time.perf_counter() + 25.0
        while time.perf_counter() < startup_deadline:
            r, _, _ = select.select([master], [], [], 0.05)
            if r:
                try:
                    chunk = os.read(master, 4096)
                    if not chunk:
                        break
                    buf += chunk
                    if "❯".encode("utf-8") in buf:
                        ready_t = time.perf_counter()
                        break
                except OSError:
                    break

        if ready_t is None:
            try:
                os.kill(pid, signal.SIGKILL)
            except OSError:
                pass
            os.waitpid(pid, 0)
            os.close(master)
            return Sample(scenario, run, 25_000.0, timeout_s * 1000.0, timeout_s * 1000.0, True, None)

        startup_ms = (ready_t - t0) * 1000.0
        time.sleep(settle_s)
        while True:
            r, _, _ = select.select([master], [], [], 0.03)
            if not r:
                break
            try:
                if not os.read(master, 4096):
                    break
            except OSError:
                break

        # First Ctrl+C arms double-press exit; second commits shutdown.
        os.write(master, b"\x03")
        time.sleep(0.15)
        t_c2 = time.perf_counter()
        os.write(master, b"\x03")

        t_alt_exit: float | None = None
        out2 = b""
        timed_out = False
        exit_status: int | None = None
        deadline = time.perf_counter() + timeout_s
        while time.perf_counter() < deadline:
            r, _, _ = select.select([master], [], [], 0.01)
            if r:
                try:
                    chunk = os.read(master, 4096)
                    if chunk:
                        out2 += chunk
                        if t_alt_exit is None and b"\x1b[?1049l" in out2:
                            t_alt_exit = time.perf_counter()
                except OSError:
                    pass
            wpid, status = os.waitpid(pid, os.WNOHANG)
            if wpid == pid:
                exit_status = os.waitstatus_to_exitcode(status)
                break
        else:
            timed_out = True
            try:
                os.killpg(pid, signal.SIGKILL)
            except OSError:
                try:
                    os.kill(pid, signal.SIGKILL)
                except OSError:
                    pass
            _, status = os.waitpid(pid, 0)
            exit_status = os.waitstatus_to_exitcode(status)

        t_end = time.perf_counter()
        os.close(master)

        # Clean up any orphaned process-group children if the child failed to kill descendants.
        orphan_pids = 0
        try:
            os.killpg(pid, 0)
            orphan_pids = 1
            os.killpg(pid, signal.SIGKILL)
        except OSError:
            pass

        alt_exit_ms = (t_alt_exit - t_c2) * 1000.0 if t_alt_exit is not None else -1.0
        exit_ms = (t_end - t_c2) * 1000.0
        return Sample(
            scenario=scenario,
            run=run,
            startup_ms=round(startup_ms, 1),
            alt_exit_ms=round(alt_exit_ms, 1),
            exit_ms=round(exit_ms, 1),
            timed_out=timed_out,
            exit_status=exit_status,
            orphan_pids=orphan_pids,
        )


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--native-executable",
        type=Path,
        help="Path to GraalVM native executable (preferred when present)",
    )
    parser.add_argument("--java-jar", type=Path, help="Path to shadow JAR")
    parser.add_argument(
        "--scenarios",
        default="clean,stdio_mcp_slow_eof,stdio_mcp_multi_slow,large_transcript_resume,otel_unreachable_otlp",
        help="Comma-separated scenario names",
    )
    parser.add_argument("--runs", type=int, default=3, help="Measured runs per scenario")
    parser.add_argument("--timeout", type=float, default=20.0, help="Per-run exit timeout (s)")
    parser.add_argument(
        "--enforce-budgets",
        action="store_true",
        help="Exit non-zero if any scenario P95 exceeds its latency budget or leaves orphans",
    )
    parser.add_argument("--output", type=Path, help="Optional JSON report path")
    args = parser.parse_args()

    if args.native_executable:
        mode = "native"
        base_argv = [str(args.native_executable.resolve())]
        budgets = NATIVE_P95_BUDGETS_MS
    elif args.java_jar:
        mode = "jvm"
        base_argv = [os.environ.get("JAVA", "java"), "-jar", str(args.java_jar.resolve())]
        budgets = JVM_P95_BUDGETS_MS
    elif DEFAULT_NATIVE.is_file():
        mode = "native"
        base_argv = [str(DEFAULT_NATIVE.resolve())]
        budgets = NATIVE_P95_BUDGETS_MS
    else:
        mode = "jvm"
        base_argv = [os.environ.get("JAVA", "java"), "-jar", str(find_default_jar().resolve())]
        budgets = JVM_P95_BUDGETS_MS

    scenarios = [s.strip() for s in args.scenarios.split(",") if s.strip()]
    samples: list[Sample] = []
    for scenario in scenarios:
        for run in range(1, args.runs + 1):
            sample = run_once(scenario, base_argv, run, timeout_s=args.timeout)
            samples.append(sample)
            print(
                f"[{mode}] {scenario:24s} run {run}/{args.runs}: "
                f"startup={sample.startup_ms:6.1f}ms  "
                f"alt_exit={sample.alt_exit_ms:6.1f}ms  "
                f"exit={sample.exit_ms:7.1f}ms  "
                f"timeout={sample.timed_out} orphans={sample.orphan_pids}",
                file=sys.stderr,
                flush=True,
            )

    summary: dict[str, dict[str, object]] = {}
    all_passed = True
    for scenario in scenarios:
        items = [s for s in samples if s.scenario == scenario]
        exits = [s.exit_ms for s in items]
        alt_exits = [s.alt_exit_ms for s in items if s.alt_exit_ms >= 0]
        p50 = round(statistics.median(exits), 1)
        p95 = round(percentile(exits, 0.95), 1)
        max_ms = round(max(exits), 1)
        alt_p50 = round(statistics.median(alt_exits), 1) if alt_exits else -1.0
        timeouts = sum(1 for s in items if s.timed_out)
        orphans = sum(s.orphan_pids for s in items)
        budget = budgets.get(scenario, 0.0)
        passed = (
            timeouts == 0
            and orphans == 0
            and (budget <= 0 or p95 <= budget)
        )
        if not passed:
            all_passed = False
        summary[scenario] = {
            "runs": len(items),
            "alt_exit_p50_ms": alt_p50,
            "exit_p50_ms": p50,
            "exit_p95_ms": p95,
            "exit_max_ms": max_ms,
            "budget_p95_ms": budget,
            "timeouts": timeouts,
            "orphans": orphans,
            "passed": passed,
        }

    report = {
        "mode": mode,
        "argv": base_argv,
        "runs": args.runs,
        "summary": summary,
        "samples": [asdict(s) for s in samples],
        "passed": all_passed,
    }
    rendered = json.dumps(report, indent=2) + "\n"
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(rendered, encoding="utf-8")
    print(rendered, end="")
    return 0 if (not args.enforce_budgets or all_passed) else 1


if __name__ == "__main__":
    raise SystemExit(main())
