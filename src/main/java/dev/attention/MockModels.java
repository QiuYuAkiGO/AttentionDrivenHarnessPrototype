package dev.attention;

import static dev.attention.Domain.*;
import static dev.attention.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.*;

/** A deterministic, request-only model double. It has no access to the scenario or its oracle. */
class MockModels implements ModelDriver {
  private record Job(long due, long seq, Runnable action) implements Comparable<Job> {
    public int compareTo(Job other) {
      int byTime = Long.compare(due, other.due);
      return byTime != 0 ? byTime : Long.compare(seq, other.seq);
    }
  }

  private final PriorityQueue<Job> jobs = new PriorityQueue<>();
  protected long now;
  private long seq;

  protected void at(long time, Runnable action) {
    jobs.add(new Job(time, ++seq, action));
  }

  public void setTime(long elapsed) {
    now = elapsed;
  }

  protected Long nextJob() {
    return jobs.isEmpty() ? null : jobs.peek().due;
  }

  public void advance(long elapsed) {
    now = elapsed;
    while (!jobs.isEmpty() && jobs.peek().due <= now) jobs.remove().action.run();
  }

  public Call request(
      boolean stream,
      ObjectNode body,
      Consumer<String> chunk,
      Consumer<Reply> done,
      Consumer<String> failed) {
    boolean[] cancelled = {false};
    JsonNode input = Requests.input(body);
    if (!stream) {
      at(
          now + 50,
          () -> {
            if (!cancelled[0]) done.accept(new Reply(str(input.has("candidates") ? batch(input) : judge(input)), null));
          });
    } else {
      String reply = str(work(input));
      int parts = 4;
      for (int i = 0; i < parts; i++) {
        String piece =
            reply.substring(i * reply.length() / parts, (i + 1) * reply.length() / parts);
        at(
            now + 100 + i * 220,
            () -> {
              if (!cancelled[0]) chunk.accept(piece);
            });
      }
      at(
          now + 850,
          () -> {
            if (!cancelled[0]) done.accept(new Reply(reply, null));
          });
    }
    return () -> cancelled[0] = true;
  }

  private static Score judge(JsonNode input) {
    JsonNode target = input.path("target");
    String type = target.path("type").asText(), text = target.path("text").asText();
    String goal = input.path("user").path("goal").asText();
    int importance = 50, urgency = 45;
    if (type.equals("background")) {
      importance = 10;
      urgency = 8;
    }
    if (type.equals("checklist")) {
      importance = 62;
      urgency = 50;
    }
    if (type.equals("reminder")) {
      importance = 95;
      urgency = 90;
    }
    if (text.contains("无需回复") || text.contains("仅补充")) {
      importance = 18;
      urgency = 12;
    }
    if (text.contains("有空") || text.contains("不赶时间")) {
      importance = 36;
      urgency = 28;
    }
    String links = input.path("linkedMessages").toString();
    if (links.contains("全组正在等") || links.contains("所有人都在等")) {
      importance = 99;
      urgency = 98;
    }
    if (text.contains("立即") && !text.contains("无需回复")) {
      importance = 97;
      urgency = 95;
    }
    for (String subject : List.of("展台", "报销", "排练", "发票")) {
      if (goal.contains("优先" + subject) && text.contains(subject)) {
        importance = 93;
        urgency = 85;
      }
    }
    Times times = Times.EMPTY;
    var matcher = Pattern.compile("([0-9一二两三四五六七八九十]+)分钟后.*?提前([0-9一二两三四五六七八九十]+)分钟").matcher(text);
    if (matcher.find()) {
      Instant due =
          Instant.parse(target.path("receivedAt").asText())
              .plusSeconds(minutes(matcher.group(1)) * 60L);
      times = new Times(due.minusSeconds(minutes(matcher.group(2)) * 60L), due, null, null);
    }
    return new Score(importance, urgency, "依据事件性质、用户目标和直接引用评估", times);
  }

  private static ObjectNode batch(JsonNode input) {
    var result = obj();
    var rows = result.putArray("scores");
    for (var candidate : input.path("candidates")) {
      var view = (ObjectNode) candidate.deepCopy();
      view.set("user", input.path("user"));
      Score score = judge(view);
      ObjectNode row = M.valueToTree(score);
      row.put("id", view.path("target").path("id").asText());
      row.put("importanceDrift", 0).put("urgencyDrift", 0).put("validForMinutes", 60);
      rows.add(row);
    }
    return result;
  }

  private static int minutes(String value) {
    if (Character.isDigit(value.charAt(0))) return Integer.parseInt(value);
    String digits = "〇一二三四五六七八九";
    value = value.replace('两', '二');
    if (value.contains("十")) {
      int ten = value.indexOf('十');
      return (ten == 0 ? 1 : digits.indexOf(value.charAt(0))) * 10
          + (ten == value.length() - 1 ? 0 : digits.indexOf(value.charAt(ten + 1)));
    }
    return digits.indexOf(value.charAt(0));
  }

  private static Step work(JsonNode input) {
    JsonNode task = input.path("event");
    int index = input.path("committed").size(), total = task.path("items").size();
    boolean list = task.path("type").asText().equals("checklist");
    String value =
        list ? task.path("items").path(index).asText() : "提醒与答复：" + task.path("text").asText();
    return new Step(
        task.path("id").asText(),
        list ? "append" : "notify",
        list ? index : 0,
        value,
        new Checkpoint(
            "已完成 " + (index + 1) + " 项",
            list ? "剩余 " + (total - index - 1) + " 项" : "无",
            list && index + 1 < total ? "继续下一项" : "结束"));
  }
}
