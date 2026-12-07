package dev.attention;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Set;
import java.util.regex.Pattern;

/** 将可信适配器的授撤权和更正转换为可持久重投的 Memory 命令。 */
record AlphaControl(AlphaEvent event, String key, String path, ObjectNode request, String refusal) {
  static final String GRANTS = "/v2/visibility-grants";
  static final String CORRECTIONS = "/v2/corrections";
  static final Pattern RECORD_ID = Pattern.compile("[0-9a-f]{64}");
  private static final Set<String> GRANT = AlphaEvent.fields("source_ref", "target_conversation_id", "use", "reason");
  private static final Set<String> REVOKE = AlphaEvent.fields("grant_id", "reason");
  private static final Set<String> CORRECT = AlphaEvent.fields("source_ref", "operation", "reason",
      "content", "assertion", "topic", "reply_to");

  /** 校验命令表单并冻结来源身份、路径及业务字段，范围外返回空值。 */
  static AlphaControl admit(JsonNode frame, AlphaConfig config, String operation) {
    var fields = switch (operation) {
      case "grant" -> GRANT;
      case "revoke" -> REVOKE;
      default -> CORRECT;
    };
    var event = AlphaEvent.admit(frame, config, fields, false);
    if (event == null) return null;
    String key = "cmd:" + event.key(event.messageId()).substring(4);
    boolean author = !operation.equals("correct");
    String refusal = null;
    if (author && !event.chatType().equals("private")) refusal = "FORBIDDEN";
    else if (author && config.grantToken() == null) refusal = "AUTHOR_CHANNEL_NOT_CONFIGURED";
    var request = Json.obj("context", event.context(config, author ? "ORCHESTRATOR" : "ROUTER"),
        "source_instance", config.source(), "event_id", key,
        "reason", AlphaEvent.bounded(frame, "reason", 1024));
    String path = switch (operation) {
      case "grant" -> {
        var source = reference(frame.path("source_ref"), "source_ref");
        String target = AlphaEvent.bounded(frame, "target_conversation_id", 256);
        if (!config.allowsConversation(target)) throw new AlphaEvent.InvalidInput("target_conversation_id");
        request.set("source_ref", source);
        request.put("target_conversation_id", target);
        request.put("use", choice(frame, "use", Set.of("READ", "CITE")));
        yield GRANTS;
      }
      case "revoke" -> GRANTS + "/" + AlphaEvent.matching(frame, "grant_id", RECORD_ID) + "/revoke";
      default -> {
        var source = reference(frame.path("source_ref"), "source_ref");
        request.set("record_id", source.get("record_id"));
        request.set("expected_revision", source.get("revision"));
        String kind = choice(frame, "operation", Set.of("REPLACE", "RETRACT"));
        request.put("operation", kind);
        if (kind.equals("REPLACE")) request.put("content", AlphaEvent.bounded(frame, "content", 32768));
        for (String field : Set.of("content", "assertion", "topic", "reply_to")) {
          if (!frame.has(field)) continue;
          if (kind.equals("RETRACT")) throw new AlphaEvent.InvalidInput(field);
          if (field.equals("topic") && frame.hasNonNull(field)) AlphaEvent.bounded(frame, field, 128);
          if (field.equals("reply_to") && frame.hasNonNull(field)) reference(frame.path(field), field);
          if (field.equals("assertion") && !frame.path(field).isObject()) throw new AlphaEvent.InvalidInput(field);
          request.set(field, frame.get(field));
        }
        yield CORRECTIONS;
      }
    };
    // 服务端在事务中核对来源作者、受众与当前修订，以免本地陈旧数据授予权限。
    return new AlphaControl(event, key, path, request, refusal);
  }

  /** 验证精确 Memory 引用的结构、记录 ID 和正整数修订。 */
  static ObjectNode reference(JsonNode node, String field) {
    if (!node.isObject() || node.size() != 2 || !node.path("record_id").isTextual()
        || !RECORD_ID.matcher(node.path("record_id").textValue()).matches()
        || !AlphaMemory.integer(node.path("revision"), 1)) throw new AlphaEvent.InvalidInput(field);
    return (ObjectNode) node;
  }

  /** 读取契约允许的枚举值。 */
  static String choice(JsonNode frame, String field, Set<String> choices) {
    String value = AlphaEvent.text(frame, field);
    if (!choices.contains(value)) throw new AlphaEvent.InvalidInput(field);
    return value;
  }
}
