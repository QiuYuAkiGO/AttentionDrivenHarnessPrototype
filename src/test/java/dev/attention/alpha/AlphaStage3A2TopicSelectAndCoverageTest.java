package dev.attention.alpha;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static dev.attention.alpha.AlphaMcpMockCloudServer.*;
import static org.junit.jupiter.api.Assertions.*;

class AlphaStage3A2TopicSelectAndCoverageTest {

    @Test void publishedTopicIsReadFromVerifiedGenerationWithoutRecall(@TempDir Path dir) throws Exception {
        try (var s = new ToolScenario(dir)) {
            s.start();
            var receipt = s.fact("周四评审固定在三楼会议室");
            var ref = Map.of("record_id", receipt.get("record_id"), "revision", receipt.get("revision"));
            var facts = List.of(Map.of("text", "评审在三楼会议室", "refs", List.of(ref)));
            s.cloud.enqueueForBranch("background_dream_analyze",
                    toolCallResponse("notes", "submit_notes", Map.of("notes", facts)));
            s.cloud.enqueueForBranch("background_dream_organize", toolCallResponse("pages", "submit_pages",
                    Map.of("pages", List.of(Map.of("name", "rooms", "title", "会议室",
                            "description", "评审地点", "facts", facts, "links", List.of())))));
            for (int i = 1; i < 32; i++) s.fact("评审备忘第" + i + "项");
            var published = s.wiki(w -> "PUBLISHED".equals(w.path("state").asText()));
            String question = "周四评审在哪个会议室？";
            s.read(question, "rooms");
            s.reply("在三楼会议室");
            var p = s.outcome(s.receive(question), "QUEUED").get("interaction");
            var material = s.lastToolResult();
            assertEquals(published.get("generation_id"), material.get("generation_id"));
            var part = material.path("parts").path(0);
            assertEquals("rooms", part.path("topics").path(0).path("name").asText());
            assertEquals("评审在三楼会议室", part.path("topics").path(0).path("facts").path(0).path("text").asText());
            assertEquals(receipt.get("record_id"), part.path("sources").path(0).path("ref").get("record_id"));
            assertTrue(material.get("deltas").isEmpty());
            assertEquals(1, p.get("read_topics_calls").intValue());
            assertEquals(0, p.get("recall_calls").intValue());
            assertEquals(0, p.get("cards_calls").intValue());
            assertTrue(s.memory.recallRequests().isEmpty() && s.memory.cardsRequests().isEmpty());
            assertEquals("在三楼会议室", s.next().get("content").asText());
            s.stop();
        }
    }

    @Test void rejectsUnknownPageAndSmuggledSearchBeforeAcceptingValidSelection(@TempDir Path dir)
            throws Exception {
        try (var s = new ToolScenario(dir)) {
            s.start();
            s.fact("会议室在三楼东侧");
            s.read("会议室在几楼？", "unknown");
            s.tool("read_topics", Map.of("parts", List.of(Map.of("part_id", "p", "question", "会议室在几楼？",
                    "pages", List.of(), "fact_index", 99, "search_memory", "越界搜索"))));
            s.read("会议室在几楼？");
            s.reply("三楼");
            var p = s.outcome(s.receive("会议室在几楼？"), "QUEUED");
            var calls = s.foreground();
            assertEquals(5, calls.size());
            for (int i : List.of(2, 3))
                assertTrue(calls.get(i).lastMessage().toString().contains("INVALID_ARGUMENT"));
            assertEquals("MATERIAL", s.lastToolResult().get("state").asText());
            assertEquals(1, p.get("interaction").get("read_topics_calls").intValue());
            assertTrue(s.memory.recallRequests().isEmpty());
            assertTrue(s.memory.cardsRequests().isEmpty());
            s.stop();
        }
    }
}
