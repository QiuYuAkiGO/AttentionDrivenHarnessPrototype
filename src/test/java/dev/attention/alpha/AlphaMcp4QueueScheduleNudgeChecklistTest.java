package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static dev.attention.alpha.AlphaMcpMockCloudServer.toolCallResponse;
import static dev.attention.alpha.AlphaMcpTestSupport.*;
import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code alpha-tools/1} 核心契约 M4：队列与受信时间窗、普通预约 {@code defer_current}、
 * 纯文字催办 {@code attach_nudge}、分步清单 {@code append_current} 及重启续跑。
 *
 * <p>对应规范 {@code 01-alpha.md} §2.2、{@code 02-mcp.md} §4、{@code 03-model.md} §3.2。
 */
class AlphaMcp4QueueScheduleNudgeChecklistTest {

    /**
     * 正例：普通消息带明示提醒原文时，首次处理调用 {@code defer_current} 登记一次预约唤醒（{@code outcome=SCHEDULED}，
     * 暂不发送）；到点后自动唤醒进入 {@code foreground_directed} 分支（工具集不含 {@code defer_current} 与
     * {@code finish_without_reply}），调用 {@code reply_current} 完成送达。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void deferCurrentSchedulesWakeAndDirectedBranchDeliversReminder(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            // 相对时间从消息接收时刻算起，不能把启动 JVM 和握手耗时计入提醒窗口。
            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "defer_current", Map.of(
                    "request", Map.of("start", 0, "end", 8),
                    "after_seconds", 5,
                    "lead_seconds", 0)));
            cloud.enqueueForeground(toolCallResponse(
                    cloud.nextCallId(), "reply_current", Map.of("text", "到点了，该交表啦。")));

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                Instant received = Instant.now();
                String nowIso = received.toString();
                String eventId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m4-defer", "5秒后提醒我交表", nowIso, nowIso)),
                        TIMEOUT).path("event_id").asText();

                JsonNode scheduled = pollProgress(harness, eventId,
                        n -> "SCHEDULED".equals(n.path("interaction").path("outcome").asText()), TIMEOUT);
                assertEquals("SCHEDULED", scheduled.path("interaction").path("outcome").asText());
                assertEquals("empty", harness.sendAndReadJson(nextSendJson(), TIMEOUT).path("type").asText());
                JsonNode queued = pollProgress(harness, eventId,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()),
                        Duration.ofSeconds(15));
                assertEquals("QUEUED", queued.path("interaction").path("outcome").asText());
                assertFalse(Instant.now().isBefore(received.plusSeconds(5)));
                var calls = cloud.requestsForBranch("foreground");
                assertEquals(2, calls.size());
                var tools = calls.getLast().toolNames();
                assertFalse(tools.contains("defer_current"), "已唤醒的提醒不得再次推迟");
                assertFalse(tools.contains("finish_without_reply"), "到点提醒分支不得静默结束");
                assertTrue(tools.contains("reply_current"));

                JsonNode next = harness.sendAndReadJson(nextSendJson(), TIMEOUT);
                assertEquals("到点了，该交表啦。", next.path("content").asText());
                assertEquals("empty", harness.sendAndReadJson(nextSendJson(), TIMEOUT).path("type").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 正例：存在同会话显式关联在办任务时，后续纯催办消息调用 {@code attach_nudge({target})}
     * 登记催办关联（{@code outcome=ATTACHED}），不产生新的外发消息。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void attachNudgeLinksToExplicitInProgressTaskWithoutSending(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            // 第一条作为在办预约任务（未来 120 秒才唤醒，保持未结束），第二条显式关联到它并调用 attach_nudge。
            String nowIso = Instant.now().toString();
            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "defer_current", Map.of(
                    "request", Map.of("start", 0, "end", 10),
                    "after_seconds", 120,
                    "lead_seconds", 0)));
            cloud.enqueueForeground(req -> {
                assertTrue(req.toolNames().contains("attach_nudge"), "存在同会话显式关联时应开放 attach_nudge");
                // 从 user 载荷中读取宿主提供的显式关联目标。
                try {
                    JsonNode user = AlphaProcessHarness.MAPPER.readTree(req.firstUserContent());
                    String target = user.path("nudge_targets").get(0).path("target").asText();
                    return toolCallResponse(cloud.nextCallId(), "attach_nudge", Map.of("target", target));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String baseEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m4-base", "两分钟后提醒我发周报", nowIso, nowIso)),
                        TIMEOUT).path("event_id").asText();
                pollProgress(harness, baseEv,
                        n -> "SCHEDULED".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);

                String nudgeEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupAttentionReceiveNode("m-m4-nudge", "催一下进展", nowIso, nowIso,
                                "message", List.of(baseEv), null, null, null)),
                        TIMEOUT).path("event_id").asText();

                JsonNode attached = pollProgress(harness, nudgeEv,
                        n -> "ATTACHED".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                assertEquals("ATTACHED", attached.path("interaction").path("outcome").asText());
                assertTrue(attached.path("actions").isEmpty(), "纯催办不产生新外发动作");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 正例：2 项分步清单在提交第 0 项（{@code append_current({index:0})}）并完成送达后重启 Alpha，
     * 重启后仅续跑第 1 项（{@code append_current({index:1})}），绝不重发第 0 项，两项均按受信原文交付。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void checklistCommitsItemByItemAndResumesFromUncommittedIndexAfterRestart(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            // 第一步故意先传错序号 index=1 触发 INVALID_ARGUMENT 反例，再纠正为 index=0。
            String wrongIdxId = cloud.nextCallId();
            cloud.enqueueForeground(toolCallResponse(wrongIdxId, "append_current", Map.of("index", 1)));
            cloud.enqueueForeground(req -> {
                assertTrue(req.lastMessage().path("content").asText().contains("INVALID_ARGUMENT"),
                        "跳号调用 append_current 须返回 INVALID_ARGUMENT");
                return toolCallResponse(cloud.nextCallId(), "append_current", Map.of("index", 0));
            });

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));
            String nowIso = Instant.now().toString();
            String eventId;

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                eventId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupAttentionReceiveNode("m-m4-list", "执行两步清单", nowIso, nowIso,
                                "checklist", null, List.of("清单第一项原文", "清单第二项原文"), null, null)),
                        TIMEOUT).path("event_id").asText();

                JsonNode firstSend = null;
                long deadline = System.nanoTime() + POLL_TIMEOUT.toNanos();
                while (System.nanoTime() < deadline) {
                    JsonNode cand = harness.sendAndReadJson(nextSendJson(), TIMEOUT);
                    if ("send".equals(cand.path("type").asText())) {
                        firstSend = cand;
                        break;
                    }
                    Thread.sleep(100);
                }
                assertNotNull(firstSend, "清单第 0 项应成功入队");
                assertEquals("清单第一项原文", firstSend.path("content").asText());
                assertEquals(eventId + "/item:0", firstSend.path("action_key").asText());
                harness.sendAndReadJson(
                        sendResultJson(firstSend.path("action_key").asText(), true, "qq-item-0", null), TIMEOUT);

                // 在第 1 项尚未入队前主动关闭并重启，验证检查点恢复。
                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }

            // 重启后仅放行第 1 项。
            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "append_current", Map.of("index", 1)));
            try (AlphaProcessHarness restarted = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", restarted.readStdoutJson(TIMEOUT).path("type").asText());

                JsonNode secondSend = null;
                long deadline = System.nanoTime() + POLL_TIMEOUT.toNanos();
                while (System.nanoTime() < deadline) {
                    JsonNode cand = restarted.sendAndReadJson(nextSendJson(), TIMEOUT);
                    if ("send".equals(cand.path("type").asText())) {
                        secondSend = cand;
                        break;
                    }
                    Thread.sleep(100);
                }
                assertNotNull(secondSend, "重启后应续跑并提交清单第 1 项");
                assertEquals("清单第二项原文", secondSend.path("content").asText());
                assertEquals(eventId + "/item:1", secondSend.path("action_key").asText());
                restarted.sendAndReadJson(
                        sendResultJson(secondSend.path("action_key").asText(), true, "qq-item-1", null), TIMEOUT);

                JsonNode done = pollProgress(restarted, eventId,
                        n -> "DONE".equals(n.path("state").asText()), POLL_TIMEOUT);
                assertEquals(2, done.path("actions").size(), "清单两项均应送达且不重复发送第 0 项");

                restarted.closeStdin();
                assertEquals(0, restarted.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：受信信封显式提供已过期的 {@code expires} 时，调度器直接将其标为 {@code EXPIRED}
     * 且不调用模型，不产生任何外发动作。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void trustedEnvelopeExpiredWindowSkipsModelAndMarksExpired(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String eventId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupAttentionReceiveNode("m-m4-exp", "过期窗口消息",
                                "2020-01-01T00:00:00Z", "2020-01-01T00:00:01Z",
                                "message", null, null, null, "2020-01-01T01:00:00Z")),
                        TIMEOUT).path("event_id").asText();

                JsonNode expired = pollProgress(harness, eventId,
                        n -> "EXPIRED".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                assertEquals("EXPIRED", expired.path("interaction").path("outcome").asText());
                assertTrue(cloud.requestsForBranch("foreground").isEmpty(), "受信已过期事件不得调用前台模型");
                assertEquals("empty", harness.sendAndReadJson(nextSendJson(), TIMEOUT).path("type").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
