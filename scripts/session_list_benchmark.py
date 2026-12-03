#!/usr/bin/env python3
"""Benchmark GET /api/sessions latency against a running `poco web` gateway.

Measures cold/warm HTTP latency (min, p50, p95, p99, max), payload size, and
project/session counts, and optionally enforces a p95 latency budget for
performance regression baselines.

Usage:
    python3 scripts/session_list_benchmark.py --runs 20 --budget-p95-ms 50
"""

from __future__ import annotations

import argparse
import json
import os
import statistics
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path


def discover_gateway() -> tuple[str, str]:
    """Read port and bearer token from $CLAUDE_CONFIG_DIR/web-gateway.json or web-gateway.log."""
    config_dir = Path(os.environ.get("CLAUDE_CONFIG_DIR") or (Path.home() / ".claude"))
    gw_json = config_dir / "web-gateway.json"
    port = 19845
    token = ""
    if gw_json.is_file():
        try:
            data = json.loads(gw_json.read_text(encoding="utf-8"))
            if data.get("port"):
                port = int(data["port"])
            if data.get("token"):
                token = str(data["token"])
        except Exception:
            pass
    if not token:
        log_file = config_dir / "web-gateway.log"
        if log_file.is_file():
            for line in reversed(log_file.read_text(encoding="utf-8", errors="ignore").splitlines()):
                if "?token=" in line:
                    token = line.split("?token=", 1)[1].strip()
                    break
    return f"http://127.0.0.1:{port}", token


def percentile(values: list[float], pct: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    idx = min(len(ordered) - 1, max(0, int(round((pct / 100.0) * (len(ordered) - 1)))))
    return ordered[idx]


def main() -> int:
    parser = argparse.ArgumentParser(description="Benchmark GET /api/sessions latency baseline")
    parser.add_argument("--base-url", default="", help="Gateway base URL (default: auto-discover)")
    parser.add_argument("--token", default="", help="Gateway bearer token (default: auto-discover)")
    parser.add_argument("--per-project", type=int, default=5, help="per_project query param")
    parser.add_argument("--warmup", type=int, default=2, help="Warmup requests before timing")
    parser.add_argument("--runs", type=int, default=20, help="Timed requests")
    parser.add_argument("--budget-p95-ms", type=float, default=50.0,
                        help="Fail with exit code 1 if warm p95 exceeds this budget (ms); <=0 disables")
    args = parser.parse_args()

    auto_url, auto_token = discover_gateway()
    base_url = (args.base_url or auto_url).rstrip("/")
    token = args.token or auto_token
    if not token:
        print("Error: could not discover gateway token; pass --token explicitly.", file=sys.stderr)
        return 2

    url = f"{base_url}/api/sessions?per_project={args.per_project}"
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def call_once() -> tuple[float, int, dict]:
        req = urllib.request.Request(url, headers={"Authorization": f"Bearer {token}"})
        t0 = time.perf_counter()
        with opener.open(req, timeout=15) as resp:
            raw = resp.read()
        elapsed_ms = (time.perf_counter() - t0) * 1000.0
        return elapsed_ms, len(raw), json.loads(raw)

    try:
        warmup_times = []
        last_body: dict = {}
        last_size = 0
        for _ in range(args.warmup):
            ms, sz, body = call_once()
            warmup_times.append(ms)
            last_body, last_size = body, sz

        samples: list[float] = []
        for _ in range(args.runs):
            ms, sz, body = call_once()
            samples.append(ms)
            last_body, last_size = body, sz
    except urllib.error.URLError as exc:
        print(f"Error: failed to reach {url}: {exc}", file=sys.stderr)
        return 2

    projects = last_body.get("projects", [])
    total_sessions = sum(p.get("session_count", 0) for p in projects)
    returned_rows = sum(len(p.get("sessions", [])) for p in projects)

    p50 = statistics.median(samples)
    p95 = percentile(samples, 95)
    p99 = percentile(samples, 99)

    report = {
        "url": url,
        "projects": len(projects),
        "total_sessions": total_sessions,
        "returned_rows": returned_rows,
        "payload_bytes": last_size,
        "warmup_ms": [round(x, 2) for x in warmup_times],
        "runs": args.runs,
        "min_ms": round(min(samples), 2),
        "p50_ms": round(p50, 2),
        "p95_ms": round(p95, 2),
        "p99_ms": round(p99, 2),
        "max_ms": round(max(samples), 2),
        "budget_p95_ms": args.budget_p95_ms,
        "passed": args.budget_p95_ms <= 0 or p95 <= args.budget_p95_ms,
    }
    print(json.dumps(report, indent=2))
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
