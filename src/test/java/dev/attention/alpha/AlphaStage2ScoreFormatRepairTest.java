package dev.attention.alpha;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static dev.attention.alpha.AlphaMcpMockCloudServer.*;
import static dev.attention.alpha.AlphaTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class AlphaStage2ScoreFormatRepairTest {

    /** 旧评分输出和不完整工具参数都不能提交。纠错沿用冻结现场，第三次才成功。 */
    @Test void repairsInvalidOutputOnOriginalBranch(@TempDir Path dir) throws Exception {
        try (var s = new ToolScenario(dir)) {
            s.cloud.enqueueForeground(plainTextResponse("{\"scores\":[]}"));
            s.cloud.enqueueForeground(toolCallRawArgumentsResponse("bad", "reply_current", "{", null, 0));
            s.reply("修复完毕");
            s.start();
            var event = s.receive("测试格式修复");
            s.outcome(event, "QUEUED");
            var requests = s.foreground();
            assertEquals(3, requests.size());
            for (int i = 0; i < 3; i++) {
                var req = requests.get(i);
                assertEquals(requests.getFirst().firstUserContent(), req.firstUserContent());
                assertEquals(requests.getFirst().systemPrompt(), req.systemPrompt());
                assertEquals(i + 2, req.body().path("messages").size());
                assertEquals("user", req.lastMessage().path("role").asText());
            }
            assertEquals(1, s.memory.ingestRequests().size());
            assertEquals("修复完毕", s.next().path("content").asText());
            assertEquals("empty", s.next().path("type").asText());
            s.stop();
        }
    }

    /** 两个退役的配置键，即使值曾合法也必须在启动前被拒绝。 */
    @Test void rejectsLegacyScoreConfiguration(@TempDir Path dir) throws Exception {
        for (var entry : Map.of("maxScoreAttempts", "2", "scoreProtocolVersion", "3").entrySet()) {
            try (var s = new ToolScenario(dir)) {
                s.config.put(entry.getKey(), entry.getValue());
                var path = writeConfig(dir.resolve("bad.properties"), s.config);
                try (var run = AlphaProcessHarness.start(path, dir, Stage2TestSupport.stage2Env())) {
                    assertNotEquals(0, run.waitForExit(TIMEOUT));
                    assertTrue(run.stdoutText().isEmpty());
                    var fatal = run.lastStderrFatalJson();
                    assertEquals("INVALID_CONFIG", fatal.path("code").asText());
                    assertEquals(entry.getKey(), fatal.path("field").asText());
                    assertTrue(s.cloud.requests().isEmpty());
                }
            }
        }
    }

    /** 崩溃时未提交的诊断不进入新分支。耗尽预算后跨重启也不得无限重试。 */
    @Test void restartDiscardsStaleRepairAndKeepsTerminalFailure(@TempDir Path dir) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var s = new ToolScenario(dir)) {
            s.cloud.enqueueForeground(plainTextResponse("过时草稿"));
            s.cloud.enqueueForeground(req -> {
                entered.countDown();
                try { release.await(15, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return toolCallResponse("late", "reply_current", Map.of("text", "过时回复"));
            });
            s.start();
            var event = s.receive("请重新核验");
            try {
                assertTrue(entered.await(8, TimeUnit.SECONDS));
                s.crash();
            } finally {
                release.countDown();
            }
            s.reply("恢复后的回复");
            s.start();
            s.outcome(event, "QUEUED");
            assertEquals(2, s.foreground().getLast().body().path("messages").size());
            assertEquals("恢复后的回复", s.next().path("content").asText());
            for (int i = 0; i < 3; i++) s.cloud.enqueueForeground(plainTextResponse("非法输出"));
            var failed = s.receive("耗尽格式修复预算");
            var p = s.outcome(failed, "FAILED");
            assertEquals("MODEL_OUTPUT_INVALID", p.path("interaction").path("error_code").asText());
            assertTrue(p.path("actions").isEmpty());
            int calls = s.foreground().size();
            s.stop();
            s.reply("继续服务");
            s.start();
            s.outcome(failed, "FAILED");
            s.outcome(s.receive("新消息"), "QUEUED");
            assertEquals(calls + 1, s.foreground().size());
            assertEquals("继续服务", s.next().path("content").asText());
            assertEquals("empty", s.next().path("type").asText());
            s.stop();
        }
    }
}
