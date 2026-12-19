package dev.attention.alpha;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static dev.attention.alpha.AlphaTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class AlphaStage3A4NativeGapRecallTest {

    @Test void scopedRecallUsesConfiguredProfileAndVerifiedDirectSources(@TempDir Path dir) throws Exception {
        try (var s = new ToolScenario(dir)) {
            s.config.put("recallProfile", "THINKING");
            s.start();
            var fact = s.fact("会费交给小陈");
            String question = "会费交给谁？";
            s.read(question);
            s.search("会费接收人");
            s.reply("小陈");
            var progress = s.outcome(s.receive(question), "QUEUED").get("interaction");
            assertEquals(1, s.memory.recallRequests().size());
            var body = s.memory.recallRequests().getFirst().body();
            assertEquals("MASTER", body.path("context").path("role").asText());
            assertEquals(groupConversationId(ALLOWED_GROUP_ID),
                    body.path("context").path("conversation_id").asText());
            assertEquals("HISTORY", body.path("kind").asText());
            assertEquals("CITE", body.path("use").asText());
            assertEquals("THINKING", body.path("profile").asText());
            assertEquals(5, body.path("limit").asInt());
            assertFalse(body.has("as_of_known_seq"));
            assertEquals("会费接收人", body.path("query").asText());
            assertEquals(1, progress.get("recall_calls").intValue());
            assertEquals(0, progress.get("cards_calls").intValue());
            assertTrue(s.memory.cardsRequests().isEmpty());
            String record = fact.get("record_id").asText();
            assertTrue(s.memory.readRequests().stream()
                    .anyMatch(r -> r.body().path("targets").toString().contains(record)));
            var sources = s.lastToolResult().get("sources");
            assertEquals(1, sources.size());
            assertEquals(record, sources.get(0).path("ref").path("record_id").asText());
            assertEquals("会费交给小陈", sources.get(0).path("text").asText());
            s.stop();
        }
    }

    @Test void rejectsInferredHitsAndCurrentQuestionAndReportsUnavailable(@TempDir Path dir) throws Exception {
        try (var s = new ToolScenario(dir)) {
            String group = groupConversationId(ALLOWED_GROUP_ID);
            String summary = s.memory.seedNonDirectRecord(group, "summary", "inferred", "派生摘要：内部秘密口径");
            String impression = s.memory.seedNonDirectRecord(group, "impression", "inferred", "派生印象：不可引用线索");
            s.start();
            s.read("谁值班？");
            s.search("值班人");
            s.reply("暂时没有一手资料");
            var q = s.receive(s.message("谁值班？"));
            s.outcome(q.get("event_id").asText(), "QUEUED");
            var result = s.lastToolResult();
            assertEquals("SEARCHED", result.get("state").asText());
            assertTrue(result.get("sources").isEmpty());
            for (String hidden : List.of(summary, impression, q.get("record_id").asText(), "内部秘密口径", "不可引用线索"))
                assertFalse(result.toString().contains(hidden));
            assertEquals("暂时没有一手资料", s.next().path("content").asText());
            s.memory.failNextRecallAttempts(2);
            s.read("明天呢？");
            s.search("明日值班");
            var p = s.outcome(s.receive("明天呢？"), "FAILED");
            assertEquals("DEPENDENCY_UNAVAILABLE", p.path("interaction").path("error_code").asText());
            assertEquals(2, p.path("interaction").path("recall_calls").asInt());
            assertEquals(3, s.memory.recallRequests().size());
            assertEquals("empty", s.next().path("type").asText());
            s.stop();
        }
    }
}
