package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static dev.attention.alpha.AlphaMcpMockCloudServer.toolCallResponse;
import static dev.attention.alpha.AlphaMcpTestSupport.*;
import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code alpha-tools/1} 核心契约 M11：正在回答的消息本身在推理中途被作者 {@code REPLACE} / {@code RETRACT}
 * 的在途取消、修订替换与已入队动作照常交付边界。
 *
 * <p>对应规范 {@code 01-alpha.md} §3.1–3.2、{@code 02-mcp.md} §6。
 */
class AlphaMcp11InFlightSelfCorrectionTest {

    /**
     * 正例：当前正在推理的消息本身被原作者 {@code correct(REPLACE)} 替换正文时，
     * 旧分支被取消且其迟到 {@code reply_current} 不得提交；重排后的新分支与后台归纳
     * 均只见到最新有效修订正文，不再使用旧正文。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void inFlightSelfReplaceCancelsStaleBranchAndReanswersWithNewRevision(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            String oldText = "OLD_TEXT_BEFORE_SELF_REPLACE_11";
            String newText = "NEW_TEXT_AFTER_SELF_REPLACE_11";
            CountDownLatch firstEntered = new CountDownLatch(1);
            CountDownLatch replaceDone = new CountDownLatch(1);
            AtomicReference<String> retryUserContent = new AtomicReference<>("");

            // 旧分支：进入模型后阻塞等待 REPLACE 生效，随后返回迟到的旧回复（不得提交）。
            cloud.enqueueForeground(req -> {
                firstEntered.countDown();
                try {
                    replaceDone.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return toolCallResponse(cloud.nextCallId(), "reply_current",
                        Map.of("text", "迟到旧分支回复：" + oldText));
            });
            // 新分支：记录实际收到的 user 载荷供主线程校验只见新修订，随后返回新回复。
            cloud.enqueueForeground(req -> {
                retryUserContent.set(req.firstUserContent());
                return toolCallResponse(cloud.nextCallId(), "reply_current",
                        Map.of("text", "已按最新修订作答。"));
            });

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                JsonNode recv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m11-rep", oldText,
                                "2026-12-13T15:00:00Z", "2026-12-13T15:00:01Z")),
                        TIMEOUT);
                assertEquals("DURABLE", recv.path("state").asText());
                String eventId = recv.path("event_id").asText();
                String recordId = recv.path("record_id").asText();
                long revision = recv.path("revision").asLong();

                assertTrue(firstEntered.await(10, TimeUnit.SECONDS), "应先进入原消息旧分支推理");

                JsonNode corrResp = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        correctNode("group", ALLOWED_GROUP_ID, "200999", "m-m11-rep-cmd",
                                recordId, revision, "REPLACE", newText, "原作者更正原问题")),
                        TIMEOUT);
                assertEquals("result", corrResp.path("type").asText());
                assertEquals("DURABLE", corrResp.path("state").asText());
                replaceDone.countDown();

                JsonNode queued = pollProgress(harness, eventId,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()),
                        Duration.ofSeconds(15));
                assertEquals("QUEUED", queued.path("interaction").path("outcome").asText());

                // 主线程强断言：重排新分支只见新修订正文，绝不再见旧正文；迟到旧回复未被交付。
                assertTrue(retryUserContent.get().contains(newText), "重排新分支模型输入必须使用最新修订正文");
                assertFalse(retryUserContent.get().contains(oldText), "重排新分支模型输入绝不得继续使用旧正文");

                JsonNode next = harness.sendAndReadJson(nextSendJson(), TIMEOUT);
                assertEquals("已按最新修订作答。", next.path("content").asText());
                assertEquals("empty", harness.sendAndReadJson(nextSendJson(), TIMEOUT).path("type").asText());

                // 等待后台归纳完成，核对后台输入同样基于最新有效修订（含 newText 且不含 oldText）。
                pollProgress(harness, eventId,
                        n -> "RECORDED".equals(n.path("interaction").path("analysis").asText())
                                && !cloud.requestsForBranch("background_analysis").isEmpty(),
                        Duration.ofSeconds(15));
                java.util.List<AlphaMcpMockCloudServer.CapturedRequest> anaReqs =
                        cloud.requestsForBranch("background_analysis");
                assertFalse(anaReqs.isEmpty(), "更正后应有对应后台归纳请求");
                String lastAnaUser = anaReqs.get(anaReqs.size() - 1).firstUserContent();
                assertTrue(lastAnaUser.contains(newText), "后台归纳输入必须使用最新有效修订正文");
                assertFalse(lastAnaUser.contains(oldText), "后台归纳输入绝不得继续使用旧正文");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：当前正在推理的消息本身被原作者 {@code correct(RETRACT)} 撤回时，
     * 旧分支被取消且其迟到 {@code reply_current} 不得提交，也不得续用原消息正文再次生成回复；
     * 同时对照验证：若回复在 {@code RETRACT} 前已入队，则已入队动作仍照常交付不回滚。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void inFlightSelfRetractStopsDeliveryWhileAlreadyQueuedActionStillDelivers(@TempDir Path tempDir)
            throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            String retractedText = "RETRACTED_SELF_TEXT_11";
            CountDownLatch firstEntered = new CountDownLatch(1);
            CountDownLatch retractDone = new CountDownLatch(1);

            // 1) 在途撤回消息的旧分支（迟到回复不得提交）。
            cloud.enqueueForeground(req -> {
                firstEntered.countDown();
                try {
                    retractDone.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return toolCallResponse(cloud.nextCallId(), "reply_current",
                        Map.of("text", "撤回后绝不得提交的迟到回复"));
            });
            // 2) 第二条对照消息：先正常入队，再发 RETRACT，已入队动作仍应照常交付。
            cloud.enqueueForeground(toolCallResponse(
                    cloud.nextCallId(), "reply_current", Map.of("text", "撤回前已入队的照常交付回复")));

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                // 场景 A：推理中途 RETRACT。
                JsonNode recv1 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m11-ret", retractedText,
                                "2026-12-13T15:05:00Z", "2026-12-13T15:05:01Z")),
                        TIMEOUT);
                String ev1 = recv1.path("event_id").asText();
                assertTrue(firstEntered.await(10, TimeUnit.SECONDS), "应先进入原消息推理");

                JsonNode ret1 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        correctNode("group", ALLOWED_GROUP_ID, "200999", "m-m11-ret-cmd",
                                recv1.path("record_id").asText(), recv1.path("revision").asLong(),
                                "RETRACT", null, "原作者撤回原消息")),
                        TIMEOUT);
                assertEquals("result", ret1.path("type").asText());
                retractDone.countDown();

                // 等待原事件结束且无任何动作入队，同时确认没有续用原正文重开第二次前台推理。
                JsonNode prog1 = pollProgress(harness, ev1,
                        n -> !"PENDING".equals(n.path("state").asText())
                                && !"RUNNING".equals(n.path("state").asText())
                                && !"READY".equals(n.path("state").asText()),
                        Duration.ofSeconds(15));
                assertNotEquals("QUEUED", prog1.path("interaction").path("outcome").asText(),
                        "推理中途撤回的原消息绝不得提交回复");
                assertTrue(prog1.path("actions").isEmpty(), "在途撤回不得产生任何外发动作");
                assertEquals(1, cloud.requestsForBranch("foreground").size(),
                        "原消息撤回后不得续用旧正文重开前台模型调用");
                assertEquals("empty", harness.sendAndReadJson(nextSendJson(), TIMEOUT).path("type").asText());

                // 场景 B：已入队后再 RETRACT，已入队动作照常交付。
                JsonNode recv2 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m11-queued", "已入队再撤回对照消息",
                                "2026-12-13T15:06:00Z", "2026-12-13T15:06:01Z")),
                        TIMEOUT);
                String ev2 = recv2.path("event_id").asText();
                pollProgress(harness, ev2,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);

                JsonNode ret2 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        correctNode("group", ALLOWED_GROUP_ID, "200999", "m-m11-queued-cmd",
                                recv2.path("record_id").asText(), recv2.path("revision").asLong(),
                                "RETRACT", null, "入队后撤回")),
                        TIMEOUT);
                assertEquals("result", ret2.path("type").asText());

                JsonNode next2 = harness.sendAndReadJson(nextSendJson(), TIMEOUT);
                assertEquals("send", next2.path("type").asText(), "撤回前已入队的动作必须照常交付");
                assertEquals("撤回前已入队的照常交付回复", next2.path("content").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
