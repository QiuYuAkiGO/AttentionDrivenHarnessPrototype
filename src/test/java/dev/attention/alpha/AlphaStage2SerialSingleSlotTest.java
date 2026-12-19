package dev.attention.alpha;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.attention.alpha.AlphaMcpMockCloudServer.*;
import static org.junit.jupiter.api.Assertions.*;

class AlphaStage2SerialSingleSlotTest {

    @Test void modelSlotSerializesForegroundAndAnalysis(@TempDir Path dir) throws Exception {
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        try (var s = new ToolScenario(dir)) {
            for (var branch : List.of("foreground", "background_analysis")) {
                s.cloud.setBranchFallback(branch, req -> {
                    peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                    try {
                        Thread.sleep(150);
                        return branch.equals("foreground")
                                ? toolCallResponse(s.cloud.nextCallId(), "reply_current", Map.of("text", "完成"))
                                : toolCallResponse(s.cloud.nextCallId(), "submit_analysis",
                                        Map.of("kind", "QUESTION", "fact_spans", List.of()));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return httpErrorResponse(503, "Interrupted");
                    } finally {
                        active.decrementAndGet();
                    }
                });
            }
            s.start();
            var first = s.receive("串行任务一");
            var second = s.receive("串行任务二");
            for (String id : List.of(first, second)) {
                s.outcome(id, "QUEUED");
                s.recorded(id);
                assertTrue(s.next().path("action_key").asText().startsWith(id));
            }
            assertEquals(1, peak.get());
            assertEquals(2, s.foreground().size());
            assertEquals(2, s.cloud.requestsForBranch("background_analysis").size());
            assertEquals(s.foreground().getFirst().systemPrompt(), s.foreground().getLast().systemPrompt());
            assertTrue(s.cloud.requests().stream().noneMatch(r -> "legacy_or_unknown".equals(r.branch())));
            s.stop();
        }
    }

    /** 普通任务在当前清单步提交后取得焦点，取代旧评分抢占和 30 秒冷却。 */
    @Test void normalArrivalWaitsForCommittedStepThenRunsBeforeNextStep(@TempDir Path dir) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var s = new ToolScenario(dir)) {
            s.cloud.enqueueForeground(req -> {
                entered.countDown();
                try { release.await(15, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return toolCallResponse("first", "append_current", Map.of("index", 0));
            });
            s.reply("普通回复");
            s.tool("append_current", Map.of("index", 1));
            s.start();
            var checklist = s.message("基础清单");
            checklist.putObject("attention").put("type", "checklist").putArray("items").add("步1").add("步2");
            String id = s.receive(checklist).get("event_id").asText();
            String normal;
            try {
                assertTrue(entered.await(8, TimeUnit.SECONDS));
                normal = s.receive("普通问题");
                assertEquals(1, s.foreground().size());
            } finally {
                release.countDown();
            }
            s.outcome(normal, "QUEUED");
            var done = s.await(id, n -> "DONE".equals(n.path("state").asText()));
            assertEquals(2, done.path("committed_count").asInt());
            for (String text : List.of("步1", "普通回复", "步2"))
                assertEquals(text, s.next().path("content").asText());
            assertEquals(3, s.foreground().size());
            s.stop();
        }
    }
}
