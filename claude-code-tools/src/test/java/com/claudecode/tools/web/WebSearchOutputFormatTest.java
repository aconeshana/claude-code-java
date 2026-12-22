package com.claudecode.tools.web;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.claudecode.core.message.WebSearchToolResultBlock;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.Test;

class WebSearchOutputFormatTest {

    private WebSearchTool tool() {
        return new WebSearchTool(null);
    }

    @Test
    void anthropicFormat_containsJsonLinks() {
        Map<Integer, WebSearchToolResultBlock> results = new TreeMap<>();
        results.put(0, new WebSearchToolResultBlock(
            "srvtoolu_1",
            List.of(new WebSearchToolResultBlock.Hit("Example Title", "https://example.com/page")),
            null));
        String out = tool().formatAnthropicSearchResults("test query", Map.of(), results);
        assertTrue(Strings.CS.contains(out, "Links:"),
            "Anthropic output must include a Links: JSON block; got: " + out);
        assertTrue(Strings.CS.contains(out, "\"title\":\"Example Title\""),
            "output must include the hit title; got: " + out);
        assertTrue(Strings.CS.contains(out, "\"url\":\"https://example.com/page\""),
            "output must include the hit url; got: " + out);
    }

    @Test
    void format_endsWithSourcesReminder() {
        Map<Integer, WebSearchToolResultBlock> results = new TreeMap<>();
        results.put(0, new WebSearchToolResultBlock(
            "srvtoolu_1",
            List.of(new WebSearchToolResultBlock.Hit("Example Title", "https://example.com/page")),
            null));
        String out = tool().formatAnthropicSearchResults("test query", Map.of(), results);
        assertTrue(Strings.CS.contains(out, "REMINDER: You MUST include the sources above"),
            "output must end with the TS REMINDER; got: " + out.substring(Math.max(0, out.length() - 100)));
        assertTrue(Strings.CS.contains(out, "markdown hyperlinks"), "must mention markdown hyperlinks");
    }

    @Test
    void schema_noLongerHasDenyDomains() {
        var props = new WebSearchTool(null).inputSchema().get("properties");
        assertFalse(props.has("deny_domains"),
            "deny_domains must be removed — use blocked_domains (TS canonical)");
    }
}
