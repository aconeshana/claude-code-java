package com.claudecode.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.claudecode.core.message.AssistantContent;
import com.claudecode.core.message.AssistantMessage;
import com.claudecode.core.message.CompactMetadata;
import com.claudecode.core.message.Message;
import com.claudecode.core.message.MessageContent;
import com.claudecode.core.message.MessageOrigin;
import com.claudecode.core.message.SystemMessage;
import com.claudecode.core.message.TextBlock;
import com.claudecode.core.message.Usage;
import com.claudecode.core.message.UserMessage;
import com.claudecode.core.serialization.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;

/**
 * Property-based invariants for {@link ContextTimelineFold} snapshot diffing:
 * monotonic sequence assignment, live + archive conservation across compaction
 * rewrites, and resilience to empty intermediate snapshots.
 */
class ContextTimelineFoldProperties {

    private static final Instant T0 = Instant.parse("2026-10-01T00:00:00Z");

    @Property(tries = 100)
    void nodeSequenceNumbersAreStrictlyMonotonicAcrossAppendsAndCompaction(
            @ForAll @IntRange(min = 1, max = 12) int preCompactTurns,
            @ForAll @IntRange(min = 1, max = 8) int postCompactTurns,
            @ForAll("prompts") String seedText
    ) {
        ContextTimelineFold fold = new ContextTimelineFold(ZoneOffset.UTC);
        List<Message> live = new ArrayList<>();
        for (int i = 0; i < preCompactTurns; i++) {
            live.add(new UserMessage("u-pre-" + i,
                MessageContent.ofText(seedText + " turn " + i),
                false, false, null, null, null, T0.plusSeconds(i * 4L), null, null));
            live.add(new AssistantMessage("a-pre-" + i,
                new AssistantContent("resp-pre-" + i,
                    List.of(new TextBlock("Reply " + i)), new Usage(100, 20, 0, 0),
                    "claude-sonnet-4-6", "end_turn", null),
                false, null, T0.plusSeconds(i * 4L + 1)));
            fold.sync(live);
        }

        ObjectNode preDetail = JsonUtils.getMapper().createObjectNode();
        fold.detailInto(preDetail);
        int preLiveNodes = preDetail.path("nodes").size();
        assertEquals(preCompactTurns * 2, preLiveNodes);

        // Simulate compaction rewrite replacing prior rows with boundary + summary, then new turns.
        List<Message> compacted = new ArrayList<>();
        compacted.add(new SystemMessage("b-1", "compact_boundary", "info",
            "Conversation compacted", null, T0.plusSeconds(100),
            new CompactMetadata("manual", 5_000L), null, null, null, null));
        compacted.add(new UserMessage("u-summary",
            MessageContent.ofText("Summary: condensed prior conversation."),
            false, true, null, MessageOrigin.COMPACT_SUMMARY, null, T0.plusSeconds(101), null, null));
        fold.sync(compacted);

        for (int j = 0; j < postCompactTurns; j++) {
            compacted.add(new UserMessage("u-post-" + j,
                MessageContent.ofText(seedText + " post " + j),
                false, false, null, null, null, T0.plusSeconds(200 + j * 4L), null, null));
            fold.sync(compacted);
        }

        ObjectNode detail = JsonUtils.getMapper().createObjectNode();
        fold.detailInto(detail);

        long prevSeq = -1;
        for (JsonNode node : detail.path("nodes")) {
            long seq = node.path("seq").asLong();
            assertTrue(seq > prevSeq,
                "Live surface node seq must be strictly increasing: " + prevSeq + " -> " + seq);
            prevSeq = seq;
        }

        // Every pre-compact visible node removed by compaction must be archived (within MAX_ARCHIVE_NODES).
        assertEquals(preLiveNodes, detail.path("archive").size(),
            "All pre-compact nodes must move into archive upon compaction rewrite");
        for (JsonNode archived : detail.path("archive")) {
            assertTrue(archived.path("gone").asLong(0) > 0,
                "Every archived node must carry a positive gone sequence stamp");
        }
    }

    @Provide
    Arbitrary<String> prompts() {
        return Arbitraries.strings().alpha().ofMinLength(4).ofMaxLength(24);
    }
}
