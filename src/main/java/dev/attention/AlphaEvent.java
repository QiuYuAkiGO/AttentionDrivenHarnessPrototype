package dev.attention;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.regex.Pattern;

/** 通过账号和会话白名单校验的入站事件，可据此生成稳定键和 Memory 原文写入请求。 */
record AlphaEvent(
    String account, String chatType, String chatId, String sender, String messageId,
    Instant occurred, Instant received, String content, String replyId) {
  private static final Pattern TIME = Pattern.compile(
      "[0-9]{4}-[0-9]{2}-[0-9]{2}[Tt][0-9]{2}:[0-9]{2}:[0-9]{2}"
          + "(?:\\.[0-9]{1,9})?(?:[Zz]|[+-][0-9]{2}:[0-9]{2})");
  static final Set<String> ENVELOPE = Set.of("op", "account_id", "chat_type", "chat_id",
      "sender_id", "message_id", "occurred_at", "received_at");
  private static final Set<String> FIELDS = fields("content", "reply_to_message_id", "attention");

  /** 生成含可信信封与操作专属字段的白名单。 */
  static Set<String> fields(String... extras) {
    var fields = new java.util.HashSet<>(ENVELOPE);
    fields.addAll(java.util.List.of(extras));
    return Set.copyOf(fields);
  }

  // 白名单先于正文校验，范围外的消息不进入账本或 Memory。
  /**
   * 从入站 JSON 构造已校验事件。
   * @return 准入的事件，或在事件不属于当前处理范围时返回 {@code null}
   */
  static AlphaEvent admit(JsonNode frame, AlphaConfig config) {
    return admit(frame, config, FIELDS, true);
  }

  /** 共同核对原文与控制命令的认证信封，范围外返回空值。 */
  static AlphaEvent admit(JsonNode frame, AlphaConfig config, Set<String> fields, boolean message) {
    String account = matching(frame, "account_id", AlphaConfig.ACCOUNT);
    if (!account.equals(config.account())) return null;
    String chatType = text(frame, "chat_type");
    if (!chatType.equals("group") && !chatType.equals("private")) throw invalid("chat_type");
    String chatId = matching(frame, "chat_id",
        chatType.equals("group") ? AlphaConfig.GROUP : AlphaConfig.ACCOUNT);
    if (!config.allows(chatType, chatId)) return null;
    String sender = matching(frame, "sender_id", AlphaConfig.ACCOUNT);
    if (sender.equals(account)) return null;
    if (chatType.equals("private") && !chatId.equals(sender)) throw invalid("sender_id");
    validateFields(frame, fields);
    return new AlphaEvent(account, chatType, chatId, sender, bounded(frame, "message_id", 128),
        instant(frame, "occurred_at"), instant(frame, "received_at"),
        message ? bounded(frame, "content", 32768) : null,
        message && frame.has("reply_to_message_id") ? bounded(frame, "reply_to_message_id", 128) : null);
  }

  /** 生成包含渠道、账号和会话类型的稳定会话标识。 */
  String conversation() {
    return (chatType.equals("group") ? "group" : "c2c") + ":onebot:" + account + ":" + chatId;
  }

  /**
   * 根据当前会话和渠道消息 ID 生成原文入账使用的稳定事件键。
   * @param channelMessageId 当前会话内的原消息 ID 或被回复消息 ID
   */
  String key(String channelMessageId) {
    return "msg:" + Json.hash((conversation() + "\n" + channelMessageId).getBytes(StandardCharsets.UTF_8));
  }

  /** 从认证信封建立单 MASTER 的 Memory 上下文。 */
  ObjectNode context(AlphaConfig config) {
    String conversation = conversation();
    var context = Json.obj("character_id", config.character(), "conversation_id", conversation,
        "session_id", conversation, "actor_id", sender, "role", "MASTER");
    // 私聊授权依赖可信渠道的对端身份。
    if (chatType.equals("private")) context.set("qq", Json.obj("account_id", account, "peer_id", chatId));
    return context;
  }

  /**
   * 构造 Memory v2 原文写入请求，将可信会话身份和已知回复引用写入载荷。
   * @param config 绑定的角色和写入源配置
   * @param reply 已有的持久引用，未知时为 {@code null}
   */
  ObjectNode ingest(AlphaConfig config, JsonNode reply) {
    String conversation = conversation();
    ObjectNode context = context(config);
    boolean privateChat = chatType.equals("private");
    ObjectNode channel = Json.obj("platform", "qq", "type", privateChat ? "qq_private" : "qq_group",
        "account_id", account, "sender_id", sender, "message_id", messageId,
        "conversation_id", conversation);
    var command = Json.obj("context", context, "source_instance", config.source(),
        "event_id", key(messageId), "kind", "observation", "occurred_at", occurred.toString(),
        "content", content, "speaker", sender, "source_venue", conversation, "privacy", "private",
        "channel", channel);
    if (reply != null) command.set("reply_to", reply);
    return command;
  }

  /** 读取必填字符串并根据给定的字段格式校验。 */
  static String matching(JsonNode frame, String field, Pattern pattern) {
    String value = text(frame, field);
    if (!pattern.matcher(value).matches()) throw invalid(field);
    return value;
  }

  /** 读取 JSON 字符串字段，缺失或类型错误时报告字段名。 */
  static String text(JsonNode frame, String field) {
    JsonNode value = frame.path(field);
    if (!value.isTextual()) throw invalid(field);
    return value.textValue();
  }

  /** 拒绝信封中未定义的字段，阻止调用方自行指定上下文或角色。 */
  static void validateFields(JsonNode frame, Set<String> allowed) {
    var fields = frame.fieldNames();
    while (fields.hasNext()) {
      String field = fields.next();
      if (!allowed.contains(field)) throw invalid(field);
    }
  }

  /** 读取有长度上限且非空白的信封文本字段。 */
  static String bounded(JsonNode frame, String field, int max) {
    String value = text(frame, field);
    if (!AlphaConfig.validText(value, max)) throw invalid(field);
    return value;
  }

  /** 解析带时区的 RFC 3339 时间为 UTC 瞬间，供写入和重投比较。 */
  static Instant instant(JsonNode frame, String field) {
    try {
      return OffsetDateTime.parse(matching(frame, field, TIME)).toInstant();
    } catch (DateTimeParseException e) {
      throw invalid(field);
    }
  }

  /** 生成可回给单条入站请求的字段校验错误。 */
  private static InvalidInput invalid(String field) {
    return new InvalidInput(field);
  }

  /** 单条输入校验失败，记录失败字段供 CLI 返回。 */
  static final class InvalidInput extends RuntimeException {
    @java.io.Serial private static final long serialVersionUID = 1L;
    /** 以不含请求值的字段名创建输入错误。 */
    InvalidInput(String field) { super(field); }
  }
}
