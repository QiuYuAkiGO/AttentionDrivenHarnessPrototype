package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static dev.attention.alpha.AlphaMcpMockCloudServer.httpErrorResponse;
import static dev.attention.alpha.AlphaMcpMockCloudServer.toolCallResponse;
import static dev.attention.alpha.AlphaMcpTestSupport.*;
import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code alpha-tools/1} 核心契约 M10：只读依赖暂时故障重试与耗尽直出 {@code DEPENDENCY_UNAVAILABLE}，
 * 以及后台专题整理失败退避（30s / 120s / 第 3 次停试）的跨重启持久化边界。
 *
 * <p>对应规范 {@code 02-mcp.md} §6、{@code 03-model.md} §5。
 */
class AlphaMcp10DependencyAndDreamBackoffTest {

    /**
     * 正例：只读依赖 {@code /v2/recall} 首次返回 HTTP 503 暂时故障、1 秒后重试恢复 200 时，
     * 宿主自动完成单次退避重试并将 {@code SEARCHED} 结果交回模型，最终正常 {@code reply_current} 入队，
     * 不把暂时故障误判为模型错误。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void transientReadOnlyFailureRecoversOnSingleRetryAndAnswersNormally(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            // 仅让第 1 次 /v2/recall 返回 503，1 秒后的重试立即恢复 200。
            mem.failNextRecallAttempts(1);
            String readId = cloud.nextCallId();
            String searchId = cloud.nextCallId();

            cloud.enqueueForeground(toolCallResponse(readId, "read_topics", Map.of(
                    "parts", List.of(Map.of("part_id", "p1", "question", "查历史交接", "pages", List.of())))));
            cloud.enqueueForeground(toolCallResponse(searchId, "search_memory", Map.of(
                    "part_id", "p1", "gap", "交接细节")));
            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "reply_current",
                    Map.of("text", "重试恢复后已正常作答。")));

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String qEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m10-rec", "查一下历史交接细节",
                                "2026-12-13T14:00:00Z", "2026-12-13T14:00:01Z")),
                        TIMEOUT).path("event_id").asText();

                JsonNode queued = pollProgress(harness, qEv,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()),
                        Duration.ofSeconds(15));
                assertEquals("QUEUED", queued.path("interaction").path("outcome").asText());
                assertTrue(queued.path("interaction").path("error_code").isNull());
                assertEquals(2, mem.recallRequests().size(), "首次 503 + 1 秒后单次重试共 2 次物理 /v2/recall");
                assertEquals(3, cloud.requestsForBranch("foreground").size(), "正常 3 轮模型调用，无多余纠错");

                JsonNode next = harness.sendAndReadJson(nextSendJson(), TIMEOUT);
                assertEquals("重试恢复后已正常作答。", next.path("content").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：只读依赖 {@code /v2/recall} 连续两次失败（首试 + 1 秒后重试均返回 503）耗尽后，
     * 宿主必须直接结束该步骤为 {@code FAILED} 且 {@code error_code=DEPENDENCY_UNAVAILABLE}，
     * 绝不得把依赖故障归为模型参数错误继续要求模型纠错，也不得外发任何消息。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void exhaustedReadOnlyFailuresFailDirectlyWithDependencyUnavailableWithoutModelRepair(@TempDir Path tempDir)
            throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            // 连续 2 次（及以后）recall 均返回 503，耗尽单次重试额度。
            mem.failNextRecallAttempts(5);

            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "read_topics", Map.of(
                    "parts", List.of(Map.of("part_id", "p1", "question", "查历史交接", "pages", List.of())))));
            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "search_memory", Map.of(
                    "part_id", "p1", "gap", "持续故障缺口")));
            // 额外预置一条不应被触发的回复，若宿主错误继续找模型纠错会暴露在前台请求计数上。
            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "reply_current",
                    Map.of("text", "不应继续请求模型纠错")));

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String qEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m10-depfail", "测试依赖彻底不可用",
                                "2026-12-13T14:05:00Z", "2026-12-13T14:05:01Z")),
                        TIMEOUT).path("event_id").asText();

                JsonNode failed = pollProgress(harness, qEv,
                        n -> "FAILED".equals(n.path("interaction").path("outcome").asText()),
                        Duration.ofSeconds(15));
                assertEquals("FAILED", failed.path("interaction").path("outcome").asText());
                assertEquals("DEPENDENCY_UNAVAILABLE", failed.path("interaction").path("error_code").asText(),
                        "只读依赖重试耗尽必须直接报 DEPENDENCY_UNAVAILABLE，而非 MODEL_OUTPUT_INVALID");
                assertEquals(2, mem.recallRequests().size(), "首试 + 1 秒后重试严格共 2 次物理 /v2/recall");
                assertEquals(2, cloud.requestsForBranch("foreground").size(),
                        "依赖故障耗尽后绝不得再发起第 3 次模型纠错调用");
                assertEquals("empty", harness.sendAndReadJson(nextSendJson(), TIMEOUT).path("type").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例（长时跨重启退避）：专题整理（Dreaming）首次失败后重启仍处于 {@code BACKOFF}，
     * 严格遵守 30 秒退避期限后才发起第 2 次尝试；第 2 次失败后重启仍遵守 120 秒退避期限；
     * 第 3 次失败后再次重启不再自动发起第 4 次整理调用。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void dreamingFailureBackoffPersistsAcrossRestartsFor30s120sAndStopsAfterThirdFailure(@TempDir Path tempDir)
            throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            cloud.setBranchFallback("foreground", req ->
                    toolCallResponse(cloud.nextCallId(), "finish_without_reply", Map.of()));
            cloud.setBranchFallback("background_analysis", req ->
                    toolCallResponse(cloud.nextCallId(), "submit_analysis", Map.of(
                            "kind", "FACT", "fact_spans", List.of())));
            // 使用可恢复的暂时故障 HTTP 503 测试 30s / 120s 跨重启退避与第 3 次停试（401/402 另有独立即停反例）。
            cloud.setBranchFallback("background_dream_analyze", req ->
                    httpErrorResponse(503, "Dreaming temporary unavailable"));

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            // 1) 投递 32 条事实触发第 1 次 Dreaming 失败，进入 30s BACKOFF 后关闭重启。
            long firstFailMs;
            try (AlphaProcessHarness run1 = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", run1.readStdoutJson(TIMEOUT).path("type").asText());
                for (int i = 1; i <= 32; i++) {
                    String ev = run1.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                            groupReceiveNode("m-m10-b-" + i, "退避事实#" + i,
                                    String.format("2026-12-13T14:10:%02dZ", i),
                                    String.format("2026-12-13T14:10:%02dZ", i))),
                            TIMEOUT).path("event_id").asText();
                    pollProgress(run1, ev,
                            n -> "NO_REPLY".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                }
                JsonNode backoff1 = Stage3ATestSupport.pollWikiStatus(run1, "group", ALLOWED_GROUP_ID,
                        n -> "BACKOFF".equals(n.path("worker_state").asText())
                                && !cloud.requestsForBranch("background_dream_analyze").isEmpty(),
                        Duration.ofSeconds(25));
                assertEquals("BACKOFF", backoff1.path("worker_state").asText(), "第 1 次失败后须进入 BACKOFF");
                firstFailMs = System.currentTimeMillis();
                run1.closeStdin();
                assertEquals(0, run1.waitForExit(TIMEOUT));
            }
            int callsAfterFirstFail = cloud.requestsForBranch("background_dream_analyze").size();

            // 2) 重启后验证仍处于 BACKOFF，且不会在 30 秒原期限前重调；满 30 秒后触发第 2 次失败进入 120 秒退避。
            long secondFailMs;
            try (AlphaProcessHarness run2 = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", run2.readStdoutJson(TIMEOUT).path("type").asText());
                JsonNode restarted1 = run2.sendAndReadJson(
                        Stage3ATestSupport.wikiStatusJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("BACKOFF", restarted1.path("worker_state").asText(), "重启后必须保留第 1 次 BACKOFF 状态");

                // 观察 5 秒，确认重启不会绕过 30 秒退避立即重调。
                Thread.sleep(5_000);
                assertEquals(callsAfterFirstFail, cloud.requestsForBranch("background_dream_analyze").size(),
                        "重启后 30 秒退避期内绝不得提前发起第 2 次整理");

                // 等待满 30 秒期限后完成第 2 次尝试并再次进入 BACKOFF（120 秒）。
                Stage3ATestSupport.pollWikiStatus(run2, "group", ALLOWED_GROUP_ID,
                        n -> cloud.requestsForBranch("background_dream_analyze").size() > callsAfterFirstFail
                                && "BACKOFF".equals(n.path("worker_state").asText()),
                        Duration.ofSeconds(40));
                long elapsedBeforeSecond = System.currentTimeMillis() - firstFailMs;
                assertTrue(elapsedBeforeSecond >= 27_000,
                        "第 2 次整理须遵守至少 30 秒退避期限，实际经过=" + elapsedBeforeSecond + "ms");
                assertTrue(cloud.requestsForBranch("background_dream_analyze").size() > callsAfterFirstFail);
                secondFailMs = System.currentTimeMillis();

                run2.closeStdin();
                assertEquals(0, run2.waitForExit(TIMEOUT));
            }
            int callsAfterSecondFail = cloud.requestsForBranch("background_dream_analyze").size();

            // 3) 再次重启，验证 120 秒退避不因重启清零，满 120 秒后触发第 3 次失败。
            try (AlphaProcessHarness run3 = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", run3.readStdoutJson(TIMEOUT).path("type").asText());
                JsonNode restarted2 = run3.sendAndReadJson(
                        Stage3ATestSupport.wikiStatusJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("BACKOFF", restarted2.path("worker_state").asText(), "重启后必须保留第 2 次 120 秒 BACKOFF");

                Thread.sleep(5_000);
                assertEquals(callsAfterSecondFail, cloud.requestsForBranch("background_dream_analyze").size(),
                        "重启后 120 秒退避期内绝不得提前发起第 3 次整理");

                // 等待第 3 次尝试发出并完成失败记账（离开 BUILDING 与 BACKOFF）后再重启，确保停试状态已持久化。
                JsonNode thirdDone = Stage3ATestSupport.pollWikiStatus(run3, "group", ALLOWED_GROUP_ID,
                        n -> cloud.requestsForBranch("background_dream_analyze").size() > callsAfterSecondFail
                                && !"BUILDING".equals(n.path("worker_state").asText())
                                && !"BACKOFF".equals(n.path("worker_state").asText()),
                        Duration.ofSeconds(140));
                assertTrue(cloud.requestsForBranch("background_dream_analyze").size() > callsAfterSecondFail,
                        "必须确已发出第 3 轮后台整理尝试，避免 pollWikiStatus 超时掩盖");
                assertNotEquals("BUILDING", thirdDone.path("worker_state").asText(),
                        "第 3 轮同轮重试必须已完成");
                assertNotEquals("BACKOFF", thirdDone.path("worker_state").asText(),
                        "第 3 轮失败后必须已记账停试而非仍处 BACKOFF");
                long elapsedBeforeThird = System.currentTimeMillis() - secondFailMs;
                assertTrue(elapsedBeforeThird >= 115_000,
                        "第 3 次整理须遵守至少 120 秒退避期限，实际经过=" + elapsedBeforeThird + "ms");

                run3.closeStdin();
                assertEquals(0, run3.waitForExit(TIMEOUT));
            }
            int callsAfterThirdFail = cloud.requestsForBranch("background_dream_analyze").size();

            // 4) 第 3 次失败后再次重启，确认停止自动重试（观察 6 秒不再新增调用）。
            try (AlphaProcessHarness run4 = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", run4.readStdoutJson(TIMEOUT).path("type").asText());
                Thread.sleep(6_000);
                assertEquals(callsAfterThirdFail, cloud.requestsForBranch("background_dream_analyze").size(),
                        "第 3 次失败后重启绝不得再次自动调用后台整理");
                JsonNode stopped = run4.sendAndReadJson(
                        Stage3ATestSupport.wikiStatusJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertNotEquals("PUBLISHED", stopped.path("state").asText());

                run4.closeStdin();
                assertEquals(0, run4.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例（03 §5 明确端点拒绝）：后台 Dreaming 遇到 HTTP 402（额度不足）时，
     * 必须立即停止自动重试并保留待办（不进入 30 秒自动退避重试，重启后也不得再次自动调用）。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void dreamingEndpoint402StopsAutomaticRetriesImmediatelyAndKeepsPending(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            cloud.setBranchFallback("foreground", req ->
                    toolCallResponse(cloud.nextCallId(), "finish_without_reply", Map.of()));
            cloud.setBranchFallback("background_analysis", req ->
                    toolCallResponse(cloud.nextCallId(), "submit_analysis", Map.of(
                            "kind", "FACT", "fact_spans", List.of())));
            cloud.setBranchFallback("background_dream_analyze", req ->
                    httpErrorResponse(402, "Insufficient Balance"));

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness run1 = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", run1.readStdoutJson(TIMEOUT).path("type").asText());
                for (int i = 1; i <= 32; i++) {
                    String ev = run1.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                            groupReceiveNode("m-m10-402-" + i, "额度不足事实#" + i,
                                    String.format("2026-12-13T14:30:%02dZ", i),
                                    String.format("2026-12-13T14:30:%02dZ", i))),
                            TIMEOUT).path("event_id").asText();
                    pollProgress(run1, ev,
                            n -> "NO_REPLY".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                }
                Stage3ATestSupport.pollWikiStatus(run1, "group", ALLOWED_GROUP_ID,
                        n -> !cloud.requestsForBranch("background_dream_analyze").isEmpty()
                                && !"BUILDING".equals(n.path("worker_state").asText()),
                        Duration.ofSeconds(25));
                assertEquals(1, cloud.requestsForBranch("background_dream_analyze").size(),
                        "HTTP 402 遇到首次明确拒绝后绝不得触发同轮自动重试");
                JsonNode status1 = run1.sendAndReadJson(
                        Stage3ATestSupport.wikiStatusJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertNotEquals("PUBLISHED", status1.path("state").asText());
                assertNotEquals("BACKOFF", status1.path("worker_state").asText(),
                        "HTTP 402 必须停止自动重试，不得进入定时退避重试状态");
                assertTrue(status1.path("pending_count").asInt(0) > 0, "停止自动重试后仍须保留待办");

                run1.closeStdin();
                assertEquals(0, run1.waitForExit(TIMEOUT));
            }

            // 重启后观察 5 秒，确认不会重新自动调用 402 端点。
            try (AlphaProcessHarness run2 = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", run2.readStdoutJson(TIMEOUT).path("type").asText());
                Thread.sleep(5_000);
                assertEquals(1, cloud.requestsForBranch("background_dream_analyze").size(),
                        "HTTP 402 停试状态跨重启也不得再次自动调用");
                JsonNode status2 = run2.sendAndReadJson(
                        Stage3ATestSupport.wikiStatusJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertTrue(status2.path("pending_count").asInt(0) > 0, "重启后待办仍应保留");

                run2.closeStdin();
                assertEquals(0, run2.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 正例（无新入站到点预约抢占后台整理）：已登记的预约在无任何新入站消息的情况下到达唤醒时刻，
     * 即使此时后台 Dreaming 正在执行较慢的 {@code background_dream_analyze}，
     * 宿主也必须主动抢占后台、让出推理槽并在到点后唤醒预约完成 {@code reply_current}，
     * 且被抢占的旧后台回包不得继续推进到 {@code background_dream_organize} 抢槽。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void dueScheduledReminderPreemptsInFlightDreamingWithoutNewInbound(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            CountDownLatch dreamAnalyzeEntered = new CountDownLatch(1);
            CountDownLatch reminderQueued = new CountDownLatch(1);

            // 首条预约消息：25 秒后唤醒（确保晚于 32 条事实触发后台整理所需的 ~13 秒）；其余 32 条事实消息静默。
            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "defer_current", Map.of(
                    "request", Map.of("start", 0, "end", 9),
                    "after_seconds", 25,
                    "lead_seconds", 0)));
            cloud.setBranchFallback("foreground", req -> {
                // 当唤醒进入 foreground_directed（工具集不含 finish_without_reply）时发送提醒正文。
                if (!req.toolNames().contains("finish_without_reply")) {
                    return toolCallResponse(cloud.nextCallId(), "reply_current", Map.of("text", "到点抢占提醒已送达。"));
                }
                return toolCallResponse(cloud.nextCallId(), "finish_without_reply", Map.of());
            });
            cloud.setBranchFallback("background_analysis", req ->
                    toolCallResponse(cloud.nextCallId(), "submit_analysis", Map.of(
                            "kind", "FACT", "fact_spans", List.of())));
            // 模拟后台分析耗时阻塞至预约完成，验证到点预约无需等待后台自然结束即可抢占并唤醒。
            cloud.enqueueForBranch("background_dream_analyze", req -> {
                dreamAnalyzeEntered.countDown();
                try {
                    reminderQueued.await(45, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                try {
                    JsonNode firstRef = AlphaProcessHarness.MAPPER.readTree(req.firstUserContent())
                            .path("batch_sources").get(0).path("ref");
                    return toolCallResponse(cloud.nextCallId(), "submit_notes", Map.of(
                            "notes", List.of(Map.of("text", "迟到的旧分析笔记",
                                    "refs", List.of(Map.of(
                                            "record_id", firstRef.path("record_id").asText(),
                                            "revision", firstRef.path("revision").asLong()))))));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String nowIso = Instant.now().toString();
                String deferEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m10-defer", "25秒后提醒我开会", nowIso, nowIso)),
                        TIMEOUT).path("event_id").asText();
                pollProgress(harness, deferEv,
                        n -> "SCHEDULED".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);

                // 立即灌入 32 条事实触发后台 Dreaming 进入阻塞分析。
                for (int i = 1; i <= 32; i++) {
                    String ev = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                            groupReceiveNode("m-m10-pre-" + i, "抢占背景事实#" + i, nowIso, nowIso)),
                            TIMEOUT).path("event_id").asText();
                    pollProgress(harness, ev,
                            n -> "NO_REPLY".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                }
                assertTrue(dreamAnalyzeEntered.await(20, TimeUnit.SECONDS), "应已进入后台 Dreaming 分析阶段");
                // 强断言：进入后台整理时，预约仍处于 SCHEDULED 未到点状态，确证确实是“整理在途被到点预约抢占”。
                JsonNode stillScheduled = harness.sendAndReadJson(progressJson(deferEv), TIMEOUT);
                assertEquals("SCHEDULED", stillScheduled.path("interaction").path("outcome").asText(),
                        "进入后台整理时预约必须尚未到点");

                // 此后不发任何新入站消息，仅轮询原预约进度，验证到点自动抢占后台并完成回复入队。
                JsonNode queued = pollProgress(harness, deferEv,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()),
                        Duration.ofSeconds(40));
                assertEquals("QUEUED", queued.path("interaction").path("outcome").asText(),
                        "无新入站时到点预约必须主动抢占在途后台整理并完成唤醒回复");
                reminderQueued.countDown();
                // 释放被抢占的旧分析回包后短暂观察，确认其绝不会推进到旧组页。
                Thread.sleep(2_000);
                assertTrue(cloud.requestsForBranch("background_dream_organize").isEmpty(),
                        "被到点预约抢占的迟到分析回包绝不得继续进入旧组页");

                JsonNode next = harness.sendAndReadJson(nextSendJson(), TIMEOUT);
                assertEquals("到点抢占提醒已送达。", next.path("content").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
