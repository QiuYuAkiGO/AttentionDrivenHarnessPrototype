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
 * {@code alpha-tools/1} 核心契约 M6：异步原文归纳 {@code submit_analysis}（含 Unicode 码点区间与失败解耦）
 * 及后台 Dreaming 整理工具 {@code submit_notes} / {@code submit_pages}。
 *
 * <p>对应规范 {@code 01-alpha.md} 场景 4 & 5 & §4、{@code 02-mcp.md} §5、{@code 03-model.md} §3.3 & §5。
 */
class AlphaMcp6BackgroundAnalysisAndDreamingTest {

    /**
     * 正例：含增补平面表情符（4 字节 UTF-8 / 2 个 UTF-16 单元 / 1 个 Unicode 码点）的混合消息，
     * 前台 {@code reply_current} 立即送达不等待后台归纳；后台 {@code background_analysis}
     * 携带 {@code target.ref} 提交按 Unicode 码点计数的 {@code MIXED} {@code fact_spans} 后，
     * {@code progress.interaction.analysis} 变为 {@code RECORDED}。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void mixedUnicodeCodepointAnalysisRecordsAsynchronouslyDecoupledFromSend(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            // 原文："🎉我已交表，下一步找谁？" 共 12 个 Unicode 码点（UTF-16 长度为 13），事实段 [0, 5) 为 "🎉我已交表"。
            String text = "🎉我已交表，下一步找谁？";
            cloud.enqueueForeground(toolCallResponse(
                    cloud.nextCallId(), "reply_current", Map.of("text", "下一步找小陈复核。")));
            cloud.setBranchFallback("background_analysis", null);
            cloud.enqueueForBranch("background_analysis", req -> {
                try {
                    JsonNode user = AlphaProcessHarness.MAPPER.readTree(req.firstUserContent());
                    JsonNode target = user.path("target");
                    assertTrue(target.path("ref").path("record_id").asText().matches("[0-9a-f]{64}"),
                            "background_analysis.target 须提供精确 ref.record_id");
                    assertTrue(target.path("ref").path("revision").asLong() >= 1);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                return toolCallResponse(cloud.nextCallId(), "submit_analysis", Map.of(
                        "kind", "MIXED",
                        "fact_spans", List.of(Map.of("start", 0, "end", 5))));
            });

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String eventId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m6-mixed", text,
                                "2026-12-13T12:00:00Z", "2026-12-13T12:00:01Z")),
                        TIMEOUT).path("event_id").asText();

                pollProgress(harness, eventId,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                JsonNode next = harness.sendAndReadJson(nextSendJson(), TIMEOUT);
                assertEquals("下一步找小陈复核。", next.path("content").asText());
                harness.sendAndReadJson(
                        sendResultJson(next.path("action_key").asText(), true, "qq-m6-1", null), TIMEOUT);

                JsonNode recorded = pollProgress(harness, eventId,
                        n -> "RECORDED".equals(n.path("interaction").path("analysis").asText()),
                        Duration.ofSeconds(15));
                assertEquals("RECORDED", recorded.path("interaction").path("analysis").asText());
                assertEquals("SENT", recorded.path("actions").get(0).path("delivery").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：后台归纳对 {@code FACT} 传入非空 {@code fact_spans} 或越界区间连续失败时，
     * 服务必须以 {@code INVALID_ARGUMENT} 拒绝非法参数，且后台归纳失败绝不回滚或改写前台已送达的 {@code SENT} 状态。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void invalidAnalysisSpansAreRejectedWithoutAffectingForegroundDelivery(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            cloud.enqueueForeground(toolCallResponse(
                    cloud.nextCallId(), "reply_current", Map.of("text", "收到，已记录。")));
            cloud.setBranchFallback("background_analysis", null);
            // 连续返回非法 FACT + 非空 spans，验证服务拒绝且前台 SENT 保持不变。
            for (int i = 0; i < 3; i++) {
                cloud.enqueueForBranch("background_analysis", toolCallResponse(
                        cloud.nextCallId(), "submit_analysis", Map.of(
                                "kind", "FACT",
                                "fact_spans", List.of(Map.of("start", 0, "end", 2)))));
            }

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String eventId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m6-bad-ana", "周三改到八点",
                                "2026-12-13T12:05:00Z", "2026-12-13T12:05:01Z")),
                        TIMEOUT).path("event_id").asText();

                pollProgress(harness, eventId,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                JsonNode next = harness.sendAndReadJson(nextSendJson(), TIMEOUT);
                harness.sendAndReadJson(
                        sendResultJson(next.path("action_key").asText(), true, "qq-m6-2", null), TIMEOUT);

                // 确认后台归纳收到 INVALID_ARGUMENT 反馈且前台 SENT 始终保持。
                JsonNode progress = pollProgress(harness, eventId,
                        n -> "SENT".equals(n.path("actions").get(0).path("delivery").asText())
                                && !"RECORDED".equals(n.path("interaction").path("analysis").asText())
                                && cloud.requestsForBranch("background_analysis").size() >= 2,
                        Duration.ofSeconds(15));
                assertEquals("SENT", progress.path("actions").get(0).path("delivery").asText());
                assertNotEquals("RECORDED", progress.path("interaction").path("analysis").asText());
                List<AlphaMcpMockCloudServer.CapturedRequest> anaReqs = cloud.requestsForBranch("background_analysis");
                assertTrue(anaReqs.size() >= 2);
                assertTrue(anaReqs.get(1).lastMessage().path("content").asText().contains("INVALID_ARGUMENT"),
                        "FACT 带非空 fact_spans 必须返回 INVALID_ARGUMENT");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 正例（场景 4/5）：通过 32 条归类为 {@code FACT} 的事实触发 Dreaming 立即整理，
     * 后台 {@code background_dream_analyze} 调用 {@code submit_notes}、
     * {@code background_dream_organize} 调用 {@code submit_pages} 后，
     * 宿主完成暂存、候选写入、双份回读与切代，{@code wiki_status} 推进至 {@code PUBLISHED}。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void dreamingPublishesGenerationViaSubmitNotesAndSubmitPages(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            // 前台对 32 条纯事实均静默，后台归类均标为 FACT。
            cloud.setBranchFallback("foreground", req ->
                    toolCallResponse(cloud.nextCallId(), "finish_without_reply", Map.of()));
            cloud.setBranchFallback("background_analysis", req ->
                    toolCallResponse(cloud.nextCallId(), "submit_analysis", Map.of(
                            "kind", "FACT", "fact_spans", List.of())));
            // Dreaming 两步：从 batch_sources 取首个精确 ref，分别调用 submit_notes 和 submit_pages。
            cloud.setBranchFallback("background_dream_analyze", req -> {
                Map<String, Object> firstRef = extractFirstBatchRef(req.firstUserContent());
                return toolCallResponse(cloud.nextCallId(), "submit_notes", Map.of(
                        "notes", List.of(Map.of("text", "周四评审固定在三楼会议室。", "refs", List.of(firstRef)))));
            });
            cloud.setBranchFallback("background_dream_organize", req -> {
                Map<String, Object> firstRef = extractFirstBatchRef(req.firstUserContent());
                return toolCallResponse(cloud.nextCallId(), "submit_pages", Map.of(
                        "pages", List.of(Map.of(
                                "name", "schedule",
                                "title", "评审日程",
                                "description", "周四评审会议室安排",
                                "facts", List.of(Map.of("text", "周四评审在三楼会议室进行。", "refs", List.of(firstRef))),
                                "links", List.of()))));
            });

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                var reading = new CountDownLatch(1);
                var release = new CountDownLatch(1);
                for (int i = 1; i <= 32; i++) {
                    if (i == 32) mem.blockNextRead(reading, release);
                    String ev = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                            groupReceiveNode("m-m6-d-" + i, "日程事实#" + i + "：周四评审在三楼会议室",
                                    String.format("2026-12-13T12:10:%02dZ", i),
                                    String.format("2026-12-13T12:10:%02dZ", i))),
                            TIMEOUT).path("event_id").asText();
                    pollProgress(harness, ev,
                            n -> "NO_REPLY".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                }

                // 慢读取尚未放行时，账本线程应能处理控制台查询。
                try {
                    assertTrue(reading.await(20, TimeUnit.SECONDS));
                    var status = harness.sendAndReadJson(
                            Stage3ATestSupport.wikiStatusJson("group", ALLOWED_GROUP_ID), Duration.ofMillis(1200));
                    assertEquals("wiki_status", status.path("op").asText());
                    assertTrue(cloud.requestsForBranch("background_dream_analyze").isEmpty());
                } finally {
                    release.countDown();
                }
                JsonNode pub = Stage3ATestSupport.pollWikiStatus(harness, "group", ALLOWED_GROUP_ID,
                        n -> "PUBLISHED".equals(n.path("state").asText()), Duration.ofSeconds(25));
                assertEquals("PUBLISHED", pub.path("state").asText(), "经 submit_notes 与 submit_pages 后应发布新专题代");
                assertFalse(cloud.requestsForBranch("background_dream_analyze").isEmpty());
                assertFalse(cloud.requestsForBranch("background_dream_organize").isEmpty());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：Dreaming 组页调用 {@code submit_pages} 传入不存在的断链 {@code links} 或批外伪造 {@code ref} 时，
     * 服务端必须返回 {@code INVALID_ARGUMENT} 拒绝草稿且绝不推进专题发布水位。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void dreamingRejectsInvalidSubmitPagesLinksAndUnlistedRefsWithoutPublishing(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            cloud.setBranchFallback("foreground", req ->
                    toolCallResponse(cloud.nextCallId(), "finish_without_reply", Map.of()));
            cloud.setBranchFallback("background_analysis", req ->
                    toolCallResponse(cloud.nextCallId(), "submit_analysis", Map.of(
                            "kind", "FACT", "fact_spans", List.of())));
            cloud.setBranchFallback("background_dream_analyze", req -> {
                Map<String, Object> firstRef = extractFirstBatchRef(req.firstUserContent());
                return toolCallResponse(cloud.nextCallId(), "submit_notes", Map.of(
                        "notes", List.of(Map.of("text", "临时笔记", "refs", List.of(firstRef)))));
            });
            // 故意引用批外不存在的全 f 记录 ID 并指向不存在的断链页，验证绝不发布。
            String fakeRecordId = "f".repeat(64);
            cloud.setBranchFallback("background_dream_organize", req ->
                    toolCallResponse(cloud.nextCallId(), "submit_pages", Map.of(
                            "pages", List.of(Map.of(
                                    "name", "broken-page",
                                    "title", "断链页",
                                    "description", "包含断链与伪造引用",
                                    "facts", List.of(Map.of(
                                            "text", "伪造事实",
                                            "refs", List.of(Map.of("record_id", fakeRecordId, "revision", 1)))),
                                    "links", List.of("missing-target-page"))))));

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                for (int i = 1; i <= 32; i++) {
                    String ev = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                            groupReceiveNode("m-m6-bad-d-" + i, "日程事实#" + i + "：周五取消",
                                    String.format("2026-12-13T12:20:%02dZ", i),
                                    String.format("2026-12-13T12:20:%02dZ", i))),
                            TIMEOUT).path("event_id").asText();
                    pollProgress(harness, ev,
                            n -> "NO_REPLY".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                }

                // 等待至少收到两次 organize 请求（首轮被拒 + 纠错回传 INVALID_ARGUMENT）。
                Stage3ATestSupport.pollWikiStatus(harness, "group", ALLOWED_GROUP_ID,
                        n -> cloud.requestsForBranch("background_dream_organize").size() >= 2,
                        Duration.ofSeconds(25));
                List<AlphaMcpMockCloudServer.CapturedRequest> orgReqs =
                        cloud.requestsForBranch("background_dream_organize");
                assertTrue(orgReqs.size() >= 2);
                assertTrue(orgReqs.get(1).lastMessage().path("content").asText().contains("INVALID_ARGUMENT"),
                        "断链与批外 ref 必须返回 INVALID_ARGUMENT");
                JsonNode status = harness.sendAndReadJson(
                        Stage3ATestSupport.wikiStatusJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertNotEquals("PUBLISHED", status.path("state").asText(), "非法专题草稿绝不得推进发布水位");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    private static Map<String, Object> extractFirstBatchRef(String userJson) {
        try {
            JsonNode root = AlphaProcessHarness.MAPPER.readTree(userJson);
            JsonNode ref = root.path("batch_sources").get(0).path("ref");
            return Map.of("record_id", ref.path("record_id").asText(), "revision", ref.path("revision").asLong());
        } catch (Exception e) {
            throw new IllegalStateException("无法从 batch_sources 提取有效 ref", e);
        }
    }
}
