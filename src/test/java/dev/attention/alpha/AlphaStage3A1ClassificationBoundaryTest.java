package dev.attention.alpha;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static dev.attention.alpha.AlphaMcpMockCloudServer.*;
import static org.junit.jupiter.api.Assertions.*;

class AlphaStage3A1ClassificationBoundaryTest {

    @Test void mixedReplyUsesOnlyEarlierFactsWhileBothFactsAreRecorded(@TempDir Path dir) throws Exception {
        try (var s = new ToolScenario(dir)) {
            s.start();
            var first = s.fact("周三例会改到十点");
            assertEquals("empty", s.next().path("type").asText());
            s.analysis("MIXED", List.of(Map.of("start", 0, "end", 9)));
            s.read("例会改到几点了？");
            s.cloud.enqueueForeground(r -> toolCallRawArgumentsResponse(
                    "mixed", "reply_current", "{\"text\":\"例会改到十点\"}", null, 700));
            s.tool("finish_without_reply", Map.of());
            s.analysis("FACT", List.of());
            var mixed = s.receive("我刚把投影仪借走了，例会改到几点了？");
            var later = s.receive("最新变更：例会取消");
            s.outcome(mixed, "QUEUED");
            s.outcome(later, "NO_REPLY");
            s.recorded(mixed);
            s.recorded(later);
            var result = s.foreground().get(2).lastMessage().path("content").asText();
            assertTrue(result.contains(first.get("record_id").asText()));
            assertTrue(result.contains("周三例会改到十点"));
            assertFalse(result.contains("例会取消"));
            assertEquals(3, s.memory.ingestRequests().size());
            s.wiki(w -> w.path("pending_count").asInt() == 3);
            assertEquals("例会改到十点", s.next().path("content").asText());
            assertEquals("empty", s.next().path("type").asText());
            s.stop();
        }
    }

    @Test void repairsMalformedSpansWithoutReingestingQuestion(@TempDir Path dir) throws Exception {
        try (var s = new ToolScenario(dir)) {
            s.start();
            s.reply("十点");
            s.analysis("MIXED", List.of(Map.of("start", 0, "end", 100)));
            s.analysis("QUESTION", List.of());
            var event = s.receive("会议几点开始？");
            s.outcome(event, "QUEUED");
            s.recorded(event);
            var calls = s.cloud.requestsForBranch("background_analysis");
            assertEquals(2, calls.size());
            assertTrue(calls.getLast().lastMessage().toString().contains("INVALID_ARGUMENT"));
            assertEquals(1, s.memory.ingestRequests().size());
            s.wiki(w -> w.path("pending_count").asInt(-1) == 0);
            s.stop();
        }
    }

    @Test void missingClassificationIsRepairedWithoutRegisteringTaskAsFact(@TempDir Path dir) throws Exception {
        try (var s = new ToolScenario(dir)) {
            s.cloud.enqueueForBranch("background_analysis", toolCallResponse(
                    "missing", "submit_analysis", Map.of("fact_spans", List.of())));
            s.analysis("TASK", List.of());
            s.reply("收到");
            s.start();
            var id = s.receive("请执行下一项任务");
            s.outcome(id, "QUEUED");
            s.recorded(id);
            assertEquals(2, s.cloud.requestsForBranch("background_analysis").size());
            assertTrue(s.next().path("action_key").asText().startsWith(id));
            s.wiki(w -> w.path("pending_count").asInt(-1) == 0);
            s.stop();
        }
    }
}
