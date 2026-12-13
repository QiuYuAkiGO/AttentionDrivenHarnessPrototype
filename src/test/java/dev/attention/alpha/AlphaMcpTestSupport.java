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
import java.util.function.Predicate;

/**
 * {@code alpha-tools/1} 协议黑盒测试共享辅助工具：配置生成、受信 JSONL 构造与状态轮询。
 */
final class AlphaMcpTestSupport {

    static final String PROTOCOL = "alpha-tools/1";
    static final Duration POLL_TIMEOUT = Duration.ofSeconds(15);

    private AlphaMcpTestSupport() {
        // 工具类禁止实例化。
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
                + "ATTENTION_KEY_FILE=" + keyFile.toAbsolutePath() + "\n"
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
    static ObjectNode groupReceiveNode(String messageId, String text, String occurredAt, String receivedAt) {
        ObjectNode node = AlphaProcessHarness.MAPPER.createObjectNode();
        node.put("op", "receive");
        node.put("account_id", AlphaTestSupport.ACCOUNT_ID);
        node.put("chat_type", "group");
        node.put("chat_id", AlphaTestSupport.ALLOWED_GROUP_ID);
        node.put("sender_id", "200999");
        node.put("message_id", messageId);
        node.put("occurred_at", occurredAt);
        node.put("received_at", receivedAt);
        node.put("text", text);
        return node;
    }

    /**
     * 构造带显式 {@code attention} 元数据的群聊 {@code op="receive"} 请求节点。
     *
     * @param messageId  渠道消息 ID
     * @param text       用户原文
     * @param occurredAt 发生时刻
     * @param receivedAt 接收时刻
     * @param type       事件类型（{@code message}/{@code task}/{@code background}/{@code reminder}/{@code checklist}）
     * @param links      显式关联的事件 ID 列表（可为空）
     * @param items      清单项文本列表（仅 {@code checklist} 时非空）
     * @param notBefore  受信最早生效时刻（可为 null）
     * @param expires    受信显式失效时刻（可为 null）
     * @return 完整的 JSON 对象
     */
    static ObjectNode groupAttentionReceiveNode(
            String messageId,
            String text,
            String occurredAt,
            String receivedAt,
            String type,
            List<String> links,
            List<String> items,
            String notBefore,
            String expires) {
        ObjectNode node = groupReceiveNode(messageId, text, occurredAt, receivedAt);
        ObjectNode att = node.putObject("attention");
        att.put("type", type);
        if (links != null && !links.isEmpty()) {
            ArrayNode arr = att.putArray("links");
            for (String link : links) {
                arr.add(link);
            }
        }
        if (items != null && !items.isEmpty()) {
            ArrayNode arr = att.putArray("items");
            for (String item : items) {
                arr.add(item);
            }
        }
        if (notBefore != null) {
            att.put("notBefore", notBefore);
        }
        if (expires != null) {
            att.put("expires", expires);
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
        ObjectNode node = AlphaProcessHarness.MAPPER.createObjectNode();
        node.put("op", "next_send");
        node.put("account_id", AlphaTestSupport.ACCOUNT_ID);
        node.put("chat_type", "group");
        node.put("chat_id", AlphaTestSupport.ALLOWED_GROUP_ID);
        return AlphaProcessHarness.MAPPER.writeValueAsString(node);
    }

    /**
     * 构造 {@code op="send_result"} 适配器回执 JSON 字符串。
     *
     * @param actionKey 动作键
     * @param ok        是否发送成功
     * @param messageId 成功时的渠道消息 ID（失败时可为 null）
     * @param code      失败时的渠道错误码（成功时可为 null）
     * @return 单行 JSON
     * @throws IOException 序列化失败时抛出
     */
    static String sendResultJson(String actionKey, boolean ok, String messageId, String code) throws IOException {
        ObjectNode node = AlphaProcessHarness.MAPPER.createObjectNode();
        node.put("op", "send_result");
        node.put("action_key", actionKey);
        node.put("ok", ok);
        if (messageId != null) {
            node.put("message_id", messageId);
        }
        if (code != null) {
            node.put("code", code);
        }
        return AlphaProcessHarness.MAPPER.writeValueAsString(node);
    }
}
