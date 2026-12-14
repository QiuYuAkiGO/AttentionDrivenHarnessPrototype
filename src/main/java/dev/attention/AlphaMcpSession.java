package dev.attention;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.BiFunction;

/** 单个分支的进程内 MCP 传输。业务授权及动作提交由绑定的宿主负责。 */
final class AlphaMcpSession implements AutoCloseable {
  static final String VERSION = "2025-11-25";
  private static final JsonNode CATALOG = Json.parse(resource("tools.json"));
  private final Set<String> visible;
  private final BiFunction<String,ObjectNode,ObjectNode> invoke;
  private final Set<JsonNode> active = new HashSet<>();
  private final Set<JsonNode> cancelled = new HashSet<>();
  private boolean initialized, ready, closed;

  /** 读取随 JAR 发布的审核版声明及分支模板，缺失时拒绝启动。 */
  static String resource(String name) {
    try (var in = AlphaMcpSession.class.getResourceAsStream("/alpha/" + name)) {
      return new String(Objects.requireNonNull(in, name).readAllBytes(), StandardCharsets.UTF_8).strip();
    } catch (IOException e) { throw new IllegalStateException(name, e); }
  }

  /** 按当前分支的工具白名单及已绑定处理器创建未握手的通道。 */
  static AlphaMcpSession open(Set<String> visibleTools, BiFunction<String,ObjectNode,ObjectNode> invoke) {
    return new AlphaMcpSession(visibleTools, invoke);
  }

  /** 固定可见集合，防止握手后通过修改调用方集合扩大权限。 */
  private AlphaMcpSession(Set<String> names, BiFunction<String,ObjectNode,ObjectNode> handler) {
    visible = Set.copyOf(names);
    if (!visible.stream().allMatch(CATALOG::has)) throw new IllegalArgumentException("tools");
    invoke = Objects.requireNonNull(handler);
  }

  /** 以严格 UTF-8 解码单条消息，拒绝重复字段和尾随数据。 */
  static JsonNode parse(String value) throws IOException {
    return Json.M.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(value);
  }

  /** 编码一对一 JSON-RPC 结果，绝不外带宿主上下文。 */
  private static Optional<byte[]> response(JsonNode id, String key, Object value) {
    return Optional.of(Json.str(Json.obj("jsonrpc","2.0","id",id,key,value)).getBytes(StandardCharsets.UTF_8));
  }

  /** 协议错误保留请求编号，与工具业务错误分开。 */
  private static Optional<byte[]> error(JsonNode id, int code, String message) {
    return response(id,"error",Json.obj("code",code,"message",message));
  }

  /**
   * 分派完整信封，业务回调期间释放通道锁以允许取消。
   * @param utf8 一条 JSON-RPC 请求或通知
   * @return 响应字节，通知或被取消的调用为空
   */
  Optional<byte[]> exchange(byte[] utf8) {
    JsonNode id, params;
    String name;
    synchronized (this) {
      if (closed) throw new IllegalStateException("closed");
      JsonNode frame;
      try {
        frame = parse(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(utf8)).toString());
      } catch (IOException e) { return error(null,-32700,"Parse error"); }
      id = frame.get("id");
      if (!"2.0".equals(frame.path("jsonrpc").textValue()) || !frame.path("method").isTextual()
          || (id != null && !id.isTextual() && !id.isIntegralNumber()))
        return error(null,-32600,"Invalid Request");
      String method = frame.get("method").textValue();
      params = frame.path("params");
      if (id == null) {
        if (method.equals("notifications/initialized") && initialized) ready = true;
        if (method.equals("notifications/cancelled") && active.contains(params.get("requestId")))
          cancelled.add(params.get("requestId"));
        return Optional.empty();
      }
      if (active.contains(id)) return error(id,-32600,"Duplicate request ID");
      if (method.equals("initialize")) {
        if (initialized || !VERSION.equals(params.path("protocolVersion").textValue())
            || !params.path("capabilities").isObject() || !params.path("clientInfo").path("name").isTextual()
            || !params.path("clientInfo").path("version").isTextual()) {
          close();
          return error(id,-32602,"Invalid initialization");
        }
        initialized = true;
        return response(id,"result",Json.obj("protocolVersion",VERSION,"serverInfo",
            Json.obj("name","alpha-tools","version","1"),"capabilities",Json.obj("tools",Json.obj("listChanged",false))));
      }
      if (!method.equals("tools/list") && !method.equals("tools/call")) return error(id,-32601,"Method not found");
      if (!ready) return error(id,-32002,"Not initialized");
      if (method.equals("tools/list"))
        return response(id,"result",Json.obj("tools",visible.stream().sorted().map(CATALOG::get).toList()));
      name = params.path("name").textValue();
      if (params.size()!=2 || name==null || !visible.contains(name) || !params.path("arguments").isObject())
        return error(id,-32602,"Invalid tool call");
      active.add(id);
    }
    try {
      var result = invoke.apply(name,(ObjectNode)params.get("arguments"));
      synchronized (this) {
        active.remove(id);
        return closed || cancelled.remove(id) ? Optional.empty() : response(id,"result",result);
      }
    } catch (RuntimeException | Error failure) {
      synchronized (this) { active.remove(id); cancelled.remove(id); }
      throw failure;
    }
  }

  /** 撤销返回资格，保留业务层已经提交的动作。 */
  @Override public synchronized void close() {
    closed = true;
    active.clear();
    cancelled.clear();
  }
}
