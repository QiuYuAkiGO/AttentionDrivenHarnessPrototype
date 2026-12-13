package dev.attention;

import static dev.attention.AlphaForegroundStore.*;
import static dev.attention.AlphaToolDialog.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;

/** 单写线程上的工具队列。异步模型只产生候选调用，提交资格始终由队列持有。 */
final class AlphaToolQueue {
  private final AlphaLedger ledger;
  private final AlphaForegroundStore store;
  private final AlphaModel model;
  private final String stream;
  private final AlphaMemory backend;
  private final java.util.function.LongSupplier watermark;
  private final AlphaConfig config;
  private final Map<String,Long> ready = new LinkedHashMap<>();
  private long ticket, quietSince;
  private Turn active;

  /** 共用会话的唯一数据库写入者和渠道绑定。 */
  AlphaToolQueue(AlphaLedger ledger, AlphaForegroundStore store, AlphaModel model,String stream,AlphaConfig config,AlphaMemory backend,java.util.function.LongSupplier watermark) {
    this.backend=backend;
    this.watermark=watermark;
    this.ledger=ledger;
    this.store=store;
    this.model=model;
    this.stream=stream;
    this.config=config;
  }

  /** 在持久回执事务内登记协议和归纳工作，后续按事件键关联各次交付。 */
  void register(Task task) throws SQLException {
    store.saveRoute(task.id(),Json.obj("protocol","alpha-tools/1","outcome","PENDING",
        "analysis",task.type().equals("message")?"PENDING":"NOT_APPLICABLE",
        "read_topics_calls",0,"recall_calls",0,"cards_calls",0,"error_code",null));
  }

  /** 诊断仅公布公共字段，不泄漏预算恢复现场或原文。 */
  static ObjectNode publicView(JsonNode route) {
    return ((ObjectNode)route).deepCopy().retain("protocol","outcome","analysis","read_topics_calls",
        "recall_calls","cards_calls","error_code");
  }

  /** 在途调用占用唯一模型槽。 */
  boolean busy() { return active!=null; }

  /** 撤销未提交步骤并废弃旧分支的本地对话。 */
  void interruptUnless(String except) throws SQLException {
    if (active==null || active.task.id().equals(except) && !active.analysis) return;
    var old=active;
    active=null;
    old.close();
    old.settle();
    if (!old.analysis) store.state(old.task.id(),"PAUSED");
    store.saveRoute(old.task.id(),old.route);
  }

  /** 仅受信信封指定的结束时间能使事件过期。 */
  void expire(Task task) throws SQLException {
    if (active!=null && active.task.id().equals(task.id())) interruptUnless(null);
    ledger.transaction(() -> {
      store.state(task.id(),"EXPIRED");
      var row=store.route(task.id());
      if (row!=null && row.has("protocol")) store.saveRoute(task.id(),((ObjectNode)row).put("outcome","EXPIRED"));
    });
  }

  /** 只准催办显式关联且同会话的在办目标。 */
  private List<String> targets(Task task,List<String> ids) throws SQLException {
    List<String> result=new ArrayList<>();
    for (String id:ids) {
      var target=store.task(id);
      if (target!=null && target.open() && target.audience().equals(task.audience())) result.add(id);
    }
    return result;
  }

  /** 结构化催办无需模型推理。 */
  void attach(Task task,List<String> ids) throws SQLException {
    var valid=targets(task,ids);
    ledger.transaction(() -> {
      store.attachWithinTransaction(task,valid,true);
      store.saveRoute(task.id(),((ObjectNode)store.route(task.id())).put("outcome","ATTACHED"));
    });
  }

  /** 查找最早尚未归纳的可见原文，失败项保留在原入站水位。 */
  private Task pendingAnalysis() throws SQLException {
    try (var sql=ledger.connection().createStatement(); var rows=sql.executeQuery("""
        SELECT r.event_id FROM alpha_question_route r JOIN events e USING(event_id)
        WHERE e.state='DURABLE' AND json_extract(r.route,'$.analysis')='PENDING' ORDER BY e.rowid
        """)) {
      while (rows.next()) {
        Task t=store.task(rows.getString(1));
        if (config.allows(t.chatType(),t.chatId())) return t;
      }
      return null;
    }
  }

  /** 到点事件领取就绪号，清单每项完成后重新排队。 */
  void tick(List<Task> candidates,Set<String> urgent,Function<Task,List<String>> related)
      throws SQLException, InterruptedException {
    var ids=new HashSet<String>();
    for (Task task:candidates) {
      ids.add(task.id());
      ready.computeIfAbsent(task.id(),k -> ++ticket);
    }
    ready.keySet().retainAll(ids);
    // 连续入站时先让前台取走槽，避免重复启动又立刻取消同一条归纳。
    if (!ids.isEmpty()) quietSince=System.nanoTime();
    if (active!=null && (active.analysis ? !ids.isEmpty() : !ids.contains(active.task.id()))) interruptUnless(null);
    if (active==null) {
      Task task=candidates.stream().min(Comparator.comparing((Task t)->!urgent.contains(t.id()))
          .thenComparingLong(t->ready.get(t.id()))).orElse(null);
      boolean analysis=task==null;
      if (analysis && System.nanoTime()-quietSince>=100_000_000L) task=pendingAnalysis();
      if (task==null) return;
      active=new Turn(task,analysis,targets(task,related.apply(task)));
    }
    if (active.advance()) {
      ready.remove(active.task.id());
      active.close();
      active=null;
    }
  }

  /** 一个可恢复的前台步骤或原文归纳分支。模型线程没有数据库提交能力。 */
  private final class Turn implements AutoCloseable {
    final Task task;
    final boolean analysis;
    final ObjectNode route;
    final List<String> targets;
    final AlphaToolDialog dialog;
    final String text;
    Future<AlphaModel.ToolReply> future;
    long started, retryAfter;
    int errors, retries;
    SQLException databaseFailure;
    AlphaToolReads reads;

    /** 根据已提交状态裁剪可用动作，目标和正文均取自受信入账记录。 */
    Turn(Task t,boolean background,List<String> links) throws SQLException,InterruptedException {
      task=t;
      analysis=background;
      targets=links;
      route=(ObjectNode)store.route(t.id());
      text=t.request().path("content").asText();
      String branch;
      var names=new LinkedHashSet<String>();
      var user=Json.obj("as_of",t.request().path("occurred_at"),"timezone",ZoneId.systemDefault().getId());
      var event=Json.obj("speaker",t.request().path("speaker"),"text",text);
      if (analysis) {
        branch="background_analysis";
        names.add("submit_analysis");
        event.set("ref",AlphaEvidence.Ref.read(t.receipt()).json());
        event.set("occurred_at",t.request().path("occurred_at"));
        user.set("target",event.put("codepoint_length",text.codePointCount(0,text.length())));
        user.putArray("context_hint");
      } else {
        store.state(t.id(),"RUNNING");
        boolean wake=t.modelTimes().has("wake_at");
        boolean plain=t.type().equals("message") && !wake;
        if (t.type().equals("checklist")) {
          branch="foreground_checklist";
          names.add("append_current");
          var items=t.attention().get("items");
          user.set("checklist",Json.obj("current_index",t.count(),"current_item",items.get(t.count()),
              "committed_count",t.count(),"total_count",items.size()));
        } else {
          branch=plain?"foreground_message":"foreground_directed";
          names.addAll(List.of("read_topics","search_memory","reply_current"));
          user.set("event",event.put("received_at",t.received().toString()).put("type",wake?"reminder":t.type())
              .put("explicit_reply_to",t.replyId()).put("nudge_count",store.nudgeCount(t.id(),Instant.now())));
          user.set("conversation",Json.obj("type",t.chatType()));
          reads=new AlphaToolReads(ledger,store,t,config,stream,backend,watermark.getAsLong(),route);
          try { user.set("directory",Json.M.valueToTree(reads.directory())); }
          catch (AlphaQuestionMemory.Unavailable e) {
            user.putArray("directory");
            user.put("directory_unavailable",true);
          }
          user.putArray("recent_context");
          user.putArray("committed_steps");
          if (plain) {
            names.add("finish_without_reply");
            if (!links.isEmpty()) {
              names.add("attach_nudge");
              var choices=user.putArray("nudge_targets");
              for (String key:links) choices.add(Json.obj("target",key,"summary",store.task(key).type()));
            }
            if (t.time("notBefore")==null && t.time("deadline")==null) names.add("defer_current");
          }
        }
      }
      dialog=new AlphaToolDialog(branch,names,user,this::dispatch);
    }

    /** 按分支独立记录预算，避免后台失败覆盖前台交付结果。 */
    String key(String suffix) { return (analysis?"analysis_":"step_")+suffix; }

    /** 已完成的请求按实际耗时结算，中断未结算的保留上限。 */
    void settle() {
      if (started==0) return;
      long elapsed=(System.nanoTime()-started)/1_000_000;
      route.put(key("ms"),route.path(key("before")).asLong()+elapsed);
      started=0;
    }

    /** 恢复只从已提交边界继续；先保留上限，再把云请求交给工作线程。 */
    boolean advance() throws SQLException,InterruptedException {
      if (future!=null) {
        if (!future.isDone()) return false;
        settle();
        AlphaModel.ToolReply reply;
        try { reply=future.get(); }
        catch (ExecutionException e) { throw new IllegalStateException("模型工作线程失败",e.getCause()); }
        future=null;
        if (reply.status()!=200) {
          if ((reply.status()>=500 || reply.status()==408 || reply.status()==429) && retries++==0) {
            retryAfter=System.nanoTime()+1_000_000_000L;
            route.put(key("ms"),route.path(key("ms")).asLong()+1000);
          } else return fail("MODEL_UNAVAILABLE");
        } else {
          retries=0;
          var result=dialog.accept(reply.body());
          if (databaseFailure!=null) throw databaseFailure;
          if (result==Result.FINISHED) return true;
          if (result==Result.CONTINUE) errors=0;
          else if (++errors>=3) return fail("MODEL_OUTPUT_INVALID");
        }
      }
      if (retryAfter!=0 && System.nanoTime()<retryAfter) return false;
      int calls=route.path(key("calls")).asInt();
      long used=route.path(key("ms")).asLong();
      if (calls>=12 || used>=180000) return fail("STEP_BUDGET_EXHAUSTED");
      long timeout=Math.min(60000,180000-used);
      route.put(key("calls"),calls+1).put(key("before"),used).put(key("ms"),used+timeout);
      store.saveRoute(task.id(),route);
      var request=dialog.request();
      started=System.nanoTime();
      future=model.submit(()->model.toolRequest(request,timeout));
      return false;
    }

    /** 前台失败与后台归纳失败独立记账。 */
    boolean fail(String code) throws SQLException {
      ledger.transaction(()->{
        if (analysis) route.put("analysis","FAILED").put("analysis_error",code);
        else {
          store.state(task.id(),"FAILED");
          route.put("outcome","FAILED").put("error_code",code);
        }
        store.saveRoute(task.id(),route);
      });
      return true;
    }

    /** 数据库异常由宿主处理，不交给模型重试未知写入。 */
    ObjectNode dispatch(String name,ObjectNode args) {
      try { return apply(name,args); }
      catch (SQLException e) {
        databaseFailure=e;
        return error("DEPENDENCY_UNAVAILABLE","","账本提交状态待核实");
      }
    }

    /** 在唯一写线程验证当前步骤并提交，端点无法指定外部地址。 */
    ObjectNode apply(String name,ObjectNode args) throws SQLException {
      if (analysis) return classify(args);
      if (name.equals("read_topics") || name.equals("search_memory")) return reads.call(name,args);
      if (name.equals("defer_current")) return schedule(args);
      if (name.equals("attach_nudge")) {
        String target=args.get("target").asText();
        if (!targets.contains(target) || !store.task(target).open()) return error("INVALID_ARGUMENT","/target","目标不在办");
        attach(task,List.of(target));
        return success(Json.obj("state","ATTACHED"));
      }
      if (name.equals("finish_without_reply")) {
        ledger.transaction(()->{
          store.state(task.id(),"DONE");
          store.saveRoute(task.id(),route.put("outcome","NO_REPLY"));
        });
        return success(Json.obj("state","NO_REPLY"));
      }
      boolean list=name.equals("append_current");
      if (!list && !name.equals("reply_current")) throw new IllegalStateException(name);
      int index=task.count();
      if (list && args.get("index").intValue()!=index) return error("INVALID_ARGUMENT","/index","只可提交当前项");
      String value=list?task.attention().get("items").get(index).asText():args.get("text").asText();
      boolean done=!list || index+1==task.attention().get("items").size();
      String actionKey=task.id()+(list?"/item:"+index:"/message");
      var action=new Action(actionKey,task.id(),list?"append":"notify",index,value,Json.obj().arrayNode(),
          AlphaEvidence.json(Set.of(AlphaEvidence.Ref.read(task.receipt()))),"QUEUED",null);
      var result=Json.obj("state","QUEUED");
      if (list) result.put("index",index);
      route.put("outcome","QUEUED").put("step_calls",0).put("step_ms",0);
      store.commit(task,action,result,done,stream,task.receipt().path("seq").asLong(),Instant.now(),route);
      return success(result);
    }

    /** 预约只能来自当前消息的一次明确原文区间，不推断终止时间。 */
    ObjectNode schedule(ObjectNode args) throws SQLException {
      var span=args.get("request");
      int start=span.get("start").intValue(), end=span.get("end").intValue();
      Instant wake=args.has("at")?Instant.parse(args.get("at").asText()):task.received().plusSeconds(args.get("after_seconds").longValue());
      wake=wake.minusSeconds(args.get("lead_seconds").longValue());
      if (start>=end || end>text.codePointCount(0,text.length()) || !wake.isAfter(Instant.now()) || task.expired(wake))
        return error("INVALID_ARGUMENT","/request","需要有效原文范围和有效期内的未来唤醒时间");
      String at=wake.toString();
      ledger.transaction(()->{
        store.modelTimes(task.id(),Json.obj("notBefore",at,"wake_at",at,"request",span));
        store.state(task.id(),"PAUSED");
        store.saveRoute(task.id(),route.put("outcome","SCHEDULED").put("step_calls",0).put("step_ms",0));
      });
      return success(Json.obj("state","SCHEDULED","wake_at",at));
    }

    /** 归纳按原文码点校验片段，只有有效归类可解除整理水位等待。 */
    ObjectNode classify(ObjectNode args) throws SQLException {
      var row=Json.obj("classification",args.get("kind"));
      var spans=row.putArray("fact_spans");
      for (var span:args.get("fact_spans")) spans.addArray().add(span.get("start")).add(span.get("end"));
      AlphaClassification parsed;
      try { parsed=AlphaClassification.parse(row,text); }
      catch (IllegalArgumentException e) { return error("INVALID_ARGUMENT","/fact_spans","仅混合消息需要有序不相交的原文事实区间"); }
      ledger.transaction(()->{
        store.classify(task.id(),parsed);
        store.saveRoute(task.id(),route.put("analysis","RECORDED"));
      });
      return success(Json.obj("state","RECORDED"));
    }

    /** 撤销未完成调用并销毁本分支上下文。 */
    @Override public void close() {
      if (future!=null) future.cancel(true);
      dialog.close();
    }
  }
}
