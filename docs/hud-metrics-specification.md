# HUD metrics normative specification

This document defines the metric semantics, persistence contracts, and status-line projection rules used by product code and tests.

## 1. Counts and lifecycle

- `SessionMetricsTracker` (one per `DefaultQuerySession`) is the sole event fold for HUD and status-line rendering.
- A step is counted on `step/end` (completed, failed, cancelled, and max-token steps all count); provider retries inside an entered step do not create a new `step/start`.
- Turns are distinct turn numbers with at least one closed step. Counts are folded from the durable event log and unaffected by paging or compaction.

## 2. Timing boundaries

- `llmMs` sums `step/start → assistant/message` for steps that assembled an assistant message (including in-step retry waits; cancelled steps without a message contribute zero).
- `toolMs` sums every matched `tool/call → tool/result` pair by call ID; unresolved calls are discarded at `turn/end`.
- First token is the first non-empty text, reasoning, or tool-argument delta, or a tool-call frame carrying a name (heartbeats/empty frames excluded).
- `ttftMs` sums `step/start → first token` across `ttftSteps`; `TTFT avg = ttftMs / ttftSteps`.
- `decodeMs` sums `first token → assistant/message` only when the step carries output-token usage; `tok/s = decodeTokens / (decodeMs / 1000)`. Negative elapsed values clamp to zero.

## 3. Token accounting

Usage within a step is cumulative and last-sample-wins (never summed across stream deltas). Disjoint buckets satisfy:

```text
billed input = uncached input + cache read + cache write
cache hit    = cache read / billed input
```

When a provider includes cached tokens in its input count, normalization sets `uncached = max(0, provider input - cached)`.

## 4. Display & status-line JSON projection

- Line order: `Context | turns/steps | LLM/Tool | TTFT/tok/s | Cache hit | Input/Output` (empty groups omitted; CJK/ANSI display-column truncation preserves left prefix and appends `…`).
- Duration `< 1m` rounds to `0.1s`; `>= 1m` formats as `XmYs`. `tok/s` uses `0.1` below `10` and integer from `10` upward. Token counts use compact `K`/`M` notation.
- Cache hit rounds half-up to integer, increasing decimal precision only to prevent a non-100% ratio from rounding to `100`.
- Custom status-line JSON includes `session_metrics` (`coverage:"complete"`, raw totals, disjoint usage buckets, `billed_input_tokens`, `ttft_average_ms`, `tokens_per_second`, `cache_hit_percent`) only when coverage is complete; incomplete metrics omit the object.

## 5. Persistence, resume, and fork compatibility

- `TranscriptRecorder` writes `type:"java-session-metrics"` (`schemaVersion: 1`, strictly increasing `seq`) without `uuid`/`parentUuid`, keeping metric rows out of message parent chains (`CLAUDE_CODE_SESSION_METRICS_SIDECAR=1` relocates writes to `<sessionId>.metrics.jsonl`).
- `SessionStorage` validates schema, session ID, and sequence continuity on replay; missing coverage marks the snapshot incomplete.
- Open steps found on resume close with synthetic `step/end` and `turn/end` events; unmatched tools contribute zero tool time. Forking retains only turns whose `turnId` belongs to kept message UUIDs and resequences from zero.
