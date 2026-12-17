#!/usr/bin/env python3
"""Configure an isolated poco config directory against any standard LLM endpoint.

Applies dependency-injected LLM server coordinates (``base_url``, ``api_key``,
``model``, ``protocol``) and optional ``settings.json`` overlays (such as
``hooks`` or ``permissions``) into an isolated ``CLAUDE_CONFIG_DIR`` without
touching ``~/.claude`` and without coupling to any specific LLM server
implementation.

Usage::

    python3 .claude/skills/verify-poco/helpers/llm_config.py \\
      --config "$RUN/config" --workspace "$RUN/workspace" \\
      --base-url "$LLM_BASE_URL" --api-key "$LLM_API_KEY" \\
      --model "${LLM_MODEL:-claude-sonnet-4-5}" --protocol "${LLM_PROTOCOL:-anthropic}" \\
      --settings-file "$RUN/hooks-settings.json"
"""

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import shlex
import subprocess
from typing import Any


def resolve_java25_home() -> str | None:
    """Locate a JDK 25 home directory when JAVA_HOME is unset."""
    env_home = os.environ.get("JAVA_HOME")
    if env_home and (Path(env_home) / "bin" / "java").is_file():
        return env_home
    java_home_tool = Path("/usr/libexec/java_home")
    if java_home_tool.is_file():
        proc = subprocess.run(
            [str(java_home_tool), "-v", "25"],
            capture_output=True,
            text=True,
            check=False,
        )
        candidate = proc.stdout.strip()
        if proc.returncode == 0 and candidate and (Path(candidate) / "bin" / "java").is_file():
            return candidate
    return None


def deep_merge(base: dict[str, Any], overlay: dict[str, Any]) -> dict[str, Any]:
    merged = dict(base)
    for key, value in overlay.items():
        if isinstance(value, dict) and isinstance(merged.get(key), dict):
            merged[key] = deep_merge(merged[key], value)
        else:
            merged[key] = value
    return merged


def ensure_trust_config(config_dir: Path, workspace: Path) -> None:
    """Write or update .claude.json without clobbering existing settings.json or model.json."""
    config_dir.mkdir(parents=True, exist_ok=True)
    workspace.mkdir(parents=True, exist_ok=True)
    claude_json_path = config_dir / ".claude.json"
    existing: dict[str, Any] = {}
    if claude_json_path.is_file():
        try:
            existing = json.loads(claude_json_path.read_text(encoding="utf-8"))
        except json.JSONDecodeError:
            existing = {}

    projects = dict(existing.get("projects") or {})
    ws_key = str(workspace.resolve())
    ws_entry = dict(projects.get(ws_key) or {})
    ws_entry["hasTrustDialogAccepted"] = True
    projects[ws_key] = ws_entry

    global_config = {
        **existing,
        "theme": existing.get("theme", "dark"),
        "hasCompletedOnboarding": True,
        "primaryApiKey": existing.get("primaryApiKey", "sk-ant-api03-verify-placeholder-key"),
        "projects": projects,
    }
    claude_json_path.write_text(
        json.dumps(global_config, indent=2, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )
    settings_path = config_dir / "settings.json"
    if not settings_path.is_file():
        settings_path.write_text("{}\n", encoding="utf-8")


def apply_llm_and_settings(
    config_dir: Path,
    workspace: Path,
    llm: dict[str, Any] | None = None,
    settings_overlay: dict[str, Any] | None = None,
    extra_models: list[dict[str, Any]] | None = None,
) -> dict[str, str]:
    """Seed .claude.json, model.json, and settings.json for an injected LLM endpoint."""
    ensure_trust_config(config_dir, workspace)
    env_exports: dict[str, str] = {}

    settings_path = config_dir / "settings.json"
    current_settings: dict[str, Any] = {}
    if settings_path.is_file():
        try:
            current_settings = json.loads(settings_path.read_text(encoding="utf-8"))
        except json.JSONDecodeError:
            current_settings = {}

    if llm:
        base_url = str(llm["base_url"]).strip()
        api_key = str(llm.get("api_key") or "poco-verify-key").strip()
        model_name = str(llm.get("model") or "claude-sonnet-4-5").strip()
        protocol = str(llm.get("protocol") or "anthropic").strip()
        context_window = int(llm.get("context_window") or 262144)
        headers = dict(llm.get("headers") or {})

        model_entries: list[dict[str, Any]] = [
            {
                "modelName": model_name,
                "protocol": protocol,
                "baseUrl": base_url,
                "apiKey": api_key,
                "headers": headers,
                "contextWindow": context_window,
                "textOnly": bool(llm.get("text_only", False)),
            }
        ]
        for extra in extra_models or llm.get("extra_models") or []:
            if isinstance(extra, dict) and extra.get("modelName"):
                model_entries.append(extra)

        (config_dir / "model.json").write_text(
            json.dumps({"version": 1, "models": model_entries}, indent=2, ensure_ascii=False) + "\n",
            encoding="utf-8",
        )
        current_settings.setdefault("model", model_name)

        if protocol == "anthropic":
            env_exports["ANTHROPIC_BASE_URL"] = base_url
            env_exports["ANTHROPIC_API_KEY"] = api_key
        env_exports["ANTHROPIC_MODEL"] = model_name

    if settings_overlay:
        current_settings = deep_merge(current_settings, settings_overlay)

    settings_path.write_text(
        json.dumps(current_settings, indent=2, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )

    java_home = resolve_java25_home()
    if java_home:
        env_exports.setdefault("JAVA_HOME", java_home)
    return env_exports


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", required=True, type=Path,
                        help="isolated CLAUDE_CONFIG_DIR to populate")
    parser.add_argument("--workspace", required=True, type=Path,
                        help="scratch workspace directory to mark trusted")
    parser.add_argument("--base-url", default=os.environ.get("POCO_VERIFY_BASE_URL"),
                        help="injected LLM server base URL")
    parser.add_argument("--api-key", default=os.environ.get("POCO_VERIFY_API_KEY", "poco-verify-key"),
                        help="injected LLM server API key")
    parser.add_argument("--model", default=os.environ.get("POCO_VERIFY_MODEL", "claude-sonnet-4-5"),
                        help="model identifier to configure and select")
    parser.add_argument("--protocol", default=os.environ.get("POCO_VERIFY_PROTOCOL", "anthropic"),
                        choices=["anthropic", "chat", "responses", "gemini"],
                        help="wire protocol spoken by the injected LLM endpoint")
    parser.add_argument("--context-window", type=int, default=262144)
    parser.add_argument("--extra-model", action="append", default=[],
                        help="additional JSON object entry for model.json (repeatable)")
    parser.add_argument("--settings-json",
                        help="inline JSON object merged into settings.json")
    parser.add_argument("--settings-file", type=Path,
                        help="JSON file merged into settings.json")
    parser.add_argument("--shell-exports", action="store_true",
                        help="print POSIX shell export statements for eval")
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    llm: dict[str, Any] | None = None
    if args.base_url:
        llm = {
            "base_url": args.base_url,
            "api_key": args.api_key,
            "model": args.model,
            "protocol": args.protocol,
            "context_window": args.context_window,
        }

    overlay: dict[str, Any] = {}
    if args.settings_file:
        overlay = deep_merge(overlay, json.loads(args.settings_file.read_text(encoding="utf-8")))
    if args.settings_json:
        overlay = deep_merge(overlay, json.loads(args.settings_json))

    extra_models = [json.loads(raw) for raw in args.extra_model]
    exports = apply_llm_and_settings(
        config_dir=args.config,
        workspace=args.workspace,
        llm=llm,
        settings_overlay=overlay or None,
        extra_models=extra_models or None,
    )
    if args.shell_exports:
        for k, v in exports.items():
            print(f"export {k}={shlex.quote(v)}")
    else:
        print(f"READY_CONFIG {args.config}", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
