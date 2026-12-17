package dev.attention;

import static dev.attention.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** VRlite 草案 v1。单连接串行请求，仅按次申请短时控制。 */
final class VrliteClient implements AutoCloseable {
  private final BufferedWriter writer;
  private final BlockingQueue<String> replies = new ArrayBlockingQueue<>(16);
  private final Thread reader;
  private final Set<String> methods = new HashSet<>();
  private final String session;
  private final int timeoutMs;
  private long sequence;
  private boolean blocked;

  VrliteClient(BufferedReader input, BufferedWriter writer) throws IOException {
    this(input, writer, 2000);
  }

  VrliteClient(BufferedReader input, BufferedWriter writer, int timeoutMs) throws IOException {
    this.writer = writer;
    this.timeoutMs = timeoutMs;
    reader = Thread.startVirtualThread(() -> {
      try {
        String line;
        while ((line = input.readLine()) != null) replies.put(line);
      } catch (IOException ignored) {
        // EOF 和读取失败都使本次连接失效。
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } finally {
        replies.offer("");
      }
    });
    try {
      var description = rpc("api.describe", obj());
      if (!"1".equals(description.path("version").asText()) || !description.path("methods").isArray())
        throw new IOException("不支持的 VRlite API");
      session = required(description, "session");
      for (var name : description.path("methods")) if (name.isTextual()) methods.add(name.textValue());
    } catch (IOException e) {
      close();
      throw e;
    }
  }

  synchronized JsonNode snapshot() throws IOException {
    return rpc("world.snapshot", obj());
  }

  synchronized JsonNode status(String id) throws IOException {
    return receipt(rpc("action.status", obj("action_id", id)), id);
  }

  synchronized JsonNode grab(String id, String prop) throws IOException {
    return action("prop.grab", id, obj("prop", prop, "target_face", "near"));
  }

  synchronized JsonNode chat(String id, String text) throws IOException {
    return action("chat.send", id, obj("text", text));
  }

  private JsonNode action(String method, String id, ObjectNode params) throws IOException {
    if (blocked || id.isBlank()) throw new IOException("请重新核验会话和动作");
    for (String name : List.of(method, "control.acquire", "control.release", "action.status",
        "world.snapshot")) check(name);
    blocked = true;
    String control = required(rpc("control.acquire", obj("mode", "short")), "control");
    JsonNode result;
    try {
      try {
        result = receipt(rpc(method, params.put("action_id", id).put("control", control)), id);
      } catch (InterruptedIOException timeout) {
        result = obj("action_id", id, "status", "unknown");
      }
      boolean uncertain = "unknown".equals(result.path("status").asText());
      if (uncertain || "submitted".equals(result.path("status").asText())) {
        try {
          result = status(id);
        } catch (InterruptedIOException timeout) {
          result = obj("action_id", id, "status", "unknown");
        }
      }
      if (uncertain || !"confirmed".equals(result.path("status").asText()))
        result = obj("receipt", result, "action_id", id, "status", result.path("status"),
            "snapshot", snapshot());
    } finally {
      if (!rpc("control.release", obj("control", control)).path("released").booleanValue())
        throw new IOException("控制权交还未确认");
    }
    blocked = !"confirmed".equals(result.path("status").asText());
    return result;
  }

  private static JsonNode receipt(JsonNode node, String id) throws IOException {
    if (!id.equals(required(node, "action_id"))
        || !Set.of("submitted", "confirmed", "failed", "unknown").contains(required(node, "status")))
      throw new IOException("无效动作回执");
    return node;
  }

  private static String required(JsonNode node, String field) throws IOException {
    String value = node.path(field).textValue();
    if (value == null || value.isBlank()) throw new IOException("缺少 VRlite 字段 " + field);
    return value;
  }

  private void check(String method) throws IOException {
    if (!methods.contains(method)) throw new IOException("VRlite 未授权或未公布 " + method);
  }

  private JsonNode rpc(String method, ObjectNode params) throws IOException {
    if (!method.equals("api.describe")) {
      check(method);
      params.put("session", session);
    }
    writer.write(str(obj("jsonrpc", "2.0", "id", ++sequence, "method", method, "params", params)));
    writer.write('\n');
    writer.flush();
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    while (true) {
      String line;
      try {
        long remaining = deadline - System.nanoTime();
        line = remaining <= 0 ? null : replies.poll(remaining, TimeUnit.NANOSECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("VRlite 请求中断");
      }
      if (line == null) throw new InterruptedIOException(method + " 超时");
      if (line.isEmpty()) throw new EOFException("VRlite 桥接已关闭");
      JsonNode reply;
      try {
        reply = parse(line);
      } catch (IllegalArgumentException e) {
        throw new IOException("无效 VRlite JSON");
      }
      var id = reply.path("id");
      if (!"2.0".equals(reply.path("jsonrpc").asText()) || !id.isIntegralNumber()
          || !id.canConvertToLong() || id.longValue() > sequence)
        throw new IOException("无效 VRlite 响应");
      if (id.longValue() < sequence) continue; // 先前已超时的请求
      if (reply.has("error") || !reply.path("result").isObject()) {
        blocked = true;
        throw new IOException(method + " 失败，错误码 " + reply.path("error").path("code").asInt());
      }
      return reply.get("result");
    }
  }

  @Override public void close() {
    reader.interrupt();
  }
}
