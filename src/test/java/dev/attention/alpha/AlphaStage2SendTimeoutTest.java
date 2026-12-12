package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段二契约第 8–9 节（#ai-memory-harness:#10）：适配器 10 秒回执期限、{@code UNKNOWN} 不重置计时、
 * 超时自动结算 {@code FAILED/SEND_TIMEOUT} 并仅记一次 {@code ERROR}、迟到回执不改判与跨重启延续截止时刻。
 */
class AlphaStage2SendTimeoutTest {

    /**
     * 正例：10 秒期限内先回报 {@code UNKNOWN} 仍维持 {@code ATTEMPTED}，随后收到 {@code SUCCESS} 或
     * {@code REJECTED} 立即按适配器凭据结算，且不产生 {@code SEND_TIMEOUT} 错误日志。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void settlesSuccessAndRejectedWithinTenSecondsAfterIntermediateUnknown(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server mem = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID)) {
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", mem.baseUrl(), "mock", null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                // 1. 第一条动作：UNKNOWN 后在期限内收到 SUCCESS -> SENT。
                String ev1 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-to-ok-1",
                                "2026-12-07T10:00:00Z", "2026-12-07T10:00:01Z", "期限内成功测试", null)),
                        TIMEOUT).path("event_id").asText();
                pollProgress(harness, ev1, n -> n.path("actions").size() >= 1, Duration.ofSeconds(10));
                String key1 = harness.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT)
                        .path("action_key").asText();

                JsonNode unk = harness.sendAndReadJson(
                        sendResultJson("group", ALLOWED_GROUP_ID, key1, "UNKNOWN", null, null), TIMEOUT);
                assertEquals("ATTEMPTED", unk.path("delivery").asText(), "UNKNOWN 无成败凭据，须保持 ATTEMPTED");

                JsonNode ok = harness.sendAndReadJson(
                        sendResultJson("group", ALLOWED_GROUP_ID, key1, "SUCCESS", "qq-within-10s", null), TIMEOUT);
                assertEquals("SENT", ok.path("delivery").asText());
                assertEquals("qq-within-10s", ok.path("message_id").asText());

                // 2. 第二条动作：期限内收到 REJECTED -> 立即 FAILED 并保留适配器原错误码。
                String ev2 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("private", ALLOWED_PRIVATE_PEER_ID, ALLOWED_PRIVATE_PEER_ID, "m-to-rej-1",
                                "2026-12-07T10:00:05Z", "2026-12-07T10:00:06Z", "期限内拒绝测试", null)),
                        TIMEOUT).path("event_id").asText();
                pollProgress(harness, ev2, n -> n.path("actions").size() >= 1, Duration.ofSeconds(10));
                String key2 = harness.sendAndReadJson(nextSendJson("private", ALLOWED_PRIVATE_PEER_ID), TIMEOUT)
                        .path("action_key").asText();

                JsonNode rej = harness.sendAndReadJson(
                        sendResultJson("private", ALLOWED_PRIVATE_PEER_ID, key2, "REJECTED", null, "CHANNEL_RATE_LIMIT"),
                        TIMEOUT);
                assertEquals("FAILED", rej.path("delivery").asText());
                assertEquals("CHANNEL_RATE_LIMIT", rej.path("channel_code").asText());

                assertTrue(findTimeoutErrorLogs(harness, key1).isEmpty());
                assertTrue(findTimeoutErrorLogs(harness, key2).isEmpty());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：交给适配器超过 10 秒仍无有效凭据（中途 {@code UNKNOWN} 不延长计时），自动结算为
     * {@code FAILED/SEND_TIMEOUT} 并仅在 stderr 输出一条 {@code ERROR} JSON；迟到回执不能改判，
     * 其他动作继续正常交付，重启后不重发且不重复记错。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void timesOutAfterTenSecondsLogsSingleErrorRejectsLateReceiptAndDoesNotRepeatOnRestart(@TempDir Path tempDir)
            throws Exception {
        try (Stage2MockMemoryV2Server mem = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID)) {
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", mem.baseUrl(), "mock", null));
            String evTimeout;
            String actionKey;

            try (AlphaProcessHarness run1 = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", run1.readStdoutJson(TIMEOUT).path("type").asText());

                evTimeout = run1.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-to-exp-1",
                                "2026-12-07T10:10:00Z", "2026-12-07T10:10:01Z", "十秒超时测试", null)),
                        TIMEOUT).path("event_id").asText();
                pollProgress(run1, evTimeout, n -> n.path("actions").size() >= 1, Duration.ofSeconds(10));
                long deliveredAtNanos = System.nanoTime();
                actionKey = run1.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT)
                        .path("action_key").asText();

                // 在交付约 5 秒时上报 UNKNOWN：若实现提前失败或被 UNKNOWN 重置为再等 10 秒（约 15 秒才超时），均可被时间窗口区分。
                Thread.sleep(5_000);
                assertTrue(findTimeoutErrorLogs(run1, actionKey).isEmpty(), "交付 5 秒内不得提前超时");
                assertEquals("ATTEMPTED", run1.sendAndReadJson(
                        sendResultJson("group", ALLOWED_GROUP_ID, actionKey, "UNKNOWN", null, null), TIMEOUT)
                        .path("delivery").asText());

                // 不再发任何请求，在首次交付起计 13 秒内（给进程调度留 3 秒余量，远早于 UNKNOWN 续时后的 15 秒）须自动结算超时。
                long remainingMs = Math.max(1_000L, 13_000L - Duration.ofNanos(System.nanoTime() - deliveredAtNanos).toMillis());
                JsonNode errLog = pollTimeoutErrorLog(run1, actionKey, Duration.ofMillis(remainingMs));
                long elapsedMs = Duration.ofNanos(System.nanoTime() - deliveredAtNanos).toMillis();
                assertNotNull(errLog, "超过 10 秒无有效回执应在原截止窗口内自动结算并输出 SEND_TIMEOUT ERROR（UNKNOWN 不得续时）");
                assertTrue(elapsedMs >= 9_800L && elapsedMs <= 13_000L,
                        "超时结算时刻须落在首次交付后 [9.8s, 13.0s] 窗口内，实际为 " + elapsedMs + "ms");
                assertEquals("ERROR", errLog.path("level").asText());
                assertEquals("SEND_TIMEOUT", errLog.path("code").asText());
                assertEquals(actionKey, errLog.path("action_key").asText());

                JsonNode prog = run1.sendAndReadJson(progressJson(evTimeout), TIMEOUT);
                assertEquals("FAILED", prog.path("actions").get(0).path("delivery").asText());
                assertEquals("SEND_TIMEOUT", prog.path("actions").get(0).path("channel_code").asText());

                // 迟到的 SUCCESS 回执不得改判为 SENT，也不得追加第二条 ERROR。
                JsonNode late = run1.sendAndReadJson(
                        sendResultJson("group", ALLOWED_GROUP_ID, actionKey, "SUCCESS", "qq-too-late", null),
                        TIMEOUT);
                assertEquals("FAILED", late.path("delivery").asText());
                assertEquals("SEND_TIMEOUT", late.path("channel_code").asText());
                assertEquals(1, findTimeoutErrorLogs(run1, actionKey).size(), "单次超时只记录一条 ERROR");

                // 超时只结束本次发送，其他会话动作仍正常交付。
                String evOther = run1.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("private", ALLOWED_PRIVATE_PEER_ID, ALLOWED_PRIVATE_PEER_ID, "m-to-other-1",
                                "2026-12-07T10:10:20Z", "2026-12-07T10:10:21Z", "其他动作继续", null)),
                        TIMEOUT).path("event_id").asText();
                pollProgress(run1, evOther, n -> n.path("actions").size() >= 1, Duration.ofSeconds(10));
                String otherKey = run1.sendAndReadJson(nextSendJson("private", ALLOWED_PRIVATE_PEER_ID), TIMEOUT)
                        .path("action_key").asText();
                assertEquals("SENT", run1.sendAndReadJson(
                        sendResultJson("private", ALLOWED_PRIVATE_PEER_ID, otherKey, "SUCCESS", "qq-other-ok", null),
                        TIMEOUT).path("delivery").asText());

                run1.closeStdin();
                assertEquals(0, run1.waitForExit(TIMEOUT));
            }

            // 重启后该已超时动作保持 FAILED/SEND_TIMEOUT、不重发且不再重复记录 ERROR。
            try (AlphaProcessHarness run2 = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", run2.readStdoutJson(TIMEOUT).path("type").asText());
                assertEquals("empty", run2.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT)
                        .path("type").asText());
                JsonNode prog2 = run2.sendAndReadJson(progressJson(evTimeout), TIMEOUT);
                assertEquals("FAILED", prog2.path("actions").get(0).path("delivery").asText());
                assertEquals("SEND_TIMEOUT", prog2.path("actions").get(0).path("channel_code").asText());
                assertTrue(findTimeoutErrorLogs(run2, actionKey).isEmpty(), "重启后不得重复记错");

                run2.closeStdin();
                assertEquals(0, run2.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 在当前进程的 stderr 行中筛选指定 {@code action_key} 的 {@code SEND_TIMEOUT} 错误日志。
     *
     * @param harness   进程夹具
     * @param actionKey 动作稳定键
     * @return 匹配的 JSON 节点列表
     */
    private static List<JsonNode> findTimeoutErrorLogs(AlphaProcessHarness harness, String actionKey) {
        return harness.stderrLines().stream()
                .map(line -> {
                    try {
                        return AlphaProcessHarness.MAPPER.readTree(line);
                    } catch (Exception ignored) {
                        return null;
                    }
                })
                .filter(n -> n != null
                        && "SEND_TIMEOUT".equals(n.path("code").asText())
                        && actionKey.equals(n.path("action_key").asText()))
                .toList();
    }

    /**
     * 轮询等待 stderr 出现指定 {@code action_key} 的 {@code SEND_TIMEOUT} 错误日志。
     *
     * @param harness   进程夹具
     * @param actionKey 动作稳定键
     * @param timeout   最长等待时长
     * @return 首条匹配的 JSON 节点，超时返回 {@code null}
     * @throws InterruptedException 等待被中断时抛出
     */
    private static JsonNode pollTimeoutErrorLog(AlphaProcessHarness harness, String actionKey, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            List<JsonNode> found = findTimeoutErrorLogs(harness, actionKey);
            if (!found.isEmpty()) {
                return found.getFirst();
            }
            Thread.sleep(150);
        }
        return null;
    }
}
