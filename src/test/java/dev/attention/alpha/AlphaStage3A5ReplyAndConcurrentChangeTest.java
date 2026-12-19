package dev.attention.alpha;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static dev.attention.alpha.AlphaMcpMockCloudServer.*;
import static dev.attention.alpha.AlphaTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class AlphaStage3A5ReplyAndConcurrentChangeTest {

    @Test void verifiedSourceIsVisibleButReplyCannotInjectCitationList(@TempDir Path dir) throws Exception {
        try (var s = new ToolScenario(dir)) {
            s.start();
            var fact = s.fact("钥匙放在门卫室");
            s.read("钥匙在哪？");
            String bogus = "f".repeat(64);
            s.tool("reply_current", Map.of("text", "伪造引用", "source_refs",
                    List.of(Map.of("record_id", bogus, "revision", 1))));
            s.reply("钥匙在门卫室");
            s.outcome(s.receive("钥匙在哪？"), "QUEUED");
            var calls = s.foreground();
            assertEquals(4, calls.size());
            var material = calls.get(2).lastMessage().path("content").asText();
            assertTrue(material.contains(fact.get("record_id").asText()));
            assertFalse(material.contains(bogus));
            assertTrue(calls.getLast().lastMessage().toString().contains("INVALID_ARGUMENT"));
            var send = s.next();
            assertEquals("钥匙在门卫室", send.path("content").asText());
            assertEquals("[]", send.path("source_refs").toString());
            assertEquals("empty", s.next().path("type").asText());
            s.stop();
        }
    }

    @Test void retractionBeforeCommitDiscardsLateModelReply(@TempDir Path dir) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var s = new ToolScenario(dir)) {
            s.start();
            String record = s.fact("口令为 RED-999").get("record_id").asText();
            s.read("口令是什么？");
            s.cloud.enqueueForeground(req -> {
                entered.countDown();
                try { release.await(12, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return toolCallResponse("late", "reply_current", Map.of("text", "RED-999"));
            });
            s.read("口令是什么？");
            s.reply("口令已作废");
            String event = s.receive("口令是什么？");
            try {
                assertTrue(entered.await(8, TimeUnit.SECONDS));
                assertTrue(s.lastToolResult().toString().contains("RED-999"));
                var retract = Stage2TestSupport.correctNode("group", ALLOWED_GROUP_ID, "200999", "cmd-a5-ret",
                        record, 1L, "RETRACT", null, "口令作废");
                assertEquals("DURABLE", s.send(retract.toString()).path("state").asText());
            } finally {
                release.countDown();
            }
            var queued = s.outcome(event, "QUEUED");
            assertEquals(1, queued.get("actions").size());
            assertFalse(s.foreground().getLast().rawBody().contains("RED-999"));
            var send = s.next();
            assertEquals("口令已作废", send.path("content").asText());
            assertFalse(send.path("source_refs").toString().contains(record));
            assertEquals("empty", s.next().path("type").asText());
            s.stop();
        }
    }
}
