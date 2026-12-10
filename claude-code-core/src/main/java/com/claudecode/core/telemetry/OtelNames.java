package com.claudecode.core.telemetry;

/**
 * Canonical OpenTelemetry metric, log-event, trace-span, scope, and attribute names
 * reverse-engineered from Claude Code 2.1.311 ({@code chunk-2369ydxq.js},
 * {@code chunk-k41j8zpt.js}, {@code chunk-krgydqj9.js}, {@code chunk-0hvvv4j9.js}).
 */
public final class OtelNames {

    private OtelNames() {}

    // ── Instrumentation scopes ───────────────────────────────────────────────

    public static final String SCOPE_METRICS = "com.anthropic.claude_code";
    public static final String SCOPE_EVENTS = "com.anthropic.claude_code.events";
    public static final String SCOPE_TRACING = "com.anthropic.claude_code.tracing";
    public static final String TRACING_SCOPE_VERSION = "1.0.0";

    public static final String DEFAULT_SERVICE_NAME = "claude-code";
    public static final String EVENT_BODY_PREFIX = "claude_code.";

    // ── All 8 standard 2.1.311 metrics ───────────────────────────────────────

    public static final String METRIC_SESSION_COUNT = "claude_code.session.count";
    public static final String METRIC_LINES_OF_CODE_COUNT = "claude_code.lines_of_code.count";
    public static final String METRIC_PULL_REQUEST_COUNT = "claude_code.pull_request.count";
    public static final String METRIC_COMMIT_COUNT = "claude_code.commit.count";
    public static final String METRIC_COST_USAGE = "claude_code.cost.usage";
    public static final String METRIC_TOKEN_USAGE = "claude_code.token.usage";
    public static final String METRIC_CODE_EDIT_TOOL_DECISION = "claude_code.code_edit_tool.decision";
    public static final String METRIC_ACTIVE_TIME_TOTAL = "claude_code.active_time.total";

    // ── Metric descriptions & units (verbatim 2.1.311) ───────────────────────

    public static final String DESC_SESSION_COUNT = "Count of CLI sessions started";
    public static final String DESC_LINES_OF_CODE_COUNT =
        "Count of lines of code modified, with the 'type' attribute indicating whether lines "
            + "were added or removed and the 'model' attribute indicating which model made the change";
    public static final String DESC_PULL_REQUEST_COUNT = "Number of pull requests created";
    public static final String DESC_COMMIT_COUNT = "Number of git commits created";
    public static final String DESC_COST_USAGE = "Cost of the Claude Code session";
    public static final String DESC_TOKEN_USAGE = "Number of tokens used";
    public static final String DESC_CODE_EDIT_TOOL_DECISION =
        "Count of code editing tool permission decisions (accept/reject) for Edit, Write, and NotebookEdit tools";
    public static final String DESC_ACTIVE_TIME_TOTAL = "Total active time in seconds";

    public static final String UNIT_USD = "USD";
    public static final String UNIT_TOKENS = "tokens";
    public static final String UNIT_SECONDS = "s";

    // ── Structured log event names (unprefixed; body is "claude_code." + name) ─

    public static final String EVENT_USER_PROMPT = "user_prompt";
    public static final String EVENT_API_REQUEST = "api_request";
    public static final String EVENT_API_ERROR = "api_error";
    public static final String EVENT_API_RETRIES_EXHAUSTED = "api_retries_exhausted";
    public static final String EVENT_API_REFUSAL = "api_refusal";
    public static final String EVENT_ASSISTANT_RESPONSE = "assistant_response";
    public static final String EVENT_API_REQUEST_BODY = "api_request_body";
    public static final String EVENT_API_RESPONSE_BODY = "api_response_body";
    public static final String EVENT_TOOL_DECISION = "tool_decision";
    public static final String EVENT_TOOL_RESULT = "tool_result";
    public static final String EVENT_HOOK_EXECUTION_START = "hook_execution_start";
    public static final String EVENT_HOOK_EXECUTION_COMPLETE = "hook_execution_complete";
    public static final String EVENT_HOOK_REGISTERED = "hook_registered";
    public static final String EVENT_COMPACTION = "compaction";
    public static final String EVENT_PERMISSION_MODE_CHANGED = "permission_mode_changed";
    public static final String EVENT_MCP_SERVER_CONNECTION = "mcp_server_connection";
    public static final String EVENT_SUBAGENT_COMPLETED = "subagent_completed";
    public static final String EVENT_SKILL_ACTIVATED = "skill_activated";
    public static final String EVENT_MANAGED_SETTINGS_RESOLVED = "managed_settings_resolved";
    public static final String EVENT_RETENTION_SWEEP = "retention_sweep";
    public static final String EVENT_SAFETY_EVENT = "safety_event";
    public static final String EVENT_PLUGIN_LOADED = "plugin_loaded";
    public static final String EVENT_PLUGIN_INSTALLED = "plugin_installed";
    public static final String EVENT_INTERNAL_ERROR = "internal_error";
    public static final String EVENT_AUTH = "auth";
    public static final String EVENT_AT_MENTION = "at_mention";
    public static final String EVENT_SYSTEM_PROMPT = "system_prompt";
    public static final String EVENT_TOOL = "tool";

    // ── Trace span names ─────────────────────────────────────────────────────

    public static final String SPAN_INTERACTION = "claude_code.interaction";
    public static final String SPAN_LLM_REQUEST = "claude_code.llm_request";
    public static final String SPAN_TOOL = "claude_code.tool";
    public static final String SPAN_TOOL_BLOCKED_ON_USER = "claude_code.tool.blocked_on_user";
    public static final String SPAN_TOOL_EXECUTION = "claude_code.tool.execution";
    public static final String SPAN_HOOK = "claude_code.hook";
    public static final String SPAN_COMPACTION = "claude_code.compaction";
    public static final String SPAN_SUBAGENT_SPAWN = "claude_code.subagent.spawn";
    public static final String SPAN_BASH_SUBPROCESS = "claude_code.bash.subprocess";
    public static final String SPAN_MCP_RPC = "claude_code.mcp.rpc";
    public static final String SPAN_SAFETY_EVENT = "claude_code.safety_event";

    public static final String SPAN_EVENT_GEN_AI_REQUEST_ATTEMPT = "gen_ai.request.attempt";

    // ── Common & semantic attribute keys ─────────────────────────────────────

    public static final String ATTR_SERVICE_NAME = "service.name";
    public static final String ATTR_SERVICE_VERSION = "service.version";
    public static final String ATTR_OS_TYPE = "os.type";
    public static final String ATTR_OS_VERSION = "os.version";
    public static final String ATTR_HOST_ARCH = "host.arch";

    public static final String ATTR_USER_ID = "user.id";
    public static final String ATTR_SESSION_ID = "session.id";
    public static final String ATTR_APP_VERSION = "app.version";
    public static final String ATTR_APP_ENTRYPOINT = "app.entrypoint";
    public static final String ATTR_TERMINAL_TYPE = "terminal.type";
    public static final String ATTR_ORGANIZATION_ID = "organization.id";
    public static final String ATTR_USER_EMAIL = "user.email";
    public static final String ATTR_USER_ACCOUNT_UUID = "user.account_uuid";
    public static final String ATTR_PROMPT_ID = "prompt.id";
    public static final String ATTR_AGENT_ID = "agent_id";
    public static final String ATTR_PARENT_AGENT_ID = "parent_agent_id";
    public static final String ATTR_WORKSPACE_HOST_PATHS = "workspace.host_paths";

    public static final String ATTR_EVENT_NAME = "event.name";
    public static final String ATTR_EVENT_TIMESTAMP = "event.timestamp";
    public static final String ATTR_EVENT_SEQUENCE = "event.sequence";

    public static final String ATTR_VCS_REPO_URL_FULL = "vcs.repository.url.full";
    public static final String ATTR_VCS_REPO_NAME = "vcs.repository.name";
    public static final String ATTR_VCS_OWNER_NAME = "vcs.owner.name";
    public static final String ATTR_VCS_PROVIDER_NAME = "vcs.provider.name";
    public static final String ATTR_VCS_REF_HEAD_REVISION = "vcs.ref.head.revision";
    public static final String ATTR_VCS_REF_HEAD_NAME = "vcs.ref.head.name";
    public static final String ATTR_VCS_REF_HEAD_TYPE = "vcs.ref.head.type";

    public static final String ATTR_SPAN_TYPE = "span.type";
    public static final String ATTR_GEN_AI_SYSTEM = "gen_ai.system";
    public static final String ATTR_GEN_AI_PROVIDER_NAME = "gen_ai.provider.name";
    public static final String ATTR_GEN_AI_OPERATION_NAME = "gen_ai.operation.name";
    public static final String ATTR_GEN_AI_REQUEST_MODEL = "gen_ai.request.model";
    public static final String ATTR_GEN_AI_CONVERSATION_ID = "gen_ai.conversation.id";
    public static final String ATTR_GEN_AI_RESPONSE_ID = "gen_ai.response.id";
    public static final String ATTR_GEN_AI_RESPONSE_FINISH_REASONS = "gen_ai.response.finish_reasons";
    public static final String ATTR_GEN_AI_TOOL_NAME = "gen_ai.tool.name";
    public static final String ATTR_GEN_AI_TOOL_CALL_ID = "gen_ai.tool.call.id";

    public static final String REDACTED = "<REDACTED>";
}
