package dev.attention;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import static dev.attention.AlphaToolDialog.*;

/** 在原有后台单槽内生成候选；只有宿主能回读、提交并切换专题代。 */
final class AlphaToolDream {
  /** 明确拒绝要求修复端点，后台调度不得自动建代重试。 */
  static final class Rejected extends RuntimeException {
    @java.io.Serial private static final long serialVersionUID = 1L;
    /** 只保留状态码，不将供应商原始报错写入账本。 */
    Rejected(int status) { super("HTTP " + status); }
  }

  private final Set<AlphaEvidence.Ref> refs;
  private ObjectNode accepted;

  /** 引用范围由已授权的本批原文决定。 */
  AlphaToolDream(List<AlphaEvidence.Ref> allowed) { refs=Set.copyOf(allowed); }

  /** 在同一冻结现场有限纠正，失败交回既有的后台恢复流程。 */
  String run(AlphaModel model,boolean organize,ObjectNode input) throws InterruptedException {
    String tool=organize?"submit_pages":"submit_notes";
    String branch=organize?"background_dream_organize":"background_dream_analyze";
    try (var dialog=new AlphaToolDialog(branch,Set.of(tool),input,this::submit)) {
      long start=System.nanoTime();
      int retries=0;
      for (int attempt=0;attempt<3;attempt++) {
        long left=180000-(System.nanoTime()-start)/1_000_000;
        if (left<=0) break;
        var reply=model.toolRequest(dialog.request(),Math.min(left,60000));
        if (reply.status()!=200) {
          if (reply.status()<500 && reply.status()!=408 && reply.status()!=429)
            throw new Rejected(reply.status());
          if (retries++==0) {
            Thread.sleep(1000);
            continue;
          }
          throw new IllegalStateException("MODEL_UNAVAILABLE HTTP "+reply.status());
        }
        if (dialog.accept(reply.body())==Result.FINISHED) return Json.str(accepted);
      }
      throw new IllegalStateException("MODEL_OUTPUT_INVALID");
    }
  }

  /** 拒绝整批中的越权引用、重复页或悬空链接，不能静默删除坏行后发布。 */
  private ObjectNode submit(String tool,ObjectNode args) {
    boolean pages=tool.equals("submit_pages");
    if (!valid(args,pages))
      return error("INVALID_ARGUMENT",pages?"/pages":"/notes","引用须属于冻结批次，专题名唯一且仅链接同批其他页");
    accepted=args;
    return success(Json.obj("state",pages?"DRAFTED":"RECORDED"));
  }

  /** 以同批页面集合解析前向链接，并按每页去重计算直接依赖。 */
  private boolean valid(ObjectNode args,boolean pages) {
    if (!pages) {
      for (var note:args.get("notes")) if (!supported(note)) return false;
      return true;
    }
    var names=new HashSet<String>();
    for (var p:args.get("pages")) if (!names.add(p.get("name").asText())) return false;
    if (names.isEmpty() && !refs.isEmpty()) return false;
    for (var p:args.get("pages")) {
      for (var link:p.get("links"))
        if (link.equals(p.get("name")) || !names.contains(link.asText())) return false;
      var sources=new HashSet<AlphaEvidence.Ref>();
      for (var fact:p.get("facts")) {
        if (!supported(fact)) return false;
        sources.addAll(AlphaQuestionTopics.references(fact.get("refs")));
      }
      if (sources.size()>128) return false;
    }
    return true;
  }

  /** 笔记和事实只能回指授权原文，不能自证。 */
  private boolean supported(JsonNode row) {
    var supplied=AlphaQuestionTopics.references(row.path("refs"));
    return !supplied.isEmpty() && refs.containsAll(supplied);
  }
}
