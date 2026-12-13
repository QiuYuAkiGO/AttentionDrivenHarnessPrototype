package dev.attention;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.SQLException;

/** 从本地原消息恢复发言身份与性质，不把助手的答复当作用户的陈述。 */
final class AlphaToolSources {
  /** 元数据不能替代权限核验；仅配合同一修订经 Memory CITE 回读的正文使用。 */
  static ObjectNode metadata(AlphaLedger ledger,AlphaEvidence.Ref ref) throws SQLException {
    try (var q=ledger.connection().prepareStatement("""
        SELECT e.request,c.classification FROM events e
        LEFT JOIN events r ON r.path='/v2/corrections' AND r.state='DURABLE'
          AND json_extract(r.details,'$.record_id')=json_extract(e.details,'$.record_id')
          AND json_extract(r.details,'$.revision')=?
        LEFT JOIN alpha_classification c ON c.event_id=coalesce(r.event_id,e.event_id)
        WHERE e.path='/v2/ingest' AND e.state='DURABLE' AND json_extract(e.details,'$.record_id')=?
        LIMIT 1
        """)) {
      q.setLong(1,ref.revision());
      q.setString(2,ref.id());
      try (var row=q.executeQuery()) {
        if (!row.next()) return null;
        var event=Json.parse(row.getString(1));
        String label=row.getString(2);
        return Json.obj("ref",ref.json(),"occurred_at",event.path("occurred_at"),"speaker",event.path("speaker"),
            "kind",label==null?"PENDING":label);
      }
    }
  }
}
