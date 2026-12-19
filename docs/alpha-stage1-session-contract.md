# Alpha 阶段一 · 会话接入与 Memory v2 持久回执契约

开发分支 `codex/alpha-stage1-session`，起点 `main@435b1667`。独立 Memory 服务以 `a32faca8` 为补丁起点，使用与 Alpha 配套的 MASTER 版 JAR。本阶段把白名单内的一条渠道原文变成一个可恢复的 Memory 引用。前台调度从已经取得持久回执的事件接手。以下各节分别给出功能点的入口、出口和失败语义。后续多任务共用一个 MASTER，以共享前缀构造短时上下文分支。接口收口、历史技术债及升级验收见[单 MASTER 与 Memory v2 过渡契约](alpha-master-memory-contract.md)。

## 1. Alpha 进程入口

`java -jar target/attention-harness.jar alpha --config <文件>`。配置文件为 UTF-8 Java properties。阶段一支持下列键，除明确给出默认值的键外均须提供。无效、重复或未知参数和配置键在启动时拒绝。现有其他子命令沿用各自的入口。

| 配置键 | 值 |
| --- | --- |
| `dataDirectory` | Harness 自己的目录。相对路径以配置文件所在目录解析。空目录可冷启动，原目录可重启。单目录只允许一个活跃写进程。 |
| `memoryBaseUrl` | 独立 Memory 的回环 HTTP 源站 `http://127.0.0.1:<port>`，端口 1–65535。由客户端追加 `/v2/…`。 |
| `characterId`、`sourceInstance` | 与 Memory 配置一致。角色为 1–128 个 ASCII 字母、数字、下划线或连字符。写入源为 1–128 个 Unicode 码点的非空白字符串。一个写入源归一个持续使用的本地账本。 |
| `accessTokenEnv` | 普通 Memory 服务凭据的环境变量名。进程从环境读取；日志、标准输出及账本均不保存凭据。作者授权专用凭据在阶段二的渠道命令上使用。 |
| `accountId` | 接收事件的机器人 QQ 账号，十进制字符串，匹配 `[1-9][0-9]{4,15}`。 |
| `allowedGroupIds`、`allowedPrivatePeerIds` | 两个独立白名单。每项都是用英文逗号分隔的十进制 ID，不带空格；空值表示该类会话全部关闭。群号为 1–20 位且首位非零，私聊对端同 QQ 账号格式。无通配、无隐含允许。部署值由渠道维护者配置。 |
| `adapter` | 阶段一为 `mock`，省略时也取 `mock`。模拟的是消息渠道，写入仍使用上述真实 Memory HTTP 契约。 |

成功获取本地排他访问、校验配置并通过握手后，stdout 首行输出一个 UTF-8 JSON 对象 `{type:"ready", character_id, stream_id}`，随即开始接收入站行。下文的大括号是字段说明，线上使用标准 JSON 双引号。每一行请求恰有一行响应；诊断写入 stderr。输入 EOF 停止接新事件，结束或持久保留已接收的工作，正常退出码为 0。配置、目录或启动握手失败时无 ready、无事件投递，非零退出。stderr 末行给出 `{type:"fatal",code,field}`，依次使用 `INVALID_CONFIG`、`LOCAL_STORAGE_UNAVAILABLE` 或第 2 节的错误码。field 指出失败字段或环节，不带原文和凭据。

当前版本还要求 `interactionProtocol=alpha-tools/1`，详见[现行工具协议](alpha-mcp/01-alpha.md)。宿主应持续读取 stdout 与 stderr。正常 EOF 按序排空回执。stdout 断开、单次写入或退出排空等待达到 10 秒，或 256 行缓冲队列满且 100 毫秒内仍无空位时，会话以非零状态结束，stderr 报告 `OUTPUT_UNAVAILABLE` 和字段 `stdout`。未收到回执的请求可能已落账。恢复时沿用原事件或动作 ID 对账。

## 2. 健康握手与流身份

入口是用普通服务凭据请求 `GET /v2/health`。就绪条件为 HTTP 200、`status=TEXT_READY`、整数 `api_major=2`、`character_id` 等于配置、合法 UUID `stream_id`、非负整数 `head_seq`，以及 `capabilities` 至少含 `durable_ingest`、`read_refs`、`audience_reads`、`author_grants`。Memory 端以成对的 `grantAccountId`、`grantAccessTokenEnv` 启用作者授权，渠道凭据应与普通凭据分开。健康响应只声明能力；实际写入源和授权请求仍分别由对应路由校验。

首次成功握手在本地保存角色、写入源、机器人账号和流 ID；后续用同一目录启动必须与这四项一致。连不上、认证失败、响应不合约或缺能力报 `MEMORY_NOT_READY`；配置或响应与绑定的身份不符，以及返回的角色与配置不符，报 `MEMORY_IDENTITY_MISMATCH`。运行中与 Memory 失联后，对账恢复先重新握手。身份不一致时同样停止写入并以该错误退出，保留旧目录和待写记录。

## 3. SessionAdapter 入站与白名单

模拟适配器从 stdin 逐行接收 UTF-8 JSON 对象。正式 OneBot 的消息事件由适配器从认证连接取出，映射到同一信封。OneBot 的整数 ID 在这一个边界按十进制转换为字符串；模拟信封直接要求字符串。身份、会话和权限字段只依赖可信信封与绑定配置。

| `op="receive"` 的其余字段 | 约定 |
| --- | --- |
| `account_id`、`chat_type`、`chat_id`、`sender_id` | 账号与发言者为 QQ 账号字符串。`chat_type` 只取 `group` 或 `private`。群聊时 `chat_id` 是群号；私聊时是对端 QQ，入站 `sender_id` 必须等于该对端。 |
| `message_id` | 渠道原消息 ID，1–128 码点的非空白字符串，整段参与身份计算。 |
| `occurred_at`、`received_at` | 分别为渠道发生时间和适配器接收时间，RFC 3339 带时区，可精确到纳秒。首次接收时间作为本地元数据；重投时间不改变原消息。 |
| `content` | 原文，1–32768 个 Unicode 码点，不能全为空白。保持正文原样。 |
| `reply_to_message_id` | 可选，同一会话内被回复的另一条消息 ID，格式同 `message_id`。首次入账时已知其持久引用的，冻结为 Memory 的 `reply_to={record_id,revision}`；未知时只保留本地渠道关联。 |

先核对账号和会话白名单。真实 OneBot 只处理白名单内的用户入站消息，群聊按群号精确匹配，私聊按对端精确匹配；忽略自发回显和无关事件。非本账号、非白名单或自发回显直接丢弃，既不落账、缓存原文、请求 Memory，也不进入模型、调度或发送。模拟适配器对这类输入只返回 `{type:"ignored",code:"OUT_OF_SCOPE"}`，不回显会话或消息。对已经准入的信封，缺字段、类型/枚举不符、私聊发言者不一致、未知字段（包括自行指定的 `context`、`role`）或格式错误返回 `{type:"error",code:"INVALID_INPUT",field}`。无法解析的行以 `field="frame"` 报错。每个失败只影响该行。

## 4. 原文映射与先落账后写入

群会话标识为 `group:onebot:<account_id>:<chat_id>`；私聊为 `c2c:onebot:<account_id>:<chat_id>`。Memory 的 `context.character_id` 取配置的角色主体。每次写入均使用 `context.role=MASTER`，`conversation_id` 和 `session_id` 均取该会话标识，`actor_id=sender_id`。仅私聊附 `qq={account_id,peer_id:chat_id}`。

同一原消息的稳定事件 ID 是 `msg:` 加小写十六进制 SHA-256。哈希输入依次为会话标识的 UTF-8 字节、单个换行字节 `0x0a`、原始 `message_id` 的 UTF-8 字节。标识中已含平台、账号、会话类型及会话 ID；`msg:` 表示原文入账操作。正文和接收时刻不参与造键。

在本地同一 SQLite 事务内保存身份、首收时间、信封语义内容和待写的冻结 HTTP 路径与 JSON 请求。事务提交后才允许 `POST /v2/ingest`。失败则不发 Memory 请求；若本地存储不能可靠记录状态，以 `LOCAL_STORAGE_UNAVAILABLE` 终止并保留可恢复的数据。

写请求沿用固定 v2 的 `Ingest`：`source_instance` 取配置，`event_id` 如上，`kind=observation`，`occurred_at` 取原发生时刻的 UTC 表示，`content` 为原文，`speaker=sender_id`，`source_venue=conversation_id`，`privacy=private`。附 `channel={platform:"qq",type,account_id,sender_id,message_id,conversation_id}`，其中 type 分别为 `qq_group` 或 `qq_private`。只在第 3 节定义的条件下附 `reply_to`。Memory 自己管理其 SQLite，Harness 只通过 HTTP 使用该服务。

## 5. 持久回执与可查询状态

对首次提交发出冻结的 POST。HTTP 200 且响应为 `{status:"DURABLE",record_id,revision,seq}` 才有持久回执。记录 ID 必须是该原文事件对应的 64 位小写十六进制 Memory ID，修订和序号都是正整数。按 v2 的规则，原文 ID 为 `[source_instance,event_id]` 的紧凑 UTF-8 JSON 数组的 SHA-256，使用 v2 的字符串转义。先把回执和本地事件可执行状态一并提交，再向调用者报告 DURABLE。该状态只表示原文已入账。

写出后断连、响应截断、超时、HTTP 5xx 或成功响应缺回执字段，均保留原命令为 PENDING。运行中及重启后自动对账，单次 HTTP 调用设置有限超时，每个键同时至多一笔在途请求。先 `GET /v2/receipts?source_instance=…&event_id=…`（参数分别 URL 编码）。HTTP 200 的有效 DURABLE 可为本账本已发出的同一冻结命令补记原回执；HTTP 200 且正文为 `{"status":"NOT_FOUND"}` 才允许按原路径和原请求重投。查询本身不可达、超时或返回 HTTP 404，都不等于查无回执。待处理项重试带退避，独立事件可继续。远端查询只返回键对应的回执，无法证明请求正文相同。只有本地持有冻结命令、且该键的历史属于同一独占写入源时才可据此补记。对来源历史无法证明的既有键，须由 Memory 按同一路径、同键、同一冻结正文判定重放是否一致，返回 409 时按冲突处理。

调用者从 `receive` 获得一次当前结果；同一进程的 `{op:"status",event_id}` 可随后只读查询本地状态。结果格式为 `{type:"result",op,event_id,state,…}`，正常 op 原样返回。status 的 ID 必须符合 `msg:[0-9a-f]{64}`。查询本身不触发投递或重试。

| state | 响应的其他字段与处理 |
| --- | --- |
| `PENDING` | 已经本地落账但没有确认回执。包括刚刚暂时不可达的请求。无 record_id、revision 或 seq。 |
| `DURABLE` | 附原回执的 `record_id`、`revision`、`seq`。相同事件只产生一个可供后续调度接续的工作项。 |
| `CONFLICT` | 附 `code="EVENT_ID_CONTENT_CONFLICT"`。同键异内容的本地判定、Memory 的同名 HTTP 409 均走此出口。行为见第 6 节。 |
| `REFUSED` | 其他明确的远端业务拒绝，附 `http_status` 和远端 `code`，若有则保留 `field`。冻结命令停止自动投递。 |
| `NOT_FOUND` | 仅用于 status，表示本地没有该事件或其会话已不在当前白名单内。 |

## 6. 重投与同键异内容

先按稳定键找本地首次接受的消息。比较账号、会话、发言者、原消息 ID、发生时刻、正文及可选的原始回复关系。时刻按同一瞬间比较，正文按原字串比较；JSON 对象键顺序和重投的接收时间不参与比较。重投复用第一次冻结的请求，包括当时解析的引用。升级后的历史请求比较与重发仅转换本地旧请求中的调用角色，适用条件见[单 MASTER 与 Memory v2 过渡契约](alpha-master-memory-contract.md)第 4 节。

同键同内容返回当前状态。已有 DURABLE 时沿用原回执，不再次写入 Memory 或重复建立工作项。同键异内容给该次请求返回 CONFLICT，并持久记录碰撞；不覆盖、取消或改写原命令与已有回执。此后 status 仍给原命令的状态，并附 `conflict_seen:true`；没有碰撞时省略该字段。若首次 POST 就被远端以同键异内容拒绝，本地原命令本身停在 CONFLICT。并发重投也由同一稳定键约束。合法编辑和撤回在阶段二用独立操作键及 `expected_revision` 走 `/v2/corrections`。

## 7. 有状态重启与后续交接

再次从同一 CLI、同一工作目录配置启动，先重新握手并核对绑定，才恢复已准入的会话、稳定键、冻结命令、待办和回执。遇到待写项，走第 5 节的查收据流程，包括本地已提交而网络写入尚未发出的窗口。已获回执但本地更新未完成的项由原回执补齐；已完成、被拒绝、发生冲突的项保持原结果。可执行工作项与回执一同落账，恢复不产生第二项。若白名单缩小，原先准入但现在被排除的待办保留在本地，不再向 Memory 或下游派发。恢复不依赖渠道重新发送历史。

阶段二的发送端按动作键把入队时冻结的正文交给目标会话的适配器。成功回执中的 `message_id` 即为发送凭据。交付后超过 10 秒仍无有效回执，动作终止为 FAILED，记一次 ERROR。渠道交付的计时与终态见[阶段二契约](alpha-stage2-foreground-contract.md)。本阶段对 Memory 入账仍按事件键查回执。

基础字段与回执结构见[补丁前的 Memory v2 OpenAPI](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/a32faca8c609264787957513a256115f18a381a1/contracts/v2/openapi.json)。
