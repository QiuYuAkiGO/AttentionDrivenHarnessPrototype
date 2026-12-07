package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段二契约第 5 节（#ai-memory-harness:#8）：评分 JSON 同分支限次修复、
 * {@code maxScoreAttempts} 配置校验、耗尽后 {@code FATAL / SCORE_FORMAT_EXHAUSTED} 与实例继续运行。
 */
class AlphaStage2ScoreFormatRepairTest {

    /**
     * 正例：缺省 {@code maxScoreAttempts=3} 下，前两次分别返回带 Markdown 围栏的非法 JSON 与越界分值，
     * 第三次在同一评分分支内修复合格并整批采纳，校验消息前缀延续、错误原文与诊断反馈及单槽串行。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void repairsInvalidScoreJsonInSameBranchWithinDefaultThreeAttempts(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server mem = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage2MockCloudServer cloud = new Stage2MockCloudServer()) {
            String grpConv = groupConversationId(ALLOWED_GROUP_ID);
            String evId = MockMemoryV2Server.computeEventId(grpConv, "m-score-repair-1");

            String badAttempt1 = "```json\n{\"scores\":[]}\n```";
            String badAttempt2 = "{\"scores\":[{\"eventId\":\"" + evId + "\","
                    + "\"baseImportance\":150,\"baseUrgency\":40,"
                    + "\"importanceRatePerMin\":0,\"urgencyRatePerMin\":0,\"validMinutes\":10}]}";
            cloud.enqueueRawScoreResponse(badAttempt1);
            cloud.enqueueRawScoreResponse(badAttempt2);

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            // 不显式配置 maxScoreAttempts，验证缺省总次数为 3（首次 + 最多两次修复）。
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                ObjectNode msg = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-score-repair-1",
                        "2026-12-07T09:00:00Z", "2026-12-07T09:00:01Z", "请安排本周评审", null);
                assertEquals("DURABLE", harness.sendAndReadJson(
                        AlphaProcessHarness.MAPPER.writeValueAsString(msg), TIMEOUT).path("state").asText());

                JsonNode done = pollProgress(harness, evId,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(15));
                assertEquals("DONE", done.path("state").asText());

                List<Stage2MockCloudServer.RecordedModelCall> scoreCalls = cloud.calls().stream()
                        .filter(c -> "score_batch".equals(c.operation()))
                        .toList();
                assertEquals(3, scoreCalls.size(), "缺省 3 次应完成 1 次首评 + 2 次同分支修复");
                assertEquals(1, cloud.maxConcurrentCalls(), "修复调用须保持全局单推理槽");

                JsonNode msgs1 = scoreCalls.get(0).body().path("messages");
                JsonNode msgs2 = scoreCalls.get(1).body().path("messages");
                JsonNode msgs3 = scoreCalls.get(2).body().path("messages");
                assertEquals("json_object", scoreCalls.get(0).body().path("response_format").path("type").asText());

                // 第 2 轮须原样延续第 1 轮消息，并追加第 1 轮助手错误原文与校验反馈。
                assertEquals(msgs1.size() + 2, msgs2.size());
                for (int i = 0; i < msgs1.size(); i++) {
                    assertEquals(msgs1.get(i), msgs2.get(i), "第 2 轮须保留同一评分分支前缀与首轮请求");
                }
                assertEquals("assistant", msgs2.get(msgs1.size()).path("role").asText());
                assertEquals(badAttempt1, msgs2.get(msgs1.size()).path("content").asText());
                assertEquals("user", msgs2.get(msgs1.size() + 1).path("role").asText());
                assertFalse(msgs2.get(msgs1.size() + 1).path("content").asText().isBlank());

                // 第 3 轮须延续第 2 轮消息，并追加第 2 轮越界原文与指出 baseImportance 约束的反馈。
                assertEquals(msgs2.size() + 2, msgs3.size());
                for (int i = 0; i < msgs2.size(); i++) {
                    assertEquals(msgs2.get(i), msgs3.get(i), "第 3 轮须保留前两轮完整分支对话");
                }
                assertEquals("assistant", msgs3.get(msgs2.size()).path("role").asText());
                assertEquals(badAttempt2, msgs3.get(msgs2.size()).path("content").asText());
                assertTrue(msgs3.get(msgs2.size() + 1).path("content").asText().contains("baseImportance"),
                        "校验反馈须指出具体出错字段 baseImportance");

                assertTrue(findFatalLogs(harness, "SCORE_FORMAT_EXHAUSTED").isEmpty(),
                        "修复成功时不应输出 SCORE_FORMAT_EXHAUSTED 致命日志");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：非法 {@code maxScoreAttempts} 在启动前报 {@code INVALID_CONFIG/field=maxScoreAttempts}；
     * 耗尽配置次数后仅输出一条不含原文/凭据的 {@code FATAL / SCORE_FORMAT_EXHAUSTED}，同批重启不重评，
     * 且实例保持存活并能继续处理其他会话工作。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void rejectsInvalidMaxScoreAttemptsAndLogsFatalOnceWithoutStoppingOtherWork(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server mem = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage2MockCloudServer cloud = new Stage2MockCloudServer()) {
            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());

            // 1. 非法配置值 0 须在 ready 前被拒绝并指出 field=maxScoreAttempts。
            Map<String, String> badCfgMap = stage2Config("state-bad", mem.baseUrl(), "cloud", modelCfg.getFileName().toString());
            badCfgMap.put("maxScoreAttempts", "0");
            Path badCfg = writeConfig(tempDir.resolve("bad-attempts.properties"), badCfgMap);
            try (AlphaProcessHarness bad = AlphaProcessHarness.start(badCfg, tempDir, stage2Env())) {
                assertNotEquals(0, bad.waitForExit(TIMEOUT));
                assertTrue(bad.stdoutLines().isEmpty());
                JsonNode fatal = bad.lastStderrFatalJson();
                assertEquals("INVALID_CONFIG", fatal.path("code").asText());
                assertEquals("maxScoreAttempts", fatal.path("field").asText());
            }

            // 2. 配置 maxScoreAttempts=2，两次均返回不合格 JSON 触发耗尽。
            String grpConv = groupConversationId(ALLOWED_GROUP_ID);
            String evFail = MockMemoryV2Server.computeEventId(grpConv, "m-score-exhaust-1");
            String secretMarker = "敏感原文哨兵-绝不进致命日志";
            cloud.enqueueRawScoreResponse("not-a-json-object");
            cloud.enqueueRawScoreResponse("{\"scores\":[{\"eventId\":\"" + evFail + "\","
                    + "\"baseImportance\":999,\"baseUrgency\":10,"
                    + "\"importanceRatePerMin\":0,\"urgencyRatePerMin\":0,\"validMinutes\":10}]}");

            Map<String, String> cfgMap = stage2Config("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString());
            cfgMap.put("maxScoreAttempts", "2");
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"), cfgMap);

            String scoreId;
            try (AlphaProcessHarness run1 = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", run1.readStdoutJson(TIMEOUT).path("type").asText());

                ObjectNode failMsg = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-score-exhaust-1",
                        "2026-12-07T09:10:00Z", "2026-12-07T09:10:01Z", secretMarker, null);
                assertEquals("DURABLE", run1.sendAndReadJson(
                        AlphaProcessHarness.MAPPER.writeValueAsString(failMsg), TIMEOUT).path("state").asText());

                JsonNode fatalLog = pollFatalLog(run1, "SCORE_FORMAT_EXHAUSTED", Duration.ofSeconds(12));
                assertNotNull(fatalLog, "耗尽次数后须在 stderr 输出 SCORE_FORMAT_EXHAUSTED 致命 JSON 日志");
                assertEquals("FATAL", fatalLog.path("level").asText());
                assertEquals("SCORE_FORMAT_EXHAUSTED", fatalLog.path("code").asText());
                assertEquals(2, fatalLog.path("attempts").asInt());
                scoreId = fatalLog.path("score_id").asText();
                assertFalse(scoreId.isBlank());
                assertTrue(fatalLog.path("field").asText().contains("baseImportance"));
                String fatalRaw = fatalLog.toString();
                assertFalse(fatalRaw.contains(secretMarker), "致命日志不得包含原文");
                assertFalse(fatalRaw.contains(TOKEN_VALUE), "致命日志不得包含凭据");

                // 原始任务不得被标为 FAILED，且实例仍存活并可继续完成其他会话任务。
                JsonNode progFail = run1.sendAndReadJson(progressJson(evFail), TIMEOUT);
                assertNotEquals("FAILED", progFail.path("state").asText());
                assertNotEquals("DONE", progFail.path("state").asText());

                ObjectNode otherMsg = receiveNode("private", ALLOWED_PRIVATE_PEER_ID, ALLOWED_PRIVATE_PEER_ID, "m-other-ok-1",
                        "2026-12-07T09:10:05Z", "2026-12-07T09:10:06Z", "无关会话正常任务", null);
                String evOther = run1.sendAndReadJson(
                        AlphaProcessHarness.MAPPER.writeValueAsString(otherMsg), TIMEOUT).path("event_id").asText();
                JsonNode doneOther = pollProgress(run1, evOther,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(12));
                assertEquals("DONE", doneOther.path("state").asText());

                long grpScoreCount = cloud.calls().stream()
                        .filter(c -> "score_batch".equals(c.operation()) && c.rawBody().contains(evFail))
                        .count();
                assertEquals(2L, grpScoreCount, "耗尽后同批不得再发起额外评分请求");
                assertEquals(1, findFatalLogs(run1, "SCORE_FORMAT_EXHAUSTED").size(), "同次耗尽只记录一次致命日志");

                run1.closeStdin();
                assertEquals(0, run1.waitForExit(TIMEOUT));
            }

            // 3. 同目录重启后，已作废的同批评分不得重新拉起，也不得重复记错。
            long beforeRestartCalls = cloud.calls().stream()
                    .filter(c -> "score_batch".equals(c.operation()) && c.rawBody().contains(evFail))
                    .count();
            try (AlphaProcessHarness run2 = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", run2.readStdoutJson(TIMEOUT).path("type").asText());
                Thread.sleep(1500);
                long afterRestartCalls = cloud.calls().stream()
                        .filter(c -> "score_batch".equals(c.operation()) && c.rawBody().contains(evFail))
                        .count();
                assertEquals(beforeRestartCalls, afterRestartCalls, "重启后不得重开已作废的评分操作");
                assertTrue(findFatalLogs(run2, "SCORE_FORMAT_EXHAUSTED").isEmpty(), "重启后不得重复输出同一致命日志");
                run2.closeStdin();
                assertEquals(0, run2.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 在当前进程的 stderr 行中筛选指定错误码的结构化日志 JSON。
     *
     * @param harness 进程夹具
     * @param code    预期错误码
     * @return 匹配的 JSON 节点列表
     */
    private static List<JsonNode> findFatalLogs(AlphaProcessHarness harness, String code) {
        return harness.stderrLines().stream()
                .map(line -> {
                    try {
                        return AlphaProcessHarness.MAPPER.readTree(line);
                    } catch (Exception ignored) {
                        return null;
                    }
                })
                .filter(n -> n != null && code.equals(n.path("code").asText()))
                .toList();
    }

    /**
     * 轮询等待 stderr 出现指定错误码的结构化日志 JSON。
     *
     * @param harness 进程夹具
     * @param code    预期错误码
     * @param timeout 最长等待时长
     * @return 首条匹配的 JSON 节点，超时返回 {@code null}
     * @throws InterruptedException 等待被中断时抛出
     */
    private static JsonNode pollFatalLog(AlphaProcessHarness harness, String code, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            List<JsonNode> found = findFatalLogs(harness, code);
            if (!found.isEmpty()) {
                return found.getFirst();
            }
            Thread.sleep(100);
        }
        return null;
    }
}
