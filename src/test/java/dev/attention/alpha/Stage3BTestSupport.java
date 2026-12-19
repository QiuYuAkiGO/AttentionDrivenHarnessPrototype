package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.function.Predicate;

/**
 * 阶段 3B 黑盒测试共享辅助工具：{@code wiki_status} 查询、轮询、{@code scope_key} 与 SHA-256 计算。
 */
final class Stage3BTestSupport {

    private Stage3BTestSupport() {
        // 工具类禁止实例化。
    }

    /**
     * 使用现行工具协议和两套独立凭据测试专题发布。
     *
     * @param dataDir       本地数据目录
     * @param memoryBaseUrl 回环 Memory v2 根地址
     * @param provider      模型提供方
     * @param modelConfig   云模型配置文件路径
     * @return 有序配置键值表
     */
    static java.util.Map<String, String> stage3BConfig(
            String dataDir, String memoryBaseUrl, String provider, String modelConfig) {
        return Stage2TestSupport.stage2Config(dataDir, memoryBaseUrl, provider, modelConfig);
    }

    /**
     * 构造本地受信适配器的只读 {@code op="wiki_status"} JSONL 请求。
     *
     * @param chatType 会话类型（{@code group} 或 {@code private}）
     * @param chatId   会话 ID
     * @return 单行 JSON 文本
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
     * 轮询 {@code wiki_status} 直到满足谓词条件或超时。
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
        return sha256Hex((characterId + "\n" + streamId + "\n" + conversationId).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 计算字节数组的小写 SHA-256 十六进制摘要。
     *
     * @param bytes 原始字节
     * @return 64 位小写十六进制哈希
     */
    static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 向指定会话批量投递 {@code count} 条 {@code FACT} 消息并等待异步归纳落账，
     * 用于通过正式入口达到 B2 的 {@code pending_count >= 32} 即时触发门槛。
     *
     * @param harness    Alpha 进程夹具
     * @param chatType   会话类型
     * @param chatId     会话 ID
     * @param senderId   发送者 ID
     * @param prefix     消息 ID 与正文前缀
     * @param count      投递条数
     * @param startSec   起始秒偏移
     * @throws Exception 进程或通信异常
     */
    static void sendFactBatch(
            AlphaProcessHarness harness,
            String chatType,
            String chatId,
            String senderId,
            String prefix,
            int count,
            int startSec) throws Exception {
        for (int i = 1; i <= count; i++) {
            int sec = startSec + i;
            String ts = String.format("2026-12-07T08:%02d:%02dZ", sec / 60, sec % 60);
            String ev = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                    AlphaTestSupport.receiveNode(chatType, chatId, senderId, prefix + "-" + i,
                            ts, ts, prefix + "事实条目#" + i, null)),
                    AlphaTestSupport.TIMEOUT).path("event_id").asText();
            awaitAnalysis(harness, ev);
        }
    }

    /** 前台 DONE 后归纳可能尚未完成，修订、撤回和计数均以归纳落账为界。 */
    static void awaitAnalysis(AlphaProcessHarness harness, String eventId) throws Exception {
        JsonNode progress = Stage2TestSupport.pollProgress(harness, eventId,
                n -> "RECORDED".equals(n.path("interaction").path("analysis").asText()), Duration.ofSeconds(10));
        org.junit.jupiter.api.Assertions.assertEquals("RECORDED",
                progress.path("interaction").path("analysis").asText(), progress::toString);
    }
}
