# Alpha 单 MASTER 与 Memory v2 过渡契约

2026-12-07 冻结。Alpha 调用方从 `codex/alpha-stage2-foreground@f23d772` 修订，Memory 服务端从 `a32faca8` 在 `codex/alpha-memory-master-only` 修订。两个 JAR 配套升级。本契约给出升级目标和可观察的出入口。

## 1. 模型与会话

Alpha 只有一个主模型 `MASTER`。评分、取证规划、执行和 Dreaming 都从目标会话已经核验的人格、目标、证据、动作和检查点构造共享前缀，按本次用途追加后缀。每个短时分支只属于一次业务操作，全实例共用一个推理槽。一次评分可在本分支的次数上限内，带着模型上轮输出和校验错误继续修复。任务切换或重启后从已提交动作与检查点重建现场。Alpha 不创建 Chat Worker 或 Task Worker，也不在分支之间传递其他会话的私有历史。[K2 调度与恢复](alpha-stage2-foreground-contract.md)

## 2. HTTP 输入与返回

Memory v2 的九个 POST 操作都要求 JSON 对象 `context`。其中 `role` 是必填字符串，唯一合法值为精确大写的 `"MASTER"`。在凭据和其余上下文合法时，缺少 role、null、类型错误或其他字符串均返回 HTTP 400、`{"code":"INVALID_INPUT","field":"role"}`。这包括 `ROUTER`、`ORCHESTRATOR`、`CHAT_WORKER`、`TASK_WORKER`、小写和带空白的值。旧值即使附带已有回执的事件键也在 HTTP 入口拒绝。OpenAPI 的 Context 必填字段、单值枚举及各 POST 的 400 响应须与此一致。其他字段仍按各自的校验规则返回错误。

`GET /v2/health`、`GET /v2/receipts`、`GET /v2/changes` 使用普通服务凭据，沿用各自原有的查询参数和响应，无须提供 context。API 主版本仍为 2。部署时按配套的两份构建版本核对升级，健康响应中的主版本无法区分补丁前后的角色约定。

## 3. 各操作的授权边界

Harness 根据认证渠道、绑定的角色主体和目标会话构造 context。本次统一的是 `context.role`。`character_id`、`actor_id`、`session_id`、`conversation_id` 以及私聊的 `qq={account_id,peer_id}` 各自保留原义。Memory 先按路由核验凭据。缺少或不认识凭据返回 401 `UNAUTHORIZED`，合法但用于错误路由的凭据返回 403 `FORBIDDEN`。账本写入继续核对配置的 `source_instance`。

| Memory POST 操作 | 请求须满足的条件与结果 |
| --- | --- |
| `/v2/ingest` | 使用普通服务凭据。Alpha 原文的 `actor_id` 取可信信封的发言者。Memory 仍校验来源渠道与会话的一致性，带 `identity` 的记录限于 `kind=observation` 且须校验身份字段。合法写入取得原格式的 DURABLE 回执。 |
| `/v2/corrections` | 使用普通服务凭据。新更正或撤回须在原会话内，由匹配原记录写入主体的 `actor_id` 提交。跨会话或其他主体返回 403 `FORBIDDEN`。旧编排器的跨主体更正例外退役。仍须命中 `expected_revision` 和在线状态，修订冲突保留 409 `REVISION_CONFLICT`。 |
| `/v2/visibility-grants`、`/v2/visibility-grants/{grant_id}/revoke` | 使用独立渠道凭据。Memory 将配置的机器人账号、可信私聊的 QQ 账号与对端、规范私聊会话逐项核对。授予还须匹配来源 QQ observation 的账号、原发件人和当前在线的精确修订，绑定不同于来源的目标受众及 READ 或 CITE。撤销按路径中的授权 ID 核对原授权的账号、作者与活动状态，从原授权取得目标和修订。原作者不符时返回 403 `FORBIDDEN`。成功回执保留 `grant_id`。 |
| `/v2/read`、`/v2/recall`、`/v2/cards` | 使用普通服务凭据，按目标会话、授权用途和全部来源依赖过滤结果。授予 READ 可读取。把证据提供给模型、将答复提交为 QUEUED 时，按目标受众核验当前修订和 CITE。发送器直接交付已入队的正文。 |
| `/v2/candidates`、`/v2/organize` | 使用普通服务凭据。Dreaming 按当前受众提交 `kind=summary,author=MASTER` 的候选并回读。派生候选仍须有 1–128 个精确、在线且可 CITE 的直接来源。替换印象须为 `kind=impression,author=MASTER`，核对同受众旧印象、预期修订、有效的一手叶子及依赖，保留敏感来源限制。目录整理沿用分页与水位。 |

Alpha 的白名单与真实原作者身份在渠道入口确定。模型输出、引用和消息正文不参与凭据选择，也不能提供或覆盖 context。取得写回执、取得引用权和渠道确认送达仍是独立结果。

## 4. 已持久化请求与回执

**Alpha 读取自己的旧账本。** 旧版已经冻结的请求中，仅将 `context.role` 为 `ROUTER` 或 `ORCHESTRATOR` 的值视作 `MASTER`，用于本地重投比较、恢复和实际发出的请求。原路径、事件键、主体和会话、作者、受众、发生时刻、正文、引用与其余业务字段均按首次冻结值处理。继续遵循原有的配置和身份握手、白名单与分路凭据。待写项先按既有规则对账，需重投时发出同键的 MASTER 请求。已经 DURABLE 的记录沿用原回执及工作项。正常渠道输入和新 HTTP 请求不走历史转换。

**Memory 核对自己的旧回执。** 已通过当前凭据、context 和写入源校验的 MASTER 写请求，以 `(source_instance,event_id)` 查找原回执。仅在比较已持久化的旧命令时，将旧命令的上述两个角色值视作 MASTER，再匹配原操作路径（包括撤销的授权 ID）和完整 JSON 语义，对象字段顺序无关。相同时返回原 `record_id,revision,seq` 及原有的 `grant_id`，不新增记录、修订、变更序号或授权。同键换操作或改业务载荷返回 HTTP 409 `EVENT_ID_CONTENT_CONFLICT`，原回执继续可查。历史回执证明原操作已提交。新命令按第 3 节校验。

升级验证可由旧版进程经正常入口留下账本和回执，再由配套的新进程打开原数据目录。结果从 Alpha JSONL、实际出站 HTTP 和 Memory 回执、变更水位观察。

## 5. 留给 Memory 重构的技术债

旧 NeuralCloud 用 Master–Worker–Router 分配对话、任务、入站与编排，Memory v2 在 2026-11-22 将五种职责固化到调用角色枚举。Alpha 把多任务并入同一个 MASTER 后，所有模型与服务操作都使用同一角色值，服务端须逐项校验该操作的权限。过渡期由路由凭据、绑定主体、原作者、目标受众、记录类型、来源及修订共同约束每次操作。后续 Memory 重构需重新设计调用身份与操作权限的关系，并以这些授权约束、既有客户端和持久回执的迁移行为为依据。[旧版架构与角色表](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/a32faca8c609264787957513a256115f18a381a1/docs/proposals/neuralcloud-memory-v2-architecture-and-data-contracts.md#L46)
