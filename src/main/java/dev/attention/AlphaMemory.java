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

/** Alpha 到固定版 Memory v2 的 HTTP 边界，负责握手、写入、查询及回执校验。 */
final class AlphaMemory implements AutoCloseable {
  private static final Duration TIMEOUT = Duration.ofSeconds(2);
  private static final Set<String> REQUIRED_CAPABILITIES =
      Set.of("durable_ingest", "read_refs", "audience_reads", "author_grants");

  private final AlphaConfig config;
  private final HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT)
      .proxy(HttpClient.Builder.NO_PROXY).version(HttpClient.Version.HTTP_1_1).build();

  /** 通过健康检查的 Memory 流标识及其当前变更水位。 */
  record Health(String stream, long head, String retrievalMode) {}
  /** HTTP 状态与响应对象，状态为 0 表示调用没有拿到 HTTP 响应。 */
  record Response(int status, JsonNode body) {
    /** 提取 Memory 返回的业务错误码，未返回错误码时取空字符串。 */
    String code() { return body.path("code").asText(""); }
  }

  /** 使用已校验的连接配置建立本地 Memory 客户端。 */
  AlphaMemory(AlphaConfig config) { this.config = config; }

  /**
   * 核验 Memory 就绪状态、协议、角色和必需能力。
   * @return 供账本建立或验证绑定的流标识与水位
   */
  Health health() throws InterruptedException {
    Response response = request("/v2/health", null);
    JsonNode body = response.body();
    boolean legacy = body.path("status").asText().equals("TEXT_READY")
        && integer(body.path("api_major"), 2) && body.path("api_major").longValue() == 2;
    // 0358280 版 Memory 用 schema_version + retrieval_mode 表示同一就绪条件。
    boolean current = body.path("status").asText().equals("ok")
        && integer(body.path("schema_version"), 2) && body.path("schema_version").longValue() == 2
        && body.path("retrieval_mode").asText().equals("CELLS");
    if (response.status() != 200 || !(legacy || current) || !integer(body.path("head_seq"), 0))
      throw notReady();
    String stream = body.path("stream_id").asText();
    if (!stream.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))
      throw notReady();
    if (legacy) {
      JsonNode capabilities = body.path("capabilities");
      var found = new HashSet<String>();
      if (!capabilities.isArray()) throw notReady();
      for (var capability : capabilities) {
        if (!capability.isTextual()) throw notReady();
        found.add(capability.textValue());
      }
      if (!found.containsAll(REQUIRED_CAPABILITIES)) throw notReady();
    }
    String character = body.path("character_id").asText();
    if (!character.matches("[A-Za-z0-9_-]{1,128}")) throw notReady();
    if (!character.equals(config.character()))
      throw new AlphaSession.Fatal("MEMORY_IDENTITY_MISMATCH", "character_id");
    return new Health(stream.toLowerCase(java.util.Locale.ROOT), body.path("head_seq").longValue(),
        body.path("retrieval_mode").textValue());
  }

  /** 读取目标受众当前可引用的原文。 */
  Response read(JsonNode query) throws InterruptedException {
    return request("/v2/read", Json.str(query));
  }

  /** 仅为已确认缺口查询 Memory 原生候选。 */
  Response recall(JsonNode query) throws InterruptedException {
    return request("/v2/recall", Json.str(query));
  }

  /** 以普通服务凭据向受众提交一页派生候选。 */
  Response candidates(JsonNode body) throws InterruptedException {
    return request("/v2/candidates", Json.str(body), config.token());
  }

  /** 在指定流和固定上界下读取变更页，首屏由服务端选择上界。 */
  Response changes(String stream, long after, Long through) throws InterruptedException {
    return request("/v2/changes?stream_id=" + encode(stream) + "&after=" + after
        + (through == null ? "" : "&through=" + through), null);
  }

  /** 使用固定写入源和事件键从 Memory 查询已有回执。 */
  Response lookup(String eventId) throws InterruptedException {
    return request("/v2/receipts?source_instance=" + encode(config.source()) + "&event_id=" + encode(eventId), null);
  }

  /** 按账本记录的原路径和原载荷发送已冻结的写入请求。 */
  Response ingest(AlphaLedger.Entry entry) throws InterruptedException {
    return request(entry.path(), Json.str(AlphaLedger.persistedCommand(entry.request())), entry.path().startsWith(AlphaControl.GRANTS)
        ? config.grantToken() : config.token());
  }

  /**
   * 确认响应是此事件的有效持久回执，并保留记录 ID、修订号和序号。
   * @return 校验通过的回执字段，或在响应不能证明持久化时返回 {@code null}
   */
  ObjectNode receipt(AlphaLedger.Entry entry, Response response) {
    JsonNode body = response.body();
    if (response.status() != 200 || !durable(body) || !integer(body.path("seq"), 1)) return null;
    String path = entry.path();
    JsonNode command = Json.parse(entry.request());
    if (path.startsWith(AlphaControl.GRANTS)) {
      // 0358280 的授权回执使用不透明 grant_id，且可能省略来源 ref。
      String grant = body.path("grant_id").asText();
      if (grant.isBlank() || grant.length() > 128) return null;
      var receipt = Json.obj("grant_id", grant, "seq", body.path("seq"));
      if (path.equals(AlphaControl.GRANTS)) {
        var ref = command.path("source_ref");
        String record = body.path("record_id").asText(ref.path("record_id").asText());
        long revision = body.path("revision").isIntegralNumber()
            ? body.path("revision").longValue() : ref.path("revision").asLong();
        if (!AlphaControl.RECORD_ID.matcher(record).matches() || !integer(body.path("revision"), 1)
            && !integer(ref.path("revision"), 1)) return null;
        if (body.path("record_id").isTextual() && !record.equals(ref.path("record_id").asText()))
          return null;
        if (body.path("revision").isIntegralNumber() && revision != ref.path("revision").longValue())
          return null;
        receipt.put("record_id", record).put("revision", revision);
      } else if (!path.equals(AlphaControl.GRANTS + "/" + grant + "/revoke")) {
        return null;
      }
      return receipt;
    }
    String record = body.path("record_id").asText();
    if (!AlphaControl.RECORD_ID.matcher(record).matches() || !integer(body.path("revision"), 1))
      return null;
    long revision = body.path("revision").longValue();
    var receipt = Json.obj("record_id", record, "revision", revision, "seq", body.path("seq"));
    if (path.equals(AlphaLedger.INGEST)) return receipt;
    if (path.equals(AlphaControl.CORRECTIONS)) {
      long expected = command.path("expected_revision").longValue();
      return record.equals(command.path("record_id").asText()) && revision - 1 == expected ? receipt : null;
    }
    return null;
  }

  // Memory v2 的记录 ID 沿用 v1 字符串转义，控制字符的十六进制字母为小写。
  /** 根据固定写入源、事件键和 Memory v2 的 JSON 转义规则计算记录 ID。 */
  private String recordId(String key) {
    try {
      String canonical = Json.M.writer().without(JsonWriteFeature.WRITE_HEX_UPPER_CASE.mappedFeature())
          .writeValueAsString(List.of(config.source(), key));
      return Json.hash(canonical.getBytes(StandardCharsets.UTF_8));
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * 向配置的回环 Memory 服务发出带凭据的请求，限制等待完整响应的时间。
   * @param path 内部定义的 v2 路由及已编码的查询参数
   * @param body 冻结的 POST 正文，为 {@code null} 时发送 GET
   */
  private Response request(String path, String body) throws InterruptedException {
    return request(path, body, config.token());
  }

  /** 仅在对应的 Memory 路由绑定由本地配置选定的凭据。 */
  private Response request(String path, String body, String token) throws InterruptedException {
    var request = HttpRequest.newBuilder(config.memory().resolve(path)).timeout(TIMEOUT)
        .header("Authorization", "Bearer " + token);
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

  /** 确认 JSON 字段是可由 long 表示且达到指定下限的整数。 */
  static boolean integer(JsonNode node, long min) {
    return node.isIntegralNumber() && node.canConvertToLong() && node.longValue() >= min;
  }

  /** 兼容旧版 {@code status} 与 0358280 版 {@code state} 两种持久回执字段。 */
  static boolean durable(JsonNode body) {
    return body.path("status").asText().equals("DURABLE")
        || body.path("state").asText().equals("DURABLE");
  }

  /** 按 UTF-8 编码单个查询参数值。 */
  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  /** 构造健康握手未满足就绪条件时的错误。 */
  private static AlphaSession.Fatal notReady() {
    return new AlphaSession.Fatal("MEMORY_NOT_READY", "health");
  }

  /** 关闭 HTTP 客户端并取消未完成的调用。 */
  @Override public void close() { client.shutdownNow(); }
}
