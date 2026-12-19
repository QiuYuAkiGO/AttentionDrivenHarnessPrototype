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
    // 受信任务没有待分析的普通消息，不能让它永久挡住整理水位。
    if (!task.type().equals("message"))
      store.classify(task.id(), new AlphaClassification(AlphaClassification.Kind.TASK, Json.M.createArrayNode()));
    store.saveRoute(task.id(),Json.obj("protocol","alpha-tools/1","outcome","PENDING",
        "analysis",task.type().equals("message")?"PENDING":"NOT_APPLICABLE",
        "read_topics_calls",0,"recall_calls",0,"cards_calls",0,"error_code",null));
  }

  /**
   * 持久更正只切换当前有效的输入。保留首次收到的事件以核对重投，已提交交付保持原文。
   * @param command 通过原作者和修订核验的持久命令
   * @throws SQLException 更正登记失败时随回执一起回滚
   */
  void correct(AlphaLedger.Entry command) throws SQLException {
    var correction = Json.parse(command.request());
    var ref = AlphaEvidence.Ref.read(command.details());
    String original;
    try (var query = ledger.connection().prepareStatement("""
        SELECT event_id FROM events WHERE path='/v2/ingest' AND state='DURABLE'
          AND json_extract(details,'$.record_id')=? AND chat_type=? AND chat_id=?
        """)) {
      query.setString(1,ref.id());
      query.setString(2,command.chatType());
      query.setString(3,command.chatId());
      try (var rows=query.executeQuery()) {
        if (!rows.next()) return;
        original=rows.getString(1);
      }
    }
    var task=store.task(original);
    var route=(ObjectNode)store.route(original);
    if (task==null || route==null || !route.has("protocol")) return;
    if (ref.revision()<=route.path("effective_revision").asLong(task.receipt().path("revision").asLong())) return;

    if (ref.revision()<route.path("invalidated_by_revision").asLong()) return;
    route.remove("invalidated_by_revision");
    // 尚未归类的旧版本已作废，不能再向模型提供，也不能阻塞同受众后续的有效变更。
    String oldKey=route.path("effective_command").asText(original);
    ledger.update("UPDATE wiki_inbound SET consumed=1 WHERE event_key=? AND kind='MESSAGE'",oldKey);
    route.put("effective_command",command.key()).put("effective_revision",ref.revision());
    if ("RETRACT".equals(correction.path("operation").asText())) {
      route.put("analysis","NOT_APPLICABLE");
      if (task.open()) {
        store.state(original,"FAILED");
        route.put("outcome","FAILED").put("error_code","STALE_CONTEXT");
      }
    } else if (task.type().equals("message")) {
      // 归纳按修订单独记账，不能沿用旧版事实区间或失败次数。
      ledger.update("UPDATE wiki_inbound SET kind='MESSAGE' WHERE event_key=?",command.key());
      route.remove(List.of("analysis_error","analysis_retry_at","analysis_failures","analysis_ms","analysis_calls"));
      route.put("analysis","PENDING");
    }
    store.saveRoute(original,route);
  }

  /** 诊断仅公布公共字段，不泄漏预算恢复现场或原文。 */
  static ObjectNode publicView(JsonNode route) {
    return ((ObjectNode)route).deepCopy().retain("protocol","outcome","analysis","read_topics_calls",
        "recall_calls","cards_calls","error_code");
  }

  /** 在途调用占用唯一模型槽。 */
  boolean busy() { return active!=null; }

  /**
   * 已知变更只影响尚未提交且依赖该修订的分支。变更页可能只报告记录和修订，
   * 此时按冻结受众中的来源范围判断，重开分支后通过 CITE 读取现行材料。
   * @param change 同流的已校验变更标识
   * @throws SQLException 读取授权范围或保存暂停状态失败
   */
  void invalidateChanged(JsonNode change) throws SQLException {
    String op=change.path("op").asText();
    if (!Set.of("REVOKE","RETRACT","REPLACE","CORRECT","SOURCE_CHANGED","ASSERTION_UPDATED").contains(op)) return;
    String id=change.path("record_id").asText();
    long revision=change.path("revision").asLong();
    // 自消息的有效性取决于来源修订，与是否占有模型槽、何时开始本轮读取无关。
    if (Set.of("RETRACT","REPLACE","CORRECT").contains(op)) retireSource(id,revision);
    if (active==null || change.path("seq").asLong()<=active.floor) return;
    boolean revoke=op.equals("REVOKE");
    if (revoke) {
      // 变更页没有收件群。只有当前分支实际读取过该修订，才为这次通知核对本群 CITE。
      if (active.reads!=null && active.reads.includes(id,revision,true))
        active.checkGrant(new AlphaEvidence.Ref(id,revision),change.get("seq").asLong());
      return;
    }
    // 其他来源更新仍按原规则丢弃失效的在途分支。
    if (active.source.id().equals(id) && revision>active.source.revision()) {
      var old=active;
      interruptUnless(null);
      old.fail("STALE_CONTEXT");
    } else if (active.reads!=null && active.reads.includes(id,revision,false)) interruptUnless(null);
  }

  /**
   * 变更页没有替换正文，持久停用旧输入并释放其整理水位。保留已提交动作和原始回执。
   * @param id 同流来源记录标识
   * @param revision 使本地旧正文失效的新修订
   * @throws SQLException 查询或更新入站账本失败
   */
  private void retireSource(String id,long revision) throws SQLException {
    List<String> keys=new ArrayList<>();
    try (var query=ledger.connection().prepareStatement("""
        SELECT event_id FROM events WHERE path='/v2/ingest' AND state='DURABLE'
          AND json_extract(details,'$.record_id')=?
        """)) {
      query.setString(1,id);
      try (var rows=query.executeQuery()) {
        while (rows.next()) keys.add(rows.getString(1));
      }
    }
    if (keys.isEmpty()) return;
    ledger.transaction(() -> {
      for (String key:keys) {
        var task=store.task(key);
        var route=(ObjectNode)store.route(key);
        if (task==null || route==null || !route.has("protocol")) continue;
        long current=route.path("effective_revision").asLong(task.receipt().path("revision").asLong());
        if (revision<=current || revision<=route.path("invalidated_by_revision").asLong()) continue;
        if (active!=null && active.task.id().equals(key)) {
          interruptUnless(null);
          route=(ObjectNode)store.route(key);
        }
        if (task.open()) {
          store.state(key,"FAILED");
          route.put("outcome","FAILED").put("error_code","STALE_CONTEXT");
        }
        route.put("invalidated_by_revision",revision).put("analysis","NOT_APPLICABLE");
        route.remove("analysis_retry_at");
        ledger.update("UPDATE wiki_inbound SET consumed=1 WHERE event_key=? AND kind='MESSAGE'",
            route.path("effective_command").asText(key));
        store.saveRoute(key,route);
      }
    });
  }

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
        WHERE e.state='DURABLE' AND (json_extract(r.route,'$.analysis')='PENDING'
          OR (json_extract(r.route,'$.analysis')='FAILED'
              AND json_extract(r.route,'$.analysis_retry_at') <= unixepoch('subsec')*1000))
        ORDER BY e.rowid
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
    while (!active.permissions.isEmpty()) {
      var check=active.permissions.getFirst();
      if (!check.isDone()) return;
      try {
        if (!check.get()) {
          interruptUnless(null);
          return;
        }
      } catch (ExecutionException e) {
        throw new IllegalStateException("受众变更确认失败",e.getCause());
      }
      active.permissions.removeFirst();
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
    final long floor=watermark.getAsLong();
    final boolean analysis;
    final ObjectNode route;
    final List<String> targets;
    AlphaToolDialog dialog;
    final Thread writer = Thread.currentThread();
    final Deque<Future<Boolean>> permissions=new ArrayDeque<>();
    final ObjectNode user;
    final String branch;
    final Set<String> names=new LinkedHashSet<>();
    Future<Result> reading;
    volatile CompletableFuture<Void> reservation;
    final String text;
    final AlphaEvidence.Ref source;
    final String analysisKey;
    Future<AlphaModel.ToolReply> future;
    long started, retryAfter, modelDeadline;
    int errors, retries;
    SQLException databaseFailure;
    AlphaToolReads reads;

    /** 根据已提交状态裁剪可用动作，目标和正文均取自受信入账记录。 */
    Turn(Task t,boolean background,List<String> links) throws SQLException,InterruptedException {
      started=System.nanoTime();
      task=t;
      analysis=background;
      targets=links;
      route=(ObjectNode)store.route(t.id());
      analysisKey=route.path("effective_command").asText(t.id());
      var effective=ledger.find(analysisKey);
      source=AlphaEvidence.Ref.read(effective.details());
      text=Json.parse(effective.request()).path("content").asText();
      user=Json.obj("as_of",t.request().path("occurred_at"),"timezone",ZoneId.systemDefault().getId());
      var event=Json.obj("speaker",t.request().path("speaker"),"text",text);
      if (analysis) {
        branch="background_analysis";
        names.add("submit_analysis");
        event.set("ref",source.json());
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
          reads=new AlphaToolReads(ledger,store,t,config,stream,backend,watermark.getAsLong(),route,this::reserveRecall);
          var history=user.putArray("committed_steps");
          if (wake) history.add(Json.obj("state","SCHEDULED","wake_at",t.modelTimes().path("wake_at")));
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
      route.put(key("before"),route.path(key("ms")).asLong());
      if (reads==null) {
        dialog=new AlphaToolDialog(branch,names,user,this::dispatch);
        settle();
      } else if (reserveRead()) {
        reading=model.submit(() -> {
          reads.prepare(user);
          return Result.CONTINUE;
        });
      }
    }

    /**
     * 只响应已收到的外部撤权，不在动作提交或发送时调用。只读一个码点，正文不进入模型。
     * @param ref 通知中的来源修订
     * @param seq 这次撤权的最低读取水位
     */
    void checkGrant(AlphaEvidence.Ref ref, long seq) {
      var context=(ObjectNode)task.request().path("context");
      var clock=Instant.parse(task.request().path("occurred_at").asText());
      permissions.add(model.submit(() -> {
        var reader=new AlphaQuestionMemory(backend,stream,context,clock,seq,config.recallProfile(),null);
        try {
          return reader.read(List.of(ref),AlphaQuestionMemory.Use.SOURCE,false,0,1).containsKey(ref);
        } catch (AlphaQuestionMemory.Unavailable e) {
          // 无法确认有效时丢弃旧材料，重开分支仍经当前受众读取。
          return false;
        }
      }));
    }

    /** 为活动读取预留上限，避免重启清空尚未结算的首轮准备时间。 */
    private boolean reserveRead() throws SQLException {
      long used=route.path(key("ms")).asLong();
      if (used>=180000) return false;
      route.put(key("before"),used).put(key("ms"),Math.min(180000,used+30000));
      store.saveRoute(task.id(),route);
      return true;
    }

    /** 工作线程不能直接操作 SQLite。收到单写线程确认才开始一次物理搜索。 */
    private void reserveRecall() throws InterruptedException {
      var ticket=new CompletableFuture<Void>();
      reservation=ticket;
      try { ticket.get(); }
      catch (ExecutionException e) { throw new IllegalStateException(e.getCause()); }
    }

    /** 仅当前步骤可以确认额度。取消时关闭工作线程，未处理的请求随该步骤作废。 */
    private void grantRecall() throws SQLException {
      var ticket=reservation;
      if (ticket==null) return;
      reservation=null;
      route.put("recall_calls",route.path("recall_calls").asInt()+1);
      store.saveRoute(task.id(),route);
      ticket.complete(null);
    }

    /** 解码和分派仍由正式 MCP 会话完成，工作线程只能受理已知的只读工具。 */
    private boolean readCall(JsonNode body) {
      String tool=body.path("choices").path(0).path("message").path("tool_calls").path(0)
          .path("function").path("name").asText();
      return reads!=null && ("read_topics".equals(tool) || "search_memory".equals(tool));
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
      if (reading!=null) {
        long elapsed=(System.nanoTime()-started)/1_000_000;
        if (elapsed+route.path(key("before")).asLong()>=180000) return fail("STEP_BUDGET_EXHAUSTED");
        if (elapsed>=30000) return fail("DEPENDENCY_UNAVAILABLE");
        grantRecall();
        if (!reading.isDone()) return false;
        Result result;
        try { result=reading.get(); }
        catch (ExecutionException e) { throw new IllegalStateException("读取工作线程失败",e.getCause()); }
        reading=null;
        settle();
        reads.mergeCounts(route);
        if (dialog==null) dialog=new AlphaToolDialog(branch,names,user,this::dispatch);
        if (result==Result.DEPENDENCY_UNAVAILABLE) return fail("DEPENDENCY_UNAVAILABLE");
        if (result==Result.CONTINUE) errors=0;
        else if (++errors>=3) return fail("MODEL_OUTPUT_INVALID");
      }
      if (future!=null) {
        AlphaModel.ToolReply reply;
        // 排队、调度和取消也计入时限，截止后即使工作线程刚刚完成也不能提交。
        if (modelDeadline - System.nanoTime() <= 0) {
          future.cancel(true);
          reply = new AlphaModel.ToolReply(null, 408);
        } else {
          if (!future.isDone()) return false;
          try { reply=future.get(); }
          catch (ExecutionException e) { throw new IllegalStateException("模型工作线程失败",e.getCause()); }
        }
        settle();
        future=null;
        if (route.path(key("ms")).asLong() >= 180000) return fail("STEP_BUDGET_EXHAUSTED");
        if (reply.status()!=200) {
          boolean temporary = reply.status()>=500 || reply.status()==408 || reply.status()==429;
          if (temporary && retries++==0) {
            retryAfter=System.nanoTime()+1_000_000_000L;
            route.put(key("ms"),route.path(key("ms")).asLong()+1000);
          } else return fail(temporary ? "DEPENDENCY_UNAVAILABLE" : "MODEL_UNAVAILABLE");
        } else {
          retries=0;
          if (readCall(reply.body())) {
            started=System.nanoTime();
            if (!reserveRead()) return fail("STEP_BUDGET_EXHAUSTED");
            reading=model.submit(() -> dialog.accept(reply.body()));
            return false;
          }
          long beforeTool = System.nanoTime();
          var result=dialog.accept(reply.body());
          route.put(key("ms"),route.path(key("ms")).asLong()+(System.nanoTime()-beforeTool)/1_000_000);
          if (databaseFailure!=null) throw databaseFailure;
          if (result==Result.DEPENDENCY_UNAVAILABLE) return fail("DEPENDENCY_UNAVAILABLE");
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
      modelDeadline=started+TimeUnit.MILLISECONDS.toNanos(timeout);
      future=model.submit(()->model.toolRequest(request,timeout));
      return false;
    }

    /** 前台失败与后台归纳失败独立记账。 */
    boolean fail(String code) throws SQLException {
      ledger.transaction(()->{
        if (analysis) {
          int count = route.path("analysis_failures").asInt()+1;
          route.put("analysis","FAILED").put("analysis_error",code).put("analysis_failures",count);
          route.remove("analysis_retry_at");
          if (count <= 2 && !"MODEL_UNAVAILABLE".equals(code)) {
            route.put("analysis_retry_at",System.currentTimeMillis()+(count==1 ? 30000 : 120000));
            route.put("analysis_calls",0).put("analysis_ms",0);
          } else System.err.println(Json.str(Json.obj("level","WARN","code",code,"event_id",task.id())));
        }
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
      try {
        if (name.equals("read_topics") || name.equals("search_memory")) return reads.call(name,args);
        if (Thread.currentThread()!=writer) throw new IllegalStateException("只读线程拒绝写入");
        var result = new ObjectNode[1];
        ledger.transaction(() -> result[0] = commitOnce(name,args));
        return result[0];
      }
      catch (SQLException e) {
        databaseFailure=e;
        return error("DEPENDENCY_UNAVAILABLE","","账本提交状态待核实");
      }
    }

    /** 传输调用号只在对话内有效，跨重启以业务步骤和解码参数恢复原回执。 */
    private ObjectNode commitOnce(String name, ObjectNode args) throws SQLException {
      String step = analysis ? "analysis/1/"+source.id()+"/"+source.revision() : task.type().equals("checklist") ? "item/" + task.count()
          : task.modelTimes().has("wake_at") ? "wake/0" : "initial/0";
      try (var query = ledger.connection().prepareStatement(
          "SELECT tool,arguments,result FROM alpha_tool_commit WHERE event_id=? AND step=?")) {
        query.setString(1,task.id());
        query.setString(2,step);
        try (var row = query.executeQuery()) {
          if (row.next()) {
            if (name.equals(row.getString(1)) && args.equals(Json.parse(row.getString(2))))
              return (ObjectNode) Json.parse(row.getString(3));
            return error("STEP_CONFLICT","","当前步骤已有不同的提交");
          }
        }
      }
      Task current = store.task(task.id());
      if (active != this || current == null || !analysis && (!current.state().equals("RUNNING")
          || current.count() != task.count() || current.expired(Instant.now())))
        return error("STALE_CONTEXT","","本步骤已失效");
      ObjectNode result = apply(name,args);
      if (!result.path("isError").asBoolean())
        ledger.update("INSERT INTO alpha_tool_commit VALUES (?,?,?,?,?)",
            task.id(),step,name,Json.str(args),Json.str(result));
      return result;
    }

    /** 在唯一写线程验证当前步骤并提交，端点无法指定外部地址。 */
    ObjectNode apply(String name,ObjectNode args) throws SQLException {
      if (analysis) return classify(args);
      if (name.equals("defer_current")) return schedule(args);
      if (name.equals("attach_nudge")) {
        String target=args.get("target").asText();
        if (!targets.contains(target) || !store.task(target).open()) return error("INVALID_ARGUMENT","/target","目标不在办");
        store.attachWithinTransaction(task,List.of(target),true);
        store.saveRoute(task.id(),route.put("outcome","ATTACHED"));
        return success(Json.obj("state","ATTACHED"));
      }
      if (name.equals("finish_without_reply")) {
        store.state(task.id(),"DONE");
        store.saveRoute(task.id(),route.put("outcome","NO_REPLY"));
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
          AlphaEvidence.json(Set.of(source)),"QUEUED",null);
      var result=Json.obj("state","QUEUED");
      if (list) result.put("index",index);
      route.put("outcome","QUEUED").put("step_calls",0).put("step_ms",0);
      store.commitWithinTransaction(task,action,result,done,route);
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
      store.modelTimes(task.id(),Json.obj("notBefore",at,"wake_at",at,"request",span));
      store.state(task.id(),"PAUSED");
      store.saveRoute(task.id(),route.put("outcome","SCHEDULED").put("step_calls",0).put("step_ms",0));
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
      store.classify(analysisKey,parsed);
      store.saveRoute(task.id(),route.put("analysis","RECORDED"));
      return success(Json.obj("state","RECORDED"));
    }

    /** 撤销未完成调用并销毁本分支上下文。 */
    @Override public void close() {
      if (future!=null) future.cancel(true);
      for (var check:permissions) check.cancel(true);
      if (reading!=null) reading.cancel(true);
      if (dialog!=null) dialog.close();
    }
  }
}
