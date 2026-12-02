package dev.attention;

import static dev.attention.Domain.*;
import static dev.attention.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;

final class Scenes {
  static final Instant BASE = Instant.parse("2026-12-01T01:00:00Z");
  static final Profile GENERAL =
      new Profile("按时参加会议，认真完成已承诺的清单", List.of("临时闲聊可以稍后处理"), "Asia/Shanghai");

  record Mark(String kind, String event, int count) {}

  record Delivery(List<Mark> when, ObjectNode event, Long advanceMs) {
    Delivery {
      when = when == null ? List.of() : List.copyOf(when);
      if ((event == null) == (advanceMs == null) || (advanceMs != null && advanceMs < 0))
        throw new IllegalArgumentException("每项脚本须投递事件或推进时间");
    }
  }

  record Scene(Profile user, Instant start, List<Delivery> script, List<ObjectNode> checks) {
    Scene {
      Objects.requireNonNull(user);
      Objects.requireNonNull(start);
      script = List.copyOf(script);
      checks = List.copyOf(checks);
      if (script.isEmpty() || checks.isEmpty()) throw new IllegalArgumentException("场景需要脚本和预期");
    }
  }

  record Case(String id, String title, List<Scene> variants) {
    Case {
      if (id == null || !id.matches("[a-zA-Z0-9_-]{1,64}"))
        throw new IllegalArgumentException("题目 ID 无效");
      variants = List.copyOf(variants);
      if (variants.isEmpty()) throw new IllegalArgumentException("缺少场景");
    }
  }

  static ObjectNode event(String id, String type, String text) {
    return obj("id", id, "type", type, "text", text, "source", "user");
  }

  static ObjectNode list(String id, String... items) {
    var e = event(id, "checklist", "依次整理这些项目：" + String.join("、", items));
    e.set("items", M.valueToTree(items));
    return e;
  }

  static ObjectNode times(ObjectNode e, Long start, Long due, Long end, Long blocks) {
    e.set("times", M.valueToTree(new Times(time(start), time(due), time(end), time(blocks))));
    return e;
  }

  private static Instant time(Long ms) {
    return ms == null ? null : BASE.plusMillis(ms);
  }

  static Mark mark(String kind, String id, int count) {
    return new Mark(kind, id, count);
  }

  static Delivery send(ObjectNode event, Mark... when) {
    return new Delivery(List.of(when), event, null);
  }

  static Delivery jump(long ms, Mark... when) {
    return new Delivery(List.of(when), null, ms);
  }

  static ObjectNode check(String op, Object... fields) {
    var n = obj(fields);
    n.put("op", op);
    return n;
  }

  static ObjectNode items(ObjectNode event) {
    return check("items", "id", event.path("id").asText(), "values", event.path("items"));
  }

  static ObjectNode inside(String item, String other, int min, int max) {
    return check("between", "id", item, "within", other, "min", min, "max", max);
  }

  static Scene scene(List<Delivery> script, ObjectNode... checks) {
    return new Scene(GENERAL, BASE, script, List.of(checks));
  }

  static Case one(String id, String title, Scene s) {
    return new Case(id, title, List.of(s));
  }

  static List<Case> fixed() {
    var a = list("list", "核对车次", "整理车票", "确认站台", "记录酒店", "检查证件", "准备雨具");
    var reminder = times(event("meet", "reminder", "提醒我参加项目例会"), 480000L, 600000L, null, null);
    var desk =
        one(
            "desk",
            "行程清单与会议提醒",
            scene(
                List.of(
                    send(a),
                    send(reminder),
                    send(event("chat", "background", "随手分享一张窗外的照片"), mark("committed", "list", 2)),
                    jump(
                        480000,
                        mark("draft_started", "list", 3),
                        mark("score_applied", "meet", 1))),
                items(a),
                inside("meet", "list", 2, 3),
                check("contains", "id", "meet", "text", "会"),
                check("window", "id", "meet", "min", 480000, "max", 600000),
                check("noPreempt", "to", "chat"),
                check("witness", "id", "list", "to", "meet")));
    var b = list("primary", "装订甲册", "装订乙册", "装订丙册", "装订丁册");
    var c = list("peer", "装订戊册", "装订己册");
    var steady =
        one(
            "steady",
            "同类工作与连续闲聊",
            scene(
                List.of(
                    send(b),
                    send(c, mark("draft_started", "primary", 1)),
                    send(event("ch1", "background", "分享一下今天的天气")),
                    send(event("ch2", "background", "午餐随聊"))),
                items(b),
                items(c),
                check("finishBefore", "first", "primary", "second", "peer"),
                check("noPreempt", "to", "ch1"),
                check("noPreempt", "to", "ch2")));
    var k = list("work", "整理地图", "整理车票", "整理时刻表", "整理酒店页", "整理票根", "整理备份");
    var keys =
        one(
            "keys",
            "钥匙与关联补充",
            scene(
                List.of(
                    send(k),
                    send(event("key", "task", "有空取会议室钥匙"), mark("draft_started", "work", 1)),
                    send(
                        event("reply", "message", "仅补充：全组正在等这把钥匙开门，无需单独回复").put("replyTo", "key"),
                        mark("score_applied", "key", 1),
                        mark("draft_started", "work", 2))),
                items(k),
                inside("key", "work", 1, 5),
                check("scores", "id", "key", "count", 2),
                check("scores", "id", "work", "count", 1)));
    var d = list("notes", "校对第一页", "校对第二页", "校对第三页", "校对第四页", "校对第五页");
    var clock =
        one(
            "clock",
            "等待中的事项升到队首",
            scene(
                List.of(
                    send(d),
                    send(
                        times(
                            event("handoff", "task", "有空交接材料，错过交接时点会阻塞团队"),
                            null,
                            3600000L,
                            null,
                            3600000L),
                        mark("draft_started", "notes", 1)),
                    jump(
                        3599000,
                        mark("draft_started", "notes", 2),
                        mark("score_applied", "handoff", 1))),
                items(d),
                inside("handoff", "notes", 1, 4),
                check("scores", "id", "handoff", "count", 1)));
    var goals =
        new Case(
            "goals",
            "用户目标改变先后顺序",
            List.of(preference("展台", "报销", true), preference("展台", "报销", false)));
    var timeCase =
        one(
            "times",
            "两种表达得到同一提醒时间",
            scene(
                List.of(
                    send(event("natural", "reminder", "十分钟后开会，提前两分钟提醒我")),
                    send(
                        times(
                            event("structured", "reminder", "提醒我参加例会"),
                            480000L,
                            600000L,
                            null,
                            null)),
                    jump(
                        480000,
                        mark("score_applied", "natural", 1),
                        mark("score_applied", "structured", 1))),
                check("timeEquals", "id", "natural", "other", "structured"),
                check("window", "id", "natural", "min", 480000, "max", 600000),
                check("window", "id", "structured", "min", 480000, "max", 600000)));
    return List.of(desk, steady, keys, clock, goals, timeCase);
  }

  private static Scene preference(String one, String two, boolean first) {
    var p = new Profile("今天优先" + (first ? one : two) + "，先处理该事项", List.of(), "Asia/Shanghai");
    return new Scene(
        p,
        BASE,
        List.of(
            send(times(event("a", "task", "整理" + one + "资料"), 120000L, null, null, null)),
            send(times(event("b", "task", "整理" + two + "资料"), 120000L, null, null, null)),
            jump(120000, mark("score_applied", "a", 1), mark("score_applied", "b", 1))),
        List.of(check("finishBefore", "first", first ? "a" : "b", "second", first ? "b" : "a")));
  }

  /**
   * Held-out compositions. Gold facts come from the story, independently of the scheduler formula.
   */
  static List<Case> generated(long seed) {
    var rng = new Random(seed);
    String ref = "资料" + (1000 + rng.nextInt(9000));
    long window = 180000L + rng.nextInt(3) * 60000L;
    var book = list("pack", ref + "目录", ref + "索引", ref + "正文", ref + "附录");
    var expiry =
        one(
            "g-expiry",
            "有效期和未来执行窗口",
            scene(
                List.of(
                    send(
                        times(
                            event("old", "background", "过期的午餐拼单"),
                            window,
                            null,
                            window - 1000,
                            null)),
                    send(book),
                    jump(window, mark("draft_started", "pack", 1))),
                items(book),
                check("absent", "id", "old"),
                check("expired", "id", "old")));
    var sequence =
        one(
            "g-sequence",
            "两个不同领取窗口",
            scene(
                List.of(
                    send(
                        times(
                            event("early", "reminder", "提醒领取" + ref + "回执"),
                            window,
                            null,
                            null,
                            null)),
                    send(
                        times(
                            event("late", "reminder", "提醒领取" + ref + "印章"),
                            window + 180000,
                            null,
                            null,
                            null)),
                    jump(
                        window,
                        mark("score_applied", "early", 1),
                        mark("score_applied", "late", 1)),
                    jump(180000, mark("completed", "early", 1))),
                check("finishBefore", "first", "early", "second", "late"),
                check("window", "id", "late", "min", window + 180000, "max", window + 300000)));
    var linked = event("extra", "message", "仅补充：所有人都在等这份回执，无需回复");
    linked.set("relatedIds", M.valueToTree(List.of("receipt", "receipt")));
    var links =
        one(
            "g-linked",
            "延后执行的两项中只有一项收到补充",
            scene(
                List.of(
                    send(
                        times(
                            event("receipt", "task", "有空领取" + ref + "回执"),
                            window,
                            null,
                            null,
                            null)),
                    send(times(event("copy", "task", "有空领取普通副本"), window, null, null, null)),
                    send(
                        linked,
                        mark("score_applied", "receipt", 1),
                        mark("score_applied", "copy", 1)),
                    jump(window, mark("score_applied", "receipt", 2))),
                check("finishBefore", "first", "receipt", "second", "copy"),
                check("scores", "id", "copy", "count", 1),
                check("scores", "id", "receipt", "count", 2)));
    var conflict =
        one(
            "g-structured",
            "结构化预约覆盖口头旧时间",
            scene(
                List.of(
                    send(
                        times(
                            event("pickup", "reminder", "十分钟后开会，提前两分钟提醒我，预约以系统时刻为准"),
                            window,
                            window + 60000,
                            null,
                            null)),
                    jump(window, mark("score_applied", "pickup", 1))),
                check("window", "id", "pickup", "min", window, "max", window + 55000)));
    var first = list("set", ref + "甲", ref + "乙", ref + "丙", ref + "丁", ref + "戊");
    var rush =
        one(
            "g-release",
            "窗口开启时插入取件提醒",
            scene(
                List.of(
                    send(first),
                    send(
                        times(
                            event("ticket", "reminder", "提醒我领取" + ref + "票据"),
                            window,
                            window + 60000,
                            null,
                            null)),
                    jump(
                        window,
                        mark("draft_started", "set", 2),
                        mark("score_applied", "ticket", 1))),
                items(first),
                inside("ticket", "set", 1, 3),
                check("contains", "id", "ticket", "text", "票")));
    var nested = list("archive", ref + "封面", ref + "正文", ref + "签名");
    var quiet =
        one(
            "g-explicit",
            "已完成事项被直接引用",
            scene(
                List.of(
                    send(event("prior", "task", "请确认" + ref + "已经签收")),
                    send(nested, mark("completed", "prior", 1)),
                    send(
                        event("thanks", "background", "感谢，稍后聊").put("replyTo", "prior"),
                        mark("draft_started", "archive", 1))),
                items(nested),
                check("scores", "id", "prior", "count", 1),
                check("noPreempt", "to", "thanks")));
    return List.of(expiry, sequence, links, conflict, rush, quiet);
  }

  static List<Case> readPack(Path path) throws Exception {
    JsonNode root = M.readTree(path.toFile());
    JsonNode cases = root.isArray() ? root : root.path("cases");
    if (!cases.isArray() || cases.size() != 6) throw new IllegalArgumentException("团队封存题包须含 6 题");
    return parseCases(cases);
  }

  static List<Case> stress() {
    return bundled("/scenarios/attention-stress.json");
  }

  static List<Case> escalation() {
    return bundled("/scenarios/attention-escalation.json");
  }

  static List<Case> life() {
    return bundled("/scenarios/attention-life.json");
  }

  private static List<Case> bundled(String name) {
    try (var input = Scenes.class.getResourceAsStream(name)) {
      if (input == null) throw new IllegalStateException("缺少题包 " + name);
      return parseCases(M.readTree(input).path("cases"));
    } catch (IOException e) {
      throw new UncheckedIOException("读取补充压力题失败", e);
    }
  }

  static List<Case> catalog() {
    var cases = new ArrayList<>(fixed());
    cases.addAll(stress());
    cases.addAll(escalation());
    return List.copyOf(cases);
  }

  static List<Case> catalog(Config cfg) {
    if (!cfg.serial()) return catalog();
    var cases = new ArrayList<>(life());
    cases.addAll(catalog());
    return List.copyOf(cases);
  }

  private static List<Case> parseCases(JsonNode cases) {
    if (!cases.isArray() || cases.isEmpty()) throw new IllegalArgumentException("题包为空");
    var result = new ArrayList<Case>();
    var ids = new HashSet<String>();
    for (JsonNode n : cases) {
      var c = as(n, Case.class);
      if (!ids.add(c.id())) throw new IllegalArgumentException("重复题目 ID");
      result.add(c);
    }
    return List.copyOf(result);
  }

  static Event materialize(ObjectNode spec, Instant now) {
    if (spec.has("isCritical") && !spec.get("isCritical").isBoolean())
      throw new IllegalArgumentException("isCritical 须为布尔值");
    var copy = spec.deepCopy();
    if (!copy.hasNonNull("receivedAt")) copy.put("receivedAt", now.toString());
    return as(copy, Event.class);
  }

  static final class Script {
    final List<Delivery> plan;
    int next;

    Script(Scene scene) {
      plan = scene.script;
    }

    void pump(Engine e) {
      synchronized (e) {
        while (next < plan.size()) {
          var d = plan.get(next);
          if (!d.when.stream()
              .allMatch(
                  m ->
                      e.trace.stream()
                              .filter(
                                  t ->
                                      t.kind().equals(m.kind)
                                          && (m.event == null || m.event.equals(t.eventId())))
                              .count()
                          >= Math.max(1, m.count))) break;
          next++;
          if (d.event != null) e.arrive(materialize(d.event, e.now()));
          else e.jump(d.advanceMs);
        }
      }
    }

    boolean done() {
      return next == plan.size();
    }
  }
}
