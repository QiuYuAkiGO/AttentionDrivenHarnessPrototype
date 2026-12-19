package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * 阶段二黑盒测试共享配置、控制命令构造与状态轮询辅助工具。
 */
final class Stage2TestSupport {

    static final String GRANT_TOKEN_ENV = "ALPHA_TEST_GRANT_TOKEN";
    static final String GRANT_TOKEN_VALUE = "secret-alpha-stage2-grant-token-distinct";
    static final String CLOUD_API_KEY = "test-cloud-key-stage2";

    private Stage2TestSupport() {
        // 工具类禁止实例化。
    }

    /**
     * 构造包含阶段二独立授权凭据与指定模型提供方的 Alpha 配置映射。
     *
     * @param dataDir        本地数据目录（可为相对路径）
     * @param memoryBaseUrl  回环 Memory v2 地址
     * @param provider       模型提供方（{@code mock} 或 {@code cloud}）
     * @param modelConfig    云模型配置文件路径（为 null 时不写入）
     * @return 可写入 properties 文件的有序键值映射
     */
    static Map<String, String> stage2Config(
            String dataDir, String memoryBaseUrl, String provider, String modelConfig) {
        Map<String, String> props = new LinkedHashMap<>(AlphaTestSupport.defaultConfig(dataDir, memoryBaseUrl));
        props.put("grantAccessTokenEnv", GRANT_TOKEN_ENV);
        if (provider != null) {
            props.put("provider", provider);
        }
        if (modelConfig != null) {
            props.put("modelConfig", modelConfig);
        }
        return props;
    }

    /**
     * 返回包含普通 Memory 凭据与独立授权渠道凭据的进程环境变量映射。
     *
     * @return 环境变量键值对
     */
    static Map<String, String> stage2Env() {
        return Map.of(
                AlphaTestSupport.TOKEN_ENV, AlphaTestSupport.TOKEN_VALUE,
                GRANT_TOKEN_ENV, GRANT_TOKEN_VALUE);
    }

    /**
     * 在临时目录下写出云模型配置文件与密钥文件，指向回环模拟云端地址。
     *
     * @param dir        临时目录
     * @param cloudUrl   回环 OpenAI 兼容 Chat Completions URL
     * @return 生成的模型配置文件路径
     * @throws IOException 写入失败时抛出
     */
    static Path writeCloudModelConfig(Path dir, String cloudUrl) throws IOException {
        Path keyFile = dir.resolve("cloud-key.txt");
        Files.writeString(keyFile, CLOUD_API_KEY, StandardCharsets.UTF_8);
        Path modelConfig = dir.resolve("model.properties");
        String content = "ATTENTION_EXEC_URL=" + cloudUrl + "\n"
                + "ATTENTION_EXEC_MODEL=deepseek-flash\n"
                + "ATTENTION_KEY_FILE=" + keyFile.toAbsolutePath().toString().replace("\\", "\\\\") + "\n";
        Files.writeString(modelConfig, content, StandardCharsets.UTF_8);
        return modelConfig;
    }

    /**
     * 按契约计算控制命令的稳定事件 ID：{@code cmd:} + SHA-256(conversationId + '\n' + messageId)。
     *
     * @param conversationId 发起命令的规范会话 ID
     * @param messageId      发起命令的渠道消息 ID
     * @return {@code cmd:} 前缀的稳定事件 ID
     */
    static String computeCommandEventId(String conversationId, String messageId) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] input = (conversationId + "\n" + messageId).getBytes(StandardCharsets.UTF_8);
            return "cmd:" + HexFormat.of().formatHex(md.digest(input));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 构造 {@code op="grant"} 私聊授权命令 JSON。
     *
     * @param messageId            发起命令的消息 ID
     * @param recordId             被授权原文的 64 位十六进制记录 ID
     * @param revision             被授权原文的精确修订号
     * @param targetConversationId 目标受众会话 ID
     * @param use                  授权用途（{@code READ} 或 {@code CITE}）
     * @param reason               授权原因
     * @param receivedAt           适配器接收时间
     * @return 可写入 stdin 的 JSON 对象
     */
    static ObjectNode grantNode(
            String messageId,
            String recordId,
            long revision,
            String targetConversationId,
            String use,
            String reason,
            String receivedAt) {
        ObjectNode node = AlphaProcessHarness.MAPPER.createObjectNode();
        node.put("op", "grant");
        node.put("account_id", AlphaTestSupport.ACCOUNT_ID);
        node.put("chat_type", "private");
        node.put("chat_id", AlphaTestSupport.ALLOWED_PRIVATE_PEER_ID);
        node.put("sender_id", AlphaTestSupport.ALLOWED_PRIVATE_PEER_ID);
        node.put("message_id", messageId);
        node.put("occurred_at", "2026-12-07T04:00:00Z");
        node.put("received_at", receivedAt);
        ObjectNode ref = node.putObject("source_ref");
        ref.put("record_id", recordId);
        ref.put("revision", revision);
        node.put("target_conversation_id", targetConversationId);
        node.put("use", use);
        node.put("reason", reason);
        return node;
    }

    /**
     * 构造 {@code op="revoke"} 私聊撤权命令 JSON。
     *
     * @param messageId 发起撤权的消息 ID
     * @param grantId   待撤销的授权 ID
     * @param reason    撤权原因
     * @return 可写入 stdin 的 JSON 对象
     */
    static ObjectNode revokeNode(String messageId, String grantId, String reason) {
        ObjectNode node = AlphaProcessHarness.MAPPER.createObjectNode();
        node.put("op", "revoke");
        node.put("account_id", AlphaTestSupport.ACCOUNT_ID);
        node.put("chat_type", "private");
        node.put("chat_id", AlphaTestSupport.ALLOWED_PRIVATE_PEER_ID);
        node.put("sender_id", AlphaTestSupport.ALLOWED_PRIVATE_PEER_ID);
        node.put("message_id", messageId);
        node.put("occurred_at", "2026-12-07T04:01:00Z");
        node.put("received_at", "2026-12-07T04:01:01Z");
        node.put("grant_id", grantId);
        node.put("reason", reason);
        return node;
    }

    /**
     * 构造 {@code op="correct"} 来源修订命令 JSON。
     *
     * @param chatType  会话类型（{@code group} 或 {@code private}）
     * @param chatId    会话 ID
     * @param senderId  发起人 QQ 账号
     * @param messageId 发起修订的消息 ID
     * @param recordId  待修订原文记录 ID
     * @param revision  期望的当前修订号
     * @param operation 操作类型（{@code REPLACE} 或 {@code RETRACT}）
     * @param content   替换正文（可为 null）
     * @param reason    修订原因
     * @return 可写入 stdin 的 JSON 对象
     */
    static ObjectNode correctNode(
            String chatType,
            String chatId,
            String senderId,
            String messageId,
            String recordId,
            long revision,
            String operation,
            String content,
            String reason) {
        ObjectNode node = AlphaProcessHarness.MAPPER.createObjectNode();
        node.put("op", "correct");
        node.put("account_id", AlphaTestSupport.ACCOUNT_ID);
        node.put("chat_type", chatType);
        node.put("chat_id", chatId);
        node.put("sender_id", senderId);
        node.put("message_id", messageId);
        node.put("occurred_at", "2026-12-07T04:02:00Z");
        node.put("received_at", "2026-12-07T04:02:01Z");
        ObjectNode ref = node.putObject("source_ref");
        ref.put("record_id", recordId);
        ref.put("revision", revision);
        node.put("operation", operation);
        if (content != null) {
            node.put("content", content);
        }
        node.put("reason", reason);
        return node;
    }

    /**
     * 构造 {@code op="progress"} 查询 JSON 字符串。
     *
     * @param eventId 已入站的 {@code msg:} 事件 ID
     * @return JSON 文本
     * @throws IOException 序列化失败时抛出
     */
    static String progressJson(String eventId) throws IOException {
        ObjectNode node = AlphaProcessHarness.MAPPER.createObjectNode();
        node.put("op", "progress");
        node.put("event_id", eventId);
        return AlphaProcessHarness.MAPPER.writeValueAsString(node);
    }

    /**
     * 构造 {@code op="next_send"} 拉取待发动作的 JSON 字符串。
     *
     * @param chatType 会话类型
     * @param chatId   会话 ID
     * @return JSON 文本
     * @throws IOException 序列化失败时抛出
     */
    static String nextSendJson(String chatType, String chatId) throws IOException {
        ObjectNode node = AlphaProcessHarness.MAPPER.createObjectNode();
        node.put("op", "next_send");
        node.put("account_id", AlphaTestSupport.ACCOUNT_ID);
        node.put("chat_type", chatType);
        node.put("chat_id", chatId);
        return AlphaProcessHarness.MAPPER.writeValueAsString(node);
    }

    /**
     * 构造 {@code op="send_result"} 回交渠道发送结果的 JSON 字符串。
     *
     * @param chatType    会话类型
     * @param chatId      会话 ID
     * @param actionKey   动作键
     * @param outcome     渠道结果（{@code SUCCESS}、{@code UNKNOWN} 或 {@code REJECTED}）
     * @param messageId   成功时的渠道消息 ID（可为 null）
     * @param channelCode 拒绝时的渠道错误码（可为 null）
     * @return JSON 文本
     * @throws IOException 序列化失败时抛出
     */
    static String sendResultJson(
            String chatType,
            String chatId,
            String actionKey,
            String outcome,
            String messageId,
            String channelCode) throws IOException {
        ObjectNode node = AlphaProcessHarness.MAPPER.createObjectNode();
        node.put("op", "send_result");
        node.put("account_id", AlphaTestSupport.ACCOUNT_ID);
        node.put("chat_type", chatType);
        node.put("chat_id", chatId);
        node.put("action_key", actionKey);
        node.put("outcome", outcome);
        if (messageId != null) {
            node.put("message_id", messageId);
        }
        if (channelCode != null) {
            node.put("channel_code", channelCode);
        }
        return AlphaProcessHarness.MAPPER.writeValueAsString(node);
    }

    /**
     * 为 {@code receive} 信封挂载 {@code attention.source_refs} 引用列表。
     *
     * @param receive    入站信封对象
     * @param sourceRefs 引用列表（每项为 {@code [record_id, revision]}）
     * @return 更新后的 attention 对象
     */
    static ObjectNode putSourceRefs(ObjectNode receive, List<Map.Entry<String, Long>> sourceRefs) {
        ObjectNode attention = receive.has("attention")
                ? (ObjectNode) receive.get("attention")
                : receive.putObject("attention");
        ArrayNode arr = attention.putArray("source_refs");
        for (Map.Entry<String, Long> ref : sourceRefs) {
            ObjectNode item = arr.addObject();
            item.put("record_id", ref.getKey());
            item.put("revision", ref.getValue());
        }
        return attention;
    }

    /**
     * 在时限内轮询 {@code progress} 直到满足条件或超时。
     *
     * @param harness   运行中的 Alpha 进程夹具
     * @param eventId   目标事件 ID
     * @param condition 结束断言条件
     * @param maxWait   最大等待时长
     * @return 最后一次读到的 progress JSON 响应
     * @throws Exception 通信或中断异常
     */
    static JsonNode pollProgress(
            AlphaProcessHarness harness,
            String eventId,
            Predicate<JsonNode> condition,
            Duration maxWait) throws Exception {
        long deadline = System.nanoTime() + maxWait.toNanos();
        JsonNode last = null;
        // 持续只读轮询 progress，直至满足预期前台状态或超期。
        while (System.nanoTime() < deadline) {
            last = harness.sendAndReadJson(progressJson(eventId), AlphaTestSupport.TIMEOUT);
            if (condition.test(last)) {
                return last;
            }
            Thread.sleep(120);
        }
        return last;
    }
}
