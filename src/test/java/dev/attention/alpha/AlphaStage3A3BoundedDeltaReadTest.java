package dev.attention.alpha;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class AlphaStage3A3BoundedDeltaReadTest {

    @Test void answerUsesVerifiedDeltaWithoutRecall(@TempDir Path dir) throws Exception {
        try (var s = new ToolScenario(dir)) {
            s.start();
            var original = s.fact("评审改到周四上午十点。");
            s.read("评审何时开始？");
            s.reply("周四上午十点");
            var p = s.outcome(s.receive("评审何时开始？"), "QUEUED").path("interaction");
            var material = s.lastToolResult();
            assertEquals("MATERIAL", material.path("state").asText());
            assertFalse(material.path("incomplete").asBoolean(true));
            var delta = material.get("deltas");
            assertEquals(1, delta.size());
            assertEquals(original.get("record_id"), delta.get(0).path("ref").get("record_id"));
            assertEquals("评审改到周四上午十点。", delta.get(0).path("text").asText());
            assertEquals(1, p.get("read_topics_calls").intValue());
            assertEquals(0, p.get("recall_calls").intValue());
            assertTrue(s.memory.recallRequests().isEmpty());
            assertTrue(s.memory.readRequests().stream().anyMatch(r ->
                    "HISTORY".equals(r.body().path("kind").asText()) && "CITE".equals(r.body().path("use").asText())
                            && r.body().path("targets").toString().contains(original.get("record_id").asText())));
            s.stop();
        }
    }

    @Test void deltaCapPreservesWholeUnicodeMessagesAndMarksGapBeforeSearch(@TempDir Path dir) throws Exception {
        try (var s = new ToolScenario(dir)) {
            s.start();
            var originals = new java.util.HashSet<String>();
            for (int i = 1; i <= 10; i++) {
                String text = "条目" + i + "🧭".repeat(300) + "完整结尾";
                originals.add(text);
                s.fact(text);
            }
            s.read("哪条是最早的？");
            s.search("最早一条记录");
            s.reply("已检查资料");
            s.outcome(s.receive("哪条是最早的？"), "QUEUED");
            var calls = s.foreground();
            var result = AlphaProcessHarness.MAPPER.readTree(
                    calls.get(calls.size() - 2).lastMessage().get("content").asText());
            var deltas = result.get("deltas");
            assertTrue(result.path("incomplete").asBoolean());
            assertTrue(!deltas.isEmpty() && deltas.size() <= 8);
            int points = 0;
            for (var delta : deltas) {
                String text = delta.path("text").asText();
                assertTrue(originals.remove(text), "不允许截断或重复原文");
                points += text.codePointCount(0, text.length());
            }
            assertTrue(points <= 2048);
            assertEquals(1, s.memory.recallRequests().size());
            assertEquals("SEARCHED", s.lastToolResult().path("state").asText());
            s.stop();
        }
    }
}
