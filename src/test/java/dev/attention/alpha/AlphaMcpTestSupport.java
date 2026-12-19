package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code alpha-tools/1} 协议黑盒测试共享辅助工具：配置生成、受信 JSONL 构造与状态轮询。
 */
final class AlphaMcpTestSupport {

    static final String PROTOCOL = "alpha-tools/1";
    static final Duration POLL_TIMEOUT = Duration.ofSeconds(15);

    private AlphaMcpTestSupport() {
        // 工具类禁止实例化。
    }

    /** 私聊原文归纳落账后再授权，避免把尚未完成的归纳当成权限过滤。 */
    static String privateFact(AlphaProcessHarness harness, AlphaMcpMockCloudServer cloud, ObjectNode message)
            throws Exception {
        cloud.enqueueForeground(AlphaMcpMockCloudServer.toolCallResponse(
                cloud.nextCallId(), "finish_without_reply", Map.of()));
        cloud.enqueueForBranch("background_analysis", AlphaMcpMockCloudServer.toolCallResponse(
                cloud.nextCallId(), "submit_analysis", Map.of("kind", "FACT", "fact_spans", List.of())));
        JsonNode receipt = harness.sendAndReadJson(message.toString(), AlphaTestSupport.TIMEOUT);
        org.junit.jupiter.api.Assertions.assertEquals("DURABLE", receipt.path("state").asText());
        var progress = Stage2TestSupport.pollProgress(harness, receipt.path("event_id").asText(),
                n -> "RECORDED".equals(n.path("interaction").path("analysis").asText()), POLL_TIMEOUT);
        org.junit.jupiter.api.Assertions.assertEquals("RECORDED", progress.path("interaction").path("analysis").asText());
        return receipt.path("record_id").asText();
    }

    /** 回复只回显工具结果里实际可见的指定原文。 */
    static void readThenReply(AlphaMcpMockCloudServer cloud, String needle) {
        String call = cloud.nextCallId();
        cloud.enqueueForeground(AlphaMcpMockCloudServer.toolCallResponse(call, "read_topics", Map.of(
                "parts", List.of(Map.of("part_id", "source", "question", "可引用的原文是什么？", "pages", List.of())))));
        cloud.enqueueForeground(request -> {
            var result = request.lastMessage();
            if (!call.equals(result.path("tool_call_id").asText()))
                throw new IllegalStateException("缺少对应的 read_topics 回包");
            String answer = result.path("content").asText().contains(needle) ? needle : "没有可见的原文";
            return AlphaMcpMockCloudServer.toolCallResponse(
                    cloud.nextCallId(), "reply_current", Map.of("text", answer));
        });
    }

    /**
     * 构造符合 {@code alpha-tools/1} 契约的 Alpha 配置（移除两个旧评分键）。
     *
     * @param dataDir       本地数据目录
     * @param memoryBaseUrl 回环 Memory v2 根地址
     * @param modelConfig   云模型配置文件路径
     * @return 有序配置键值映射
     */
    static Map<String, String> mcpConfig(String dataDir, String memoryBaseUrl, String modelConfig) {
        Map<String, String> props = new LinkedHashMap<>(
                Stage2TestSupport.stage2Config(dataDir, memoryBaseUrl, "cloud", modelConfig));
        props.put("interactionProtocol", PROTOCOL);
        // 显式确保不含旧评分配置键，避免误混配。
        props.remove("scoreProtocolVersion");
        props.remove("maxScoreAttempts");
        return props;
    }

    /**
     * 写出指向回环模拟云端服务的 {@code model.properties} 文件。
     *
     * @param dir      临时目录
     * @param cloudUrl 回环 Chat Completions URL
     * @return 生成的模型配置文件路径
     * @throws IOException 写入失败时抛出
     */
    static Path writeMcpModelConfig(Path dir, String cloudUrl) throws IOException {
        Path keyFile = dir.resolve("cloud-key.txt");
        Files.writeString(keyFile, Stage2TestSupport.CLOUD_API_KEY, StandardCharsets.UTF_8);
        Path modelConfig = dir.resolve("model.properties");
        String content = "ATTENTION_EXEC_URL=" + cloudUrl + "\n"
                + "ATTENTION_EXEC_MODEL=alpha-test-model\n"
                + "ATTENTION_KEY_FILE=" + keyFile.toAbsolutePath().toString().replace("\\", "\\\\") + "\n"
                + "ATTENTION_SCHEDULER_PROFILE=serial\n";
        Files.writeString(modelConfig, content, StandardCharsets.UTF_8);
        return modelConfig;
    }

    /**
     * 构造基础的群聊 {@code op="receive"} 请求节点。
     *
     * @param messageId  渠道消息 ID
     * @param text       用户原文
     * @param occurredAt 发生时刻（RFC 3339）
     * @param receivedAt 接收时刻（RFC 3339）
     * @return 可继续补充 {@code attention} 字段的 JSON 对象
     */
    static ObjectNode groupReceiveNode(String messageId, String content, String occurredAt, String receivedAt) {
        // 复用阶段一正式入站信封，正文字段严格使用 content。
        return AlphaTestSupport.receiveNode(
                "group", AlphaTestSupport.ALLOWED_GROUP_ID, "200999",
                messageId, occurredAt, receivedAt, content, null);
    }

    /**
     * 构造带显式 {@code attention} 元数据的群聊 {@code op="receive"} 请求节点。
     *
     * @param messageId  渠道消息 ID
     * @param content    用户原文
     * @param occurredAt 发生时刻
     * @param receivedAt 接收时刻
     * @param type       事件类型（{@code message}/{@code task}/{@code background}/{@code reminder}/{@code checklist}）
     * @param relatedIds 显式关联的事件 ID 列表（可为空）
     * @param items      清单项文本列表（仅 {@code checklist} 时非空）
     * @param notBefore  受信最早生效时刻（可为 null）
     * @param expires    受信显式失效时刻（可为 null）
     * @return 完整的 JSON 对象
     */
    static ObjectNode groupAttentionReceiveNode(
            String messageId,
            String content,
            String occurredAt,
            String receivedAt,
            String type,
            List<String> relatedIds,
            List<String> items,
            String notBefore,
            String expires) {
        ObjectNode node = groupReceiveNode(messageId, content, occurredAt, receivedAt);
        ObjectNode att = node.putObject("attention");
        att.put("type", type);
        if (relatedIds != null && !relatedIds.isEmpty()) {
            ArrayNode arr = att.putArray("relatedIds");
            for (String link : relatedIds) {
                arr.add(link);
            }
        }
        if (items != null && !items.isEmpty()) {
            ArrayNode arr = att.putArray("items");
            for (String item : items) {
                arr.add(item);
            }
        }
        if (notBefore != null || expires != null) {
            ObjectNode times = att.putObject("times");
            if (notBefore != null) {
                times.put("notBefore", notBefore);
            }
            if (expires != null) {
                times.put("expires", expires);
            }
        }
        return node;
    }

    /**
     * 构造 {@code op="next_send"} 拉取待发动作的 JSON 字符串。
     *
     * @return 单行 JSON
     * @throws IOException 序列化失败时抛出
     */
    static String nextSendJson() throws IOException {
        return Stage2TestSupport.nextSendJson("group", AlphaTestSupport.ALLOWED_GROUP_ID);
    }

    /**
     * 构造 {@code op="send_result"} 适配器回执 JSON 字符串（按正式协议携带会话三元组与 {@code outcome}）。
     *
     * @param actionKey   动作键
     * @param ok          是否发送成功（映射为 {@code SUCCESS} / {@code REJECTED}）
     * @param messageId   成功时的渠道消息 ID（失败时可为 null）
     * @param channelCode 失败时的渠道错误码（成功时可为 null）
     * @return 单行 JSON
     * @throws IOException 序列化失败时抛出
     */
    static String sendResultJson(String actionKey, boolean ok, String messageId, String channelCode)
            throws IOException {
        return Stage2TestSupport.sendResultJson(
                "group",
                AlphaTestSupport.ALLOWED_GROUP_ID,
                actionKey,
                ok ? "SUCCESS" : "REJECTED",
                messageId,
                channelCode);
    }
}
