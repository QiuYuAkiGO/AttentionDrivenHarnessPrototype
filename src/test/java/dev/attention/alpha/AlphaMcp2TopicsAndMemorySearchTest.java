package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static dev.attention.alpha.AlphaMcpMockCloudServer.toolCallResponse;
import static dev.attention.alpha.AlphaMcpTestSupport.*;
import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code alpha-tools/1} 核心契约 M2：文档优先 {@code read_topics}、缺口补查 {@code search_memory}、
 * 零多余搜索验证以及非法参数/读取预算上限拒绝。
 *
 * <p>对应规范 {@code 01-alpha.md} 场景 1 & 2、{@code 02-mcp.md} §3.2–3.3 与 §6。
 */
class AlphaMcp2TopicsAndMemorySearchTest {

    /**
     * 正例（场景 1）：模型调用 {@code read_topics} 读取增量/目录并足以作答后直接调用 {@code reply_current}，
     * 核对 {@code read_topics_calls=1}、{@code recall_calls=0}、{@code cards_calls=0}，
     * 且回环 Memory 物理 {@code /v2/recall} 与 {@code /v2/cards} 调用次数均为 0。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void readTopicsSufficientAvoidsRecallAndCardsCalls(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            // 第一条消息为先导事实，模型直接静默；第二条消息提问时通过 read_topics(pages=[]) 读取最新增量后作答。
            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "finish_without_reply", Map.of()));
            String readCallId = cloud.nextCallId();
            cloud.enqueueForeground(toolCallResponse(readCallId, "read_topics", Map.of(
                    "parts", List.of(Map.of(
                            "part_id", "owner",
                            "question", "谁负责周四评审？",
                            "pages", List.of())))));
            cloud.enqueueForeground(req -> {
                // 核对工具结果已通过 role="tool" 且原 tool_call_id 原样回传，并含 deltas 与 state=MATERIAL。
                JsonNode last = req.lastMessage();
                assertEquals("tool", last.path("role").asText());
                assertEquals(readCallId, last.path("tool_call_id").asText());
                assertTrue(last.path("content").asText().contains("\"MATERIAL\""));
                return toolCallResponse(cloud.nextCallId(), "reply_current",
                        Map.of("text", "周四评审由小王负责。"));
            });

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String fEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m2-fact", "周四评审改由小王负责。",
                                "2026-12-13T09:00:00Z", "2026-12-13T09:00:01Z")),
                        TIMEOUT).path("event_id").asText();
                pollProgress(harness, fEv,
                        n -> "NO_REPLY".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);

                String qEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m2-q1", "谁负责周四评审？",
                                "2026-12-13T09:05:00Z", "2026-12-13T09:05:01Z")),
                        TIMEOUT).path("event_id").asText();

                JsonNode queued = pollProgress(harness, qEv,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                JsonNode inter = queued.path("interaction");
                assertEquals(1, inter.path("read_topics_calls").asInt());
                assertEquals(0, inter.path("recall_calls").asInt());
                assertEquals(0, inter.path("cards_calls").asInt());
                assertEquals(0, mem.recallRequests().size(), "仅 read_topics 时物理 /v2/recall 必须为 0");
                assertEquals(0, mem.cardsRequests().size(), "物理 /v2/cards 必须为 0");

                JsonNode next = harness.sendAndReadJson(nextSendJson(), TIMEOUT);
                assertEquals("周四评审由小王负责。", next.path("content").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 正例（场景 2）：{@code read_topics} 后模型对具体缺口调用一次 {@code search_memory}，
     * 核对 Memory 收到一次 {@code /v2/recall}（limit=5、不加载 cards），回包带 {@code SEARCHED}
     * 与 {@code remaining_calls=4}，随后 {@code reply_current} 入队且计数准确。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void searchMemoryFillsSpecificGapAfterReadTopicsWithBudgetTracking(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            String readId = cloud.nextCallId();
            String searchId = cloud.nextCallId();
            cloud.enqueueForeground(toolCallResponse(readId, "read_topics", Map.of(
                    "parts", List.of(Map.of("part_id", "pay", "question", "周三找谁转钱？", "pages", List.of())))));
            cloud.enqueueForeground(toolCallResponse(searchId, "search_memory", Map.of(
                    "part_id", "pay", "gap", "老周暂停订场后谁接手收款")));
            cloud.enqueueForeground(req -> {
                JsonNode last = req.lastMessage();
                assertEquals("tool", last.path("role").asText());
                assertEquals(searchId, last.path("tool_call_id").asText());
                String content = last.path("content").asText();
                assertTrue(content.contains("\"SEARCHED\""));
                assertTrue(content.contains("\"remaining_calls\":4"));
                return toolCallResponse(cloud.nextCallId(), "reply_current",
                        Map.of("text", "目前未查到新的收款交接通知，建议在群里确认。"));
            });

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String qEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m2-gap", "老周暂停订场后周三找谁转钱？",
                                "2026-12-13T09:10:00Z", "2026-12-13T09:10:01Z")),
                        TIMEOUT).path("event_id").asText();

                JsonNode queued = pollProgress(harness, qEv,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                JsonNode inter = queued.path("interaction");
                assertEquals(1, inter.path("read_topics_calls").asInt());
                assertEquals(1, inter.path("recall_calls").asInt());
                assertEquals(0, inter.path("cards_calls").asInt());
                assertEquals(1, mem.recallRequests().size(), "应只发起一次物理 /v2/recall");
                assertEquals(5, mem.recallRequests().get(0).body().path("limit").asInt());
                assertEquals(0, mem.cardsRequests().size(), "不得请求 /v2/cards");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：模型未先调用 {@code read_topics} 即直接调用 {@code search_memory}，或传入未知专题名时，
     * 服务端必须拒绝并返回 {@code INVALID_ARGUMENT} 错误 JSON，绝不触发物理 {@code /v2/recall}；
     * 纠正后模型可正常回复结束。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void rejectsSearchBeforeReadTopicsAndUnknownPageWithoutPhysicalRecall(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            String badSearchId = cloud.nextCallId();
            String badPageId = cloud.nextCallId();
            // 1) 未读专题先搜库 -> 须返回 INVALID_ARGUMENT。
            cloud.enqueueForeground(toolCallResponse(badSearchId, "search_memory", Map.of(
                    "part_id", "p1", "gap", "未先读专题就搜索")));
            // 2) 收到错误后，尝试传入不在可见目录中的专题名 -> 须返回 INVALID_ARGUMENT。
            cloud.enqueueForeground(req -> {
                JsonNode last = req.lastMessage();
                assertEquals("tool", last.path("role").asText());
                assertEquals(badSearchId, last.path("tool_call_id").asText());
                assertTrue(last.path("content").asText().contains("INVALID_ARGUMENT"));
                return toolCallResponse(badPageId, "read_topics", Map.of(
                        "parts", List.of(Map.of("part_id", "p1", "question", "查未知页", "pages", List.of("nonexistent-page")))));
            });
            // 3) 再次收到 INVALID_ARGUMENT 后改用 reply_current 正常结束。
            cloud.enqueueForeground(req -> {
                JsonNode last = req.lastMessage();
                assertEquals("tool", last.path("role").asText());
                assertEquals(badPageId, last.path("tool_call_id").asText());
                assertTrue(last.path("content").asText().contains("INVALID_ARGUMENT"));
                return toolCallResponse(cloud.nextCallId(), "reply_current", Map.of("text", "当前暂无可查专题。"));
            });

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String qEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m2-bad", "帮我查下旧制度",
                                "2026-12-13T09:20:00Z", "2026-12-13T09:20:01Z")),
                        TIMEOUT).path("event_id").asText();

                JsonNode queued = pollProgress(harness, qEv,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                assertEquals(0, queued.path("interaction").path("recall_calls").asInt());
                assertEquals(0, mem.recallRequests().size(), "被拒的 search_memory 绝不得触发物理 /v2/recall");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：同一问题连续 5 次不同缺口 {@code search_memory} 耗尽额度后，第 6 次调用必须返回
     * {@code BUDGET_EXHAUSTED} 且不再发起第 6 次物理 {@code /v2/recall}，模型据此结束作答。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void sixthSearchMemoryReturnsBudgetExhaustedWithoutExtraRecall(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "read_topics", Map.of(
                    "parts", List.of(Map.of("part_id", "p1", "question", "查历次规则", "pages", List.of())))));
            for (int i = 1; i <= 5; i++) {
                cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), "search_memory", Map.of(
                        "part_id", "p1", "gap", "缺口词-" + i)));
            }
            String sixthId = cloud.nextCallId();
            cloud.enqueueForeground(toolCallResponse(sixthId, "search_memory", Map.of(
                    "part_id", "p1", "gap", "超出额度的第6次检索")));
            cloud.enqueueForeground(req -> {
                JsonNode last = req.lastMessage();
                assertEquals("tool", last.path("role").asText());
                assertEquals(sixthId, last.path("tool_call_id").asText());
                assertTrue(last.path("content").asText().contains("BUDGET_EXHAUSTED"),
                        "第 6 次物理搜索必须返回 BUDGET_EXHAUSTED");
                return toolCallResponse(cloud.nextCallId(), "reply_current",
                        Map.of("text", "已达到本轮检索上限，现有信息不足以完全确认。"));
            });

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String qEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m2-budget", "把历次规则都翻出来看看",
                                "2026-12-13T09:30:00Z", "2026-12-13T09:30:01Z")),
                        TIMEOUT).path("event_id").asText();

                JsonNode queued = pollProgress(harness, qEv,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                assertEquals(5, queued.path("interaction").path("recall_calls").asInt());
                assertEquals(5, mem.recallRequests().size(), "物理 /v2/recall 上限必须严格封顶在 5 次");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
