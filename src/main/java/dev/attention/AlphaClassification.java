package dev.attention;

import com.fasterxml.jackson.databind.JsonNode;

/** 模型确认的消息类别与混合消息中的新增事实区间。 */
record AlphaClassification(Kind kind, JsonNode spans) {
  /** 按内容区分事实、问题和两者并存的消息。 */
  enum Kind { FACT, QUESTION, MIXED, TASK }

  /**
   * 校验评分中附带的归类。区间按冻结原文的 Unicode 码点定位。
   * @param row 模型返回的单条评分
   * @param content 渠道入账的完整原文
   * @return 已校验的类别和区间
   */
  static AlphaClassification parse(JsonNode row, String content) {
    var label = row.path("classification");
    if (!label.isTextual()) throw new IllegalArgumentException("classification");
    Kind kind = Kind.valueOf(label.textValue());
    var intervals = row.path("fact_spans");
    if (kind != Kind.MIXED) {
      if (!intervals.isMissingNode() && (!intervals.isArray() || !intervals.isEmpty()))
        throw new IllegalArgumentException("fact_spans");
      return new AlphaClassification(kind, Json.M.createArrayNode());
    }
    if (!intervals.isArray() || intervals.isEmpty()) throw new IllegalArgumentException("fact_spans");
    int limit = content.codePointCount(0, content.length());
    long previousEnd = 0;
    for (JsonNode interval : intervals) {
      if (!interval.isArray() || interval.size() != 2
          || !AlphaMemory.integer(interval.get(0), previousEnd)
          || interval.get(0).longValue() >= limit
          || !AlphaMemory.integer(interval.get(1), interval.get(0).longValue() + 1)
          || interval.get(1).longValue() > limit)
        throw new IllegalArgumentException("fact_spans");
      previousEnd = interval.get(1).longValue();
    }
    return new AlphaClassification(kind, intervals.deepCopy());
  }
}
