# 阶段 3B · Dreaming 实现映射（Java 主线）

> 依据：`docs/alpha-stage3b-dreaming-contract.md`（B1–B6）与 `docs/alpha-stage3-topics-contract.md`（§1–§4）。
> 目标分支：`codex/alpha-stage3-4-integration`（1c63cf5）。本文只定边界与签名，不改契约。
> 归属：3B 由 @大肥鱼 实现；3A 读侧（`openPage`/`readCurrent`）由 @做题龙-Sol 实现，两边共用本文第 2 节的接口。

## 0. 一句话

3B 是"按受众记事实水位 → 空闲时成批整理 → 写暂存 Markdown 与 Memory 候选 → 双份回读 → 本地事务切换指针"的后台子系统；前台随时可抢占，进程随时可中断，恢复后只有 `ABSENT / EMPTY / PUBLISHED` 三种可观察状态。

## 1. 新增类型（直接放 `dev.attention`，与 `AlphaEvidence.Ref` 同包复用，不新开子包）

```java
record Audience(String characterId, String streamId, String conversationId) {}
record RecordRef(String recordId, String revision16) {}          // 64 位小写十六进制 + 正整数
record ChangeSeq(long value) {}                                   // 受众内事实变更序号，从 1 起

enum ChangeKind { SOURCE, INVALIDATION }   // 新来源 / 失效目标

record ChangeEntry(ChangeSeq seq, ChangeKind kind, AlphaEvidence.Ref ref, AlphaEvidence.Ref target,
                   Integer codepoints, String correlation) {}
// kind=SOURCE 时 target 为 null；kind=INVALIDATION 时 ref 为失效依据、target 为被失效的精确修订。
// codepoints 未知为 null；correlation 是受信关联标识（回复/更正链），无关联为 null。
// 不含正文，不触发 Memory 搜索。

enum SnapshotState { ABSENT, EMPTY, PUBLISHED }

record PageSnapshot(String name, PageKind kind, AlphaEvidence.Ref ref, String sha256,
                    int codepoints, List<AlphaEvidence.Ref> sourceRefs, JsonNode page) {}
// kind: TOPIC / INDEX；sourceRefs 为该页直接依赖；page 为清单里的结构化内容（3A 重渲染与行级依赖核对用）

record CurrentSnapshot(SnapshotState state, String generationId, String baseGenerationId,
                       int revision, long factWatermark, Map<String, PageSnapshot> pages,
                       Path generationDir) {}

record PendingPage(List<ChangeEntry> entries, Long nextCursor, long throughWatermark) {}

record FrozenSnapshot(CurrentSnapshot snapshot, long throughWatermark, long inboundSeq,
                      boolean gap, List<Undetermined> undetermined) {}
record Undetermined(long fromInbound, long toInbound) {}   // 问句之前仍 PENDING 的入站区间
// 按"问句在持久入站顺序中的位置"冻结。throughWatermark 是**按入站顺序已提交的连续边界**：
// 只有当 (0, w] 内每个已提交变更的入站位置都 ≤ 问句入站位置时才推进；
// 遇到第一个入站位置晚于问句的变更即停（见 §6.1 的 f1/q/f2 例子，提交器保证 seq 顺序 == 入站顺序）。
// undetermined 列出入站序早于问句、但尚无 CONFIRMED 归类行的区间（含"还没有归类行"的事件）。
// gap=true 表示范围内的旧代已被清理、无法按上界取到旧代，读侧按缺口处理。

record FactSpan(int start, int end) {}                            // Unicode 码点，零基半开

record Registration(String eventKey,        // = AlphaEvent.key(messageId)，与 AlphaLedger.Entry.key()/Task.id() 同值
                    Audience audience, List<FactSpan> factSpans,
                    AlphaEvidence.Ref ref, Instant occurredAt,
                    AlphaEvidence.Ref invalidatedTarget, String operationKey) {}
// 跨会话更正/授权：按 operationKey + 已核验变更身份去重，再按受影响受众分别登记。

record VerifiedManifest(String generationId, String sha256, int revision, long factWatermark,
                        Map<String, PageSnapshot> pages) {}

record Activation(String expectedBaseGeneration, VerifiedManifest manifest) {}

record WikiStatus(String state, String generationId, int revision, long factWatermark,
                  int pendingCount, Long oldestPendingMs, String workerState) {}

enum WorkerState { IDLE, WAITING, BUILDING, VERIFYING, BACKOFF }
```

## 2. 共享读写接口（3A/3B 共同实现，Sol 要核对的就是这三个读侧签名）

```java
interface WikiBoundary {

  /** 读侧：固定一代返回不可变快照；生成中的资料永不出现在这里。 */
  CurrentSnapshot current(Audience audience);

  /** 读侧：按问句的持久入站位置冻结水位并取同一代快照（一次调用，避免"先取水位再取代"的漏读/误纳）。
   *  inboundEventKey = AlphaEvent.key(问句 messageId)，须已在 alpha_inbound 登记（入站首接受时由 AlphaLedger 落盘）。 */
  FrozenSnapshot freeze(Audience audience, String inboundEventKey);

  /** 读侧：取 (after, through] 内已登记的变更元数据，按本受众序号升序分页，不返回正文。 */
  PendingPage pendingFor(Audience audience, long afterWatermark, long throughWatermark,
                         int limit, Long cursor);

  /** 写侧：登记本批事实变更。3B 自身与 3A 的 MIXED 路由共用；按 eventKey + 变更身份去重，
   *  在同一事务内为受影响受众分配序号并推进待办。 */
  void register(Registration registration);

  /** 写侧：提交一代。仅在双份回读通过、基准未前进、依据仍有效时于 SQLite 单事务内切换指针。 */
  ActivationResult activate(Activation activation);

  /** 观测：受信适配器的 wiki_status 只读查询，不制造事实、不触发整理。 */
  WikiStatus status(String accountId, String chatType, String chatId);
}
```

约束（写进实现，不靠调用方自觉）：

- `current()` 只读活动指针，**不扫描目录选"最新"**；读到不同代时由调用方从同一快照重取。
- `pendingFor()` 的 `throughWatermark` 由调用方在进入本问时固定；分页上界固定（建议 128），返回 `nextCursor`。
- `register()` 对同 `eventKey` 的重复登记是幂等空操作；对 `factSpans` 为空（纯 QUESTION）的登记不推进水位。
- `activate()` 的失败原因必须区分：基准已前进 / 依据被更正或撤权 / 本次构建已失格 / 清单不全。四者都不动指针。

## 3. 存储（扩展现有 SQLite，`Ledger` 同库新表）

| 表 | 关键列 | 用途 |
| --- | --- | --- |
| `wiki_audience` | `scope_key` PK，`character_id/stream_id/conversation_id`，`fact_watermark`，`revision`，`active_generation`，`worker_state`，`first_seen_at` | 受众与活动指针 |
| `wiki_change` | `scope_key`，`seq`，`event_key`，`kind`（SOURCE/INVALIDATION），`record_id`，`record_rev`，`target_id`，`target_rev`，`codepoints`，`correlation`，`arrived_at`，`consumed_gen` | 事实变更日志（B1） |
| `alpha_inbound` | `global_seq` INTEGER PK AUTOINCREMENT，`event_key` UNIQUE，`received_at` | **由 `AlphaLedger` 首次接受入站时写入**（消息与控制命令都写），不等到 `register()`；入站顺序的唯一权威 |
| `alpha_classification` | `event_id` PK，`classification`（FACT / MIXED / QUESTION / **TASK**），`fact_spans` | **3A 与 3B 共用的唯一标签源**（2026-12-11 与 Sol 约定）：先到者写、行不可变、insert-if-absent；`event_id` = `AlphaEvent.key(messageId)` |
| `wiki_queue` | `scope_key`，`oldest_arrived_at`，`pending_count` | 待办与最老等待（B2） |
| `wiki_generation` | `generation_id` PK，`scope_key`，`base_generation`，`revision`，`fact_watermark`，`state`（BUILDING/STAGED/VERIFIED/ACTIVE/ABANDONED），`manifest_sha256`，`created_at` | 代状态机 |
| `wiki_retry` | `scope_key`，`generation_id`，`backoff_until`，`reason` | 失败退避（B2 末） |
| `wiki_receipt` | `scope_key`，`generation_id`，`page`，`event_id`，`ref`，`seq` | 候选回执（B4 响应丢失重投依据） |

所有时间：`arrived_at` 用墙钟（恢复积压年龄），空闲计时用单调钟（`System.nanoTime`），两者不混用。

## 4. 文件布局

```
<data>/wiki/<scope_key>/<generation_id>/manifest.json
<data>/wiki/<scope_key>/<generation_id>/<page>.md        # 页名白名单：^[a-z][a-z0-9-]{0,63}$，另允许 _index 与分片名 _index-<层>-<序号>
```

`scope_key = lowerhex(sha256(character_id + LF + stream_id + LF + conversation_id))`。写文件先写临时名再原子改名；`manifest.json` 最后落盘。

## 5. Worker 状态机（每受众一份，全局一个调度器）

```
IDLE ──(有积压 且 空闲边界满足)──▶ BUILDING ──(暂存完成)──▶ VERIFYING ──(双读通过)──▶ IDLE
  ▲                                   │                       │
  └────────(前台抢占 / 取消)───────────┘                       │
  └────────(失败，写 backoff)──────────BACKOFF ──(退避到期)────┘
```

- `WAITING`：有积压但未到空闲边界（供 `wiki_status` 观察）。
- 状态迁移只发生在调度器线程内；前台事件只投递"抢占请求"，不直接改状态。

## 6. 触发与批次（B2 的可执行版）

```
就绪(受众) =
  (前台槽真正空闲 && 连续空闲 ≥ 60s && pending_count > 0)
  或 (前台槽真正空闲 && (pending_count ≥ 32 || oldest_pending_ms ≥ 600_000))
```

- 就绪队列按 `oldest_arrived_at` 升序，同刻按 **`AlphaEvent.conversation()` 产出的规范会话 ID** 的 ASCII 升序。
- 每轮取一个受众的一个批次：最早连续至多 32 条变更；批次结束换下一个受众，剩余者重新到队尾。
- 前台持续空闲时批次之间直接轮转，不重算 60 秒。
- 失败：该受众写 `backoff_until`（指数退避，上限 10 分钟），到期仍积压则重新入队。
- 满载时只记录积压与最老等待，不抢前台。

### 6.1 冻结边界：按入站顺序提交，不用"登记完成顺序"

入站顺序与归类完成顺序可以不一致：`f1`、`q`、`f2` 依次入站，但归类可能先完成 `f2`、后完成 `f1`。

- 若按**登记完成顺序**分配序号（f2=1、f1=2），对问句 `q` 只能在第 1 条前截断 → 把 `q` 之前已登记的 `f1` 一并丢掉，旧页会被误判为"完整"。
- 若用 `MAX(受众序号)`，又会把 `f2` 夹进来。

**采用"归类暂存 + 按入站连续提交"（Sol 建议的主路径）：**

1. `register()` 只写 `alpha_classification`（与 3A 共用的唯一标签源，行不可变），不分配受众序号；未确认的事件即"尚无标签行"。
2. **提交器**（每受众一个，单线程）按 `alpha_inbound.global_seq` 顺序扫描该受众的入站事件：
   - 队首事件已 `CONFIRMED` → 升为 `wiki_change`，分配下一个受众 `seq`，继续；
   - 队首事件仍 `PENDING`（尚未归类完成）→ **停住**（head-of-line），后面的 `f2` 不得越过。
   - 由此保证：受众 `seq` 的递增顺序 == 入站顺序，且已提交范围连续无缺。
3. `freeze(audience, inboundEventKey)`：`through = ` 入站序 ≤ 问句的最大已提交 `seq`。此时 `(0, through]` 内全部事件都早于问句，既不漏 `f1`、也不夹 `f2`。
4. **未确定缺口显式标记**：若问句之前仍有 `PENDING` 事件未提交，`FrozenSnapshot.undetermined = [{fromInbound, toInbound}]`（或 `gap=true` 的细分形式）。此时 3A 不得宣称"本问已完整"，只能按已提交范围作答，并在交付里标注"尚有未确定变更"。
5. `pendingFor()` 仍按连续上下界分页；若调用方请求的区间跨过未提交段，返回 `undetermined` 标记而非静默跳过。
6. 纯 `QUESTION` 也必须有入站位置（`AlphaLedger` 首接受时写），否则 `freeze()` 无法定界。

**完整性判据**：只有"问句之前的入站事件全部已提交（无 PENDING、无缺行）"时，才允许对该问作完整性判断；否则是"部分视图"。

**协议版本（2026-12-11 Astra 兼容决定）**：生产配置新增 `scoreProtocolVersion`（2 或 3，省略按 2；阶段三发行配置与 3A/3B 测试写 3）。
- v2：评分行没有 `classification` 也合法，按原路径执行，不臆造分类；
- v3：普通 message 必须给出 `FACT / QUESTION / MIXED / TASK`，缺失或非法走既有有界评分修复；
- 受信类型（task / background / reminder / checklist / nudge）沿用原语义；不得因缺字段或含问号把普通消息判成任务；
- 升级时旧已提交动作不重做；未分类的旧材料在核清前以 `undetermined` 呈现，不计入完整命中。

补充规则（2026-12-11 Sol 第三轮确认）：
- 扫描时**连"还没有归类行"的更早入站事件也算未确定**：提交器不能因为没有行就跳过，必须等它归类（或显式判为 IGNORED）才解除阻塞。
- 纯 `QUESTION` 或纯 `TASK` 归类成功 → 解除 head-of-line 阻塞、**不产生**事实变更、不推进 `fact_watermark`；`TASK` 的 `fact_spans` 必须为空，由前台按原事件键执行一次。
- 水位内的 `MIXED` 必须**本条事实已提交**后才允许回答；未提交则该问带 `undetermined`，不判完整命中。
- 3A 消费 `undetermined`：存在未确定变更时，交付不得宣称完整。


## 7. 冻结与模型调用（B3）

批次开始即冻结：`audience / generation_id(UUID) / base_generation_id / through_watermark / occurred_at / 已读来源修订与 Memory 水位`。

- `operation=dream_analyze` → `notes:[{text, refs}]`，每条非空笔记必须列出材料中支持它的**全部**原文 refs。
- `operation=dream_organize` → `pages:[{name,title,description,facts:[{text,refs}],links}]`。
- 模型产出不能自证来源：`refs` 必须是本批材料里可引用的原始 refs，否则该条作废。
- 仅当"本批 + 可继承旧事实"都核验为不可发布时才允许 `EMPTY`；漏回 pages / 读取失败 / 仍有有效事实却回空页 → 保留当前代与待办，不发布。

## 8. 暂存与候选（B4）

1. 校验页名、链接、单页 ≤ 16,384 码点、每条事实的全部出处、受众白名单；超限先拆分，不能裁引用来凑上限。
2. 先写 `<generation_id>/` 下的 Markdown 与哈希，再发候选：`POST /v2/candidates`
   `event_id = "wiki:" + scope_key + ":" + generation_id + ":" + page`，`kind=summary, author=MASTER, topic=page`，附清单的直接 `source_refs`，`occurred_at` 用冻结业务时刻。
3. 回执：先按 `source_instance/event_id` 查 receipts；确认 `NOT_FOUND` 才允许同键同内容重投。**同键异内容永不重试**，直接废弃本代并重新取证。
4. 子页先提交，目录后提交；目录的 `source_refs` 取子页 ref 的升序合集。

## 9. 双份回读（B5）

逐页比对：本地字节 / 结构渲染字节 / Memory 精确修订正文，三者 SHA-256、码点数一致；再核对索引、可达页、链接目的、事实引文、受众与依赖。全部通过后写 `manifest.json` 并持久化 `VERIFIED`。

拒绝时写入 `wiki_reject(scope_key, generation_id, reason, detail, at)`，保留四类原因（基准前进 / 依据撤权 / 构建失格 / 清单不全）与后台结果；**不**计入阶段二的渠道发送 ERROR 计数（那个计数专用于渠道）。

最后一刻再核验：已用依据仍有效、基准仍是当前代、本批仍具备提交资格。

## 10. 指针事务（B5 末）

```sql
BEGIN IMMEDIATE;
  -- 断言 wiki_audience.active_generation = expected_base
  UPDATE wiki_audience SET active_generation = ?, fact_watermark = ?, revision = revision + 1
   WHERE scope_key = ? AND (active_generation = ? OR (active_generation IS NULL AND ? IS NULL));
  UPDATE wiki_change SET consumed_gen = ? WHERE scope_key = ? AND seq <= ? AND consumed_gen IS NULL;
  DELETE FROM wiki_queue WHERE scope_key = ? AND pending_count = 0;
COMMIT;
```

提交成功是"发布"的唯一判据；文件存在、候选持久化都不算。

## 11. 三个中断窗口（B6 → 可执行判定）

| 启动扫描发现 | 判定 | 动作 |
| --- | --- | --- |
| 有 `BUILDING` 代但 `manifest.json` 缺失或哈希不符 | 未完成暂存 | 按 `wiki_receipt` 原键查回执；能复原原字节就补齐并重跑双读，否则标 `ABANDONED`，待办保留 |
| `VERIFIED` 代存在但指针未切换 | 已写完未发布 | 重核全部文件、基准与来源；基准未变才允许提交一次切换，变了就 `ABANDONED` |
| 指针已切到新代，进程在回复/清理前退出 | 已发布 | 不重复推进；补清理暂存旧代，其余会话正常恢复 |

外部文件损坏时以"可回读且当前受众仍有权使用的前一代"为准，用该代自己的 `fact_watermark` 承接增量；无法重建连续区间按缺口处理，不能让旧内容冒充新水位。

## 12. 单槽仲裁（与阶段二共用）

```java
interface InferenceSlot {
  Lease acquire(Priority priority, String reason);   // FOREGROUND 可抢占 BACKGROUND
  boolean yield(Lease lease);                        // 后台让出后立即失效
  void cancel(Lease lease);                          // 迟到回调一律拒收
}
```

- 后台调用持 `Lease`；前台到达或预约到点 → `cancel(backgroundLease)`，迟到的模型片段/完成回调/IO 回执**在解析层直接丢弃**（带 lease 代际号比对）。
- 重取槽后必须重新核验基准、截止与依赖；材料或正文有变则分配新 `generation_id`。
- 用量分账：后台分析/生成/取消/重试的模型用量与延迟单列，不并入前台问答用量。

## 13. `wiki_status`（B4 观测出口）

```json
{"type":"result","op":"wiki_status","state":"PUBLISHED","generation_id":"…","revision":3,
 "fact_watermark":128,"pending_count":5,"oldest_pending_ms":42000,"worker_state":"WAITING"}
```

名单外受众只返回阶段一的 `ignored`；查询不制造事实、不触发整理。

## 14. 黑盒可测性（按测试子 2026-12-11 的约定，不设内部钩子）

测试只走正式出入口：`java -jar … alpha --config <file>` + JSONL `receive / progress / grant / correct / wiki_status`，Memory v2 与云模型由**回环假服务**顶替，产物落在契约约定的 `wiki/<scope_key>/<generation_id>/`。**不加任何测试开关、不注入 Clock、不耦合 `WikiBoundary` 内部签名。**

由此对生产代码的硬要求（都是正式能力，不是为测试加的）：

1. **端点可配置**：Memory base URL、候选/回执路径、模型端点与采样参数全部走 `AlphaConfig`，与阶段二同一套配置键；测试把 URL 指到回环即可。
2. **触发可被积压驱动**：`pending ≥ 32` 时在**下一个真正空闲边界**立即就绪，不必等满 60 秒；`<32` 且未满 60 秒不得抢跑。测试用前一条，不需要可控时钟。
3. **状态可观察**：`wiki_status` 返回 `state/generation_id/revision/fact_watermark/pending_count/oldest_pending_ms/worker_state`，测试据此断言，不读内部字段。
4. **失败可观察**：`wiki_reject` 的原因写入 `wiki_status` 或日志中的结构化行（正式路径已有 trace 机制），供黑盒断言"四类拒绝"。
5. **时钟纪律**：`oldest_pending_ms` 与 60 秒判定用单调钟，`arrived_at` 用墙钟；重启后恢复积压年龄依赖持久化的首到时刻。

## 15. 与 3A / #7 的对接

- 3A 的 MIXED 路由：先 `register()` 写事实与 `fact_spans`，再固定本问 `through_watermark`，然后才进路由。
- 3A 的 `openPage` 用本文 `PageSnapshot.ref + sha256 + codepoints` 回读，不自行推导页集合。
- **已发布代水位高于问句上界时**：`freeze()` 返回"水位 ≤ 上界的最近一代"（保留最近两代目录）；该代已被清理则返回 `gap=true`，3A 按缺口处理（不得用旧内容冒充新水位）。
- #7 验收：从正式 receive 到生成、选页、交付的端到端；本文不改任何测试开关，全部走正式路径。

## 16. 待确认（交 3A / 测试方）

已确认（2026-12-11 @做题龙-Sol）：
- 登记键 = `AlphaEvent.key(messageId)`，与 `AlphaLedger.Entry.key()`、`Task.id()` 同值；跨会话更正/授权按稳定操作键 + 已核验变更身份去重，再按受影响受众分别登记。
- `pendingFor()` 分页上界 128 可用；问答正文预算仍是每问 8 条 / 2,048 码点。
- B5 四种拒绝保留原因与后台结果；阶段二渠道发送 `ERROR` 计数专用于渠道，不混用。

仍需 3A 侧确认：
- `freeze()` 的调用形状（Sol 已确认）：`wiki.freeze(audience, task.id())`，`task.id()` 即 `AlphaEvent.key(messageId)`。
- MIXED 顺序：原文 DURABLE → `register()` 归类暂存 → 提交器推进 → `freeze()` → 路由。
