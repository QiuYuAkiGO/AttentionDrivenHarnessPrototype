package dev.attention;

import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class AlphaMemory implements AutoCloseable {
  private static final Duration TIMEOUT = Duration.ofSeconds(2);
  private static final Set<String> REQUIRED_CAPABILITIES =
      Set.of("durable_ingest", "read_refs", "audience_reads", "author_grants");

  private final AlphaConfig config;
  private final HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT)
      .proxy(HttpClient.Builder.NO_PROXY).version(HttpClient.Version.HTTP_1_1).build();

  record Health(String stream, long head) {}
  record Response(int status, JsonNode body) {
    String code() { return body.path("code").asText(""); }
  }

  AlphaMemory(AlphaConfig config) { this.config = config; }

  Health health() throws InterruptedException {
    Response response = request("/v2/health", null);
    JsonNode body = response.body();
    if (response.status() != 200 || !body.path("status").asText().equals("TEXT_READY")
        || !integer(body.path("api_major"), 2) || body.path("api_major").longValue() != 2
        || !integer(body.path("head_seq"), 0)) throw notReady();
    String stream = body.path("stream_id").asText();
    if (!stream.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))
      throw notReady();
    JsonNode capabilities = body.path("capabilities");
    var found = new HashSet<String>();
    if (!capabilities.isArray()) throw notReady();
    for (var capability : capabilities) {
      if (!capability.isTextual()) throw notReady();
      found.add(capability.textValue());
    }
    if (!found.containsAll(REQUIRED_CAPABILITIES)) throw notReady();
    String character = body.path("character_id").asText();
    if (!character.matches("[A-Za-z0-9_-]{1,128}")) throw notReady();
    if (!character.equals(config.character()))
      throw new AlphaSession.Fatal("MEMORY_IDENTITY_MISMATCH", "character_id");
    return new Health(stream.toLowerCase(java.util.Locale.ROOT), body.path("head_seq").longValue());
  }

  Response lookup(String eventId) throws InterruptedException {
    return request("/v2/receipts?source_instance=" + encode(config.source()) + "&event_id=" + encode(eventId), null);
  }

  Response ingest(AlphaLedger.Entry entry) throws InterruptedException {
    return request(entry.path(), entry.request());
  }

  ObjectNode receipt(String key, Response response) {
    JsonNode body = response.body();
    if (response.status() != 200 || !body.path("status").asText().equals("DURABLE")
        || !body.path("record_id").asText().equals(recordId(key))
        || !integer(body.path("revision"), 1) || !integer(body.path("seq"), 1)) return null;
    return Json.obj("record_id", body.path("record_id"), "revision", body.path("revision"),
        "seq", body.path("seq"));
  }

  // Memory v2 的记录 ID 沿用 v1 字符串转义，控制字符的十六进制字母为小写。
  private String recordId(String key) {
    try {
      String canonical = Json.M.writer().without(JsonWriteFeature.WRITE_HEX_UPPER_CASE.mappedFeature())
          .writeValueAsString(List.of(config.source(), key));
      return Json.hash(canonical.getBytes(StandardCharsets.UTF_8));
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private Response request(String path, String body) throws InterruptedException {
    var request = HttpRequest.newBuilder(config.memory().resolve(path)).timeout(TIMEOUT)
        .header("Authorization", "Bearer " + config.token());
    if (body == null) request.GET();
    else request.header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body));
    var pending = client.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    HttpResponse<String> response;
    try {
      response = pending.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    } catch (ExecutionException | TimeoutException e) {
      pending.cancel(true);
      return new Response(0, Json.obj());
    } catch (InterruptedException e) {
      pending.cancel(true);
      throw e;
    }
    try {
      JsonNode parsed = Json.parse(response.body());
      if (parsed != null && parsed.isObject()) return new Response(response.statusCode(), parsed);
    } catch (IllegalArgumentException ignored) {
      // 截断响应不能证明写入成功或给出明确的业务拒绝。
    }
    return new Response(response.statusCode(), Json.obj());
  }

  private static boolean integer(JsonNode node, long min) {
    return node.isIntegralNumber() && node.canConvertToLong() && node.longValue() >= min;
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static AlphaSession.Fatal notReady() {
    return new AlphaSession.Fatal("MEMORY_NOT_READY", "health");
  }

  @Override public void close() { client.shutdownNow(); }
}
