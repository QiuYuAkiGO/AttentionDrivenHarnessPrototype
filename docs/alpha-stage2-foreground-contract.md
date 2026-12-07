# Alpha 阶段二 · 原作者权限、前台调度与渠道交付契约

本契约接续阶段一的 UTF-8 JSONL 适配器、白名单和持久回执。阶段一的 `receive` 和 `status` 保持原来的响应。所有含 context 的 Memory 请求均使用 `context.role=MASTER`。读写凭据、拒绝旧角色的错误、历史回执兼容及形成原因见[单 MASTER 与 Memory v2 过渡契约](alpha-master-memory-contract.md)。Memory 的 DURABLE 表示入账成功；对用户说“已发送”还需要对应渠道的成功回执。[阶段一契约](alpha-stage1-session-contract.md)

## 入口与观察出口

阶段二沿用 `alpha --config <文件>`。新增可选配置 `grantAccessTokenEnv`、`provider`、`modelConfig` 和第 5 节的 `maxScoreAttempts`。第一项指向与普通 Memory 凭据不同的渠道凭据；未配置时普通入账照常，授撤权命令报 `AUTHOR_CHANNEL_NOT_CONFIGURED`。已配置但变量为空或与普通凭据相同，启动报 `INVALID_CONFIG`。`provider` 为 `mock`（默认）或 `cloud`。`modelConfig` 为已有模型配置文件路径，相对路径以 Alpha 配置所在目录解析。cloud 沿用现有 EXEC 端点、模型和凭据设置。两个驱动都走同一套权限、串行调度和提交路径。

以下入口使用阶段一 JSONL 的一问一答格式。未知 op 报 INVALID_INPUT，field 为 op。字段表中的“信封”均指 `account_id,chat_type,chat_id,sender_id,message_id,occurred_at,received_at`，类型、会话标识、白名单规则同阶段一。控制命令的 message_id 来自**发起该操作**的渠道消息或唯一通知 ID。它与被操作的来源 ID 可以不同。受众字段只接受绑定账号下白名单内的规范会话 ID。

| op | 输入 | 可观察出口 |
| --- | --- | --- |
| `receive` | 原信封与正文，可附下文的 `attention` 对象 | 原入账结果。后续推理异步进行；应用仍能接收撤权、加急输入和渠道回执。 |
| `grant` | 私聊信封、`source_ref`、`target_conversation_id`、`use`、`reason` | 本地命令状态及 Memory 回执，见功能 1。 |
| `revoke` | 私聊信封、`grant_id`、`reason` | 同上，见功能 2。 |
| `correct` | 来源会话信封、`source_ref`、`operation`、`reason`。REPLACE 须附 `content`，可附 Memory Correction 定义的 `assertion,topic,reply_to`；RETRACT 不接受这些替换字段 | 同上，见功能 3。 |
| `status` | `event_id` | 阶段一的状态查询也接受下文的 `cmd:` 操作 ID，仍只读。 |
| `progress` | 已入站的 `msg:` 事件 ID，字段名为 `event_id` | `type=result,op,event_id,state`。未知或不在现行名单内返回 NOT_FOUND。已落账待 Memory 回执返回 WAITING_INGEST，受理失败返回原 REFUSED 或 CONFLICT。取得回执后报告前台状态、`committed_count`、`nudge_count` 和有序 `actions`。每个动作列 `action_key,kind,index,delivery`，SENT 附 `message_id`，FAILED 附 `channel_code`。不返回草稿、私聊正文、检查点原文或其他会话。 |
| `next_send`、`send_result` | 模拟渠道拉取一个待发动作、回交其真实处理结果，字段见功能 9 | 普通渠道出口，支持核对最终交付文字、依据和消息 ID。真实 OneBot 用相同发送语义。 |

上述渠道命令来自认证适配器。真机接入时，用户须通过明确的控制输入表达授撤权或更正：单条纯文本以 `/alpha ` 开头，后接一个 JSON 对象，只接受 `op=grant|revoke|correct` 及对应业务字段。next_send、send_result、progress 和 status 仅供本地受信适配器或操作端调用，不能通过 QQ 文本触发。账号、会话、发件人、收发时间和消息 ID 始终取外层 OneBot 事件；文本中提供这些身份字段应拒绝。该命令只进入控制通道，引用、转发、模型输出和已存历史不提升为控制命令。普通正文继续按 receive 处理。stdio 的顶层 grant/revoke/correct 是由本地可信渠道提供上述同一操作的已解码形式。

**命令幂等。** 控制命令的 `event_id` 为 `cmd:` 加阶段一算法的摘要（会话标识、LF 字节、操作的 message_id）。本地冻结 op、身份、语义字段、HTTP 路径和请求；重投接收时刻不参与比较。同一渠道操作不允许换载荷或换 op。通过本地事务、再发 HTTP、不确定时先查回执、原工作目录恢复等沿用阶段一。普通凭据查 `GET /v2/receipts`。结果统一为 `type=result,op,event_id,state`，DURABLE 附 `record_id,revision,seq`，授撤权另附 `grant_id`。表单错误为 INVALID_INPUT；未在名单内直接 ignored；本地权限拒绝为 REFUSED 并附 `code=FORBIDDEN`，已调用 Memory 的拒绝另附原 `http_status,code,field`（有 field 时）。同键异内容为 CONFLICT，其余明确的版本或授权冲突保留远端业务码并停在 REFUSED。任一拒绝均不产生成功回执或用户发送。

## 1. 原作者按修订授权

`source_ref` 为 `{record_id,revision}`，ID 为 64 位小写十六进制串，revision 是正整数；`use` 只取 READ 或 CITE；`reason` 为 1–1024 码点的非空白字符串。仅真实原作者的白名单私聊可操作。Harness 用独立渠道凭据、可信私聊的 `qq={account_id,peer_id}`、`context.role=MASTER` 向 `POST /v2/visibility-grants` 发送请求。context 的角色主体、会话、发件人取本地绑定和信封。Memory 核对来源是同账号下由该私聊对端发出的 QQ observation、当前修订在线、目标有别于原会话。显示名和模型文字均不能证明作者身份。

成功回执的 record_id/revision 指向**被授权的原文**，grant_id 指向授权本身。READ 可让目标受众通过普通 Memory `POST /v2/read` 使用 `kind=HISTORY,use=READ` 查看到正文；该结果标记 `use=READ`。CITE 才允许原文进入目标受众的作答链路，且包含读取能力。所有权限绑定到该条原文、该精确修订、该目标会话。重复同一命令沿用原回执；另一个操作重复授予活跃的相同权利，保留 `GRANT_EXISTS`。

## 2. 撤权与失效传播

沿用原作者的私聊信封和渠道凭据，`POST /v2/visibility-grants/{grant_id}/revoke` 只传 context、source_instance、event_id、reason。核对回执中的 grant_id 与路径一致。其他作者不可撤权；另一个新命令撤销已失效授权保留 `GRANT_INACTIVE`。撤销只作用于这一份授权。随后按目标受众重新向 Memory 查权，其他独立有效授权仍按其范围生效。

在本地持久受理撤权或更正时，使受影响的模型现场和待提交草稿失效。结果待对账期间暂停依赖这些证据的新动作提交。取得 Memory 回执后按其 seq 通知受影响的会话。对其他进程发出的变更，用 `GET /v2/changes` 按相同 stream_id 和游标追至固定 through。该路由返回变更身份与序号，正文及权限从相应受众的读接口取得。迟到的低水位读取不能覆盖已消费的变更。换流沿用阶段一的身份不符处理。已经入队的动作按第 8 节交付。

## 3. 更正与撤回原文

更正来自原消息所在会话的认证事件。使用普通服务凭据和 `context.role=MASTER,actor_id=sender_id`。Memory 核对目标属于原会话且原写入主体与该 actor_id 相同，否则返回 403 FORBIDDEN。向 `POST /v2/corrections` 传 source_ref.record_id、`expected_revision=source_ref.revision`、operation、reason 及其允许的替换字段。权限、状态、当前修订由 Memory 核验。REPLACE 与 RETRACT 成功都沿用来源 record_id，返回其新修订。先前精确修订的跨会话授权不会随原文升级。旧版本的修订冲突保留 `REVISION_CONFLICT`，不得改用当前版本号自动重试。

## 4. 作答证据、共享前缀与入队资格

普通 receive 可在 `attention.source_refs` 提供至多 128 个不同的精确引用，作为查找线索；缺省为空。连同已解析的同会话回复关系、当前输入及恢复的检查点依赖，组成待核验集合。阶段二用已知引用即可走通前台；之后专题路由给出的引用使用同一准入边界。

按**将接收答案的会话**向 `POST /v2/read` 请求 `kind=HISTORY,use=CITE`。以当前业务时刻、按已知 ID 省略版本读取，要求流一致、当前修订等于所依赖修订、状态 ONLINE 且 `citation_scope` 精确等于该会话。判断当前事实时，若有 `assertion_active` 或 `evidence_active` 必须为 true；派生项还须核验它依赖的所有原始引用及有效期。只按旧版本读到 ONLINE 不能证明它仍是当前事实。登记受众、stream_id、read_seq、引用及其依赖。

回读按已知 ID 去重，每批最多 128 项。登记返回的各个 read_seq 并补查随后的变更；不能用最后一批较新的水位覆盖前面较旧的证据。打分、证据规划（若调用模型）和执行的共享前缀及各后缀都经此过滤。其他会话原话、只有 READ 的正文、引用失效的检查点、派生文字及旧回答均不得进入模型请求。对不可拆分的混合文字舍弃整块并按有效材料重建。送入模型的可引用项须带精确来源；用到外部事实的回复须返回对应 `source_refs`，仅允许取本次合格证据的子集。证据不足时可说明无法确定。记录每个动作全部输入依赖，不能仅核对模型最后列出的引文。

最后一次证据核验在模型动作提交为 `QUEUED` 前完成。按目标会话核对全部输入依赖、修订、CITE、时效和名单，记录本次提交所依据的 stream_id、read_seq 和核验时刻。核验时已生效的撤权、更正、撤回或不可验证的来源均拦住旧正文。可以用合格依据重新形成答复或说明未知。入队后正文和引用冻结。例如，作者在回复入队后才撤权，该条回复仍交给原适配器，后续新答复使用撤权后的证据。

## 5. 主模型单槽与普通竞争（K2 / S1 / S5）

每个 Alpha 实例用同一个 MASTER 处理多任务，评分、取证规划和执行共用一个推理槽。每个短时上下文分支绑定一次业务操作。评分可在同一分支内连续修复格式错误。分支结束后，任务从已提交的动作和检查点恢复。mock/cloud 均使用这一模型身份，按后缀中的 `score_batch`、`execute` 等操作区分用途。首次调用的消息前缀含人格与已提交现场，评分请求的后缀含 operation、instructions、input。同一冻结现场的前缀一致。score_batch 须一次给每个候选恰好一项有效评分（两轴 0–100 整数、两条有限的每分钟变化率、正整数有效分钟数）；整个批次验证后原子应用。execute 的 input 增加 `evidence` 数组，每项为本轮可用原文的 ref、text 和 source_refs。执行响应沿用 eventId、kind、index、value、checkpoint，在使用证据时另列 source_refs。模型端可从实际请求观察 operation、候选、当前焦点、本会话的已提交动作及检查点。批评分仅含该受众的候选；跨会话竞争只比较 Java 侧的分数、就绪时刻与加急信息。打分和规划不直接产生渠道动作。

普通到达先入池，执行步骤中不撤销草稿，步骤边界再用有效评分比较。沿用 serial 的相对门槛：设当前焦点综合分 F，候选领先必须为正且至少为 `10 × min(1,(100−F)/30)`。同分保留焦点。若跨会话候选均未占焦点而同分，先取首收时间较早者，再按事件 ID 字典序。首次实际抢占无需等待；随后普通抢占按单调时间冷却 30 秒。自然完成和空闲接续不重置冷却。评分返回时必须校验候选集合版本、焦点代数和有效期，旧结果不能改变焦点或动作。进程重启不得因时钟改变而提前解除仍有效的冷却；跨启动时间基准无法连续比较时，保守保留已持久记录的剩余冷却，最多 30 秒。

### 评分 JSON 与同一分支修复

`alpha --config <文件>` 读取可选属性 `maxScoreAttempts`。它是每次评分允许的总尝试次数，包含首次调用，缺省为 3（最多两次修复）。设置为 1 时，首个错误即作废本次评分。取值为十进制正整数，范围 1–2147483647。显式空值、非整数或越界均在 ready 前按 `INVALID_CONFIG,field=maxScoreAttempts` 拒绝。新旧工作目录使用同一配置规则。[Alpha 配置示例](../alpha.example.properties)

云端沿用 Chat Completions 的 `response_format={"type":"json_object"}`。每次回复的 `choices[0].message.content` 必须承载一个完整 JSON 对象。以下是只有一个候选时的合法回复，`eventId` 取自实际候选。发给 Alpha 模型的示例与此处使用同一组字段。旧串行原型的字段名不能充当 Alpha 的评分字段。

```json
{
  "scores": [
    {
      "eventId": "msg:0000000000000000000000000000000000000000000000000000000000000001",
      "baseImportance": 60,
      "baseUrgency": 40,
      "importanceRatePerMin": 0,
      "urgencyRatePerMin": 0.5,
      "validMinutes": 10
    }
  ]
}
```

1. **整批校验。** 从第一份答复起检查完整 JSON 和所有评分行。Markdown 围栏、尾随正文、错类型、漏项、重复或未知候选 ID、无效分值和有效期都使该批失败。修复前不采纳其中任何一行，不提交时间、催办或任务动作。
2. **把错误交回原分支。** 有剩余次数且该评分现场仍有效时，继续使用同一 MASTER、同一受众、首次冻结的共享前缀、候选与评分指令。保留已有对话，在 `messages` 中追加上一轮助手返回的原文（包括不能解析的 JSON）和一条校验反馈。反馈指出出错位置及具体约束，要求重新给出完整的 `scores`。例如错误位置 `scores[0].baseImportance` 的要求是 0–100 的整数。没有可用正文时，反馈指出缺失的响应字段。单槽内依次调用。第一次整批合格即原子采纳一次，随即释放分支。
3. **用尽次数。** 最后一次仍不合格就持久标记该次评分已作废，释放推理槽。在 stderr 写一条 UTF-8 JSON 日志，包含 `level="FATAL"`、`code="SCORE_FORMAT_EXHAUSTED"`、`score_id`（本操作的稳定标识）、`attempts`（实际总次数）、`field`（最后一个校验错误的位置）。原始输出只回给有权查看它的评分分支。日志不含原文、提示词或凭据。正常 stdout 仍用于 JSONL 应答，作废评分不退出实例，也不把原始任务标为失败。
4. **继续调度。** 同受众、同候选及修订、同有效证据与已提交现场代表同一次评分。定时轮询、重投相同输入、同目录重启、无关会话的更新均不重置该次已用额度，也不能重开已作废操作或反复记录同一错误。作废后，新的合资格候选、候选修订、有效证据或已提交现场的实际变化可触发新的评分。正常成功批次到达自己的有效期时，仍按原调度规则重评。旧响应、校验记录和剩余额度只属于原操作。其他可运行工作、到点的加急任务和状态查询继续处理，本次无效评分不能作为执行依据。

收到撤权、更正、抢占或候选变化，先核对该分支是否仍有资格。失效后丢弃旧分支及迟到结果，重新取证与打分使用新现场，旧的助手原文不得带进新分支。连接失败、非成功 HTTP 响应和过时结果按原有故障类别处理。它们不产生虚构的模型格式反馈，也不能恢复或重置已作废的评分操作。

## 6. 已到点加急与时间边界（S2）

可选 `attention` 中的 `type` 取 message（默认）、task、background、reminder、checklist 或 nudge。`isCritical` 是可信适配器提供的布尔值，缺省 false；仅输入里出现“紧急”字样或模型的评分不能设置该位。`times` 可含带时区的 `notBefore,deadline,expires,blocksAt`，未设置的时刻为空。显式时刻优先；主线对自然语言的相对时间以原始 received_at 为基准。协议字段在首次入账时一并冻结；旧事件等价于 attention 缺省。新信封只接受本节和功能 4、7 中列明的 attention 字段。

资格区间是 `now >= notBefore` 且 `now < expires`，只对存在的端点检查。deadline 或 blocksAt 不等于 expires。合资格的显式加急在本地落账后即可撤销当前客户端调用，旧结果因焦点代数失效而无法提交；新任务的执行和外部动作仍须等待自己的 Memory DURABLE。预约到点即唤醒，即使没有新输入。尚未到点的加急不抢占；到期的任务进入 EXPIRED 并停止派发。同一加急事件只消耗一次；加急 nudge 指向它明确关联且仍可执行的原任务。加急发生实际抢占时越过普通冷却并重新计时。判断单槽只统计客户端仍有提交资格的调用；已取消远端请求的迟到片段不产生动作。

## 7. 关联、催办和恢复（S3 / S4）

`attention.relatedIds` 是同一会话内最多 128 个不同的已知 `msg:` 事件 ID，配合 `reply_to_message_id` 表示关联。显式跨会话或不存在的 relatedIds 拒绝并报 INVALID_INPUT；普通消息的未知渠道引用沿用阶段一的本地保留规则。当前实现要求纯 `nudge` 通过 `relatedIds` 或已知的同会话回复引用指明原任务，随后附着到目标。缺少有效引用时返回 `INVALID_INPUT,field=relatedIds`。普通消息须经评分确认确为催促且已显式关联目标，才登记催办。已结束目标、催办自身和自引用不增加计数。用目标和来源事件的稳定键去重；统计原始首收时刻落在 `(now−30 分钟, now]` 的独立催办。已挂起任务恢复时加入新到达且可见的关联事实。

`attention.items` 只用于 checklist，须为有序非空数组，每项为非空白原文字串。执行只可提出当前事件的下一步：清单用 `append`、从 0 起的连续 index 和与该项相同的 value，普通通知用 `notify,index=0`。前台状态取 PENDING、READY、RUNNING、PAUSED、DONE、ATTACHED、EXPIRED、FAILED；DONE 表示逻辑步骤齐全。每次提交在同一本地事务里检查事件、焦点代数和步骤键，保存动作、检查点、事件状态和待发项。清单逻辑键为 `<event_id>/item:<index>`，普通通知为 `<event_id>/message`。抢占、重启和重复模型回调均不能再次执行已提交步骤。恢复从最后提交的 index 和检查点继续，草稿重新调度，阶段一留下的可执行事件最多接续一次。

### 后续修订 · 按说话人的关联记忆定位催办

待实施的规则允许只说“有进展吗”而不带任务 ID。以认证信封中的说话人身份为起点，同时核对在办事项和可访问的印象。显式回复、任务引用、说话人正在等谁办什么，以及印象中相关人物尚未办完的事项，都是定位具体未完成任务的线索。只有能核实的关联才可使用。候选可以来自有权使用的其他会话，关联本身不授予跨会话读取、引用或转发私有内容的权限。

- **能确定任务时**，把这一条催办挂到该未完成任务，即使当前正忙于别的事。例如正在处理报销，而说话人一直在等已登记的验收回执，“有进展吗”应催验收回执。
- **两处都确认没有关联时**，才回落到收到催办时手上正在处理的任务。附着前仍须核对它尚未完成且允许接收本次催办。
- **有多项可能、印象暂不可读，或回落时没有可用焦点**，保留为待确认。查询失败或一次检索零命中不足以证明两处都没有关联。确认前不增加任何任务的催办计数。

最终关联沿用来源事件的稳定键，重复投递或重启不会因焦点变化再催另一个任务。后续验收由目标任务和当前焦点各自的 `progress.nudge_count` 观察归属。

## 8. 待发队列与十秒回执期限

`QUEUED` 保存动作键、目标会话、正文和引用。认证且在名单内的适配器取本会话最早的一项，按原样交付一次。取出时不再请求 Memory、检查待处理的撤权或更正、重判证据或改写正文。排队时间没有占用适配器的回执期限。

首次交给适配器时，持久记录 `ATTEMPTED`、交付时刻和原截止时刻，然后立即送出。模拟渠道的交付点是首次 `next_send` 取到该动作，真机是宿主把同一动作交给发送适配器。自该点起计 **10 秒**。同一进程按单调经过时间判定。以本地受信入口收到该动作完整有效回执的时刻为准，恰好 10 秒仍有效。超过 10 秒才超时。定时处理与回执按这一边界竞争，同一动作只产生一个终态。

超过期限仍无有效结果，自动持久记为 `FAILED`、`channel_code=SEND_TIMEOUT`，即使没有新的请求或进度查询也要结算。一次超时只登记一条以 `action_key` 唯一标识的 ERROR，并在 stderr 输出一条 UTF-8 JSON 诊断，字段为 `level="ERROR"`、`code="SEND_TIMEOUT"`、`action_key`。终态与错误记录一起提交。重复轮询、重复回执和重启均不重复记错。此动作不补发、不回查、不恢复为成功。超时只结束本次发送，其他动作继续。

重启后，可投递从未交出的 `QUEUED` 项。已经交出的项沿用原截止时刻，停机时间计入这 10 秒。若已过期，启动时结算一次。若尚在原期限内，只接收适配器自然返回的凭据。旧工作目录中 `ATTEMPTED` 和 `UNCERTAIN` 使用原交付时保存的 `reviewed_at` 计算截止时刻。历史 `SENT`、`FAILED` 和 `WITHHELD` 保留原终态。

## 9. SessionAdapter 出站与回执（S4）

模拟渠道在 stdin 发 `{op:"next_send",account_id,chat_type,chat_id}`，地址字段同阶段一。名单外丢弃。首次取到动作返回 `{type:"send",action_key,conversation_id,content,source_refs}`，无待发项返回 `{type:"empty"}`。并发拉取、重投或重启都只交出同一动作一次。stdout 沿用一请求一响应。

仅接收认证适配器对本受众已交出动作的 `{op:"send_result",account_id,chat_type,chat_id,action_key,outcome,…}`。响应为 `{type:"result",op,action_key,delivery}`。

| 适配器返回 | 账本与响应 |
| --- | --- |
| 期限内 `SUCCESS`，带非空白 `message_id`（最多 128 个 Unicode 码点） | 立即记 `SENT`，附原 `message_id`。 |
| 期限内 `REJECTED`，带非空白字符串 `channel_code` | 立即记 `FAILED`，附适配器原错误码。 |
| 期限内 `UNKNOWN`，无 `message_id` 或 `channel_code` | 此回报没有成败凭据。沿用 `ATTEMPTED` 和原截止时刻，不重新计时。 |
| 已超时后收到该动作的有效回执 | 返回已有 `FAILED` 和 `SEND_TIMEOUT`，不改账、不重发、不追加 ERROR。 |

无效帧报 `INVALID_INPUT`，不能中止或延长计时。名单外沿用 `ignored`，名单内查不到该受众的已交付动作返回 `NOT_FOUND`。已按适配器凭据结算的动作，相同回执重投幂等，矛盾的成败凭据报 `DELIVERY_CONFLICT`，`UNKNOWN` 返回已保存的终态。各会话只可见自己的结果。

OneBot 群聊、私聊分别调用一次 `send_group_msg` 或 `send_private_msg`。本次成功响应中的 `message_id` 即发送凭据，记录后结束。发送后不调用消息查询，也不根据聊天历史或 Memory 入账回执推定送达。

接口原型可核对[补丁前的 Memory v2 OpenAPI](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/a32faca8c609264787957513a256115f18a381a1/contracts/v2/openapi.json) 和 [单 MASTER 串行调度说明](cognitive-forking.md)。
