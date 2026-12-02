package dev.attention;

import static dev.attention.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;

final class CloudModels implements ModelDriver {
  private static HttpClient client() {
    return HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .version(HttpClient.Version.HTTP_1_1)
        .build();
  }

  private static final HttpClient SCORING = client(), STREAMING = client();
  private static final ScheduledThreadPoolExecutor DEADLINES =
      new ScheduledThreadPoolExecutor(
          1, Thread.ofPlatform().daemon().name("attention-http-deadline").factory());

  static {
    DEADLINES.setRemoveOnCancelPolicy(true);
  }

  private final Config config;
  private final Semaphore transportSlot;

  CloudModels(Config config) {
    this.config = config;
    this.transportSlot = config.serial() ? new Semaphore(1, true) : null;
  }

  @Override
  public Call call(
      boolean stream,
      ObjectNode body,
      Consumer<String> chunk,
      Consumer<Reply> done,
      Consumer<String> failed,
      Consumer<String> retrying) {
    var stopped = new AtomicBoolean();
    var current = new AtomicReference<Call>();
    Thread coordinator =
        Thread.startVirtualThread(
            () -> {
              try {
                for (int attempt = 1; attempt <= 2 && !stopped.get(); attempt++) {
                  var answer = new CompletableFuture<Reply>();
                  Call exchange =
                      request(
                          stream,
                          body,
                          chunk,
                          answer::complete,
                          error -> answer.completeExceptionally(new IOException(error)));
                  current.set(exchange);
                  if (stopped.get()) {
                    exchange.cancel();
                    return;
                  }
                  try {
                    Reply reply = answer.get();
                    if (!stopped.get()) done.accept(reply);
                    return;
                  } catch (ExecutionException error) {
                    String reason = error.getCause().getMessage();
                    if (stopped.get()) return;
                    if (attempt == 2 || !transientFailure(reason)) {
                      failed.accept(reason);
                      return;
                    }
                    retrying.accept(reason);
                    Thread.sleep(350);
                  } finally {
                    current.compareAndSet(exchange, null);
                  }
                }
              } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
              }
            });
    return () -> {
      stopped.set(true);
      coordinator.interrupt();
      Call exchange = current.get();
      if (exchange != null) exchange.cancel();
    };
  }

  private static boolean transientFailure(String detail) {
    String reason = detail.toLowerCase(java.util.Locale.ROOT);
    return reason.contains("timeout")
        || reason.contains("超时")
        || reason.contains("reset")
        || reason.contains("closed")
        || reason.contains("header parser")
        || reason.contains("connectexception")
        || reason.contains("未完整结束")
        || reason.matches("(?s).*http (408|429|500|502|503|504)\\b.*");
  }

  public Call request(
      boolean stream,
      ObjectNode body,
      Consumer<String> chunk,
      Consumer<Reply> done,
      Consumer<String> failed) {
    var endpoint = stream ? config.executor() : config.scorer();
    int timeoutSeconds = stream || config.serial() ? 35 : 15;
    var req =
        HttpRequest.newBuilder(endpoint.uri())
            .timeout(Duration.ofSeconds(timeoutSeconds))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + endpoint.secret())
            .POST(HttpRequest.BodyPublishers.ofString(str(body)))
            .build();
    var cancelled = new AtomicBoolean();
    var active = new AtomicReference<InputStream>();
    var timer = new AtomicReference<ScheduledFuture<?>>();
    Thread worker =
        Thread.ofVirtual()
            .unstarted(
                () -> {
                  boolean acquired = false;
                  try {
                    if (transportSlot != null) {
                      transportSlot.acquire();
                      acquired = true;
                    }
                    if (cancelled.get()) return;
                    var response =
                        (stream || config.serial() ? STREAMING : SCORING)
                            .send(req, HttpResponse.BodyHandlers.ofInputStream());
                    try (InputStream input = response.body()) {
                      active.set(input);
                      if (cancelled.get()) return;
                      if (response.statusCode() / 100 != 2) {
                        String detail =
                            new String(input.readNBytes(1200), StandardCharsets.UTF_8)
                                .replaceAll("sk-[A-Za-z0-9_-]+", "[redacted]");
                        throw new IOException("HTTP " + response.statusCode() + " " + detail);
                      }
                      Reply reply;
                      if (stream) reply = readStream(input, chunk, cancelled);
                      else {
                        var node = M.readTree(input);
                        String content =
                            node.path("choices").path(0).path("message").path("content").asText();
                        if (content.isBlank()) throw new IOException("评分服务未返回内容");
                        reply =
                            new Reply(
                                content,
                                node.get("usage"),
                                node.path("model").asText(null),
                                node.path("system_fingerprint").asText(null));
                      }
                      if (cancelled.compareAndSet(false, true)) done.accept(reply);
                    }
                  } catch (Exception e) {
                    if (cancelled.compareAndSet(false, true))
                      failed.accept(e.getClass().getSimpleName() + " " + e.getMessage());
                  } finally {
                    active.set(null);
                    if (acquired) transportSlot.release();
                    var deadline = timer.get();
                    if (deadline != null) deadline.cancel(false);
                  }
                });
    Runnable stop =
        () -> {
          worker.interrupt();
          InputStream in = active.get();
          if (in != null)
            Thread.startVirtualThread(
                () -> {
                  try {
                    in.close();
                  } catch (IOException ignored) {
                  }
                });
        };
    timer.set(
        DEADLINES.schedule(
            () -> {
              if (cancelled.compareAndSet(false, true)) {
                stop.run();
                Thread.startVirtualThread(() -> failed.accept("云模型请求超时 " + timeoutSeconds + " 秒"));
              }
            },
            timeoutSeconds,
            TimeUnit.SECONDS));
    worker.start();
    return () -> {
      if (cancelled.compareAndSet(false, true)) stop.run();
      timer.get().cancel(false);
    };
  }

  private static Reply readStream(InputStream in, Consumer<String> chunk, AtomicBoolean cancelled)
      throws IOException {
    var result = new StringBuilder();
    JsonNode usage = null;
    boolean ended = false;
    String model = null, fingerprint = null;
    var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
    String line;
    while (!cancelled.get() && (line = reader.readLine()) != null) {
      if (!line.startsWith("data:")) continue;
      String data = line.substring(5).strip();
      if (data.equals("[DONE]")) {
        ended = true;
        break;
      }
      if (data.isEmpty()) continue;
      JsonNode packet = parse(data);
      if (packet.hasNonNull("model")) model = packet.get("model").asText();
      if (packet.hasNonNull("system_fingerprint"))
        fingerprint = packet.get("system_fingerprint").asText();
      if (packet.has("error"))
        throw new IOException("流式服务返回错误 " + packet.path("error").path("code").asText());
      if (packet.hasNonNull("usage")) usage = packet.get("usage");
      JsonNode delta = packet.path("choices").path(0).path("delta").path("content");
      if (delta.isTextual() && !delta.asText().isEmpty()) {
        result.append(delta.textValue());
        chunk.accept(delta.textValue());
      }
    }
    if (!ended || result.isEmpty()) throw new IOException("生成流未完整结束");
    return new Reply(result.toString(), usage, model, fingerprint);
  }
}
