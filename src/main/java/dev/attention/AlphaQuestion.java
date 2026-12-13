package dev.attention;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 文档优先问答。仅把已知来源和经核验的缺口搜索结果交给作答模型。 */
final class AlphaQuestion {
  /** 本问冻结的受众内事实修订。未知长度的记录不能进入有界增量。 */
  record Change(AlphaEvidence.Ref ref, Integer codepoints, List<JsonNode> spans) {}

  /** 存储提供固定边界、页面代及边界内可作证的事实集合。 */
  record Input(AlphaQuestionTopics.Generation generation, List<Change> pending,
      Map<AlphaEvidence.Ref, Change> allowed, boolean undetermined) {}

  /** 已为本问保留的增量正文及额度之外仍可能有关的变更。 */
  record DeltaPlan(List<Change> reads, boolean omitted) {}

  /** 检查记录是独立一手依据，原生派生材料不得进入答案。 */
  static boolean direct(AlphaEvidence.Ref ref, JsonNode item) {
    return item != null && item.path("basis").asText().equals("direct")
        && Set.of("observation", "self_expression", "tool_attempt", "tool_result", "delivery_receipt")
            .contains(item.path("kind").asText())
        && AlphaQuestionTopics.references(item.path("source_refs")).equals(List.of(ref));
  }
}
