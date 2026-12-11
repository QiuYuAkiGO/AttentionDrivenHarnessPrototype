package dev.attention;

import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 从固定发布代读取并验证目录、专题和原文之间的依赖。 */
final class AlphaQuestionTopics {
  /** 与活动指针一起冻结的清单数据。 */
  record Generation(String id, long revision, Path directory, JsonNode files) {}

  private final Generation generation;
  private final AlphaQuestionMemory memory;
  private final Set<AlphaEvidence.Ref> allowed;
  private final Map<String, Set<AlphaEvidence.Ref>> checked = new HashMap<>();
  private final Set<String> checking = new HashSet<>();
  private final Set<String> openedTopics = new HashSet<>();
  private final Set<AlphaEvidence.Ref> visiblePages = new LinkedHashSet<>();

  /** 读取器只接收存储层已按当前受众和问题边界过滤的代。 */
  AlphaQuestionTopics(Generation generation, AlphaQuestionMemory memory, Set<AlphaEvidence.Ref> allowed) {
    this.generation = generation;
    this.memory = memory;
    this.allowed = allowed;
  }

  /** 返回可交给选页模型的已核验描述。 */
  List<ObjectNode> index() throws InterruptedException, AlphaQuestionMemory.Unavailable {
    var entries = new ArrayList<ObjectNode>();
    if (generation != null) collect("_index", entries, new HashSet<>());
    return entries;
  }

  /** 已验证且实际暴露的页面引用，答复入队前重新核验。 */
  Set<AlphaEvidence.Ref> pageDependencies() { return Set.copyOf(visiblePages); }

  /** 从同一代拿到已核验专题，正文内容由清单结构表示。 */
  JsonNode topic(String name) throws InterruptedException, AlphaQuestionMemory.Unavailable {
    if (generation == null || !topicName(name) || !tryTopic(name)) return null;
    visiblePages.add(AlphaEvidence.Ref.read(generation.files().path(name).path("ref")));
    return generation.files().path(name).path("page");
  }

  /** 展开经过双份验证的目录树，保留经过验证的子目录。 */
  private void collect(String name, List<ObjectNode> entries, Set<String> scanned)
      throws InterruptedException, AlphaQuestionMemory.Unavailable {
    if (!scanned.add(name)) return;
    var file = generation.files().path(name);
    if (!file.path("kind").asText().equals("index")) return;
    boolean valid = open(name) != null;
    if (valid) visiblePages.add(AlphaEvidence.Ref.read(file.path("ref")));
    for (var entry : file.path("page").path("entries")) {
      String child = entry.path("name").asText("");
      if (child.matches("_index-[1-9][0-9]*-[1-9][0-9]*")) collect(child, entries, scanned);
      else if (topicName(child)) {
        if (valid) entries.add(Json.obj("name", child, "description", entry.path("description")));
        else {
          // 目录因其他子页失效时，仅使用能各自完成双份回读及原文授权检查的专题。
          var opened = topic(child);
          if (opened != null) entries.add(Json.obj("name", child, "description", opened.path("description")));
        }
      }
    }
  }

  /** 目录失效后的独立回读与模型选页共用同一五页上限。 */
  private boolean tryTopic(String name) throws InterruptedException, AlphaQuestionMemory.Unavailable {
    if (!openedTopics.contains(name) && openedTopics.size() >= 5) return false;
    openedTopics.add(name);
    return open(name) != null;
  }

  /** 缓存本问的回读，拒绝循环和页面副本不一致。 */
  private Set<AlphaEvidence.Ref> open(String name) throws InterruptedException, AlphaQuestionMemory.Unavailable {
    if (checked.containsKey(name)) return checked.get(name);
    if (!checking.add(name)) return null;
    try {
      var leaves = verify(name);
      checked.put(name, leaves);
      return leaves;
    } finally {
      checking.remove(name);
    }
  }

  /** 验证页面当前性、精确副本、正文、直接依赖和 Memory 展开的叶子。 */
  private Set<AlphaEvidence.Ref> verify(String name) throws InterruptedException, AlphaQuestionMemory.Unavailable {
    var file = generation.files().path(name);
    var page = file.path("page");
    var kind = file.path("kind").asText();
    if (!page.path("name").asText().equals(name)) return null;
    boolean index = kind.equals("index") && name.matches("_index(?:-[1-9][0-9]*-[1-9][0-9]*)?");
    if (!index && !(kind.equals("topic") && topicName(name))) return null;
    var direct = references(file.path("source_refs"));
    var pageRef = reference(file.path("ref"));
    if (direct.isEmpty() || direct.size() > 128 || pageRef == null) return null;
    String rendered = index ? renderIndex(page) : renderTopic(page, generation.revision(), direct);
    if (rendered == null) return null;
    int length = rendered.codePointCount(0, rendered.length());
    if (length != file.path("codepoints").asInt(-1) || length > 16384) return null;
    byte[] encoded = rendered.getBytes(StandardCharsets.UTF_8);
    try {
      Path path = generation.directory().resolve(name + ".md");
      if (!Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)
          || Files.size(path) != encoded.length || !Arrays.equals(encoded, Files.readAllBytes(path))
          || !Json.hash(encoded).equals(file.path("sha256").textValue())) return null;
    } catch (IOException e) { return null; }

    var scope = List.of(pageRef);
    var current = memory.read(scope, AlphaQuestionMemory.Use.PAGE, false, 0, 1).get(pageRef);
    if (current == null) return null;
    var exact = memory.read(scope, AlphaQuestionMemory.Use.PAGE, true, 0, Math.min(length + 1, 16384)).get(pageRef);
    if (exact == null || !rendered.equals(exact.path("text").textValue())) return null;
    if (length == 16384) {
      var tail = memory.read(scope, AlphaQuestionMemory.Use.PAGE, true, length, 1).get(pageRef);
      if (tail == null || !"".equals(tail.path("text").textValue())) return null;
    }
    var leaves = new LinkedHashSet<AlphaEvidence.Ref>();
    if (index) {
      var childRefs = new ArrayList<AlphaEvidence.Ref>();
      for (var entry : page.path("entries")) {
        String child = entry.path("name").asText();
        var childFile = generation.files().path(child);
        var childRef = reference(childFile.path("ref"));
        var found = declaredLeaves(child, new HashSet<>());
        if (childRef == null || found == null) return null;
        if (topicName(child) && !entry.path("description").equals(childFile.path("page").path("description")))
          return null;
        childRefs.add(childRef);
        leaves.addAll(found);
      }
      if (!childRefs.equals(direct)) return null;
    } else {
      for (var fact : page.path("facts")) leaves.addAll(references(fact.path("refs")));
      if (!List.copyOf(leaves).equals(direct)) return null;
    }
    if (!allowed.containsAll(leaves) || !leaves.equals(Set.copyOf(references(exact.path("source_refs"))))) return null;
    var refs = List.copyOf(leaves);
    for (int i = 0; i < refs.size(); i += 128) {
      var batch = refs.subList(i, Math.min(refs.size(), i + 128));
      var cited = memory.read(batch, AlphaQuestionMemory.Use.PAGE, false, 0, 1);
      for (var leaf : batch) if (!AlphaQuestion.direct(leaf, cited.get(leaf))) return null;
    }
    return leaves;
  }

  /** 对照清单直接依赖展开目录叶子，无需打开尚未选中的专题正文。 */
  private Set<AlphaEvidence.Ref> declaredLeaves(String name, Set<String> stack) {
    if (!stack.add(name)) return null;
    try {
      var file = generation.files().path(name);
      var page = file.path("page");
      if (!name.equals(page.path("name").asText())) return null;
      var refs = references(file.path("source_refs"));
      if (refs.isEmpty() || refs.size() > 128) return null;
      if (topicName(name) && file.path("kind").asText().equals("topic")) return Set.copyOf(refs);
      if (!name.matches("_index-[1-9][0-9]*-[1-9][0-9]*") || !file.path("kind").asText().equals("index"))
        return null;
      var children = new ArrayList<AlphaEvidence.Ref>();
      var leaves = new LinkedHashSet<AlphaEvidence.Ref>();
      for (var entry : page.path("entries")) {
        String child = entry.path("name").asText();
        var ref = reference(generation.files().path(child).path("ref"));
        var found = declaredLeaves(child, stack);
        if (ref == null || found == null) return null;
        children.add(ref);
        leaves.addAll(found);
      }
      return children.equals(refs) ? leaves : null;
    } finally {
      stack.remove(name);
    }
  }

  /** 按固定格式渲染 ASCII 排序的目录。 */
  private static String renderIndex(JsonNode page) {
    var entries = page.path("entries");
    if (!entries.isArray() || entries.isEmpty()) return null;
    var out = new StringBuilder("# 专题索引\n\n");
    String previous = "";
    for (var entry : entries) {
      String name = entry.path("name").asText();
      String description = line(entry.path("description"));
      if (description == null || name.compareTo(previous) <= 0) return null;
      out.append("- [[").append(name).append("]]　").append(description).append('\n');
      previous = name;
    }
    return out.toString();
  }

  /** 用清单的结构化事实和引用重建专题 UTF-8 正文。 */
  private String renderTopic(JsonNode page, long revision, List<AlphaEvidence.Ref> direct) {
    String name = page.path("name").asText();
    String title = line(page.path("title"));
    String description = line(page.path("description"));
    var facts = page.path("facts");
    var links = page.path("links");
    if (title == null || description == null || !facts.isArray() || facts.isEmpty() || !links.isArray()) return null;
    String escaped;
    try {
      escaped = Json.M.writer().without(JsonWriteFeature.WRITE_HEX_UPPER_CASE.mappedFeature())
          .writeValueAsString(description);
    } catch (IOException e) { throw new IllegalStateException(e); }
    var out = new StringBuilder("---\nname: ").append(name).append("\ndescription: ").append(escaped)
        .append("\nmetadata: {revision: ").append(revision).append("}\n---\n\n# ").append(title).append("\n\n");
    for (var fact : facts) {
      String text = line(fact.path("text"));
      var refs = references(fact.path("refs"));
      if (text == null || refs.isEmpty() || !direct.containsAll(refs)) return null;
      var labels = refs.stream().map(ref -> "S" + (direct.indexOf(ref) + 1)).toList();
      out.append("- ").append(text).append(" 〔").append(String.join(", ", labels)).append("〕\n");
    }
    if (!links.isEmpty()) {
      var names = new LinkedHashSet<String>();
      for (var link : links) {
        String target = link.asText("");
        if (!topicName(target) || !generation.files().has(target) || !names.add(target)) return null;
      }
      var labels = names.stream().map(target -> "[[" + target + "]]").toList();
      out.append("\n相关专题　").append(String.join(" · ", labels)).append('\n');
    }
    out.append("\n## 出处\n\n");
    for (int i = 0; i < direct.size(); i++) {
      var ref = direct.get(i);
      out.append("- S").append(i + 1).append('　').append(ref.id()).append('@').append(ref.revision()).append('\n');
    }
    return out.toString();
  }

  /** 接受清单中有序且无重复的精确引用。 */
  static List<AlphaEvidence.Ref> references(JsonNode nodes) {
    if (!nodes.isArray()) return List.of();
    var result = new LinkedHashSet<AlphaEvidence.Ref>();
    for (var node : nodes) {
      var ref = reference(node);
      if (ref == null || !result.add(ref)) return List.of();
    }
    return List.copyOf(result);
  }

  /** 校验稳定记录 ID 和正整数修订。 */
  static AlphaEvidence.Ref reference(JsonNode node) {
    if (!AlphaControl.RECORD_ID.matcher(node.path("record_id").asText()).matches()
        || !AlphaMemory.integer(node.path("revision"), 1)) return null;
    return AlphaEvidence.Ref.read(node);
  }

  /** 用户维护的标题和描述必须为非空单行。 */
  private static String line(JsonNode node) {
    String text = node.textValue();
    return text == null || text.isBlank() || text.contains("\r") || text.contains("\n") ? null : text;
  }

  /** 专题名的文件映射不接受目录分隔符。 */
  private static boolean topicName(String name) { return name.matches("[a-z][a-z0-9-]{0,63}"); }
}
