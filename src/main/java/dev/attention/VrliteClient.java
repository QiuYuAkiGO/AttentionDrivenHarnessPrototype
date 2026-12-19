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
  // Windows 匿名管道写可能停在本机调用中，调用方必须还能关闭子进程。
  private final ExecutorService writes = Executors.newSingleThreadExecutor(
      Thread.ofPlatform().daemon().name("vrlite-writer").factory());
  private final BlockingQueue<String> replies = new ArrayBlockingQueue<>(16);
  private final Thread reader;
  private final Set<String> methods = new HashSet<>();
  private final String session;
  private final int timeoutMs;
  private long sequence;
  private boolean blocked;
  private volatile boolean closed;

  VrliteClient(BufferedReader input, BufferedWriter writer) throws IOException {
    this(input, writer, 2000);
  }

  VrliteClient(BufferedReader input, BufferedWriter writer, int timeoutMs) throws IOException {
    this.writer = writer;
    this.timeoutMs = timeoutMs;
    reader = Thread.ofPlatform().daemon().name("vrlite-reader").start(() -> {
      try (input) {
        String line;
        while (!closed && (line = input.readLine()) != null) replies.put(line);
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
    } catch (IOException | RuntimeException e) {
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
    try (var lease = new ControlLease(control)) {
      try {
        result = receipt(rpc(method, params.put("action_id", id).put("control", lease.token)), id);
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
    }
    blocked = !"confirmed".equals(result.path("status").asText());
    return result;
  }

  /** 交还失败不能覆盖原始异常。写入状态不明的管道不能再追加任何帧。 */
  private final class ControlLease implements Closeable {
    private final String token;

    ControlLease(String token) { this.token = token; }

    @Override public void close() throws IOException {
      if (!closed && !rpc("control.release", obj("control", token)).path("released").booleanValue())
        throw new IOException("控制权交还未确认");
    }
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

  private void send(String frame, String method, long deadline) throws IOException {
    if (closed) throw new EOFException("VRlite 桥接已关闭");
    try {
      var sent = writes.submit(() -> {
        writer.write(frame);
        writer.write('\n');
        writer.flush();
        return null;
      });
      sent.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
    } catch (TimeoutException e) {
      close();
      // 区别于响应超时，写入可能只完成了半帧，必须放弃这条连接。
      throw new IOException(method + " 写入超时，结果未知", e);
    } catch (InterruptedException e) {
      close();
      Thread.currentThread().interrupt();
      throw new IOException("VRlite 写入中断", e);
    } catch (ExecutionException | RejectedExecutionException e) {
      close();
      throw new IOException("VRlite 写入失败", e);
    }
  }

  private JsonNode rpc(String method, ObjectNode params) throws IOException {
    if (!method.equals("api.describe")) {
      check(method);
      params.put("session", session);
    }
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    send(str(obj("jsonrpc", "2.0", "id", ++sequence, "method", method, "params", params)),
        method, deadline);
    while (true) {
      String line;
      try {
        long remaining = deadline - System.nanoTime();
        line = remaining <= 0 ? null : replies.poll(remaining, TimeUnit.NANOSECONDS);
      } catch (InterruptedException e) {
        close();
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
    closed = true;
    writes.shutdownNow();
    reader.interrupt();
    replies.clear();
    replies.offer("");
  }
}
