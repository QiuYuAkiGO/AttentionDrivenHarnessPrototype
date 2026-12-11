package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Predicate;

/**
 * 阶段 3A 黑盒测试共享辅助工具：配置构造、{@code wiki_status} 查询与 {@code scope_key} 计算。
 */
final class Stage3ATestSupport {

    private Stage3ATestSupport() {
        // 工具类禁止实例化。
    }

    /**
     * 构造包含阶段二授权凭据与可选 {@code recallProfile} 的阶段 3A 配置映射。
     *
     * @param dataDir       本地数据目录
     * @param memoryBaseUrl 回环 Memory v2 根地址
     * @param provider      模型提供方（{@code cloud} 或 {@code mock}）
     * @param modelConfig   云模型配置文件路径（可为 null）
     * @param recallProfile 可选原生搜索档位（{@code QUICK} 或 {@code THINKING}，为 null 时不写入以验证默认 {@code QUICK}）
     * @return 有序配置键值表
     */
    static Map<String, String> stage3AConfig(
            String dataDir,
            String memoryBaseUrl,
            String provider,
            String modelConfig,
            String recallProfile) {
        Map<String, String> props = new LinkedHashMap<>(
                Stage2TestSupport.stage2Config(dataDir, memoryBaseUrl, provider, modelConfig));
        props.put("scoreProtocolVersion", "3");
        if (recallProfile != null && !recallProfile.isBlank()) {
            props.put("recallProfile", recallProfile);
        }
        return props;
    }

    /**
     * 构造本地受信适配器的只读 {@code op="wiki_status"} JSONL 请求。
     *
     * @param chatType 会话类型（{@code group} 或 {@code private}）
     * @param chatId   会话 ID
     * @return 单行 JSON 字符串
     * @throws IOException 序列化失败时抛出
     */
    static String wikiStatusJson(String chatType, String chatId) throws IOException {
        ObjectNode node = AlphaProcessHarness.MAPPER.createObjectNode();
        node.put("op", "wiki_status");
        node.put("account_id", AlphaTestSupport.ACCOUNT_ID);
        node.put("chat_type", chatType);
        node.put("chat_id", chatId);
        return AlphaProcessHarness.MAPPER.writeValueAsString(node);
    }

    /**
     * 轮询 {@code wiki_status} 直到满足给定条件或超时。
     *
     * @param harness   Alpha 进程夹具
     * @param chatType  会话类型
     * @param chatId    会话 ID
     * @param predicate 终止谓词
     * @param timeout   最大等待时长
     * @return 末次读取到的 {@code wiki_status} JSON 响应
     * @throws Exception 进程或通信异常
     */
    static JsonNode pollWikiStatus(
            AlphaProcessHarness harness,
            String chatType,
            String chatId,
            Predicate<JsonNode> predicate,
            Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        JsonNode last = null;
        while (System.nanoTime() < deadline) {
            last = harness.sendAndReadJson(wikiStatusJson(chatType, chatId), AlphaTestSupport.TIMEOUT);
            if (predicate.test(last)) {
                return last;
            }
            Thread.sleep(100);
        }
        return last;
    }

    /**
     * 按共享契约第 2 节计算受众目录键：{@code SHA-256(character_id + "\n" + stream_id + "\n" + conversation_id)} 小写十六进制。
     *
     * @param characterId    角色 ID
     * @param streamId       Memory 流 ID
     * @param conversationId 规范会话 ID
     * @return 64 位小写十六进制 {@code scope_key}
     */
    static String computeScopeKey(String characterId, String streamId, String conversationId) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] bytes = (characterId + "\n" + streamId + "\n" + conversationId).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
