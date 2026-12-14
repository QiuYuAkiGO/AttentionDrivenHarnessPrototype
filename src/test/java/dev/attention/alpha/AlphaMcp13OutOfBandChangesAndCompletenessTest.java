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
import java.util.concurrent.atomic.AtomicReference;

import static dev.attention.alpha.AlphaMcpMockCloudServer.toolCallResponse;
import static dev.attention.alpha.AlphaMcpTestSupport.*;
import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code alpha-tools/1} 核心契约 M13：其他进程经 {@code /v2/changes} 发出的外部撤权通知
 * （受影响在途分支取消、无关来源不误杀、已入队动作照常交付）以及 {@code read_topics.incomplete}
 * 完整性判定（当前提问单列不得误报 {@code incomplete=true}，确有更早未覆盖材料时报告 {@code true}）。
 *
 * <p>对应规范 {@code 01-alpha.md} §3.1、{@code 02-mcp.md} §3.2。
 */
class AlphaMcp13OutOfBandChangesAndCompletenessTest {

    /**
     * 正例：目标群在途分支经 {@code read_topics} 读到已授权私聊原文后，
     * 由其他进程直接在 Memory 侧撤销授权（仅通过 {@code /v2/changes} 暴露，不发本地 {@code revoke} 帧）；
     * Alpha 同流变更游标必须独立感知撤权、废弃旧分支（迟到回复不得提交），
     * 重排新分支重新 {@code read_topics} 后不再含已撤权私聊原文并完成回复。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void outOfBandChangesRevokeCancelsAffectedInFlightBranchAndReanswers(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            String privateSecret = "OOB_REVOKED_SECRET_M13";
            String groupConv = groupConversationId(ALLOWED_GROUP_ID);
            CountDownLatch preReadDone = new CountDownLatch(1);
            CountDownLatch oobRevoked = new CountDownLatch(1);
            AtomicReference<String> preToolContent = new AtomicReference<>("");
            AtomicReference<String> postToolContent = new AtomicReference<>("");

            cloud.setBranchFallback("background_analysis", req ->
                    toolCallResponse(cloud.nextCallId(), "submit_analysis", Map.of(
                            "kind", "FACT", "fact_spans", List.of())));
            // 私聊入站静默。
            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "finish_without_reply", Map.of()));

            // 群聊旧分支：read_topics 真实读到私聊原文后阻塞等待外部撤权，随后返回迟到旧回复。
            String preReadId = cloud.nextCallId();
            cloud.enqueueForeground(toolCallResponse(preReadId, "read_topics", Map.of(
                    "parts", List.of(Map.of("part_id", "p1", "question", "查外部撤权", "pages", List.of())))));
            cloud.enqueueForeground(req -> {
                JsonNode last = req.lastMessage();
                if ("tool".equals(last.path("role").asText()) && preReadId.equals(last.path("tool_call_id").asText())) {
                    preToolContent.set(last.path("content").asText(""));
                }
                preReadDone.countDown();
                try {
                    oobRevoked.await(15, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return toolCallResponse(cloud.nextCallId(), "reply_current",
                        Map.of("text", "外部撤权后绝不得提交的旧分支泄漏：" + privateSecret));
            });

            // 撤权后重排新分支：再次 read_topics 确认不再含已撤权原文，然后回复。
            String postReadId = cloud.nextCallId();
            cloud.enqueueForeground(toolCallResponse(postReadId, "read_topics", Map.of(
                    "parts", List.of(Map.of("part_id", "p1", "question", "查外部撤权", "pages", List.of())))));
            cloud.enqueueForeground(req -> {
                JsonNode last = req.lastMessage();
                if ("tool".equals(last.path("role").asText()) && postReadId.equals(last.path("tool_call_id").asText())) {
                    postToolContent.set(last.path("content").asText(""));
                }
                return toolCallResponse(cloud.nextCallId(), "reply_current",
                        Map.of("text", "外部撤权生效后已按新受众上下文回复。"));
            });

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            // 仅在本对照用例的临时配置中显式允许两个测试群，确保无关群授权本身可通过白名单校验。
            Map<String, String> props = mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString());
            props.put("allowedGroupIds", ALLOWED_GROUP_ID + ",999888777");
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"), props);

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                JsonNode privRecv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("private", ALLOWED_PRIVATE_PEER_ID, ALLOWED_PRIVATE_PEER_ID, "m-m13-priv",
                                "2026-12-13T17:00:00Z", "2026-12-13T17:00:01Z", privateSecret, null)),
                        TIMEOUT);
                pollProgress(harness, privRecv.path("event_id").asText(),
                        n -> "NO_REPLY".equals(n.path("interaction").path("outcome").asText())
                                && "RECORDED".equals(n.path("interaction").path("analysis").asText()),
                        Duration.ofSeconds(15));

                JsonNode grantResp = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        grantNode("m-m13-grant", privRecv.path("record_id").asText(),
                                privRecv.path("revision").asLong(), groupConv, "CITE", "跨进程撤权测试",
                                "2026-12-13T17:00:05Z")),
                        TIMEOUT);
                String grantId = grantResp.path("grant_id").asText();

                String qEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m13-q", "群里能看到私聊共享吗？",
                                "2026-12-13T17:01:00Z", "2026-12-13T17:01:01Z")),
                        TIMEOUT).path("event_id").asText();
                assertTrue(preReadDone.await(10, TimeUnit.SECONDS), "应先在旧分支完成 read_topics");

                // 不发送本地 revoke 帧，仅模拟其他进程直接在 Memory 侧撤权并等待 Alpha 确实从 /v2/changes 读到该序号。
                long revokeSeq = mem.revokeGrantOutOfBand(grantId);
                assertTrue(mem.awaitChangesDelivered(revokeSeq, Duration.ofSeconds(10)),
                        "Alpha 同流变更游标必须在超时前从 /v2/changes 拉取到包含外部撤权序号的变更页");
                oobRevoked.countDown();

                JsonNode queued = pollProgress(harness, qEv,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()),
                        Duration.ofSeconds(20));
                assertEquals("QUEUED", queued.path("interaction").path("outcome").asText());
                assertTrue(preToolContent.get().contains(privateSecret), "撤权前旧分支应真实读到授权私聊");
                assertTrue(postToolContent.get().contains("\"MATERIAL\""));
                assertFalse(postToolContent.get().contains(privateSecret),
                        "外部撤权后重排新分支 read_topics 绝不得再含已撤权私聊原文");

                JsonNode next = harness.sendAndReadJson(nextSendJson(), TIMEOUT);
                assertEquals("外部撤权生效后已按新受众上下文回复。", next.path("content").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 对照反例：其他进程经 {@code /v2/changes} 撤销与当前分支无关的来源授权时，
     * 正在推理的群聊分支不得被误取消重排；且已入队动作在后续收到外部撤权时仍照常交付。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void unrelatedOutOfBandRevokeDoesNotCancelBranchAndQueuedActionStillDelivers(@TempDir Path tempDir)
            throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            String unrelatedSecret = "UNRELATED_PRIVATE_M13";
            String otherGroupConv = groupConversationId("999888777");
            CountDownLatch fgEntered = new CountDownLatch(1);
            CountDownLatch releaseFg = new CountDownLatch(1);

            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "finish_without_reply", Map.of()));
            // 群聊正常分支：不读取任何无关私聊，阻塞等待无关外部撤权发出后继续完成（仅 1 次前台模型调用）。
            cloud.enqueueForeground(req -> {
                fgEntered.countDown();
                try {
                    releaseFg.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return toolCallResponse(cloud.nextCallId(), "reply_current",
                        Map.of("text", "无关撤权未打断原分支。"));
            });

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            // 仅在本对照用例的临时配置中显式允许两个测试群，确保无关群授权本身可通过白名单校验。
            Map<String, String> props = mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString());
            props.put("allowedGroupIds", ALLOWED_GROUP_ID + ",999888777");
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"), props);

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                JsonNode privRecv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("private", ALLOWED_PRIVATE_PEER_ID, ALLOWED_PRIVATE_PEER_ID, "m-m13-unrel-priv",
                                "2026-12-13T17:10:00Z", "2026-12-13T17:10:01Z", unrelatedSecret, null)),
                        TIMEOUT);
                pollProgress(harness, privRecv.path("event_id").asText(),
                        n -> "NO_REPLY".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                // 授权给另一个在白名单内的无关群会话，并先强断言授权 DURABLE 与非空 grant_id。
                JsonNode grantResp = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        grantNode("m-m13-unrel-grant", privRecv.path("record_id").asText(),
                                privRecv.path("revision").asLong(), otherGroupConv, "CITE", "无关群授权",
                                "2026-12-13T17:10:05Z")),
                        TIMEOUT);
                assertEquals("result", grantResp.path("type").asText());
                assertEquals("DURABLE", grantResp.path("state").asText());
                String unrelatedGrantId = grantResp.path("grant_id").asText();
                assertFalse(unrelatedGrantId.isBlank(), "无关群授权必须返回非空 grant_id");

                String qEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m13-unrel-q", "今天天气怎么样？",
                                "2026-12-13T17:11:00Z", "2026-12-13T17:11:01Z")),
                        TIMEOUT).path("event_id").asText();
                assertTrue(fgEntered.await(10, TimeUnit.SECONDS));

                // 外部撤销无关授权，等待 Alpha 从 /v2/changes 实际拉取到该序号后再放行原分支。
                long unrelSeq = mem.revokeGrantOutOfBand(unrelatedGrantId);
                assertTrue(mem.awaitChangesDelivered(unrelSeq, Duration.ofSeconds(10)),
                        "Alpha 应实际拉取到覆盖无关撤权序号的变更页");
                releaseFg.countDown();

                JsonNode queued = pollProgress(harness, qEv,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                assertEquals("QUEUED", queued.path("interaction").path("outcome").asText());
                assertEquals(2, cloud.requestsForBranch("foreground").size(),
                        "无关来源撤权不得取消原分支或导致重排（私聊 1 次 + 当前群问 1 次）");

                JsonNode next = harness.sendAndReadJson(nextSendJson(), TIMEOUT);
                assertEquals("无关撤权未打断原分支。", next.path("content").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 正反例（{@code read_topics.incomplete} 完整性判定）：
     * 1) 此前所有群消息均已完成归纳且在 8 条增量窗内、仅当前提问本身尚待归纳时，
     * {@code read_topics(pages=[])} 必须返回 {@code incomplete=false}（当前问题单列）；
     * 2) 当此前存在超过 8 条上限的更早未覆盖材料时，{@code read_topics(pages=[])} 必须返回 {@code incomplete=true}。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void readTopicsIncompleteExcludesCurrentQuestionAndFlagsEarlierUncoveredMaterial(@TempDir Path tempDir)
            throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            AtomicReference<JsonNode> completeResult = new AtomicReference<>();
            AtomicReference<JsonNode> incompleteResult = new AtomicReference<>();

            cloud.setBranchFallback("background_analysis", req ->
                    toolCallResponse(cloud.nextCallId(), "submit_analysis", Map.of(
                            "kind", "FACT", "fact_spans", List.of())));
            cloud.setBranchFallback("foreground", req ->
                    toolCallResponse(cloud.nextCallId(), "finish_without_reply", Map.of()));

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            // 仅在本对照用例的临时配置中显式允许两个测试群，确保无关群授权本身可通过白名单校验。
            Map<String, String> props = mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString());
            props.put("allowedGroupIds", ALLOWED_GROUP_ID + ",999888777");
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"), props);

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                // 场景 1：仅 1 条已归纳的先导事实，无更早未覆盖材料。
                String f1 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m13-inc-f1", "先导事实一：周五下午两点评审。",
                                "2026-12-13T17:20:00Z", "2026-12-13T17:20:01Z")),
                        TIMEOUT).path("event_id").asText();
                pollProgress(harness, f1,
                        n -> "NO_REPLY".equals(n.path("interaction").path("outcome").asText())
                                && "RECORDED".equals(n.path("interaction").path("analysis").asText()),
                        Duration.ofSeconds(15));

                String readId1 = cloud.nextCallId();
                cloud.enqueueForeground(toolCallResponse(readId1, "read_topics", Map.of(
                        "parts", List.of(Map.of("part_id", "p1", "question", "周五几点评审？", "pages", List.of())))));
                cloud.enqueueForeground(req -> {
                    try {
                        completeResult.set(AlphaProcessHarness.MAPPER.readTree(req.lastMessage().path("content").asText()));
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                    return toolCallResponse(cloud.nextCallId(), "reply_current", Map.of("text", "周五下午两点。"));
                });

                String q1 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m13-inc-q1", "周五几点评审？",
                                "2026-12-13T17:20:10Z", "2026-12-13T17:20:11Z")),
                        TIMEOUT).path("event_id").asText();
                pollProgress(harness, q1,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                assertNotNull(completeResult.get());
                assertFalse(completeResult.get().path("incomplete").asBoolean(true),
                        "此前材料齐全且仅当前提问待归类时，read_topics.incomplete 必须为 false");

                // 场景 2：继续灌入 10 条历史消息（超过整问 8 条增量上限），随后提问并核对 incomplete=true。
                for (int i = 1; i <= 10; i++) {
                    String ev = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                            groupReceiveNode("m-m13-over-" + i, "补充记录#" + i + "：场地规则细节说明。",
                                    String.format("2026-12-13T17:21:%02dZ", i),
                                    String.format("2026-12-13T17:21:%02dZ", i))),
                            TIMEOUT).path("event_id").asText();
                    pollProgress(harness, ev,
                            n -> "NO_REPLY".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                }

                String readId2 = cloud.nextCallId();
                cloud.enqueueForeground(toolCallResponse(readId2, "read_topics", Map.of(
                        "parts", List.of(Map.of("part_id", "p2", "question", "查全部补充记录", "pages", List.of())))));
                cloud.enqueueForeground(req -> {
                    try {
                        incompleteResult.set(AlphaProcessHarness.MAPPER.readTree(req.lastMessage().path("content").asText()));
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                    return toolCallResponse(cloud.nextCallId(), "reply_current", Map.of("text", "记录较多，部分未装入。"));
                });

                String q2 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m13-inc-q2", "把前面全部补充记录汇总一下",
                                "2026-12-13T17:22:00Z", "2026-12-13T17:22:01Z")),
                        TIMEOUT).path("event_id").asText();
                pollProgress(harness, q2,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                assertNotNull(incompleteResult.get());
                assertTrue(incompleteResult.get().path("incomplete").asBoolean(false),
                        "确有超出 8 条增量上限的更早未覆盖材料时，read_topics.incomplete 必须为 true");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 对照正例：同一来源同一修订同时 {@code grant(CITE)} 授权给群 A 与群 B 后，
     * 外部进程仅撤销群 B 的授权并通过无 {@code grant_id} 的 {@code /v2/changes} 变更页推送；
     * 群 A 自身权限仍有效，无论是否按同修订重排，群 A 重新取数时仍可合法见到该原文并完成回复。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void sameRevisionGrantedToTwoGroupsRevokingOtherGroupKeepsCurrentGroupVisible(@TempDir Path tempDir)
            throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            String sharedSecret = "DUAL_GROUP_SHARED_SECRET_M13";
            String groupAConv = groupConversationId(ALLOWED_GROUP_ID);
            String groupBConv = groupConversationId("999888777");
            CountDownLatch groupAReadDone = new CountDownLatch(1);
            CountDownLatch groupBRevoked = new CountDownLatch(1);
            AtomicReference<String> lastMaterialContent = new AtomicReference<>("");

            cloud.setBranchFallback("background_analysis", req ->
                    toolCallResponse(cloud.nextCallId(), "submit_analysis", Map.of(
                            "kind", "FACT", "fact_spans", List.of())));
            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "finish_without_reply", Map.of()));

            // 群 A 首次分支：read_topics 读到共享原文后等待群 B 撤权送达，再返回回复。
            String readA1 = cloud.nextCallId();
            cloud.enqueueForeground(toolCallResponse(readA1, "read_topics", Map.of(
                    "parts", List.of(Map.of("part_id", "p1", "question", "查双群共享", "pages", List.of())))));
            cloud.enqueueForeground(req -> {
                JsonNode last = req.lastMessage();
                if ("tool".equals(last.path("role").asText())) {
                    lastMaterialContent.set(last.path("content").asText(""));
                }
                groupAReadDone.countDown();
                try {
                    groupBRevoked.await(15, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return toolCallResponse(cloud.nextCallId(), "reply_current",
                        Map.of("text", "群A权限仍有效，已正常答复。"));
            });
            // 若同修订变更触发群 A 重排，则再次 read_topics 并验证群 A 仍可见该原文后回复。
            String readA2 = cloud.nextCallId();
            cloud.enqueueForeground(toolCallResponse(readA2, "read_topics", Map.of(
                    "parts", List.of(Map.of("part_id", "p1", "question", "查双群共享", "pages", List.of())))));
            cloud.enqueueForeground(req -> {
                JsonNode last = req.lastMessage();
                if ("tool".equals(last.path("role").asText())) {
                    lastMaterialContent.set(last.path("content").asText(""));
                }
                return toolCallResponse(cloud.nextCallId(), "reply_current",
                        Map.of("text", "群A重排后权限仍有效，已正常答复。"));
            });

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Map<String, String> props = mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString());
            props.put("allowedGroupIds", ALLOWED_GROUP_ID + ",999888777");
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"), props);

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                JsonNode privRecv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("private", ALLOWED_PRIVATE_PEER_ID, ALLOWED_PRIVATE_PEER_ID, "m-m13-dual-priv",
                                "2026-12-13T17:30:00Z", "2026-12-13T17:30:01Z", sharedSecret, null)),
                        TIMEOUT);
                pollProgress(harness, privRecv.path("event_id").asText(),
                        n -> "NO_REPLY".equals(n.path("interaction").path("outcome").asText())
                                && "RECORDED".equals(n.path("interaction").path("analysis").asText()),
                        Duration.ofSeconds(15));

                String rid = privRecv.path("record_id").asText();
                long rev = privRecv.path("revision").asLong();

                // 同一修订分别授权给群 A 与群 B。
                JsonNode grantA = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        grantNode("m-m13-dual-ga", rid, rev, groupAConv, "CITE", "授权群A", "2026-12-13T17:30:05Z")),
                        TIMEOUT);
                assertEquals("DURABLE", grantA.path("state").asText());
                JsonNode grantB = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        grantNode("m-m13-dual-gb", rid, rev, groupBConv, "CITE", "授权群B", "2026-12-13T17:30:06Z")),
                        TIMEOUT);
                assertEquals("DURABLE", grantB.path("state").asText());
                String grantBId = grantB.path("grant_id").asText();
                assertFalse(grantBId.isBlank());

                // 群 A 提问进入在途取数。
                String qEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m13-dual-q", "群A查双群共享内容",
                                "2026-12-13T17:31:00Z", "2026-12-13T17:31:01Z")),
                        TIMEOUT).path("event_id").asText();
                assertTrue(groupAReadDone.await(10, TimeUnit.SECONDS));

                // 仅在外部撤销群 B 的授权，等变更页实际送达 Alpha 后放行。
                long revBSeq = mem.revokeGrantOutOfBand(grantBId);
                assertTrue(mem.awaitChangesDelivered(revBSeq, Duration.ofSeconds(10)));
                groupBRevoked.countDown();

                JsonNode queued = pollProgress(harness, qEv,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()),
                        Duration.ofSeconds(20));
                assertEquals("QUEUED", queued.path("interaction").path("outcome").asText());
                assertTrue(lastMaterialContent.get().contains(sharedSecret),
                        "只撤销群 B 授权时，群 A 的可见材料中必须继续保留该共享原文");

                JsonNode next = harness.sendAndReadJson(nextSendJson(), TIMEOUT);
                assertEquals("send", next.path("type").asText());
                assertTrue(next.path("content").asText().contains("群A"));

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例（跨进程自消息 RETRACT）：其他进程直接经 {@code /v2/changes} 撤回
     * ① 前台推理在途中的消息本身、以及 ② 尚在排队等待的消息本身时，
     * 两条已撤回消息均不得提交外发回复，且后续前台与后台 {@code background_analysis}
     * 均绝不得再使用已撤回的旧正文。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void outOfBandSelfRetractStopsInFlightQueuedAndBackgroundAnalysis(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            String activeSecret = "OOB_RETRACT_ACTIVE_MSG_M13";
            String queuedSecret = "OOB_RETRACT_QUEUED_MSG_M13";
            CountDownLatch activeEntered = new CountDownLatch(1);
            CountDownLatch releaseActive = new CountDownLatch(1);

            // 仅编排消息 A 的在途旧分支；排队中的消息 B 撤回后绝不应触发前台调用。
            cloud.enqueueForeground(req -> {
                activeEntered.countDown();
                try {
                    releaseActive.await(15, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return toolCallResponse(cloud.nextCallId(), "reply_current",
                        Map.of("text", "跨进程撤回后绝不得提交的迟到回复"));
            });
            // 第三条普通对照消息用于确认实例在两条撤回后仍可正常前进并触发后台循环。
            cloud.enqueueForeground(toolCallResponse(
                    cloud.nextCallId(), "reply_current", Map.of("text", "后续正常消息回复。")));

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                // 1) 投递消息 A 并等其进入前台推理阻塞。
                JsonNode recvA = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m13-oobr-a", activeSecret,
                                "2026-12-13T17:40:00Z", "2026-12-13T17:40:01Z")),
                        TIMEOUT);
                assertTrue(activeEntered.await(10, TimeUnit.SECONDS), "消息 A 应先进入前台推理");

                // 2) 在消息 A 占槽期间投递消息 B，使其处于排队状态。
                JsonNode recvB = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m13-oobr-b", queuedSecret,
                                "2026-12-13T17:40:02Z", "2026-12-13T17:40:03Z")),
                        TIMEOUT);

                // 3) 模拟其他进程直接撤回消息 A（在途）与消息 B（排队中），并等变更页实际送达 Alpha。
                mem.retractRecordOutOfBand(recvA.path("record_id").asText());
                long seqB = mem.retractRecordOutOfBand(recvB.path("record_id").asText());
                assertTrue(mem.awaitChangesDelivered(seqB, Duration.ofSeconds(10)),
                        "Alpha 必须从 /v2/changes 实际拉取到覆盖两条跨进程撤回的变更页");
                releaseActive.countDown();

                // 4) 投递正常消息 C 并显式断言其已 QUEUED 与 RECORDED，避免 pollProgress 超时掩盖失败。
                JsonNode recvC = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m13-oobr-c", "正常消息C",
                                "2026-12-13T17:40:10Z", "2026-12-13T17:40:11Z")),
                        TIMEOUT);
                String evC = recvC.path("event_id").asText();
                JsonNode progC = pollProgress(harness, evC,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText())
                                && "RECORDED".equals(n.path("interaction").path("analysis").asText()),
                        Duration.ofSeconds(15));
                assertEquals("QUEUED", progC.path("interaction").path("outcome").asText(), "正常消息 C 必须成功入队");
                assertEquals("RECORDED", progC.path("interaction").path("analysis").asText(), "正常消息 C 必须完成归纳");

                // 核对唯一待发动作的 action_key 严格归属于消息 C（A/B 均无外发）。
                JsonNode send = harness.sendAndReadJson(nextSendJson(), TIMEOUT);
                assertEquals("send", send.path("type").asText());
                assertEquals(evC + "/message", send.path("action_key").asText(), "唯一外发动作必须严格归属于正常消息 C");
                assertEquals("后续正常消息回复。", send.path("content").asText());
                assertEquals("empty", harness.sendAndReadJson(nextSendJson(), TIMEOUT).path("type").asText());

                // 主线程强断言：排队中的消息 B 未进入前台，且 A/B 的旧正文均未进入任何后台归纳请求。
                for (AlphaMcpMockCloudServer.CapturedRequest fg : cloud.requestsForBranch("foreground")) {
                    assertFalse(fg.rawBody().contains(queuedSecret),
                            "排队中被跨进程撤回的消息 B 绝不得进入前台模型推理");
                }
                for (AlphaMcpMockCloudServer.CapturedRequest ana : cloud.requestsForBranch("background_analysis")) {
                    assertFalse(ana.rawBody().contains(activeSecret),
                            "在途中被跨进程撤回的消息 A 旧正文绝不得进入后台归纳");
                    assertFalse(ana.rawBody().contains(queuedSecret),
                            "排队中被跨进程撤回的消息 B 旧正文绝不得进入后台归纳");
                }

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
