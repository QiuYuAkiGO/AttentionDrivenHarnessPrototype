# 02 · MCP 服务接口与实施方案

**实施规范 v1 · 2026-12-13 · 方案已确认**　|　[01 · Alpha 职责](01-alpha.md)　|　[03 · 模型输出](03-model.md)

MCP（Model Context Protocol）在这里连接 Alpha 和模型可调用的工具。主模型决定是否找资料、如何作答。**工具只能在宿主分配的当前会话和步骤内工作。** 例如回复只需 `{"text":"周三找小陈报名。"}`，不用让模型填群号、授权、操作编号或一个“已发送”标记。

## 1. 服务放在哪里

首版把 MCP 客户端与工具服务都放在 Alpha 的同一 JVM 内，共用现有账本写入者。使用双向进程内传输，传递 UTF-8 JSON-RPC 2.0 消息，保留请求 ID、错误、取消和完整生命周期。这样既能用本地事务提交动作，又不增加对外端口、第二个数据库写入者或常驻进程。该实现需配套的进程内客户端，外部通用 MCP 客户端不能直接接入。若以后需要跨进程，再单独评审标准传输与会话认证。

本稿固定 **MCP 2025-11-25** 和应用工具版本 **alpha-tools/1**。前者规定接线方式，后者规定此项目的字段与行为。参见官方的[生命周期](https://modelcontextprotocol.io/specification/2025-11-25/basic/lifecycle)、[自定义传输](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports#custom-transports)与[工具调用](https://modelcontextprotocol.io/specification/2025-11-25/server/tools)。以下十个工具名均由 Alpha 定义。

| 顺序 | 发起方与调用 | 服务行为 |
|---|---|---|
| 1 | 宿主创建绑定当前步骤的双向通道。客户端发 `initialize`，带协议版本、`clientInfo`、`capabilities:{}` | 服务答同版本、`serverInfo.name=alpha-tools`、`serverInfo.version="1"`、`capabilities.tools.listChanged=false`。版本或必需能力不匹配即关闭，不退回自由文本。 |
| 2 | 客户端发 `notifications/initialized`，然后 `tools/list` | 通知无答复。清单一次返回当前分支可见的工具及描述、`inputSchema`、`outputSchema`，不分页。分支内名单固定，调用时再检查有无对应状态。 |
| 3 | 客户端把工具声明交给模型驱动，收到完整调用后发 `tools/call` | 请求参数只有 `name`、`arguments`。调用 ID 只做配对。服务从已绑定通道取身份和版本，按工具定义读取或事务提交，再返回结果。 |
| 4 | 正常结束、抢占或超时 | 正常关闭通道。取消时先撤销本地提交资格，再对未决普通请求发 `notifications/cancelled`，携带原 `requestId`。已提交的动作不能靠取消撤回。重连重新初始化。 |

宿主在模型驱动之外绑定下列信息。它们不出现在模型可写的工具参数中。服务只接受由本实例内受信宿主创建的通道，不能根据一段文字创建新身份。

- 会话由 `character_id`、`stream_id`、`conversation_id` 唯一确定。账号、发言人、收件人、`MASTER`、控制权限来自认证入口。工作上下文另含稳定事件键、当前阶段、步骤序号、焦点代数及提交资格。
- 取数固定业务时刻、入站上界、已发布代、事实水位、当前材料及读取预算。更正和授权变动按现行状态决定可见性。重取快照时丢弃旧材料，不混代，不重置同问已消耗的预算。
- 后台分支只能访问本次授权的来源修订、待归纳键或冻结批次及其基准代。每个短分支独立使用 MCP 通道，前台、逐条归纳、后台分析与专题生成不共用工具权限。

### 1.1 MCP 请求和回包示例

```json
{"jsonrpc":"2.0","id":17,"method":"tools/call","params":{"name":"reply_current","arguments":{"text":"周三找小陈报名。"}}}
```

```json
{"jsonrpc":"2.0","id":17,"result":{"isError":false,"structuredContent":{"state":"QUEUED"},"content":[{"type":"text","text":"{\"state\":\"QUEUED\"}"}]}}
```

`structuredContent` 是下文定义的结果对象，`content` 只放同一对象的 JSON 文本副本。Alpha 只消费一次结构化结果。该回包表示本地提交成功，不会被当成第二条聊天消息。模型供应商的工具调用格式见 [03 第 2 节](03-model.md)。

### 1.2 Java 进程内传输边界

宿主在 `dev.attention` 包内使用 `AlphaMcpSession`。每个实例只服务一个已绑定的分支，正常流程和恢复后重建的分支都经此入口。它不向渠道暴露 JSON-RPC，也不提供直接读写账本的接口。

| 签名 | 契约 |
|---|---|
| `static AlphaMcpSession open(Set<String> visibleTools, BiFunction<String, ObjectNode, ObjectNode> invoke)` | 宿主按第 2 节选定可用工具，把集合快照和绑定当前会话、步骤及提交资格的业务处理器交给服务。通道初始未握手。 |
| `Optional<byte[]> exchange(byte[] utf8)` | 一次交付一条完整的 UTF-8 JSON-RPC 消息。已完成的请求返回完整响应字节，通知和被取消且尚未响应的请求返回 `Optional.empty()`。握手、列举、协议错误和取消均由通道处理。 |
| `public void close()` | 实现 `AutoCloseable`，关闭可重复。关闭后再调用 `exchange` 抛出 `IllegalStateException`，不执行工具。 |

`Set` 与 `Optional` 来自 `java.util`，`BiFunction` 来自 `java.util.function`，`ObjectNode` 来自 Jackson 的 `com.fasterxml.jackson.databind.node`。通道按 [04 §2](04-prompts.md) 和本文附录提供工具描述与结构，不依赖模型返回的声明。工具顺序不承载权限。

1. 完成 `initialize` 和 `notifications/initialized` 前，`tools/list`、`tools/call` 返回本通道的未就绪错误 `-32002`。未知或当前分支不可见的工具按 §6 返回 `-32602`。以上路径均不调用业务处理器。
2. 通道核对调用外壳和可见名称后，把工具名与解码一次的参数对象传给 `invoke.apply(name, arguments)`。处理器负责工具参数和业务状态，返回 §1.1 或 §6 规定的完整工具结果对象（含 `isError`，不含 JSON-RPC 外壳）。通道将它作为 `result` 与原请求 ID 配对。每次获准的调用只分派一次。重放与互斥提交由 §6 的业务键处理。
3. 等待业务处理器期间必须能接收取消通知。宿主先撤销旧分支提交资格，再通知通道丢弃迟到结果。取消和关闭均不回滚已提交动作，写入状态不明按 §6.2 恢复。

**验收范围。** 通道握手、消息格式、工具清单与分派从上述正式接口核对。调度、实际取数、交付、归纳和恢复仍从 `dev.attention.Main.main(String[] args)` 启动 `alpha --config <文件>`，使用受信 JSONL、模型端点、Memory 请求与公开结果核对。通道处理器的替身只能用于验证传输协议，不能据此判定业务写入或发送成功。

## 2. 工具目录

未写“可选”的字段均必填。以下规则限于应用工具的参数和结构化结果。对象拒绝未知字段、重复键和未约定的 null。整数按十进制整数字面量解析，布尔、数字字符串与浮点字面量不代替整数。长度均为 Unicode 码点。非空文字须至少有一个非空白字符，校验不改变原值。本文的状态名按原样区分大小写。

| 分支 | 工具 | 输入 | 成功结果 | 写入范围 |
|---|---|---|---|---|
| 普通对话、任务、到点提醒 | `read_topics` | `parts` | `state=MATERIAL` 及第 3 节材料 | 只登记读取、预算和本问选页 |
| 同上 | `search_memory` | `part_id,gap` | `state=SEARCHED` 及第 3 节候选原文 | 仅补已打开问题的缺口 |
| 同上 | `reply_current` | `text` | `{state:QUEUED}` | 当前会话一次通知 |
| 普通对话 | `finish_without_reply` | `{}` | `{state:NO_REPLY}` | 结束，不产生渠道动作 |
| 普通对话，有显式同会话关联 | `attach_nudge` | `target` | `{state:ATTACHED}` | 登记纯催办，不发新消息 |
| 普通对话，首次处理 | `defer_current` | `request,lead_seconds` 和 `at`、`after_seconds` 之一 | `{state:SCHEDULED,wake_at}` | 当前事件的一次预约 |
| 清单当前步 | `append_current` | `index` | `{state:QUEUED,index}` | 只提交这一项 |
| 原文归纳 | `submit_analysis` | `kind,fact_spans` | `{state:RECORDED}` | 仅本条归类与片段 |
| Dreaming 分析 | `submit_notes` | `notes` | `{state:RECORDED}` | 仅本批整理笔记 |
| Dreaming 组页 | `submit_pages` | `pages` | `{state:DRAFTED}` | 仅本批草稿，未发布 |

普通对话指 `attention.type=message`。显式 `task/background/reminder` 使用任务工具集；已预约的普通对话唤醒后使用到点提醒工具集。受信 `nudge` 由入口已有关系直接处理。工具清单按分支裁剪，禁止后台拿到前台发送能力。读取工具可继续对话，其余工具成功都结束当前步骤。清单与预约还会有后续步骤。

### 2.1 保持在模型之外的接口

| 现有接口 | 责任方与理由 |
|---|---|
| `receive`、`status`、`progress`、`wiki_status` | 受信适配器与本地操作端。事件原文和发件人由渠道给出，模型不能伪造入站历史。 |
| `grant`、`revoke`、`correct` | 原作者经认证渠道发起，继续调用 `/v2/visibility-grants`、`/v2/visibility-grants/{grant_id}/revoke`、`/v2/corrections`。引用命令、聊天正文或工具返回值不产生控制事件。 |
| `next_send`、`send_result` | 适配器负责交付与回执。模型不能设置目标、成功标志或 `message_id`。 |
| Memory 的 health、ingest、receipts、changes、read、recall、candidates 及专题发布 | 宿主负责身份、原始请求、持久化和回执。模型用业务工具间接调用所需能力，不持有凭据、任意 URL、SQL、文件路径或发布指针。 |

## 3. 读什么，返回什么

### 3.1 共同类型

| 名称 | 类型与含义 |
|---|---|
| `Ref` | `{record_id,revision}`。前者为 64 位小写十六进制字符串，后者为正整数。只能引用当前材料中的精确修订。 |
| `PartId`、`PageName` | 本问内部分编号匹配 `^[a-z][a-z0-9_]{0,31}$`。专题名匹配 `^[a-z][a-z0-9-]{0,63}$`，必须来自可见目录。 |
| `Time` | RFC 3339 时间，必须带时区，最多 9 位小数秒。服务返回 UTC。 |
| `Source` | `{ref:Ref,text:string,occurred_at:Time,speaker:string,kind}`。kind 为 `FACT/MIXED/TASK/QUESTION/PENDING` 之一。按可见身份给出发言人，正文保持原文。原话只证明发言及其上下文，不自动证明事项已经发生。 |
| `Fact` | `{text,refs:Ref[]}`。单行非空陈述，至少一个原文引用，所有引用去重。 |
| `Span` | `{start,end}`，均非负整数，零基半开区间，满足 `start < end ≤ 原文码点数`。 |

### 3.2 读取专题及未整理原话

`read_topics({parts:[{part_id,question,pages}]})`。1–8 个不同部分，每个 `question` 为 1–32,768 码点的非空文本，`pages` 为不重复的专题名数组。整问最多 5 个不同专题。目录在初始上下文中给出，同代无可用页时允许 `pages=[]`。一次声明完整选页计划，成功后冻结，不接受追加新计划。同一计划在同一有效快照上重放时只返回原结果，不能再消耗增量条目。

**结果**　`{state:"MATERIAL",generation_id,parts,deltas,incomplete}`。代为 UUID 字符串或 null。每个结果部分含 `{part_id,topics:[{name,facts:Fact[]}],sources:Source[]}`，保留请求顺序。`deltas:Source[]` 为整问共享增量。`incomplete:boolean` 标明仍有可能相关的未读、未归纳或失效材料。空目录、部分为空、未核实的来源都不能凭名称算作事实。此前台字段不等于最终答案质量。

1. 按专题清单与 Memory 副本回读。原文用当前受众的 `HISTORY/CITE`，按 ID 查当前修订，单批最多 128 个。仅合法有效材料及其受众可见的原文可进模型。目录失效时只用能独立核对的专题。不可见与不存在均不给正文。
2. 已登记变更与待归纳原文按局部入站顺序、来源 ID 合并去重，同一修订只占一次。只取本问以前的材料，当前问题本身单列。整问至多 8 条且总计 2,048 码点。下一条无法完整装入就停止，记录未覆盖范围。待归纳项标 `PENDING`，不冒充已整理事实。当前混合发言在本轮按用户原话理解，后台标记事实后才进入专题。
3. 输入不含未获准的跨会话记录、后到独立消息、未经核对的摘要或自行生成的“出处”。回放可见性受提问上界约束，不能因查询时库内已有未来消息而向模型泄漏。

### 3.3 只补查明确缺口

`search_memory({part_id,gap})` 要求本轮已成功读取专题且该部分存在。非空 `gap` 为 1–256 码点，说明该部分缺什么，同时作为检索词。不接受受众、搜索模式、数量、时间上界或原始查询表达式。

**结果**　`{state:"SEARCHED",part_id,sources:Source[],remaining_calls:integer}`，剩余额度为 0–5。只回到本问上界内的可用一手原话，保留问题和请求的发言性质。空数组只说明本次未取得材料。检索失败报错，不能伪装成空数组。

服务调用 `POST /v2/recall`，使用冻结的 `as_of_valid`、`HISTORY/CITE`，沿用 `recallProfile`，缺省 QUICK。每次 limit 为 5，每问物理调用至多 5 次，含重试；不加载 cards。先按已知 ID 回读再交给模型。相同快照的同部分同缺口复用已核准结果，不能因此多占预算。材料发生失效后不能重放旧结果。

**边界**　程序保证先读专题、缺口属于本问和预算可计量。模型负责判断语义是否充分。模型虚报缺口仍可能产生多余检索，所以要以实际请求和独立覆盖判定验收。纯聊天可直接答，不通过程序猜测句子是不是问题。

## 4. 前台动作

| 调用 | 生效条件 | 一次提交的效果 |
|---|---|---|
| `reply_current({text})` | 当前步骤有回复权。text 为 1–32,768 码点、非全空白的原始字符串。 | 原样保存为 `notify`。入队的是字符串解码后的内容，不带工具包装。保留首尾空格、换行和标点，不自动附标题、引用或说明。 |
| `finish_without_reply({})` | 普通对话明确无需回复。主模型自行负责判断。 | 前台 DONE，结束原因 NO_REPLY，动作数 0，保留原文归纳。不能用模型超时、空正文或工具故障自动生成该动作。 |
| `attach_nudge({target})` | target 是 `msg:` 加 64 位小写十六进制，与本次显式关联、同会话且尚未结束。 | 登记同一来源对该目标的一次催办，当前项 ATTACHED。无关或目标已关闭则要求当前模型改选有效行动。 |
| `defer_current({request,lead_seconds,at})` 或 `defer_current({request,lead_seconds,after_seconds})` | request 为当前消息明确要求提醒的原文 Span。at 为 Time，after_seconds 为相对首收的正整数秒。提前量为非负整数秒，无提前量时传 0。不能改受信预约；每事件仅可登记一次。 | 到点时刻取 at 或首次 received_at 加时长，减提前量得 wake_at。须晚于当前业务时刻，若已有显式 expires，还须早于该时刻。登记后暂停本事件，唤醒时开下一步，不立即发送。不制造新的终止时间。 |
| `append_current({index})` | 非负整数，等于清单首个未提交项的零基序号。 | 直接取受信 `items[index]` 的原文为 `append`，不请模型复制或改写。该项入队即保存检查点。全部项目提交后才 DONE，送达逐项记录。 |

时间秒数上限为 2,147,483,647。时刻越界、时间不明或已经错过时让主模型说明或追问，不让任务静默过期。程序只检查片段范围、时刻和分支是否合法，无法保证模型对“提醒我”的语义理解正确。首版为首次处理且没有受信预约的普通对话开放一次预约。登记成功后才算已安排。

## 5. 后台动作

- `submit_analysis({kind,fact_spans})`。kind 仅为 `FACT/QUESTION/TASK/MIXED`。只有 MIXED 提交非空、有序、互不重叠的 Span 数组，其余传空数组。FACT 按整条用户原话登记，MIXED 只摘出陈述，引用仍指整条原文。QUESTION 与 TASK 解除归类等待但不增加事实数。原始提问、命令可作为对话记录供后续理解。此工具无权结束前台任务。
- `submit_notes({notes:[{text,refs}]})`。笔记可为空，非空项须有非空文字及不重复的原文 Ref，来自冻结批次。只存为整理材料。笔记本身不能成为新事实。
- `submit_pages({pages:[{name,title,description,facts,links}]})`。沿用[专题清单约定](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/f7cf5e3275fab5dff95d3847607734267d7d0569/docs/alpha-stage3-topics-contract.md)。名称唯一，标题与描述为单行非空文字。每页至少一条 Fact。links 只指向同批其他专题且去重。每页至多 128 个直接来源，渲染后至多 16,384 码点。无可发布事实且无有效继承内容时才能交空页集。服务记录草稿，宿主组织目录、暂存、写候选、双读核对、切换指针。失败不推进水位。

## 6. 错误、幂等与恢复

协议错误按 JSON-RPC 返回 `error`。无法解析为 -32700，非法信封为 -32600，未知方法为 -32601，未知工具或错误的调用外壳为 -32602。合法工具的业务错误返回 `isError:true`，`content` 内放一个 text 块，值为 `{code,field,detail}` 的 JSON 文本，三个字段均为字符串，`field` 用 JSON Pointer，整步错误为空串。detail 只说明规则，不回显私聊、凭据或其他会话信息。失败不返回成功结果对象。由客户端按下表处理。

| 类别 | 代码 | 调用方行为 |
|---|---|---|
| 模型可改 | `INVALID_ARGUMENT` | 返回具体字段与违反的规则，同分支有界纠正。重复部分编号、越界页、错误步骤及时间参数按同一路径处理。 |
| 读取预算已满 | `BUDGET_EXHAUSTED` | 禁止继续该类读取。用已获取的资料回复、说明不足或追问。 |
| 资格消失 | `STALE_CONTEXT` | 关闭旧分支，已提交效果保留。仍可执行才按现行材料重排。 |
| 依赖暂不可用 | `DEPENDENCY_UNAVAILABLE` | 只读失败可按[03 第 5 节](03-model.md)的次数和时限退避。写入结果不明先对账。禁止改用旧权限或把错误记成未命中。 |
| 已有相斥的提交 | `STEP_CONFLICT` | 保留先提交者，拒绝改写，记录诊断，不另起动作。 |

### 6.1 三种 ID 不混用

1. 模型的调用 ID 关联模型轮次和工具回包。JSON-RPC 的 id 关联请求与响应。二者均不能充当长期的业务去重键。
2. 普通事件使用原稳定事件 ID 加阶段（首次、到点）和步骤号作为**互斥提交键**。回复、静默、附着和预约竞争同一位置。清单按事件和 index 逐项互斥。普通回复的实际发送键仍为 `<event_id>/message`，清单为 `<event_id>/item:<index>`。预约首步没有发送键。
3. 归纳按受众、来源、修订和协议版本，整理按受众、代和分析或组页阶段去重。重建一代不重用已经冻结成不同内容的旧键。Memory 写入不明按原 source_instance 和 event_id 查回执。

### 6.2 最容易出错的中断点

- 在同一账本事务内，先查该受众本步骤有无提交。工具名和解码后的参数相同则返回保存的原始结果。对象键序无关，数组顺序和字符串内容必须一致。不同则报 STEP_CONFLICT。未提交时校验当前分支代数和步骤资格，原子写入效果及回执。重复结果只说明当初提交结果，当前送达另查 progress。
- 调用超时或通道失联，先关闭该次写入资格，按上面的互斥键查本地账本。只有确认旧执行无法再提交且尚未写入时才可重试。无法对账则保留待恢复状态，不让模型猜“再发一次”。账本不可用遵循原有存储故障出口。
- 只读预算在实际请求前登记。重启不抹掉已用次数。清单从首个未提交项继续。原始回复已入队后，解析失败只影响归纳。适配器超时按 [01 第 3.2 节](01-alpha.md) 直接终止，绝不套用工具重试。

## 附录 · 十个工具的输入与成功结果

<details>
<summary>展开 JSON Schema 2020-12 定义表</summary>

从同一份定义表分别取工具名加 `_in` 和 `_out` 作为 inputSchema 和 outputSchema 的根对象。复制其传递依赖至各自根的 `$defs`，保留引用或在驱动内展开。不把整张定义表当成一个工具。错误结果按第 6 节返回。空白、精确整数表示、时刻合法性、跨字段约束、材料来源和额度由负责该输入的接口校验。整数的交换上限取 2⁵³−1，清单索引上限取 2³¹−2。

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "$defs": {
    "Nonblank": {"type":"string","minLength":1,"pattern":"\\S"},
    "Line": {"allOf":[{"$ref":"#/$defs/Nonblank"},{"type":"string","pattern":"^[^\\r\\n]+$"}]},
    "Time": {"type":"string","format":"date-time","pattern":"^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,9})?(Z|[+-]\\d{2}:\\d{2})$"},
    "Text": {"type":"string","minLength":1,"maxLength":32768,"pattern":"\\S"},
    "PartId": {"type":"string","pattern":"^[a-z][a-z0-9_]{0,31}$"},
    "PageName": {"type":"string","pattern":"^[a-z][a-z0-9-]{0,63}$"},
    "Ref": {"type":"object","required":["record_id","revision"],"additionalProperties":false,"properties":{"record_id":{"type":"string","pattern":"^[0-9a-f]{64}$"},"revision":{"type":"integer","minimum":1,"maximum":9007199254740991}}},
    "Span": {"type":"object","required":["start","end"],"additionalProperties":false,"properties":{"start":{"type":"integer","minimum":0,"maximum":32767},"end":{"type":"integer","minimum":1,"maximum":32768}}},
    "Fact": {"type":"object","required":["text","refs"],"additionalProperties":false,"properties":{"text":{"$ref":"#/$defs/Line"},"refs":{"type":"array","items":{"$ref":"#/$defs/Ref"},"minItems":1,"maxItems":128,"uniqueItems":true}}},
    "Source": {"type":"object","required":["ref","text","occurred_at","speaker","kind"],"additionalProperties":false,"properties":{"ref":{"$ref":"#/$defs/Ref"},"text":{"$ref":"#/$defs/Nonblank"},"occurred_at":{"$ref":"#/$defs/Time"},"speaker":{"$ref":"#/$defs/Nonblank"},"kind":{"enum":["FACT","MIXED","QUESTION","TASK","PENDING"]}}},
    "Part": {"type":"object","required":["part_id","question","pages"],"additionalProperties":false,"properties":{"part_id":{"$ref":"#/$defs/PartId"},"question":{"$ref":"#/$defs/Text"},"pages":{"type":"array","items":{"$ref":"#/$defs/PageName"},"maxItems":5,"uniqueItems":true}}},
    "PartResult": {"type":"object","required":["part_id","topics","sources"],"additionalProperties":false,"properties":{"part_id":{"$ref":"#/$defs/PartId"},"topics":{"type":"array","items":{"type":"object","required":["name","facts"],"additionalProperties":false,"properties":{"name":{"$ref":"#/$defs/PageName"},"facts":{"type":"array","items":{"$ref":"#/$defs/Fact"},"minItems":1}}},"maxItems":5},"sources":{"type":"array","items":{"$ref":"#/$defs/Source"}}}},
    "Page": {"type":"object","required":["name","title","description","facts","links"],"additionalProperties":false,"properties":{"name":{"$ref":"#/$defs/PageName"},"title":{"$ref":"#/$defs/Line"},"description":{"$ref":"#/$defs/Line"},"facts":{"type":"array","items":{"$ref":"#/$defs/Fact"},"minItems":1},"links":{"type":"array","items":{"$ref":"#/$defs/PageName"},"uniqueItems":true}}},
    "read_topics_in": {"type":"object","required":["parts"],"additionalProperties":false,"properties":{"parts":{"type":"array","items":{"$ref":"#/$defs/Part"},"minItems":1,"maxItems":8}}},
    "read_topics_out": {"type":"object","required":["state","generation_id","parts","deltas","incomplete"],"additionalProperties":false,"properties":{"state":{"const":"MATERIAL"},"generation_id":{"anyOf":[{"type":"string","format":"uuid"},{"type":"null"}]},"parts":{"type":"array","items":{"$ref":"#/$defs/PartResult"},"minItems":1,"maxItems":8},"deltas":{"type":"array","items":{"$ref":"#/$defs/Source"},"maxItems":8},"incomplete":{"type":"boolean"}}},
    "search_memory_in": {"type":"object","required":["part_id","gap"],"additionalProperties":false,"properties":{"part_id":{"$ref":"#/$defs/PartId"},"gap":{"type":"string","minLength":1,"maxLength":256,"pattern":"\\S"}}},
    "search_memory_out": {"type":"object","required":["state","part_id","sources","remaining_calls"],"additionalProperties":false,"properties":{"state":{"const":"SEARCHED"},"part_id":{"$ref":"#/$defs/PartId"},"sources":{"type":"array","items":{"$ref":"#/$defs/Source"},"maxItems":5},"remaining_calls":{"type":"integer","minimum":0,"maximum":5}}},
    "reply_current_in": {"type":"object","required":["text"],"additionalProperties":false,"properties":{"text":{"$ref":"#/$defs/Text"}}},
    "reply_current_out": {"type":"object","required":["state"],"additionalProperties":false,"properties":{"state":{"const":"QUEUED"}}},
    "finish_without_reply_in": {"type":"object","additionalProperties":false,"properties":{}},
    "finish_without_reply_out": {"type":"object","required":["state"],"additionalProperties":false,"properties":{"state":{"const":"NO_REPLY"}}},
    "attach_nudge_in": {"type":"object","required":["target"],"additionalProperties":false,"properties":{"target":{"type":"string","pattern":"^msg:[0-9a-f]{64}$"}}},
    "attach_nudge_out": {"type":"object","required":["state"],"additionalProperties":false,"properties":{"state":{"const":"ATTACHED"}}},
    "defer_current_in": {"type":"object","required":["request","lead_seconds"],"additionalProperties":false,"properties":{"request":{"$ref":"#/$defs/Span"},"lead_seconds":{"type":"integer","minimum":0,"maximum":2147483647},"at":{"$ref":"#/$defs/Time"},"after_seconds":{"type":"integer","minimum":1,"maximum":2147483647}},"oneOf":[{"required":["at"]},{"required":["after_seconds"]}]},
    "defer_current_out": {"type":"object","required":["state","wake_at"],"additionalProperties":false,"properties":{"state":{"const":"SCHEDULED"},"wake_at":{"$ref":"#/$defs/Time"}}},
    "append_current_in": {"type":"object","required":["index"],"additionalProperties":false,"properties":{"index":{"type":"integer","minimum":0,"maximum":2147483646}}},
    "append_current_out": {"type":"object","required":["state","index"],"additionalProperties":false,"properties":{"state":{"const":"QUEUED"},"index":{"type":"integer","minimum":0,"maximum":2147483646}}},
    "submit_analysis_in": {"type":"object","required":["kind","fact_spans"],"additionalProperties":false,"properties":{"kind":{"enum":["FACT","QUESTION","TASK","MIXED"]},"fact_spans":{"type":"array","items":{"$ref":"#/$defs/Span"}}}},
    "submit_analysis_out": {"type":"object","required":["state"],"additionalProperties":false,"properties":{"state":{"const":"RECORDED"}}},
    "submit_notes_in": {"type":"object","required":["notes"],"additionalProperties":false,"properties":{"notes":{"type":"array","items":{"type":"object","required":["text","refs"],"additionalProperties":false,"properties":{"text":{"$ref":"#/$defs/Nonblank"},"refs":{"type":"array","items":{"$ref":"#/$defs/Ref"},"minItems":1,"uniqueItems":true}}}}}},
    "submit_notes_out": {"type":"object","required":["state"],"additionalProperties":false,"properties":{"state":{"const":"RECORDED"}}},
    "submit_pages_in": {"type":"object","required":["pages"],"additionalProperties":false,"properties":{"pages":{"type":"array","items":{"$ref":"#/$defs/Page"}}}},
    "submit_pages_out": {"type":"object","required":["state"],"additionalProperties":false,"properties":{"state":{"const":"DRAFTED"}}}
  }
}
```

</details>
