#!/usr/bin/env python3
"""Loopback Anthropic Messages server for verification runs.

Serves ``/v1/messages`` with either a streamed text turn or one scripted
tool_use turn, and records every request body so a proof can show what the
app actually sent. Every other path returns ``{}``.

The default script is two turns:

1. If ``--tool-name`` is set, answer the first Messages request with a
   ``tool_use`` block for that tool, then answer the request carrying its
   ``tool_result`` with ``--done-text``.
2. Without ``--tool-name``, answer every request with ``--text``.

Usage::

    python3 fake_model.py --port 0 --requests-dir /tmp/run/requests \\
      --tool-name Bash --tool-input '{"command":"echo PROBE"}'
    # prints: READY http://127.0.0.1:<port>

Derived from claude-code-wire-tests' fake_anthropic_skill_server.py and
scripts/pty_high_frequency_e2e.py; this copy is self-contained so the public
repository never depends on the gitignored wire-tests checkout.
"""

from __future__ import annotations

import argparse
import json
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit


def sse(name: str, data: dict[str, object]) -> bytes:
    return f"event: {name}\ndata: {json.dumps(data, separators=(',', ':'))}\n\n".encode()


def message_start(message_id: str) -> dict[str, object]:
    return {
        "type": "message_start",
        "message": {
            "id": message_id,
            "type": "message",
            "role": "assistant",
            "model": "claude-sonnet-5",
            "content": [],
            "stop_reason": None,
            "stop_sequence": None,
            "usage": {"input_tokens": 1, "output_tokens": 1},
        },
    }


def text_turn(text: str, message_id: str) -> bytes:
    return b"".join(
        [
            sse("message_start", message_start(message_id)),
            sse("content_block_start", {
                "type": "content_block_start",
                "index": 0,
                "content_block": {"type": "text", "text": ""},
            }),
            sse("content_block_delta", {
                "type": "content_block_delta",
                "index": 0,
                "delta": {"type": "text_delta", "text": text},
            }),
            sse("content_block_stop", {"type": "content_block_stop", "index": 0}),
            sse("message_delta", {
                "type": "message_delta",
                "delta": {"stop_reason": "end_turn", "stop_sequence": None},
                "usage": {"output_tokens": 1},
            }),
            sse("message_stop", {"type": "message_stop"}),
        ]
    )


def tool_turn(
    tool_name: str,
    tool_input: dict[str, object],
    tool_use_id: str,
    message_id: str,
) -> bytes:
    encoded = json.dumps(tool_input, separators=(",", ":"))
    return b"".join(
        [
            sse("message_start", message_start(message_id)),
            sse("content_block_start", {
                "type": "content_block_start",
                "index": 0,
                "content_block": {"type": "tool_use", "id": tool_use_id,
                                  "name": tool_name, "input": {}},
            }),
            sse("content_block_delta", {
                "type": "content_block_delta",
                "index": 0,
                "delta": {"type": "input_json_delta", "partial_json": encoded},
            }),
            sse("content_block_stop", {"type": "content_block_stop", "index": 0}),
            sse("message_delta", {
                "type": "message_delta",
                "delta": {"stop_reason": "tool_use", "stop_sequence": None},
                "usage": {"output_tokens": 1},
            }),
            sse("message_stop", {"type": "message_stop"}),
        ]
    )


def equals_response(text: str, message_id: str) -> bytes:
    return json.dumps({
        "id": message_id,
        "type": "message",
        "role": "assistant",
        "model": "claude-sonnet-5",
        "content": [{"type": "text", "text": text}],
        "stop_reason": "end_turn",
        "stop_sequence": None,
        "usage": {"input_tokens": 1, "output_tokens": 1},
    }, separators=(",", ":")).encode()


def carries_tool_result(request: dict[str, object]) -> bool:
    messages = request.get("messages")
    if not isinstance(messages, list):
        return False
    for message in messages:
        if not isinstance(message, dict):
            continue
        content = message.get("content")
        if not isinstance(content, list):
            continue
        for block in content:
            if isinstance(block, dict) and block.get("type") == "tool_result":
                return True
    return False


class FakeModel:
    def __init__(self, options: argparse.Namespace) -> None:
        self.options = options
        self.requests: list[dict[str, object]] = []
        self.lock = threading.Lock()
        self.requests_dir = Path(options.requests_dir) if options.requests_dir else None
        if self.requests_dir is not None:
            self.requests_dir.mkdir(parents=True, exist_ok=True)

        owner = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, _format: str, *_args: object) -> None:
                return

            def do_GET(self) -> None:
                self.respond_json(404, b"{}")

            def do_POST(self) -> None:
                length = int(self.headers.get("content-length", "0"))
                raw = self.rfile.read(length)
                try:
                    body: object = json.loads(raw)
                except json.JSONDecodeError:
                    body = raw.decode("utf-8", errors="replace")
                if not isinstance(body, dict):
                    body = {"raw": body}
                with owner.lock:
                    owner.requests.append(body)
                    index = len(owner.requests)
                    owner.persist(index, body)
                if not urlsplit(self.path).path.endswith("/v1/messages"):
                    self.respond_json(200, b"{}")
                    return
                owner.answer(self, body, index)

            def respond_json(self, status: int, payload: bytes) -> None:
                self.send_response(status)
                self.send_header("content-type", "application/json")
                self.send_header("content-length", str(len(payload)))
                self.send_header("connection", "close")
                self.end_headers()
                self.wfile.write(payload)
                self.wfile.flush()
                self.close_connection = True

        self.server = ThreadingHTTPServer(("127.0.0.1", options.port), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)

    def persist(self, index: int, body: dict[str, object]) -> None:
        if self.requests_dir is None:
            return
        path = self.requests_dir / f"request-{index:02d}.json"
        path.write_text(json.dumps(body, indent=2, ensure_ascii=False) + "\n",
                        encoding="utf-8")

    def answer(self, handler: BaseHTTPRequestHandler, body: dict[str, object],
               index: int) -> None:
        options = self.options
        if options.delay_ms:
            time.sleep(options.delay_ms / 1000.0)
        message_id = f"{options.message_prefix}_{index:02d}"
        streaming = bool(body.get("stream", False))
        if options.tool_name and not carries_tool_result(body):
            payload = tool_turn(options.tool_name, options.tool_input, options.tool_use_id,
                                message_id)
        else:
            text = options.done_text if options.tool_name else options.text
            payload = text_turn(text, message_id) if streaming else equals_response(text, message_id)
        handler.send_response(200)
        handler.send_header("content-type", "text/event-stream")
        handler.send_header("cache-control", "no-cache")
        handler.send_header("connection", "close")
        handler.end_headers()
        try:
            handler.wfile.write(payload)
            handler.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            pass
        handler.close_connection = True

    @property
    def base_url(self) -> str:
        return f"http://127.0.0.1:{self.server.server_address[1]}"

    def serve(self) -> None:
        self.thread.start()
        print(f"READY {self.base_url}", flush=True)
        try:
            self.thread.join()
        except KeyboardInterrupt:
            pass
        finally:
            self.server.shutdown()
            self.server.server_close()


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=0,
                        help="0 picks a free loopback port")
    parser.add_argument("--requests-dir", type=Path,
                        help="persist each request body here as request-NN.json")
    parser.add_argument("--text", default="FAKE_MODEL_TURN_OK",
                        help="text answered when no tool turn is scripted")
    parser.add_argument("--done-text", default="FAKE_MODEL_TOOL_DONE",
                        help="text answered after the scripted tool_result")
    parser.add_argument("--tool-name",
                        help="answer the first turn with a tool_use for this tool")
    parser.add_argument("--tool-input", default="{}",
                        help="JSON object for the tool_use input")
    parser.add_argument("--tool-use-id", default="toolu_poco_probe")
    parser.add_argument("--message-prefix", default="msg_poco")
    parser.add_argument("--delay-ms", type=int, default=0)
    return parser.parse_args()


def main() -> int:
    options = parse_args()
    options.tool_input = json.loads(options.tool_input)
    FakeModel(options).serve()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
