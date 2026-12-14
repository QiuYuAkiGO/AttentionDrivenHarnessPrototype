package dev.attention;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

/** 一个模型分支的 MCP 客户端。用户原文只能进入 user 消息，不能扩展工具权限。 */
final class AlphaToolDialog implements AutoCloseable {
  private final AlphaMcpSession channel;
  private final Set<String> ids = new HashSet<>();
  private final Map<String,JsonNode> schemas = new LinkedHashMap<>();
  private final List<JsonNode> messages = new ArrayList<>();
  private final List<ObjectNode> tools = new ArrayList<>();
  private int sequence;
  private static final Pattern BLOCK = Pattern.compile("(?s)\\{\\{#(if|unless) tool:(\\w+)}}(.*?)\\{\\{/\\1}}");

  /** 绑定宿主处理器，握手后仅装载服务实际公布的工具和提示片段。 */
  AlphaToolDialog(String branch, Set<String> visible, ObjectNode user,
      BiFunction<String,ObjectNode,ObjectNode> handler) {
    channel = AlphaMcpSession.open(visible, handler);
    var hello = rpc("initialize",Json.obj("protocolVersion",AlphaMcpSession.VERSION,
        "clientInfo",Json.obj("name","alpha","version","1"),"capabilities",Json.obj()));
    if (!AlphaMcpSession.VERSION.equals(hello.path("protocolVersion").asText())
        || !hello.path("capabilities").has("tools")) throw new IllegalStateException("MCP handshake");
    channel.exchange(Json.str(Json.obj("jsonrpc","2.0","method","notifications/initialized"))
        .getBytes(StandardCharsets.UTF_8));
    var catalog = rpc("tools/list",Json.obj()).path("tools");
    for (var spec : catalog) schemas.put(spec.get("name").asText(),spec.get("inputSchema"));
    for (String name : visible) {
      for (var spec : catalog) if (name.equals(spec.get("name").asText()))
        tools.add(Json.obj("type","function","function",Json.obj("name",name,
            "description",spec.get("description"),"parameters",schemas.get(name))));
    }
    String template = AlphaMcpSession.resource(branch+".txt");
    String system = BLOCK.matcher(template).replaceAll(m ->
        java.util.regex.Matcher.quoteReplacement(visible.contains(m.group(2)) == m.group(1).equals("if")
            ? m.group(3) : "")).replace("{{PERSONA}}",AlphaMcpSession.resource("persona.txt"));
    messages.add(Json.obj("role","system","content",system));
    messages.add(Json.obj("role","user","content",Json.str(user)));
  }

  /** 请求编号只用于传输配对，绝不作为账本动作键。 */
  private JsonNode rpc(String method, ObjectNode params) {
    var frame = Json.obj("jsonrpc","2.0","id",++sequence,"method",method,"params",params);
    byte[] bytes = channel.exchange(Json.str(frame).getBytes(StandardCharsets.UTF_8)).orElseThrow();
    var reply = Json.parse(new String(bytes,StandardCharsets.UTF_8));
    if (reply.has("error") || reply.path("id").asInt()!=sequence) throw new IllegalStateException("MCP "+method);
    return reply.get("result");
  }

  /** 为一次非流式单工具调用冻结完整请求。 */
  ObjectNode request() {
    return Json.obj("messages",messages,"tools",tools,"tool_choice","required",
        "parallel_tool_calls",false,"stream",false);
  }

  /** 成功读操作需要继续推理，成功写操作结束，非法外壳与参数共用纠正额度。 */
  enum Result { CONTINUE, FINISHED, INVALID, EXHAUSTED, DEPENDENCY_UNAVAILABLE }

  /** 在任何分派前校验整条模型回包，杜绝截断或多动作造成部分提交。 */
  Result accept(JsonNode response) {
    var choices = response.path("choices");
    var choice = choices.path(0);
    var msg = choice.path("message");
    var content = msg.path("content");
    var calls = msg.path("tool_calls");
    var call = calls.path(0);
    var fn = call.path("function");
    String id = call.path("id").asText("");
    String name = fn.path("name").asText("");
    if (calls.isArray() && calls.size()>1) return invalid(1);
    if (!choices.isArray() || choices.size()!=1 || !"tool_calls".equals(choice.path("finish_reason").asText())
        || !"assistant".equals(msg.path("role").asText()) || msg.hasNonNull("refusal")
        || !(content.isMissingNode() || content.isNull() || "".equals(content.textValue()))
        || !calls.isArray() || calls.size()!=1 || !"function".equals(call.path("type").textValue())
        || !call.path("id").isTextual() || id.isBlank() || !ids.add(id)
        ) return invalid(0);
    if (!schemas.containsKey(name) || !fn.path("arguments").isTextual()) return invalid(2);
    JsonNode args;
    try { args = AlphaMcpSession.parse(fn.get("arguments").textValue()); }
    catch (IOException e) { return invalid(2); }
    if (!args.isObject()) return invalid(2);
    String field = violation(schemas.get(name),args,"");
    var result = field == null ? rpc("tools/call",Json.obj("name",name,"arguments",args))
        : error("INVALID_ARGUMENT",field,"参数不符合当前工具声明");
    boolean failed = result.path("isError").asBoolean();
    if (!failed && !name.equals("read_topics") && !name.equals("search_memory")) return Result.FINISHED;
    String text = result.path("content").path(0).path("text").asText();
    messages.add(Json.obj("role","assistant","content",null,"tool_calls",calls));
    messages.add(Json.obj("role","tool","tool_call_id",id,"content",text));
    if (!failed) return Result.CONTINUE;
    // 依赖的重试由读取器负责，不能要求模型改写合法参数来掩盖服务故障。
    return switch (Json.parse(text).path("code").asText()) {
      case "DEPENDENCY_UNAVAILABLE" -> Result.DEPENDENCY_UNAVAILABLE;
      case "BUDGET_EXHAUSTED" -> Result.EXHAUSTED;
      default -> Result.INVALID;
    };
  }

  /** 无合法调用信封时用用户层诊断，不虚构工具回执。 */
  private Result invalid(int reason) {
    String detail = switch (reason) {
      case 1 -> "上一轮输出违反调用规则：单轮只允许发起一个工具调用，禁止并行多调用或同时提交多个结束动作。请只保留当前最合适的一个工具调用重新提交。";
      case 2 -> "上一轮工具调用无效（工具名不在本轮清单中或 arguments 不是完整合法的 JSON 对象）。请核对本轮允许的工具名及参数结构后重新发起单个合法调用。";
      default -> "上一轮输出违反调用规则：必须且只能发起恰好一个工具调用，且 assistant.content 必须为空。请仅使用本轮工具列表中的一个工具重新作答，不要输出自由文本。";
    };
    messages.add(Json.obj("role","user","content",detail));
    return Result.INVALID;
  }

  /** 按 02 附录输入声明使用的关键字校验类型、范围及闭合字段，返回首个错误指针。 */
  private static String violation(JsonNode schema, JsonNode v, String path) {
    for (var sub : schema.path("allOf")) if (violation(sub,v,path)!=null) return path;
    if (schema.has("enum")) {
      boolean found = false;
      for (var value : schema.get("enum")) if (value.equals(v)) found = true;
      if (!found) return path;
    }
    for (var key : schema.path("required")) if (!v.has(key.asText())) return path+"/"+key.asText();
    if (schema.has("oneOf")) {
      int matches=0;
      for (var sub : schema.get("oneOf")) if (violation(sub,v,path)==null) matches++;
      if (matches!=1) return path;
    }
    switch (schema.path("type").asText()) {
      case "object" -> {
        if (!v.isObject()) return path;
        var keys = v.fieldNames();
        while (keys.hasNext()) {
          String k = keys.next();
          var spec = schema.path("properties").get(k);
          if (spec==null) return path;
          String bad = violation(spec,v.get(k),path+"/"+k);
          if (bad!=null) return bad;
        }
      }
      case "array" -> {
        if (!v.isArray() || v.size()<schema.path("minItems").asInt()
            || v.size()>schema.path("maxItems").asInt(Integer.MAX_VALUE)) return path;
        var seen = new HashSet<JsonNode>();
        for (int i=0;i<v.size();i++) {
          if (schema.path("uniqueItems").asBoolean() && !seen.add(v.get(i))) return path+"/"+i;
          String bad = violation(schema.get("items"),v.get(i),path+"/"+i);
          if (bad!=null) return bad;
        }
      }
      case "integer" -> {
        if (!v.isIntegralNumber() || !v.canConvertToLong() || v.longValue()<schema.path("minimum").asLong()
            || v.longValue()>schema.path("maximum").asLong(9007199254740991L)) return path;
      }
      case "string" -> {
        String s=v.textValue();
        if (s==null || s.isBlank() || !StandardCharsets.UTF_8.newEncoder().canEncode(s)
            || s.codePointCount(0,s.length())>schema.path("maxLength").asInt(Integer.MAX_VALUE)
            || schema.has("pattern") && !Pattern.compile(schema.get("pattern").asText()).matcher(s).find()) return path;
        if (schema.has("format")) try { OffsetDateTime.parse(s); }
        catch (java.time.DateTimeException e) { return path; }
      }
      default -> { /* 联合约束由上方的枚举或组合声明处理。 */ }
    }
    return null;
  }

  /** 成功结果的文本与结构化数据同源。 */
  static ObjectNode success(ObjectNode data) {
    return Json.obj("isError",false,"structuredContent",data,"content",List.of(Json.obj("type","text","text",Json.str(data))));
  }

  /** 只向模型返回可纠正的字段和规则，隔离内部异常。 */
  static ObjectNode error(String code,String field,String detail) {
    return Json.obj("isError",true,"content",List.of(Json.obj("type","text","text",
        Json.str(Json.obj("code",code,"field",field,"detail",detail)))));
  }

  /** 关闭分支，后续不得复用该次会话。 */
  @Override public void close() { channel.close(); }
}
