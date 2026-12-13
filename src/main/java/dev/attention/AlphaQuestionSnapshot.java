package dev.attention;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 从后台登记和活动指针取得本问固定、只读的取证现场。 */
final class AlphaQuestionSnapshot implements AlphaQuestionState {
  /** 一条当前可用来源与受众内登记序号。 */
  private record Source(long seq, AlphaQuestion.Change change) {}

  /** 按受众入站边界还原已确认的一手事实。 */
  private record Sources(long lastSeq, Map<String, Source> live, boolean incomplete) {}

  /** 本问可用的发布代与该代消费的受众水位。 */
  private record Published(AlphaQuestionTopics.Generation generation, long watermark) {}

  private final AlphaConfig config;
  private final AlphaLedger ledger;
  private final String stream;

  /** 绑定阶段三共享存储、可信角色和 Memory 流。 */
  AlphaQuestionSnapshot(AlphaConfig config, AlphaLedger ledger, String stream) {
    this.config = config;
    this.ledger = ledger;
    this.stream = stream;
  }

  /** 固定入站边界、实际已登记事实和同一受众可用的一代。 */
  @Override public AlphaQuestion.Input freeze(AlphaForegroundStore.Task task) throws SQLException {
    Long inbound = ledger.inboundSeq(task.id());
    if (inbound == null) return null;
    String scope = AlphaDreaming.scopeKey(config.character(), stream, task.audience());
    var sources = sources(scope, inbound);
    var published = published(scope, task.audience(), sources.lastSeq());
    long consumed = published == null ? 0 : published.watermark();
    var allowed = new LinkedHashMap<AlphaEvidence.Ref, AlphaQuestion.Change>();
    var pending = new ArrayList<AlphaQuestion.Change>();
    for (var source : sources.live().values()) {
      allowed.put(source.change().ref(), source.change());
      if (source.seq() > consumed) pending.add(source.change());
    }
    return new AlphaQuestion.Input(published == null ? null : published.generation(),
        List.copyOf(pending), Map.copyOf(allowed), sources.incomplete() || pendingClassification(scope, inbound));
  }

  /** 按受众序号消化确认范围内的来源和失效目标。 */
  private Sources sources(String scope, long inbound) throws SQLException {
    var live = new LinkedHashMap<String, Source>();
    long lastSeq = 0;
    boolean incomplete = false;
    try (var query = ledger.connection().prepareStatement("""
        SELECT c.seq,c.kind,c.record_id,c.record_rev,c.target_id,c.codepoints,
               e.event_id AS original_id,original.classification,original.fact_spans,
               CASE WHEN instr(json_extract(e.request,'$.content'),char(0))=0
                    THEN length(json_extract(e.request,'$.content')) END AS original_length
        FROM wiki_change c JOIN wiki_inbound i USING(scope_key,event_key)
        LEFT JOIN events e ON e.path='/v2/ingest' AND e.state='DURABLE'
          AND json_extract(e.details,'$.record_id')=c.record_id
          AND json_extract(e.details,'$.revision')=c.record_rev
        LEFT JOIN alpha_classification original ON original.event_id=coalesce(e.event_id,c.event_key)
        WHERE c.scope_key=? AND i.inbound_seq<=?
        ORDER BY c.seq
        """)) {
      query.setString(1, scope);
      query.setLong(2, inbound);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          long seq = rows.getLong("seq");
          if (seq != lastSeq + 1) incomplete = true;
          lastSeq = seq;
          String id = rows.getString("record_id");
          String target = rows.getString("target_id");
          if (target != null) live.remove(target);
          // 当前修订或权限变化按受众序号覆盖该 ID 的旧依据。
          live.remove(id);
          String kind = rows.getString("kind");
          String classification = rows.getString("classification");
          boolean confirmedOriginal = "FACT".equals(classification) || "MIXED".equals(classification);
          if (!"SOURCE".equals(kind) && !("MESSAGE".equals(kind) && confirmedOriginal)) continue;
          if (rows.getString("original_id") != null && classification == null) {
            incomplete = true;
            continue;
          }
          if ("QUESTION".equals(classification) || "TASK".equals(classification)) continue;
          var ref = new AlphaEvidence.Ref(id, rows.getLong("record_rev"));
          int length = rows.getInt("codepoints");
          Integer size = rows.wasNull() ? null : length;
          if (size == null && confirmedOriginal) {
            int originalLength = rows.getInt("original_length");
            if (!rows.wasNull()) size = originalLength;
          }
          var spans = new ArrayList<JsonNode>();
          if ("MIXED".equals(classification)) Json.parse(rows.getString("fact_spans")).forEach(spans::add);
          live.put(id, new Source(seq, new AlphaQuestion.Change(ref, size, List.copyOf(spans))));
        }
      }
    }
    return new Sources(lastSeq, live, incomplete);
  }

  /** 未归类或尚未收到持久回执的早期入站会阻止完整性判断。 */
  private boolean pendingClassification(String scope, long inbound) throws SQLException {
    try (var query = ledger.connection().prepareStatement("""
        SELECT 1 FROM wiki_inbound
        WHERE scope_key=? AND inbound_seq<=? AND consumed=0 LIMIT 1
        """)) {
      query.setString(1, scope);
      query.setLong(2, inbound);
      try (var rows = query.executeQuery()) { return rows.next(); }
    }
  }

  /** 整理只能继承本批开始时的活动代，禁止回退到已被替换的旧页面。 */
  AlphaQuestionTopics.Generation baseline(AlphaDreaming.Frozen frozen, String conversation) throws SQLException {
    if (frozen.baseGeneration()==null) return null;
    var base=published(frozen.scopeKey(),conversation,frozen.throughSeq());
    return base!=null && frozen.baseGeneration().equals(base.generation().id()) ? base.generation() : null;
  }

  /** 只沿活动指针向前找已发布且在问题水位内的完整代。 */
  private Published published(String scope, String audience, long through) throws SQLException {
    try (var query = ledger.connection().prepareStatement("""
        WITH RECURSIVE chain(id,depth) AS (
          SELECT active_generation,0 FROM wiki_audience WHERE scope_key=?
          UNION ALL
          SELECT g.base_generation,chain.depth+1 FROM chain
          JOIN wiki_generation g ON g.generation_id=chain.id
          WHERE chain.depth=0 AND g.scope_key=?
        )
        SELECT g.generation_id,g.revision,g.fact_watermark,g.manifest_sha256
        FROM chain JOIN wiki_generation g ON g.generation_id=chain.id
        WHERE g.scope_key=? AND g.state='ACTIVE' AND g.fact_watermark<=?
        ORDER BY chain.depth
        """)) {
      query.setString(1, scope);
      query.setString(2, scope);
      query.setString(3, scope);
      query.setLong(4, through);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          String id = rows.getString(1);
          long revision = rows.getLong(2);
          long watermark = rows.getLong(3);
          String hash = rows.getString(4);
          if (!id.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")) continue;
          Path directory = config.directory().resolve("wiki").resolve(scope).resolve(id);
          var files = hash == null ? Json.obj() : manifest(directory, audience, id, revision, watermark, hash);
          if (files != null) return new Published(new AlphaQuestionTopics.Generation(id, revision, directory, files),
              watermark);
        }
      }
    }
    return null;
  }

  /** 比对活动指针保存的清单指纹和受众信息，再使用本代登记的页面。 */
  private JsonNode manifest(Path directory, String audience, String id, long revision, long watermark, String hash) {
    try {
      Path file = directory.resolve("manifest.json");
      if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return null;
      byte[] bytes = Files.readAllBytes(file);
      if (!hash.equals(Json.hash(bytes))) return null;
      var value = Json.parse(new String(bytes, StandardCharsets.UTF_8));
      if (value == null || value.path("format_version").asInt() != 1
          || !id.equals(value.path("generation_id").asText()) || value.path("revision").asLong() != revision
          || value.path("fact_watermark").asLong(-1) != watermark || !value.path("files").isObject()) return null;
      var scope = value.path("audience");
      if (!config.character().equals(scope.path("character_id").asText())
          || !stream.equals(scope.path("stream_id").asText())
          || !audience.equals(scope.path("conversation_id").asText())) return null;
      return value.path("files");
    } catch (IOException | IllegalArgumentException invalid) {
      return null;
    }
  }
}
