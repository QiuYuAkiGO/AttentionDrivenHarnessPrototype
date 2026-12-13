package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static dev.attention.alpha.AlphaMcpMockCloudServer.toolCallResponse;
import static dev.attention.alpha.AlphaMcpTestSupport.*;
import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code alpha-tools/1} 核心契约 M9：幂等重投、同键冲突保护、检索同参缓存、
 * 分支内重复 {@code tool_call_id} 拒绝以及重启后预算持久化。
 *
 * <p>对应规范 {@code 02-mcp.md} §3.3 & §6.1–6.2、{@code 03-model.md} §2.2 & §5。
 */
class AlphaMcp9IdempotencyAndRecoveryTest {

    /**
     * 正例：同事件同内容重投（分别覆盖已回复与主动静默两类终态）时，
     * 不得再次调用前台模型，也不得重复入队或重复外发。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void duplicateSameContentRedeliveryDoesNotReinvokeModelOrResend(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            cloud.enqueueForeground(toolCallResponse(
                    cloud.nextCallId(), "reply_current", Map.of("text", "仅发送一次的回复")));
            cloud.enqueueForeground(toolCallResponse(
                    cloud.nextCallId(), "finish_without_reply", Map.of()));

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                // 1) 回复路径：首次入队并送达。
                String replyFrame = AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m9-dup-reply", "周三几点开会？",
                                "2026-12-13T13:00:00Z", "2026-12-13T13:00:01Z"));
                String replyEv = harness.sendAndReadJson(replyFrame, TIMEOUT).path("event_id").asText();
                pollProgress(harness, replyEv,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                JsonNode send = harness.sendAndReadJson(nextSendJson(), TIMEOUT);
                assertEquals("仅发送一次的回复", send.path("content").asText());
                harness.sendAndReadJson(
                        sendResultJson(send.path("action_key").asText(), true, "qq-m9-1", null), TIMEOUT);

                // 同事件同内容重投：不得再次调模型，也不得再产生待发动作。
                JsonNode dupReply = harness.sendAndReadJson(replyFrame, TIMEOUT);
                assertEquals(replyEv, dupReply.path("event_id").asText());
                assertEquals(1, cloud.requestsForBranch("foreground").size(), "同内容重投回复事件不得再调前台模型");
                assertEquals("empty", harness.sendAndReadJson(nextSendJson(), TIMEOUT).path("type").asText());

                // 2) 静默路径：首次 NO_REPLY 后重投同内容。
                String silentFrame = AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m9-dup-silent", "已收到，不用回。",
                                "2026-12-13T13:01:00Z", "2026-12-13T13:01:01Z"));
                String silentEv = harness.sendAndReadJson(silentFrame, TIMEOUT).path("event_id").asText();
                pollProgress(harness, silentEv,
                        n -> "NO_REPLY".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);

                JsonNode dupSilent = harness.sendAndReadJson(silentFrame, TIMEOUT);
                assertEquals(silentEv, dupSilent.path("event_id").asText());
                assertEquals(2, cloud.requestsForBranch("foreground").size(), "同内容重投静默事件不得再调前台模型");
                assertEquals("empty", harness.sendAndReadJson(nextSendJson(), TIMEOUT).path("type").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：相同渠道消息键以不同正文内容重投时，入口必须拒绝冲突并保留原已提交动作，
     * 绝不得改写原回复或触发第二次前台生成。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void sameKeyDifferentContentConflictPreservesOriginalAction(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            cloud.enqueueForeground(toolCallResponse(
                    cloud.nextCallId(), "reply_current", Map.of("text", "原始动作正文")));

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String origEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m9-conflict", "原始问题内容",
                                "2026-12-13T13:05:00Z", "2026-12-13T13:05:01Z")),
                        TIMEOUT).path("event_id").asText();
                pollProgress(harness, origEv,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                JsonNode send = harness.sendAndReadJson(nextSendJson(), TIMEOUT);
                assertEquals("原始动作正文", send.path("content").asText());
                harness.sendAndReadJson(
                        sendResultJson(send.path("action_key").asText(), true, "qq-m9-conf", null), TIMEOUT);

                // 同 message_id 但篡改正文重投：必须拒绝或报冲突，且原动作与模型调用数均不变。
                JsonNode conflictResp = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m9-conflict", "被篡改的新问题内容",
                                "2026-12-13T13:05:00Z", "2026-12-13T13:05:05Z")),
                        TIMEOUT);
                assertTrue("error".equals(conflictResp.path("type").asText())
                                || "CONFLICT".equals(conflictResp.path("state").asText()),
                        "同键不同内容重投必须显式报告冲突/错误，实际: " + conflictResp);

                assertEquals(1, cloud.requestsForBranch("foreground").size(), "同键冲突绝不得再次触发前台模型");
                assertEquals("empty", harness.sendAndReadJson(nextSendJson(), TIMEOUT).path("type").asText());
                JsonNode prog = harness.sendAndReadJson(progressJson(origEv), TIMEOUT);
                assertEquals("SENT", prog.path("actions").get(0).path("delivery").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 正反例：同一快照内对同一 {@code part_id} 与同一 {@code gap} 重复调用 {@code search_memory}
     * 必须复用已核准缓存结果、不增加物理 {@code /v2/recall} 次数；
     * 同时，若模型在同分支后续轮次重复使用已用过的 {@code tool_call_id}，驱动必须拒绝并要求纠正。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void searchCacheAvoidsDuplicateRecallAndDuplicateToolCallIdIsRejected(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            String readId = "call_dup_check_read";
            String searchId1 = "call_dup_check_search_1";
            String searchId2 = "call_dup_check_search_2";

            // 1) read_topics
            cloud.enqueueForeground(toolCallResponse(readId, "read_topics", Map.of(
                    "parts", List.of(Map.of("part_id", "p1", "question", "谁接手订场？", "pages", List.of())))));
            // 2) 首次 search_memory -> 消耗 1 次物理 recall，remaining_calls=4
            cloud.enqueueForeground(toolCallResponse(searchId1, "search_memory", Map.of(
                    "part_id", "p1", "gap", "订场接手人")));
            // 3) 相同 part_id + 相同 gap 再次 search_memory（换新 callId）-> 命中缓存，remaining_calls 仍为 4
            cloud.enqueueForeground(toolCallResponse(searchId2, "search_memory", Map.of(
                    "part_id", "p1", "gap", "订场接手人")));
            // 4) 故意复用本分支已使用过的 tool_call_id（searchId1）发起 reply_current -> 驱动必须拒绝并走 user 诊断纠正
            cloud.enqueueForeground(req -> {
                JsonNode last = req.lastMessage();
                assertEquals("tool", last.path("role").asText());
                assertEquals(searchId2, last.path("tool_call_id").asText());
                assertTrue(last.path("content").asText().contains("\"remaining_calls\":4"),
                        "同参缓存命中不得额外扣减 remaining_calls");
                return toolCallResponse(searchId1, "reply_current", Map.of("text", "重复 ID 不应直接提交"));
            });
            // 5) 收到驱动纠错后，换唯一新 callId 合法提交 reply_current
            cloud.enqueueForeground(req -> {
                assertEquals("user", req.lastMessage().path("role").asText(),
                        "重复 tool_call_id 属于非法外壳，须拒绝并以 user 角色追加诊断");
                return toolCallResponse("call_dup_check_reply_ok", "reply_current",
                        Map.of("text", "使用唯一调用 ID 提交成功"));
            });

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String qEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m9-cache", "订场现在谁接手？",
                                "2026-12-13T13:10:00Z", "2026-12-13T13:10:01Z")),
                        TIMEOUT).path("event_id").asText();

                JsonNode queued = pollProgress(harness, qEv,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                assertEquals(1, queued.path("interaction").path("recall_calls").asInt(),
                        "同参缓存复用不得重复计数 recall_calls");
                assertEquals(1, mem.recallRequests().size(), "同参缓存命中不得发出第二次物理 /v2/recall");

                JsonNode next = harness.sendAndReadJson(nextSendJson(), TIMEOUT);
                assertEquals("使用唯一调用 ID 提交成功", next.path("content").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例（重启持久化边界）：同一未完成问题在消耗 2 次 {@code search_memory} 额度后进程中断并重启，
     * 重启后不得清零已用搜索额度；继续发起 3 次新缺口搜索后，第 4 次（累计第 6 次）必须返回
     * {@code BUDGET_EXHAUSTED}，跨重启物理 {@code /v2/recall} 总计严格不超过 5 次。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void restartPreservesConsumedSearchBudgetAcrossProcessCrash(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            CountDownLatch twoRecallsDone = new CountDownLatch(1);
            CountDownLatch holdUntilKill = new CountDownLatch(1);

            // 第一段进程：read_topics + 2 次不同缺口 search_memory，随后阻塞在第 4 次模型调用等待进程退出。
            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "read_topics", Map.of(
                    "parts", List.of(Map.of("part_id", "hist", "question", "查跨重启预算", "pages", List.of())))));
            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "search_memory", Map.of(
                    "part_id", "hist", "gap", "重启前缺口1")));
            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "search_memory", Map.of(
                    "part_id", "hist", "gap", "重启前缺口2")));
            cloud.enqueueForeground(req -> {
                twoRecallsDone.countDown();
                try {
                    holdUntilKill.await(15, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return toolCallResponse(cloud.nextCallId(), "reply_current", Map.of("text", "不应在旧进程提交"));
            });

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));
            String eventId;

            try (AlphaProcessHarness run1 = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", run1.readStdoutJson(TIMEOUT).path("type").asText());
                eventId = run1.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m9-restart-budget", "查一下全部历史变更记录",
                                "2026-12-13T13:15:00Z", "2026-12-13T13:15:01Z")),
                        TIMEOUT).path("event_id").asText();
                assertTrue(twoRecallsDone.await(10, TimeUnit.SECONDS), "重启前应已完成 2 次物理 search_memory");
                assertEquals(2, mem.recallRequests().size());
                // 直接关闭夹具模拟进程中断，不释放阻塞中的第 4 次模型响应。
            }
            holdUntilKill.countDown();

            // 重启后的新进程：重新 read_topics，再发起 3 次新缺口搜索后，第 4 次（累计第 6 次）须报 BUDGET_EXHAUSTED。
            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "read_topics", Map.of(
                    "parts", List.of(Map.of("part_id", "hist", "question", "查跨重启预算", "pages", List.of())))));
            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "search_memory", Map.of(
                    "part_id", "hist", "gap", "重启后缺口3")));
            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "search_memory", Map.of(
                    "part_id", "hist", "gap", "重启后缺口4")));
            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "search_memory", Map.of(
                    "part_id", "hist", "gap", "重启后缺口5")));
            String overBudgetId = cloud.nextCallId();
            cloud.enqueueForeground(toolCallResponse(overBudgetId, "search_memory", Map.of(
                    "part_id", "hist", "gap", "重启后超额缺口6")));
            cloud.enqueueForeground(req -> {
                JsonNode last = req.lastMessage();
                assertEquals("tool", last.path("role").asText());
                assertEquals(overBudgetId, last.path("tool_call_id").asText());
                assertTrue(last.path("content").asText().contains("BUDGET_EXHAUSTED"),
                        "重启不得清零已用额度，跨重启累计第 6 次搜索必须返回 BUDGET_EXHAUSTED");
                return toolCallResponse(cloud.nextCallId(), "reply_current",
                        Map.of("text", "重启后额度已满，基于现有材料结束作答。"));
            });

            try (AlphaProcessHarness run2 = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", run2.readStdoutJson(TIMEOUT).path("type").asText());

                JsonNode queued = pollProgress(run2, eventId,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()),
                        Duration.ofSeconds(20));
                assertEquals(5, queued.path("interaction").path("recall_calls").asInt(),
                        "跨重启总 recall_calls 必须累计并封顶为 5");
                assertEquals(5, mem.recallRequests().size(), "跨重启物理 /v2/recall 总次数严格不得超过 5 次");

                run2.closeStdin();
                assertEquals(0, run2.waitForExit(TIMEOUT));
            }
        }
    }
}
