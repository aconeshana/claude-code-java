package com.claudecode.core.engine;

import com.claudecode.core.config.EnvUtils;
import com.claudecode.core.message.FriendlyApiError;
import com.claudecode.core.model.ModelApiProtocol;
import com.claudecode.core.model.ModelNames;
import com.claudecode.core.process.SubprocessEnvironment;
import java.net.IDN;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/**
 * Shared model/endpoint capability gate for native server-side {@code WebSearch}.
 *
 * <p>Mirrors {@link ToolSearchGate}'s static resolver design so {@code core}, {@code tools},
 * {@code runtime}, and {@code cli} share one source of truth without circular dependencies.
 * Subscription reverse proxies with custom {@code baseUrl} values stay enabled by default for
 * Anthropic, OpenAI Responses, and Google Gemini protocols; endpoints that reject server-side web
 * search at runtime are recorded via {@link #markUnsupported(String, String)} so subsequent turns
 * automatically hide {@code WebSearch}.
 */
public final class WebSearchGate {

    private static final Set<String> NON_SEARCH_ANTHROPIC_SHIM_HOSTS = Set.of(
        "api.deepseek.com",
        "api.moonshot.cn",
        "api.moonshot.ai",
        "open.bigmodel.cn",
        "dashscope.aliyuncs.com",
        "api.minimaxi.com",
        "api.minimax.chat"
    );
    private static final Pattern VERTEX_OPUS_4_0 =
        Pattern.compile("(?i)claude-opus-4(?:$|@|[-.]0(?!\\d)|-20\\d{6})");
    private static final Pattern TOOLS_ZERO_LOC =
        Pattern.compile("\"tools\"\\s*,\\s*0");
    private static final Pattern UNSUPPORTED_TOOL_KIND = Pattern.compile(
        "(?i)\\b(?:unknown|unsupported|unrecognized)\\s+tool"
            + "(?!_?choice|\\s+(?:choices?|parameters?|params?|fields?|properties|property"
            + "|arguments?|args?|inputs?|calls?|options?|filters?|configs?|configurations?"
            + "|settings?|values?|schemas?|attributes?|outputs?|results?)\\b)\\b");
    private static final Pattern TOOL_IN_TOOL_CHOICE = Pattern.compile(
        "(?i)\\b(?:invalid|unsupported|unknown|unrecognized)\\s+tool(?:\\s+(?:type|name))?\\b[^.\\n]{0,60}?"
            + "\\b(?:in|for|when\\s+using)\\s+(?:(?:the\\s+)?(?:parameter|field)\\s+)?['\"]?tool[_\\s]?choice\\b");
    private static final Pattern REASONING_MODEL_QUALIFIER = Pattern.compile(
        "(?i)\\b(?:o[134](?:-mini|-pro)?|gpt-5(?:[.-]\\w+)*|codex)\\b");
    private static final Pattern REASONING_WORD = Pattern.compile(
        "(?i)(?<!non[-\\s])\\breasoning\\b");
    private static final Pattern INVALID_TOOL_TYPE = Pattern.compile(
        "(?i)\\binvalid\\s+(?:server_tool|tool_type|tool\\s+(?:type|kind|name|definition|spec)"
            + "|type\\s+['\"]?(?:web_search|google_search))");
    private static final Pattern TOOL_PARAM_OR_CALL_ERROR = Pattern.compile(
        "(?i)\\b(?:unknown|unsupported|unrecognized|unexpected|invalid)\\s+tool\\s+"
            + "(?:parameters?|params?|fields?|properties|property|arguments?|args?|inputs?|calls?"
            + "|options?|filters?|configs?|configurations?|settings?|values?|schemas?|attributes?|outputs?|results?)\\b");
    private static final Pattern UNKNOWN_OR_UNEXPECTED_TOOL_OR_FIELD = Pattern.compile(
        "(?i)\\b(?:unknown|unrecognized|unexpected)\\s+(?:tool"
            + "(?!_?choice|\\s+(?:choices?|parameters?|params?|fields?|properties|property"
            + "|arguments?|args?|inputs?|calls?|options?|filters?|configs?|configurations?"
            + "|settings?|values?|schemas?|attributes?|outputs?|results?)\\b)"
            + "|server_tool|type|tool_type|field|parameter|property|key|name)\\b");
    private static final Pattern PERFORM_QUERY_PREFIX = Pattern.compile(
        "(?i)perform a web search for the query:");
    private static final Pattern PAREN_QUERY_PREFIX = Pattern.compile(
        "(?i)\\(\\s*query\\s*:");
    private static final Pattern EMPTY_TOOLS_PHRASE = Pattern.compile(
        "(?i)(?:without\\s+(?:(?:specifying|providing|any)\\s+)?['\"]?\\btools\\b['\"]?"
            + "|\\bno\\s+['\"]?\\btools\\b['\"]?"
            + "|\\bempty\\s+['\"]?\\btools\\b['\"]?(?:\\s+(?:list|array))?"
            + "|['\"]?\\btools\\b['\"]?(?:\\s+(?:list|array))?\\s+"
            + "(?:is|are|was|were|cannot\\s+be|can't\\s+be|must\\s+not\\s+be)\\s+empty"
            + "|['\"]?\\btools\\b['\"]?(?:\\s+(?:list|array))?\\s+"
            + "(?:is|are|was|were)\\s+(?:not\\s+provided|not\\s+specified|missing)"
            + "|only\\s+(?:allowed|valid|supported|permitted|available|usable)\\s+when\\s+"
            + "['\"]?\\btools\\b['\"]?(?:\\s+(?:list|array))?\\s+"
            + "(?:is|are)\\s+(?:specified|provided|not\\s+empty|non-?empty)"
            + "|unless\\s+['\"]?\\btools\\b['\"]?(?:\\s+(?:list|array))?\\s+"
            + "(?:is|are)\\s+(?:specified|provided|not\\s+empty|non-?empty))");
    private static final Pattern MISSING_FROM_TOOLS_PHRASE = Pattern.compile(
        "(?i)\\bnot\\s+(?:(?:present|listed|found|defined|included|specified|declared)\\s+)?in\\s+"
            + "['\"]?(?:(?:body|request)\\.)?\\btools\\b['\"]?");
    private static final Pattern MAX_USES_SCHEMA_REJECTION = Pattern.compile(
        "(?i)(?:(?:extra\\s+inputs\\s+are\\s+not\\s+permitted|cannot\\s+find\\s+field"
            + "|(?:unknown|unrecognized|unexpected|unsupported)\\s+(?:field|parameter|property|key|name|argument))"
            + "(?:\\s*(?:[:=]|for|of|in|at|on))?\\s*['\"]?(?:(?:body|request|tools)(?:\\[\\d+\\]|\\.\\d+)?\\.)*\\bmax_uses\\b"
            + "|additional\\s+properties(?:\\s+are\\s+not\\s+allowed)?\\s*\\(?\\s*['\"]?\\bmax_uses\\b"
            + "|['\"]?\\bmax_uses\\b['\"]?\\s*(?:\\]\\s*,\\s*['\"](?:msg|message|error)['\"]\\s*:\\s*['\"]"
            + "|[:=]\\s*|(?:(?:field|parameter|property|key|attribute)\\s+)?is\\s+(?:an?\\s+)?)"
            + "(?:extra\\s+inputs\\s+are\\s+not\\s+permitted|additional\\s+properties|cannot\\s+find\\s+field"
            + "|(?:unknown|unrecognized|unexpected|unsupported)\\s+(?:field|parameter|property|key|name|argument)))");
    private static final Pattern MAX_USES_SOFT_REJECTION = Pattern.compile(
        "(?i)['\"]?\\bmax_uses\\b['\"]?\\s*(?:[:=]\\s*|(?:(?:field|parameter|property|key|attribute)\\s+)?is\\s+)"
            + "(?:not\\s+supported|unsupported|not\\s+permitted|not\\s+allowed)"
            + "(?!\\s*(?:[:=,;(]\\s*(?:\\d+|<=?|>=?|must|max|min|expected|got|received|value|values|number|integer|range|limit|invalid|negative|positive|zero|non-?negative|between|at\\s+(?:least|most))"
            + "|for\\s+(?:\\d+|values?|numbers?|integers?|ranges?|limits?)\\b"
            + "|(?:value|values|input|number|integer|range|limit|to|above|below|over|under|greater|less|more|fewer|beyond|outside|with|when|if|unless|while)\\b))");
    private static final Pattern REQUEST_LEVEL_PARAM_ERROR = Pattern.compile(
        "(?i)(?:\\b(?:temperature|top_p|top_k|max_tokens|max_output_tokens|reasoning_effort|effort)\\b"
            + "|['\"]stream['\"]|\\b(?:parameter|field|option)\\b[^.\\n]{0,20}\\bstream\\b"
            + "|\\bstream\\s+(?:parameter|field|option|is\\s+not\\s+supported))");
    private static final Pattern EXPLICIT_REQUEST_PARAM_REJECTION = Pattern.compile(
        "(?i)(?:\\b(?:unsupported|unknown|unrecognized|unexpected|invalid)\\s+"
            + "(?:(?:(?:parameter|field|property|argument|option)\\s+)?value(?:\\s*[:=]\\s*|\\s+(?:for|of)\\s+))?"
            + "(?:(?:the\\s+)?(?:parameter|field|property|value|argument|option)(?:\\s*[:=]|\\s+(?:for|of))?\\s*)?"
            + "['\"]?(?:temperature|top_p|top_k|max_tokens|max_output_tokens|reasoning_effort|effort)\\b"
            + "|\\b(?:unsupported|unknown|unrecognized|unexpected|invalid)\\s+"
            + "(?:(?:(?:parameter|field|property|argument|option)\\s+)?value(?:\\s*[:=]\\s*|\\s+(?:for|of)\\s+)"
            + "(?:(?:the\\s+)?(?:parameter|field|property|argument|option)(?:\\s*[:=]|\\s+(?:for|of))?\\s*)?['\"]?stream\\b"
            + "|(?:the\\s+)?(?:parameter|field|property|value|argument|option)(?:\\s*[:=]|\\s+(?:for|of))?\\s*['\"]?stream\\b"
            + "|['\"]stream['\"]|\\bstream\\s+(?:parameter|field|option)\\b)"
            + "|(?:\\b(?:parameter|field|option)(?:\\s*[:=]\\s*|\\s+))?"
            + "['\"]?(?:temperature|top_p|top_k|max_tokens|max_output_tokens|reasoning_effort|effort)\\b['\"]?"
            + "(?:\\s+(?:parameter|field|option))?(?:\\s+value)?(?:\\s+(?:is\\s+)?|\\s*[:=]\\s*)"
            + "(?:not\\s+supported|unsupported|invalid|not\\s+allowed|not\\s+permitted|cannot\\s+be\\s+(?:used|set)|must\\s+(?:be|not\\s+(?:be|exceed)|exceed|remain))"
            + "|(?:\\b(?:parameter|field|option)(?:\\s*[:=]\\s*|\\s+))?['\"]stream['\"]"
            + "(?:\\s+(?:parameter|field|option))?(?:\\s+value)?(?:\\s+(?:is\\s+)?|\\s*[:=]\\s*)"
            + "(?:not\\s+supported|unsupported|invalid|not\\s+allowed|not\\s+permitted|cannot\\s+be\\s+(?:used|set)|must\\s+(?:be|not\\s+(?:be|exceed)|exceed|remain))"
            + "|(?:\\b(?:parameter|field|option)(?:\\s*[:=]\\s*|\\s+)stream\\b|\\bstream\\s+(?:parameter|field|option|value)\\b)"
            + "(?:\\s+value)?(?:\\s+(?:is\\s+)?|\\s*[:=]\\s*)"
            + "(?:not\\s+supported|unsupported|invalid|not\\s+allowed|not\\s+permitted|cannot\\s+be\\s+(?:used|set)|must\\s+(?:be|not\\s+(?:be|exceed)|exceed|remain))"
            + "|\\bstream(?:\\s+(?:is\\s+)?|\\s*[:=]\\s*)"
            + "(?:not\\s+supported|unsupported|not\\s+allowed|not\\s+permitted|cannot\\s+be\\s+(?:used|set)|must\\s+(?:be|not\\s+(?:be|exceed)|exceed|remain)))");
    private static final Pattern ERROR_PROSE_MARKER = Pattern.compile(
        "(?i)(?:web_search|google_search|server_tool|tool_choice|\\btools\\b"
            + "|not\\s+support|unsupported|not\\s+permitted|not\\s+available"
            + "|field\\s+required|cannot\\s+find\\s+field|\\brejected\\b)");
    private static final Pattern QUERY_PARAMETER_ERROR = Pattern.compile(
        "(?i)(?:\\binvalid\\s+(?:search\\s+)?query\\b"
            + "|(?:field\\s+required|required\\s+field|missing\\s+(?:required\\s+)?field)"
            + "\\s*[:=]?\\s*['\"]?(?:search\\s+)?query\\b"
            + "|(?:\\bsearch\\s+query\\b|['\"]query['\"]"
            + "|\\bquery\\s+(?:parameter|field|string|value)?\\s*(?:is|was|must|cannot|can't|:|=))"
            + "[^.(\\n]{0,40}?"
            + "(?:not\\s+found|invalid|too\\s+long|too\\s+short|required|empty|blank|missing|malformed))");
    private static final Pattern CLIENT_REJECTION_HTTP_STATUS = Pattern.compile(
        "(?i)(?:^\\s*(?:400|422)\\b|\\b(?:http|status|code|error|failed)(?:\\s+code)?\\s*[:=]?\\s*(?:400|422)\\b)");
    private static final Pattern NON_CAPABILITY_HTTP_STATUS = Pattern.compile(
        "(?i)(?:^\\s*(?:401|403|404|408|409|429|5\\d\\d)\\b"
            + "|\\b(?:http|status|code|error|failed)(?:\\s+code)?\\s*[:=]?\\s*(?:401|403|404|408|409|429|5\\d\\d)\\b)");

    private static volatile Function<String, ModelApiProtocol> protocolResolver = _ -> null;
    private static volatile Function<String, String> baseUrlResolver = _ -> null;
    private static volatile Function<String, String> providerResolver = _ -> null;
    private static final Set<String> UNSUPPORTED_ENDPOINTS = ConcurrentHashMap.newKeySet();

    private WebSearchGate() {}

    /** Supplies the wire protocol configured for each request model. */
    public static void configureProtocolResolver(Function<String, ModelApiProtocol> resolver) {
        protocolResolver = resolver != null ? resolver : _ -> null;
    }

    /** Supplies the per-model {@code baseUrl} resolved from {@code model.json} or env defaults. */
    public static void configureBaseUrlResolver(Function<String, String> resolver) {
        baseUrlResolver = resolver != null ? resolver : _ -> null;
    }

    /** Supplies the resolved API provider family ({@code firstParty}, {@code bedrock}, etc.) per model. */
    public static void configureProviderResolver(Function<String, String> resolver) {
        providerResolver = resolver != null ? resolver : _ -> null;
    }

    /** Returns whether {@code model} supports protocol-native server-side web search. */
    public static boolean isSupported(String model) {
        return isSupported(model, null);
    }

    /**
     * Returns whether {@code model} supports protocol-native server-side web search, falling back
     * to {@code fallbackProvider} when no per-model provider resolver entry applies.
     */
    public static boolean isSupported(String model, String fallbackProvider) {
        String key = endpointKey(model, fallbackProvider);
        if (UNSUPPORTED_ENDPOINTS.contains(key)) {
            return false;
        }
        ModelApiProtocol protocol = resolveProtocol(model, fallbackProvider);
        if (protocol == ModelApiProtocol.OPENAI_CHAT) {
            return false;
        }
        if (protocol == ModelApiProtocol.OPENAI_RESPONSES || protocol == ModelApiProtocol.GEMINI) {
            return true;
        }
        String provider = resolveProvider(model, fallbackProvider);
        if (Strings.CI.equals("bedrock", provider)
                || Strings.CI.equals("openai", provider)
                || Strings.CI.equals("openai_chat", provider)) {
            return false;
        }
        if (Strings.CI.equals("vertex", provider)) {
            return isVertexWebSearchModel(model);
        }
        String baseUrl = resolveBaseUrl(model);
        if (isKnownNonSearchAnthropicShimHost(baseUrl)) {
            return false;
        }
        return true;
    }

    /** Records that {@code model}'s current endpoint rejected server-side web search at runtime. */
    public static void markUnsupported(String model) {
        markUnsupported(model, null);
    }

    /** Records that {@code model}'s current endpoint rejected server-side web search at runtime. */
    public static void markUnsupported(String model, String fallbackProvider) {
        UNSUPPORTED_ENDPOINTS.add(endpointKey(model, fallbackProvider));
    }

    /**
     * Returns {@code true} when {@code failure} is a client-level HTTP 400/422 rejection indicating
     * the endpoint/deployment does not support server-side web search tools. Transient 5xx, 429,
     * and transport/stream errors (status 0) never return {@code true}.
     */
    public static boolean isUnsupportedWebSearchError(Throwable failure) {
        if (failure == null) {
            return false;
        }
        FriendlyApiError apiError = findFriendlyApiError(failure);
        if (apiError != null) {
            int status = apiError.statusCode();
            if (status != 400 && status != 422) {
                return false;
            }
            if (isUnsupportedWebSearchError(failure.getMessage())) {
                return true;
            }
            return apiError instanceof Throwable cause
                && cause != failure
                && isUnsupportedWebSearchError(cause.getMessage());
        }
        String message = failure.getMessage();
        if (StringUtils.isBlank(message)) {
            return false;
        }
        String cleaned = stripEchoedQueryPrompt(message);
        if (StringUtils.isBlank(cleaned)
                || NON_CAPABILITY_HTTP_STATUS.matcher(cleaned).find()
                || !CLIENT_REJECTION_HTTP_STATUS.matcher(cleaned).find()) {
            return false;
        }
        return isUnsupportedWebSearchError(cleaned);
    }

    /** Strips echoed side-query prompt text so user search words cannot skew error classification. */
    public static String stripEchoedQueryPrompt(String message) {
        if (StringUtils.isBlank(message)) {
            return "";
        }
        String withoutPerform = stripPerformQueryPrompts(message);
        return stripBalancedQueryParens(withoutPerform);
    }

    private static String stripPerformQueryPrompts(String input) {
        Matcher startMatcher = PERFORM_QUERY_PREFIX.matcher(input);
        if (!startMatcher.find()) {
            return input;
        }
        StringBuilder out = new StringBuilder(input.length());
        int cursor = 0;
        startMatcher.reset();
        while (startMatcher.find(cursor)) {
            int start = startMatcher.start();
            out.append(input, cursor, start).append(' ');
            char opener = start > 0 ? input.charAt(start - 1) : 0;
            if (opener == '"' || opener == '\'') {
                int rawBackslashes = 0;
                int backIdx = start - 2;
                while (backIdx >= 0 && input.charAt(backIdx) == '\\') {
                    rawBackslashes++;
                    backIdx--;
                }
                int inferred = inferQuoteBackslashes(rawBackslashes, Integer.MAX_VALUE);
                cursor = resolveQuotedPerformEnd(input, start, startMatcher.end(), opener, inferred);
            } else if (opener == '(') {
                int end = findBalancedParenEndWithFallbacks(input, startMatcher.end());
                cursor = end >= 0 ? end - 1 : findUnquotedPerformPromptEnd(input, startMatcher.end());
            } else {
                int enclosingEnd = findEnclosingQuoteEnd(input, start, startMatcher.end());
                cursor = enclosingEnd >= 0
                    ? enclosingEnd : findUnquotedPerformPromptEnd(input, startMatcher.end());
            }
        }
        out.append(input, cursor, input.length());
        return out.toString();
    }

    private static int findPerformPromptEnd(String input, int startIdx, char opener, int openerBackslashes) {
        int i = startIdx;
        while (i < input.length()) {
            char c = input.charAt(i);
            if (c == '\n') {
                return -1;
            }
            if (c == '\\') {
                int bs = 0;
                while (i + bs < input.length() && input.charAt(i + bs) == '\\') {
                    bs++;
                }
                if (i + bs < input.length() && input.charAt(i + bs) == opener) {
                    boolean escapedApostrophe = opener == '\''
                        && bs == openerBackslashes
                        && isIntraWordApostrophe(input, i, i + bs);
                    if (!escapedApostrophe && isClosingEscapedQuote(bs, openerBackslashes)) {
                        if (openerBackslashes > 1 && !isClosingQuoteBoundary(input, i + bs + 1)) {
                            return -1;
                        }
                        return i + bs - openerBackslashes;
                    }
                    i += bs + 1;
                    continue;
                }
                i += bs;
                continue;
            }
            if (openerBackslashes == 0 && c == opener
                    && (opener != '\'' || !isIntraWordApostrophe(input, i, i))) {
                return i;
            }
            i++;
        }
        return -1;
    }

    private static int findUnquotedPerformPromptEnd(String input, int startIdx) {
        int i = startIdx;
        while (i < input.length()) {
            char c = input.charAt(i);
            if (c == '\n') {
                break;
            }
            if (c == '\\' && i + 1 < input.length()) {
                i += 2;
                continue;
            }
            if (c == '"' || c == '}'
                    || (c == '\'' && !isIntraWordApostrophe(input, i, i))) {
                break;
            }
            i++;
        }
        return i;
    }

    private static int findLineEnd(String input, int startIdx) {
        int nl = input.indexOf('\n', startIdx);
        return nl >= 0 ? nl : input.length();
    }

    private static int inferQuoteBackslashes(int backslashes, int maxQuoteBackslashes) {
        if ((backslashes & 1) == 0) {
            return 0;
        }
        int inferred = Integer.lowestOneBit(backslashes + 1) - 1;
        while (inferred > maxQuoteBackslashes) {
            inferred >>= 1;
        }
        return inferred;
    }

    private static int resolveQuotedPerformEnd(
            String input, int start, int promptEnd, char opener, int inferred) {
        int lineStart = input.lastIndexOf('\n', start - 1) + 1;
        int lineEnd = findLineEnd(input, start);
        int openerPos = start - 1;
        int effectiveDepth = inferred;
        if (inferred > 1) {
            for (int depth = 1; depth < inferred; depth = (depth << 1) | 1) {
                if ((exactDepthQuoteSummary(input, lineStart, lineEnd, openerPos, opener, depth).count() & 1) == 1) {
                    effectiveDepth = depth;
                    break;
                }
                if ((exactDepthQuoteSummary(input, lineStart, openerPos, openerPos, opener, depth).count() & 1) == 1) {
                    int enclosingEnd = findPerformPromptEnd(input, promptEnd, opener, depth);
                    if (enclosingEnd >= 0) {
                        if (hasWordAfter(input, enclosingEnd + depth + 1, lineEnd)) {
                            return enclosingEnd;
                        }
                        int extended = extendWithinEnclosingString(
                            input, promptEnd, enclosingEnd, opener, inferred);
                        if (extended >= 0) {
                            return extended;
                        }
                    }
                }
            }
        }
        int end = findPerformPromptEnd(input, promptEnd, opener, effectiveDepth);
        for (int depth = effectiveDepth >> 1; end < 0 && depth >= 1; depth >>= 1) {
            end = findPerformPromptEnd(input, promptEnd, opener, depth);
        }
        return end >= 0 ? end : lineEnd;
    }

    private static int extendWithinEnclosingString(
            String input, int promptEnd, int enclosingEnd, char opener, int inferred) {
        int firstEnd = findPerformPromptEnd(input, promptEnd, opener, inferred);
        if (firstEnd < 0 || firstEnd >= enclosingEnd) {
            return enclosingEnd;
        }
        if (!ERROR_PROSE_MARKER.matcher(input.substring(firstEnd, enclosingEnd)).find()) {
            return enclosingEnd;
        }
        int best = firstEnd;
        int cursor = firstEnd + inferred + 1;
        while (cursor < enclosingEnd) {
            int nextEnd = findPerformPromptEnd(input, cursor, opener, inferred);
            if (nextEnd < 0 || nextEnd > enclosingEnd) {
                break;
            }
            if (!ERROR_PROSE_MARKER.matcher(input.substring(firstEnd, nextEnd)).find()) {
                best = nextEnd;
            }
            cursor = nextEnd + inferred + 1;
        }
        return best;
    }

    private static boolean hasWordAfter(String input, int from, int to) {
        for (int i = from; i < to; i++) {
            if (Character.isLetterOrDigit(input.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static int findEnclosingQuoteEnd(String input, int start, int promptEnd) {
        record OpenQuote(int pos, char opener, int depth) {}

        int lineStart = input.lastIndexOf('\n', start - 1) + 1;
        List<OpenQuote> openQuotes = new ArrayList<>();
        for (char candidate : new char[] {'"', '\''}) {
            int maxDepth = maxOddQuoteDepthOnLine(input, lineStart, start);
            for (int depth = maxDepth; depth >= 1; depth >>= 1) {
                QuoteSummary summary = exactDepthQuoteSummary(input, lineStart, start, -1, candidate, depth);
                if ((summary.count() & 1) == 1) {
                    openQuotes.add(new OpenQuote(summary.lastPos(), candidate, depth));
                }
            }
            QuoteSummary plain = exactDepthQuoteSummary(input, lineStart, start, -1, candidate, 0);
            if ((plain.count() & 1) == 1) {
                openQuotes.add(new OpenQuote(plain.lastPos(), candidate, 0));
            }
        }
        openQuotes.sort(Comparator.comparingInt(OpenQuote::pos).reversed());
        for (int k = 0; k < openQuotes.size(); k++) {
            OpenQuote open = openQuotes.get(k);
            int end = findPerformPromptEnd(input, promptEnd, open.opener(), open.depth());
            if (end < 0) {
                continue;
            }
            boolean crossedOuter = false;
            for (int j = k + 1; j < openQuotes.size(); j++) {
                OpenQuote outer = openQuotes.get(j);
                int outerEnd = findPerformPromptEnd(input, promptEnd, outer.opener(), outer.depth());
                if (outerEnd >= 0 && outerEnd < end) {
                    crossedOuter = true;
                    break;
                }
            }
            if (!crossedOuter) {
                return end;
            }
        }
        return -1;
    }

    private record QuoteSummary(int count, int lastPos) {}

    private static QuoteSummary exactDepthQuoteSummary(
            String input, int from, int to, int skipQuotePos, char opener, int targetDepth) {
        int count = 0;
        int lastPos = -1;
        int i = from;
        while (i < to) {
            char c = input.charAt(i);
            if (c == '\\') {
                int bs = 0;
                while (i + bs < to && input.charAt(i + bs) == '\\') {
                    bs++;
                }
                int quotePos = i + bs;
                if (quotePos < to && input.charAt(quotePos) == opener) {
                    boolean apostrophe = opener == '\''
                        && bs == targetDepth
                        && isIntraWordApostrophe(input, i, quotePos);
                    if (quotePos != skipQuotePos && !apostrophe
                            && inferQuoteBackslashes(bs, Integer.MAX_VALUE) == targetDepth) {
                        count++;
                        lastPos = quotePos;
                    }
                    i = quotePos + 1;
                    continue;
                }
                i += bs;
                continue;
            }
            if (targetDepth == 0 && c == opener && i != skipQuotePos
                    && (opener != '\'' || !isIntraWordApostrophe(input, i, i))) {
                count++;
                lastPos = i;
            }
            i++;
        }
        return new QuoteSummary(count, lastPos);
    }

    private static int maxOddQuoteDepthOnLine(String input, int startIdx) {
        return maxOddQuoteDepthOnLine(input, startIdx, input.length());
    }

    private static int maxOddQuoteDepthOnLine(String input, int from, int to) {
        int maxDepth = 0;
        int i = from;
        while (i < to) {
            char c = input.charAt(i);
            if (c == '\n') {
                break;
            }
            if (c == '\\') {
                int bs = 0;
                while (i + bs < to && input.charAt(i + bs) == '\\') {
                    bs++;
                }
                if (i + bs < to) {
                    char after = input.charAt(i + bs);
                    if ((after == '"' || after == '\'') && (bs & 1) == 1) {
                        int depth = inferQuoteBackslashes(bs, Integer.MAX_VALUE);
                        if (depth > maxDepth) {
                            maxDepth = depth;
                        }
                    }
                }
                i += bs;
                continue;
            }
            i++;
        }
        return maxDepth;
    }

    private static boolean isClosingEscapedQuote(int backslashes, int openerBackslashes) {
        if (backslashes < openerBackslashes) {
            return false;
        }
        int unit = openerBackslashes + 1;
        if ((unit & openerBackslashes) == 0) {
            return (backslashes - openerBackslashes) % (2 * unit) == 0;
        }
        return backslashes == openerBackslashes;
    }

    private static boolean isIntraWordApostrophe(String input, int startIndex, int quoteIndex) {
        return startIndex > 0
            && quoteIndex + 1 < input.length()
            && Character.isLetterOrDigit(input.charAt(startIndex - 1))
            && Character.isLetterOrDigit(input.charAt(quoteIndex + 1));
    }

    private static boolean isClosingQuoteBoundary(String input, int afterIndex) {
        if (afterIndex >= input.length()) {
            return true;
        }
        char next = input.charAt(afterIndex);
        return Character.isWhitespace(next)
            || next == ',' || next == '}' || next == ']' || next == ')'
            || next == ';' || next == ':' || next == '.' || next == '!'
            || next == '?' || next == '"' || next == '\'' || next == '\\';
    }

    private static int findBalancedParenEndWithFallbacks(String input, int startIdx) {
        int closeEnd = findBalancedParenEnd(input, startIdx, true, Integer.MAX_VALUE);
        if (closeEnd < 0) {
            int maxDepth = maxOddQuoteDepthOnLine(input, startIdx);
            for (int depth = maxDepth >> 1; closeEnd < 0 && depth >= 1; depth >>= 1) {
                closeEnd = findBalancedParenEnd(input, startIdx, true, depth);
            }
        }
        if (closeEnd < 0) {
            closeEnd = findBalancedParenEnd(input, startIdx, false, 0);
        }
        return closeEnd;
    }

    private static String stripBalancedQueryParens(String input) {
        Matcher startMatcher = PAREN_QUERY_PREFIX.matcher(input);
        if (!startMatcher.find()) {
            return input;
        }
        StringBuilder out = new StringBuilder(input.length());
        int cursor = 0;
        startMatcher.reset();
        while (startMatcher.find(cursor)) {
            int openIdx = startMatcher.start();
            out.append(input, cursor, openIdx);
            int closeEnd = findBalancedParenEndWithFallbacks(input, startMatcher.end());
            if (closeEnd >= 0) {
                out.append(' ');
                cursor = closeEnd;
            } else {
                out.append(input.charAt(openIdx));
                cursor = openIdx + 1;
            }
        }
        out.append(input, cursor, input.length());
        return out.toString();
    }

    private static int findBalancedParenEnd(
            String input, int startIdx, boolean trackQuotes, int maxQuoteBackslashes) {
        int depth = 1;
        char quote = 0;
        int quoteBackslashes = 0;
        int i = startIdx;
        while (i < input.length() && depth > 0) {
            char c = input.charAt(i);
            if (c == '\n') {
                return -1;
            }
            if (c == '\\') {
                int bs = 0;
                while (i + bs < input.length() && input.charAt(i + bs) == '\\') {
                    bs++;
                }
                if (i + bs >= input.length()) {
                    return -1;
                }
                char after = input.charAt(i + bs);
                if (trackQuotes) {
                    if (quote != 0) {
                        boolean escapedApostrophe = quote == '\''
                            && bs == quoteBackslashes
                            && isIntraWordApostrophe(input, i, i + bs);
                        if (after == quote && !escapedApostrophe
                                && isClosingEscapedQuote(bs, quoteBackslashes)) {
                            if (quoteBackslashes > 1 && !isClosingQuoteBoundary(input, i + bs + 1)) {
                                return -1;
                            }
                            quote = 0;
                            quoteBackslashes = 0;
                        }
                        i += bs + 1;
                        continue;
                    }
                    if (after == '"' || (after == '\'' && !isIntraWordApostrophe(input, i, i + bs))) {
                        quote = after;
                        quoteBackslashes = inferQuoteBackslashes(bs, maxQuoteBackslashes);
                        i += bs + 1;
                        continue;
                    }
                }
                i += (bs & 1) == 1 ? bs + 1 : bs;
                continue;
            }
            if (trackQuotes && quote != 0) {
                if (quoteBackslashes == 0 && c == quote
                        && (quote != '\'' || !isIntraWordApostrophe(input, i, i))) {
                    quote = 0;
                    quoteBackslashes = 0;
                }
                i++;
                continue;
            }
            if (trackQuotes && (c == '"' || (c == '\''
                    && (i == startIdx || !Character.isLetterOrDigit(input.charAt(i - 1)))))) {
                quote = c;
                quoteBackslashes = 0;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            }
            i++;
        }
        return depth == 0 ? i : -1;
    }

    /**
     * Returns {@code true} when {@code lower} (an already lower-cased, prompt-stripped error body)
     * states that {@code tools} is empty, missing, or omitted.
     */
    public static boolean hasEmptyToolsPhrase(String lower) {
        return StringUtils.isNotBlank(lower) && EMPTY_TOOLS_PHRASE.matcher(lower).find();
    }

    /**
     * Returns {@code true} when {@code lower} (an already lower-cased, prompt-stripped error body)
     * states that a requested tool is not present in {@code tools} / {@code request.tools}.
     */
    public static boolean hasMissingFromToolsPhrase(String lower) {
        return StringUtils.isNotBlank(lower) && MISSING_FROM_TOOLS_PHRASE.matcher(lower).find();
    }

    /**
     * Returns {@code true} when {@code lower} (an already lower-cased, prompt-stripped error body)
     * rejects a tool kind/type as unknown/unsupported/unrecognized outside {@code in/for tool_choice}.
     */
    public static boolean isUnsupportedToolKindOutsideToolChoice(String lower) {
        return StringUtils.isNotBlank(lower)
            && UNSUPPORTED_TOOL_KIND.matcher(lower).find()
            && !TOOL_IN_TOOL_CHOICE.matcher(lower).find();
    }

    /**
     * Returns {@code true} when {@code lower} (an already lower-cased, prompt-stripped error body)
     * rejects the hardcoded {@code max_uses} server-tool field itself as unknown/unsupported.
     */
    public static boolean isUnsupportedMaxUsesFieldError(String lower) {
        if (StringUtils.isBlank(lower) || !Strings.CS.contains(lower, "max_uses")) {
            return false;
        }
        if (MAX_USES_SCHEMA_REJECTION.matcher(lower).find()) {
            return true;
        }
        return !mentionsDomainFilterOrQueryParam(lower)
            && MAX_USES_SOFT_REJECTION.matcher(lower).find();
    }

    /**
     * Returns {@code true} when {@code lower} names a reasoning model family ({@code o1/o3/o4},
     * {@code gpt-5}, {@code codex}, or {@code reasoning}) whose refusal of forced {@code tool_choice}
     * should relax to {@code "auto"} rather than disabling {@code WebSearch}.
     */
    public static boolean hasReasoningModelQualifier(String lower) {
        return StringUtils.isNotBlank(lower)
            && (REASONING_MODEL_QUALIFIER.matcher(lower).find()
                || REASONING_WORD.matcher(lower).find());
    }

    /**
     * Returns {@code true} when an upstream error indicates {@code web_search} was stripped from
     * {@code tools[]} or rejected as a missing/unsupported tool type when {@code tool_choice} is
     * present, rather than a reasoning-model refusal of forced {@code tool_choice}.
     */
    public static boolean isStrippedWebSearchToolChoiceError(String message) {
        if (StringUtils.isBlank(message)) {
            return false;
        }
        String lower = stripEchoedQueryPrompt(message).toLowerCase(Locale.ROOT);
        boolean mentionsToolChoice = mentionsToolChoice(lower);
        boolean hasParamOrQueryError = mentionsDomainFilterOrQueryParam(lower)
            || isMaxUsesValueError(lower)
            || EXPLICIT_REQUEST_PARAM_REJECTION.matcher(lower).find();
        boolean unambiguousStrippedTools =
            (Strings.CS.contains(lower, "web_search")
                && ((mentionsToolChoice
                        && !hasParamOrQueryError
                        && (Strings.CS.contains(lower, "not found")
                            || Strings.CS.contains(lower, "not defined")
                            || (isUnsupportedToolKindOutsideToolChoice(lower)
                                && !hasReasoningModelQualifier(lower))))
                    || hasMissingFromToolsPhrase(lower)))
            || (mentionsToolChoice && hasEmptyToolsPhrase(lower));
        if (unambiguousStrippedTools) {
            return true;
        }
        return !mentionsParameterOrQuery(lower)
            && !(mentionsToolChoice && hasReasoningModelQualifier(lower))
            && (Strings.CS.contains(lower, "type 'web_search' is not supported")
                || Strings.CS.contains(lower, "type \"web_search\" is not supported"));
    }

    /**
     * Returns {@code true} when an upstream 4xx error is about request parameters or query values
     * (such as {@code allowed_domains}, {@code blocked_domains}, {@code filters},
     * {@code cache_control}, {@code max_uses} range, or query validation) rather than tool or
     * {@code tool_choice} capability support.
     */
    public static boolean isWebSearchParameterOrQueryError(String message) {
        if (StringUtils.isBlank(message)) {
            return false;
        }
        String lower = stripEchoedQueryPrompt(message).toLowerCase(Locale.ROOT);
        return mentionsDomainFilterOrQueryParam(lower)
            || isMaxUsesValueError(lower)
            || EXPLICIT_REQUEST_PARAM_REJECTION.matcher(lower).find();
    }

    /**
     * Returns {@code true} when an upstream error message indicates that the endpoint/deployment
     * does not support server-side web search tools (e.g. HTTP 400/422 rejecting
     * {@code web_search_20250305}, {@code web_search}, or {@code google_search}).
     */
    public static boolean isUnsupportedWebSearchError(String message) {
        if (StringUtils.isBlank(message)) {
            return false;
        }
        if (isStrippedWebSearchToolChoiceError(message)) {
            return true;
        }
        String lower = stripEchoedQueryPrompt(message).toLowerCase(Locale.ROOT);
        if (isUnsupportedMaxUsesFieldError(lower)) {
            return true;
        }
        boolean mentionsToolsZero = Strings.CS.contains(lower, "tools.0")
            || Strings.CS.contains(lower, "tools[0]")
            || TOOLS_ZERO_LOC.matcher(lower).find();
        boolean mentionsSearchOrToolsZero = Strings.CS.contains(lower, "web_search")
            || Strings.CS.contains(lower, "google_search")
            || mentionsToolsZero;
        boolean hasParamOrQueryError = mentionsDomainFilterOrQueryParam(lower) || isMaxUsesValueError(lower);
        boolean functionOnlyToolSchemaRejection =
            ((Strings.CS.contains(lower, "input should be 'custom'")
                    || Strings.CS.contains(lower, "input should be 'function'")
                    || (Strings.CS.contains(lower, "input_schema") && Strings.CS.contains(lower, "required")))
                && mentionsSearchOrToolsZero)
            || (mentionsToolsZero
                && !hasParamOrQueryError
                && (Strings.CS.contains(lower, "field required")
                    || Strings.CS.contains(lower, "cannot find field")));
        if (functionOnlyToolSchemaRejection) {
            return true;
        }
        if (mentionsToolChoice(lower)) {
            return false;
        }
        boolean explicitToolTypeRejection =
            (UNSUPPORTED_TOOL_KIND.matcher(lower).find()
                || INVALID_TOOL_TYPE.matcher(lower).find())
            && mentionsSearchOrToolsZero;
        if (explicitToolTypeRejection) {
            return true;
        }
        if (mentionsParameterOrQuery(lower)
                || isMaxUsesValueError(lower)
                || TOOL_PARAM_OR_CALL_ERROR.matcher(lower).find()) {
            return false;
        }
        boolean mentionsTool = Strings.CS.contains(lower, "web_search")
            || Strings.CS.contains(lower, "google_search")
            || Strings.CS.contains(lower, "server_tool")
            || mentionsToolsZero;
        boolean rejects = Strings.CS.contains(lower, "unsupported")
            || Strings.CS.contains(lower, "not support")
            || UNKNOWN_OR_UNEXPECTED_TOOL_OR_FIELD.matcher(lower).find()
            || INVALID_TOOL_TYPE.matcher(lower).find()
            || Strings.CS.contains(lower, "not permitted")
            || Strings.CS.contains(lower, "not available")
            || Strings.CS.contains(lower, "cannot find field")
            || Strings.CS.contains(lower, "field required");
        return mentionsTool && rejects;
    }

    private static boolean mentionsToolChoice(String lower) {
        return Strings.CS.contains(lower, "tool_choice")
            || Strings.CS.contains(lower, "tool choice")
            || Strings.CS.contains(lower, "toolchoice");
    }

    private static boolean mentionsDomainFilterOrQueryParam(String lower) {
        return Strings.CS.contains(lower, "allowed_domains")
            || Strings.CS.contains(lower, "blocked_domains")
            || Strings.CS.contains(lower, "filters")
            || Strings.CS.contains(lower, "user_location")
            || Strings.CS.contains(lower, "search_context_size")
            || Strings.CS.contains(lower, "cache_control")
            || QUERY_PARAMETER_ERROR.matcher(lower).find();
    }

    private static boolean isRequestLevelParamError(String lower) {
        return REQUEST_LEVEL_PARAM_ERROR.matcher(lower).find()
            || EXPLICIT_REQUEST_PARAM_REJECTION.matcher(lower).find();
    }

    private static boolean mentionsParameterOrQuery(String lower) {
        return mentionsDomainFilterOrQueryParam(lower)
            || isRequestLevelParamError(lower)
            || Strings.CS.contains(lower, "thinking")
            || REASONING_WORD.matcher(lower).find();
    }

    private static boolean isMaxUsesValueError(String lower) {
        return Strings.CS.contains(lower, "max_uses")
            && !isUnsupportedMaxUsesFieldError(lower);
    }

    private static FriendlyApiError findFriendlyApiError(Throwable failure) {
        Throwable cursor = failure;
        for (int depth = 0; cursor != null && depth < 8; depth++) {
            if (cursor instanceof FriendlyApiError apiError) {
                return apiError;
            }
            cursor = cursor.getCause();
        }
        return null;
    }

    static String canonicalModelId(String model) {
        if (StringUtils.isBlank(model)) {
            return model;
        }
        String parsed = ModelNames.parseUserSpecifiedModel(model.trim());
        String stripped = ModelNames.normalizeModelStringForApi(parsed);
        return ModelNames.parseUserSpecifiedModel(stripped);
    }

    /** Clears all configured resolvers and learned runtime capabilities (for unit tests). */
    public static void resetForTests() {
        protocolResolver = _ -> null;
        baseUrlResolver = _ -> null;
        providerResolver = _ -> null;
        UNSUPPORTED_ENDPOINTS.clear();
    }

    private static ModelApiProtocol resolveProtocol(String model, String fallbackProvider) {
        ModelApiProtocol resolved = lookupWithCanonicalFallback(protocolResolver, model);
        if (resolved != null) {
            return resolved;
        }
        if (Strings.CI.equals("openai", fallbackProvider)
                || Strings.CI.equals("openai_chat", fallbackProvider)) {
            return ModelApiProtocol.OPENAI_CHAT;
        }
        if (Strings.CI.equals("openai_responses", fallbackProvider)) {
            return ModelApiProtocol.OPENAI_RESPONSES;
        }
        if (Strings.CI.equals("gemini", fallbackProvider)) {
            return ModelApiProtocol.GEMINI;
        }
        return ModelApiProtocol.ANTHROPIC;
    }

    private static String resolveProvider(String model, String fallbackProvider) {
        String resolved = lookupNonBlankWithCanonicalFallback(providerResolver, model);
        if (StringUtils.isNotBlank(resolved)) {
            return resolved;
        }
        if (StringUtils.isNotBlank(fallbackProvider)) {
            return fallbackProvider;
        }
        if (EnvUtils.isEnvTruthy(SubprocessEnvironment.get("CLAUDE_CODE_USE_BEDROCK"))) {
            return "bedrock";
        }
        if (EnvUtils.isEnvTruthy(SubprocessEnvironment.get("CLAUDE_CODE_USE_VERTEX"))) {
            return "vertex";
        }
        return "firstParty";
    }

    private static String resolveBaseUrl(String model) {
        String baseUrl = lookupNonBlankWithCanonicalFallback(baseUrlResolver, model);
        if (StringUtils.isBlank(baseUrl)) {
            baseUrl = SubprocessEnvironment.get("ANTHROPIC_BASE_URL");
        }
        return baseUrl;
    }

    private static <T> T lookupWithCanonicalFallback(Function<String, T> resolver, String model) {
        for (String candidate : lookupCandidates(model)) {
            T value = resolver.apply(candidate);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static String lookupNonBlankWithCanonicalFallback(Function<String, String> resolver, String model) {
        for (String candidate : lookupCandidates(model)) {
            String value = resolver.apply(candidate);
            if (StringUtils.isNotBlank(value)) {
                return value;
            }
        }
        return null;
    }

    private static List<String> lookupCandidates(String model) {
        if (StringUtils.isBlank(model)) {
            return List.of();
        }
        Set<String> candidates = new LinkedHashSet<>();
        candidates.add(model);
        String trimmed = model.trim();
        candidates.add(trimmed);
        String stripped = ModelNames.normalizeModelStringForApi(trimmed);
        if (StringUtils.isNotBlank(stripped)) {
            candidates.add(stripped);
        }
        String parsed = ModelNames.parseUserSpecifiedModel(trimmed);
        if (StringUtils.isNotBlank(parsed)) {
            candidates.add(parsed);
        }
        String canonical = canonicalModelId(trimmed);
        if (StringUtils.isNotBlank(canonical)) {
            candidates.add(canonical);
        }
        return List.copyOf(candidates);
    }

    private static boolean isVertexWebSearchModel(String model) {
        String resolved = canonicalModelId(model);
        if (StringUtils.isBlank(resolved)) {
            return false;
        }
        if (VERTEX_OPUS_4_0.matcher(resolved).find()) {
            return false;
        }
        return Strings.CI.contains(resolved, "claude-opus-5")
            || Strings.CI.contains(resolved, "claude-opus-4")
            || Strings.CI.contains(resolved, "claude-sonnet-5")
            || Strings.CI.contains(resolved, "claude-sonnet-4")
            || Strings.CI.contains(resolved, "claude-haiku-5")
            || Strings.CI.contains(resolved, "claude-haiku-4")
            || Strings.CI.contains(resolved, "claude-fable-5");
    }

    private static boolean isKnownNonSearchAnthropicShimHost(String baseUrl) {
        if (StringUtils.isBlank(baseUrl)) {
            return false;
        }
        String trimmed = baseUrl.trim();
        String normalized = Strings.CS.contains(trimmed, "://") ? trimmed : "https://" + trimmed;
        String host = null;
        try {
            host = URI.create(normalized).getHost();
        } catch (IllegalArgumentException _) {
            // Fall through to lenient authority extraction for Unicode/non-ASCII hosts.
        }
        if (StringUtils.isBlank(host)) {
            host = extractAuthorityHostLenient(normalized);
        }
        if (StringUtils.isBlank(host) || Strings.CS.contains(host, ":")) {
            return false;
        }
        String lower;
        try {
            lower = IDN.toASCII(host, IDN.ALLOW_UNASSIGNED | IDN.USE_STD3_ASCII_RULES)
                .toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException _) {
            return false;
        }
        while (Strings.CS.endsWith(lower, ".")) {
            lower = lower.substring(0, lower.length() - 1);
        }
        if (StringUtils.isBlank(lower)) {
            return false;
        }
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '-';
            if (!ok) {
                return false;
            }
        }
        for (String shim : NON_SEARCH_ANTHROPIC_SHIM_HOSTS) {
            if (Strings.CS.equals(lower, shim) || Strings.CS.endsWith(lower, "." + shim)) {
                return true;
            }
        }
        return false;
    }

    private static String extractAuthorityHostLenient(String normalized) {
        int schemeSep = normalized.indexOf("://");
        if (schemeSep < 0) {
            return "";
        }
        String rest = normalized.substring(schemeSep + 3);
        int end = rest.length();
        for (char sep : new char[] {'/', '?', '#', '\\'}) {
            int idx = rest.indexOf(sep);
            if (idx >= 0 && idx < end) {
                end = idx;
            }
        }
        String authority = rest.substring(0, end);
        int at = authority.lastIndexOf('@');
        if (at >= 0) {
            authority = authority.substring(at + 1);
        }
        if (StringUtils.isBlank(authority)) {
            return "";
        }
        if (authority.charAt(0) == '[') {
            int close = authority.indexOf(']');
            return close > 1 ? authority.substring(1, close) : "";
        }
        int colon = authority.indexOf(':');
        return colon >= 0 ? authority.substring(0, colon) : authority;
    }

    private static String endpointKey(String model, String fallbackProvider) {
        ModelApiProtocol protocol = resolveProtocol(model, fallbackProvider);
        String provider = StringUtils.defaultString(resolveProvider(model, fallbackProvider))
            .trim().toLowerCase(Locale.ROOT);
        String baseUrl = normalizeEndpointBaseUrl(resolveBaseUrl(model));
        String normalizedModel = StringUtils.defaultString(canonicalModelId(model))
            .trim().toLowerCase(Locale.ROOT);
        return protocol.configValue() + "|" + provider + "|" + baseUrl + "|" + normalizedModel;
    }

    private static String normalizeEndpointBaseUrl(String rawBaseUrl) {
        String base = StringUtils.defaultString(rawBaseUrl).trim().toLowerCase(Locale.ROOT);
        while (Strings.CS.endsWith(base, "/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base;
    }
}
