package dev.attention;

import static dev.attention.AlphaToolDialog.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import dev.attention.AlphaEvidence.Ref;
import dev.attention.AlphaQuestionMemory.Unavailable;

/** 以受众、入站上界和业务时钟冻结检索范围。缓存只活到分支终止。 */
final class AlphaToolReads {
  /** 每次物理搜索前由单写线程登记额度，工作线程只等待确认。 */
  interface Reservation {
    /** 中断后不再发起下一次读取。 */
    void reserve() throws InterruptedException;
  }
  private final Reservation reservation;
  private final AlphaQuestionMemory memory;
  private final AlphaQuestionTopics topics;
  private final AlphaQuestion.Input input;
  private final AlphaQuestion.DeltaPlan plan;
  private final List<AlphaQuestion.Change> contextReads;
  private final ObjectNode route;
  private final Map<Ref,ObjectNode> metadata=new LinkedHashMap<>();
  private final Set<String> names=new HashSet<>();
  private final Set<String> parts=new HashSet<>();
  private final Map<JsonNode,ObjectNode> hits=new HashMap<>();
  private final Map<Ref,ObjectNode> bodies=new LinkedHashMap<>();
  private ObjectNode selection, material;
  private boolean incomplete;

  /** 只收集受众内早于本问的来源身份；所有正文仍须经 Memory 当前权限回读。 */
  AlphaToolReads(AlphaLedger ledger,AlphaForegroundStore store,AlphaForegroundStore.Task task,
      AlphaConfig config,String stream,AlphaMemory backend,long head,ObjectNode progress,
      Reservation reservation) throws SQLException {
    this.reservation=reservation;
    route=progress.deepCopy();
    memory=new AlphaQuestionMemory(backend,stream,(ObjectNode)task.request().get("context"),
        Instant.parse(task.request().get("occurred_at").asText()),head,config.recallProfile(),route.deepCopy());
    input=new AlphaQuestionSnapshot(config,ledger,stream).freeze(task);
    topics=new AlphaQuestionTopics(input.generation(),memory,input.allowed().keySet());
    var pending=new LinkedHashMap<Ref,AlphaQuestion.Change>();
    var conversation=new ArrayDeque<AlphaQuestion.Change>();
    for (var change:input.pending()) pending.put(change.ref(),change);
    var scope=AlphaDreaming.scopeKey(config.character(),stream,task.audience());
    // 尚未归类的消息和问题可用于对话理解，但没有发布为专题事实的资格。
    try (var q=ledger.connection().prepareStatement("""
        SELECT i.record_id,i.record_rev,i.codepoints,i.consumed,c.classification,e.request
        FROM wiki_inbound i JOIN events e ON e.event_id=i.event_key
        LEFT JOIN alpha_classification c ON c.event_id=e.event_id
        WHERE e.path='/v2/ingest' AND i.scope_key=? AND i.kind='MESSAGE' AND i.ready=1 AND i.inbound_seq<?
        ORDER BY i.inbound_seq
        """)) {
      q.setString(1,scope);
      q.setLong(2,ledger.inboundSeq(task.id()));
      try (var rows=q.executeQuery()) {
        while (rows.next()) {
          var ref=new Ref(rows.getString(1),rows.getLong(2));
          var event=Json.parse(rows.getString(6));
          if (Instant.parse(event.get("occurred_at").asText()).isAfter(memory.asOf())) continue;
          String kind=rows.getString(5);
          metadata.put(ref,Json.obj("ref",ref.json(),"speaker",event.get("speaker"),
              "occurred_at",event.get("occurred_at"),"kind",kind==null?"PENDING":kind));
          var change=new AlphaQuestion.Change(ref,rows.getInt(3),List.of());
          if (!rows.getBoolean(4)) pending.putIfAbsent(ref,change);
          else if ("QUESTION".equals(kind) || "TASK".equals(kind)) {
            // 已归类的问题仍可作为对话上下文，但不能进入主题事实或占用事实优先的增量位置。
            conversation.addFirst(change);
            if (conversation.size()>8) conversation.removeLast();
          }
        }
      }
    }
    for (var ref:input.allowed().keySet()) {
      if (metadata.containsKey(ref)) continue;
      var meta=AlphaToolSources.metadata(ledger,ref);
      if (meta!=null && !Instant.parse(meta.get("occurred_at").asText()).isAfter(memory.asOf())) metadata.put(ref,meta);
    }
    plan=store.reserveDeltas(task.id(),List.copyOf(pending.values()));
    incomplete=plan.omitted() || input.undetermined();
    var window=new ArrayList<>(plan.reads());
    if (!plan.omitted() && !conversation.isEmpty()) {
      var history=store.reserveDeltas(task.id(),List.copyOf(conversation));
      window.addAll(history.reads().reversed());
    }
    contextReads=List.copyOf(window);
  }

  /** 按实际读取的依赖判定受影响范围，不以整个候选目录推断本次调用看过的内容。 */
  boolean includes(String id, long revision, boolean revoke) {
    return memory.dependsOn(id,revision,revoke);
  }

  /** 仅在工作任务返回后将本轮物理用量合并至宿主的步骤记录。 */
  void mergeCounts(ObjectNode target) {
    memory.counts(target);
    target.put("read_topics_calls",route.path("read_topics_calls").asInt());
  }

  /** 在独立工作线程准备首轮工具输入，绝不读写账本。 */
  void prepare(ObjectNode user) throws InterruptedException {
    memory.beginRequest();
    try { user.set("directory",Json.M.valueToTree(directory())); }
    catch (Unavailable e) {
      user.putArray("directory");
      user.put("directory_unavailable",true);
    }
    try { user.set("recent_context",recent()); }
    catch (Unavailable e) { incomplete=true; user.putArray("recent_context"); }
  }

  /** 近期对话与增量共享同一批已保留的条目，只展示当前仍能引用的原文。 */
  JsonNode recent() throws InterruptedException,Unavailable {
    var rows=Json.M.createArrayNode();
    var refs=contextReads.stream().map(AlphaQuestion.Change::ref).filter(metadata::containsKey).toList();
    var items=memory.read(refs,AlphaQuestionMemory.Use.DELTA,false,0,2048);
    for (var change:contextReads) {
      var ref=change.ref();
      if (!metadata.containsKey(ref)) { incomplete=true; continue; }
      var item=items.get(ref);
      if (!AlphaQuestion.direct(ref,item)) { incomplete=true; continue; }
      var text=item.get("text").asText();
      if (text.codePointCount(0,text.length())!=change.codepoints()) { incomplete=true; continue; }
      memory.deltaBody(ref,text);
      rows.add(source(ref,text));
    }
    return rows;
  }

  /** 仅在双份核验通过后向模型公开目录。 */
  List<ObjectNode> directory() throws InterruptedException,Unavailable {
    var entries=topics.index();
    for (var entry:entries) {
      String name=entry.get("name").asText();
      names.add(name);
      entry.set("title",input.generation().files().path(name).path("page").path("title"));
    }
    return entries;
  }

  /** 调用后回填实际物理读取次数，业务错误不能伪装成搜索未命中。 */
  ObjectNode call(String tool,ObjectNode args) throws SQLException {
    try {
      memory.beginRequest();
      for (int attempt=0; ; attempt++) {
        try { return tool.equals("read_topics")?read(args):search(args); }
        catch (Unavailable e) {
          memory.counts(route);
          if (attempt>0 || !memory.canRetry() || tool.equals("search_memory") && route.path("recall_calls").asInt()>=5)
            return error("DEPENDENCY_UNAVAILABLE","","Memory 暂时不可用");
          Thread.sleep(1000);
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return error("STALE_CONTEXT","","取数已取消");
    } finally { memory.counts(route); }
  }

  /** 一问只冻结一次选页，同参重放不再消耗增量窗口。 */
  private ObjectNode read(ObjectNode args) throws Unavailable,InterruptedException {
    if (selection!=null) return selection.equals(args)?material:error("INVALID_ARGUMENT","/parts","选页已经冻结");
    var ids=new HashSet<String>();
    var pages=new LinkedHashSet<String>();
    for (var part:args.get("parts")) {
      if (!ids.add(part.get("part_id").asText())) return error("INVALID_ARGUMENT","/parts","部分编号须唯一");
      for (var page:part.get("pages")) pages.add(page.asText());
    }
    if (!names.containsAll(pages) || pages.size()>5) return error("INVALID_ARGUMENT","/parts","只能选择目录内至多五页");
    var data=Json.obj("state","MATERIAL","generation_id",input.generation()==null?null:input.generation().id());
    var results=data.putArray("parts");
    var deltas=data.putArray("deltas");
    for (var change:plan.reads()) {
      var row=bodies.get(change.ref());
      if (row==null) incomplete=true;
      else deltas.add(row);
    }
    for (var part:args.get("parts")) {
      var row=results.addObject().put("part_id",part.get("part_id").asText());
      var selected=row.putArray("topics");
      var refs=new LinkedHashSet<Ref>();
      for (var key:part.get("pages")) {
        var page=topics.topic(key.asText());
        if (page==null) { incomplete=true; continue; }
        var sources=new LinkedHashSet<Ref>();
        for (var fact:page.get("facts")) sources.addAll(AlphaQuestionTopics.references(fact.get("refs")));
        fetch(sources);
        if (!bodies.keySet().containsAll(sources)) { incomplete=true; continue; }
        refs.addAll(sources);
        selected.add(Json.obj("name",key,"facts",page.get("facts")));
      }
      row.set("sources",Json.M.valueToTree(refs.stream().map(bodies::get).toList()));
    }
    parts.addAll(ids);
    selection=args;
    route.put("read_topics_calls",route.path("read_topics_calls").asInt()+1);
    material=success(data.put("incomplete",incomplete));
    return material;
  }

  /** 按问题、缺口去重，在访问服务之前拒绝越界搜索。 */
  private ObjectNode search(ObjectNode args) throws Unavailable,InterruptedException,SQLException {
    String part=args.get("part_id").textValue();
    if (!parts.contains(part)) return error("INVALID_ARGUMENT","/part_id","请先读取包含本部分的专题");
    if (hits.containsKey(args)) return hits.get(args);
    if (route.path("recall_calls").asInt()>=5) return error("BUDGET_EXHAUSTED","","本问已用完五次补查");
    var refs=new LinkedHashSet<Ref>();
    // 先落盘再发出物理请求，进程在网络等待期崩溃也不能回收额度。
    reservation.reserve();
    for (var hit:memory.recall(args.get("gap").asText())) {
      var ref=AlphaQuestionTopics.reference(hit.path("ref"));
      if (ref!=null && metadata.containsKey(ref) && AlphaQuestion.direct(ref,hit)) refs.add(ref);
      if (refs.size()==5) break;
    }
    fetch(refs);
    refs.retainAll(bodies.keySet());
    memory.counts(route);
    var result=success(Json.obj("state","SEARCHED","part_id",part,"sources",refs.stream().map(bodies::get).toList(),
        "remaining_calls",5-route.path("recall_calls").asInt()));
    hits.put(args,result);
    return result;
  }

  /** 分批读取指定修订。长原文的后续窗口仍需命中同一有效来源。 */
  private void fetch(Set<Ref> refs) throws InterruptedException,Unavailable {
    var need=refs.stream().filter(metadata::containsKey).filter(r->!bodies.containsKey(r)).toList();
    for (int i=0;i<need.size();i+=128) {
      var batch=need.subList(i,Math.min(need.size(),i+128));
      var rows=memory.read(batch,AlphaQuestionMemory.Use.SOURCE,false,0,16384);
      for (var ref:batch) {
        var row=rows.get(ref);
        if (!AlphaQuestion.direct(ref,row)) continue;
        String text=row.get("text").textValue();
        if (text.codePointCount(0,text.length())==16384) {
          var known=input.allowed().get(ref);
          if (known==null || !Objects.equals(known.codepoints(),16384)) {
            var next=memory.read(List.of(ref),AlphaQuestionMemory.Use.SOURCE,false,16384,16384).get(ref);
            if (!AlphaQuestion.direct(ref,next)) continue;
            text+=next.get("text").textValue();
          }
        }
        source(ref,text);
      }
    }
  }

  /** 只合并与精确修订匹配的发言人信息及核准正文。 */
  private ObjectNode source(Ref ref,String text) {
    var source=metadata.get(ref).deepCopy().put("text",text);
    bodies.put(ref,source);
    return source;
  }
}
