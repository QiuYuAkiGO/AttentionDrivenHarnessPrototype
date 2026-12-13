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
 * {@code alpha-tools/1} 核心契约 M12：慢读（首次近期材料 {@code /v2/read} 与模型发起
 * {@code search_memory} {@code /v2/recall}）期间接收控制帧不得被阻塞，
 * 且旧读迟到返回不得触发旧分支的新一次模型推理。
 *
 * <p>对应规范 {@code 01-alpha.md} §2.2 & §3.1、{@code 03-model.md} §5。
 */
class AlphaMcp12SlowReadControlPreemptTest {

    /**
     * 正例：模型发起 {@code search_memory} 阻塞在慢 {@code /v2/recall} 期间，
     * 作者发送 {@code correct(RETRACT)} 控制帧必须在放开慢读之前就收到 {@code DURABLE} 确认；
     * 放开慢读后，迟到的检索结果绝不得触发旧分支的第 3 次模型推理，也不得产生外发动作。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void controlFrameAcknowledgesBeforeSlowRecallFinishesAndDropsLateBranch(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            CountDownLatch recallEntered = new CountDownLatch(1);
            CountDownLatch recallRelease = new CountDownLatch(1);
            mem.blockNextRecall(recallEntered, recallRelease);

            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "read_topics", Map.of(
                    "parts", List.of(Map.of("part_id", "p1", "question", "查慢读撤回", "pages", List.of())))));
            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "search_memory", Map.of(
                    "part_id", "p1", "gap", "慢读检索词")));
            // 预置一条绝不应被触发的回复，用来核对迟到检索不会触发旧分支第 3 次推理。
            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "reply_current",
                    Map.of("text", "慢读迟到后绝不得触发的旧分支回复")));

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                JsonNode recv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m12-recall", "触发慢检索后被撤回的消息",
                                "2026-12-13T16:00:00Z", "2026-12-13T16:00:01Z")),
                        TIMEOUT);
                String evId = recv.path("event_id").asText();
                assertTrue(recallEntered.await(10, TimeUnit.SECONDS), "应已进入阻塞中的 /v2/recall");

                // 在放开慢读前发送 RETRACT 控制帧：必须远快于单次 2 秒 HTTP 超时并立即返回 DURABLE 确认。
                long t0 = System.nanoTime();
                JsonNode corrResp = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        correctNode("group", ALLOWED_GROUP_ID, "200999", "m-m12-recall-ret",
                                recv.path("record_id").asText(), recv.path("revision").asLong(),
                                "RETRACT", null, "慢检索期间撤回")),
                        Duration.ofSeconds(5));
                long ackMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                assertEquals("result", corrResp.path("type").asText(), "慢检索期间控制帧必须在放开慢读前收到确认");
                assertEquals("DURABLE", corrResp.path("state").asText());
                assertTrue(ackMs < 1_500, "控制帧确认耗时须短于单次 HTTP 超时(2s)，实际=" + ackMs + "ms");

                // 放开慢读，等待短暂窗口核对迟到检索不会触发第 3 次前台模型推理或外发。
                recallRelease.countDown();
                Thread.sleep(1_500);

                assertEquals(2, cloud.requestsForBranch("foreground").size(),
                        "控制帧取消后，慢检索迟到返回绝不得触发旧分支的第 3 次模型推理");
                assertEquals("empty", harness.sendAndReadJson(nextSendJson(), TIMEOUT).path("type").asText());
                JsonNode prog = harness.sendAndReadJson(progressJson(evId), TIMEOUT);
                assertNotEquals("QUEUED", prog.path("interaction").path("outcome").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 正例：新消息触发首次近期材料读取（{@code /v2/read}）且阻塞在慢读期间，
     * 作者发送 {@code correct(REPLACE)} 控制帧必须在放开慢读前收到 {@code DURABLE} 确认；
     * 放开慢读后旧分支不采纳旧正文继续推理，重排新分支只见到最新有效修订正文并正常回复。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void controlFrameAcknowledgesBeforeInitialSlowReadFinishesAndReanswersWithReplacement(@TempDir Path tempDir)
            throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            String oldText = "OLD_TEXT_DURING_SLOW_READ_12";
            String newText = "NEW_TEXT_AFTER_SLOW_READ_12";
            AtomicReference<String> firstModelUser = new AtomicReference<>("");

            // 先发一条历史消息以便下一条消息进入前台时触发 /v2/read 读取近期材料。
            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "finish_without_reply", Map.of()));
            cloud.enqueueForeground(req -> {
                firstModelUser.set(req.firstUserContent());
                return toolCallResponse(cloud.nextCallId(), "reply_current", Map.of("text", "按最新修订答复。"));
            });

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String seedEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m12-seed", "前文背景消息",
                                "2026-12-13T16:05:00Z", "2026-12-13T16:05:01Z")),
                        TIMEOUT).path("event_id").asText();
                pollProgress(harness, seedEv,
                        n -> "NO_REPLY".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);

                // 挂载下一次 /v2/read 慢读阻塞，再发送目标消息。
                CountDownLatch readEntered = new CountDownLatch(1);
                CountDownLatch readRelease = new CountDownLatch(1);
                mem.blockNextRead(readEntered, readRelease);

                JsonNode recv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m12-read", oldText,
                                "2026-12-13T16:06:00Z", "2026-12-13T16:06:01Z")),
                        TIMEOUT);
                String evId = recv.path("event_id").asText();
                assertTrue(readEntered.await(10, TimeUnit.SECONDS), "应已进入首次近期材料慢读 /v2/read");

                // 放开慢读前立刻发送 REPLACE，必须远快于单次 2 秒 HTTP 超时并立即收到 DURABLE 确认。
                long t0 = System.nanoTime();
                JsonNode corrResp = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        correctNode("group", ALLOWED_GROUP_ID, "200999", "m-m12-read-rep",
                                recv.path("record_id").asText(), recv.path("revision").asLong(),
                                "REPLACE", newText, "首次慢读期间更正")),
                        Duration.ofSeconds(5));
                long ackMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                assertEquals("result", corrResp.path("type").asText(), "首次慢读期间控制帧必须在放开慢读前收到确认");
                assertEquals("DURABLE", corrResp.path("state").asText());
                assertTrue(ackMs < 1_500, "控制帧确认耗时须短于单次 HTTP 超时(2s)，实际=" + ackMs + "ms");

                readRelease.countDown();

                JsonNode queued = pollProgress(harness, evId,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()),
                        Duration.ofSeconds(15));
                assertEquals("QUEUED", queued.path("interaction").path("outcome").asText());
                assertTrue(firstModelUser.get().contains(newText), "慢读被更正取消后，后续模型输入必须只见新修订正文");
                assertFalse(firstModelUser.get().contains(oldText), "慢读迟到返回绝不得继续以旧正文发起推理");

                JsonNode next = harness.sendAndReadJson(nextSendJson(), TIMEOUT);
                assertEquals("按最新修订答复。", next.path("content").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
