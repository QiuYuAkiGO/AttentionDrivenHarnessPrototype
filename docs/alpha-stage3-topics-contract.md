# 阶段三共享契约 · 已发布专题与已知引用

3A 从这里读取，3B 向这里发布。两边使用相同的清单、正文、引用和可见性判据。Memory v2 仍是出处与引用权的权威。3A 检索、已知引用回读和 3B 派生写入均使用普通服务凭据及 `context.role=MASTER`，每次调用都绑定目标受众。详见[单 MASTER 与 Memory v2 过渡契约](alpha-master-memory-contract.md)。本文中的接口是宿主内的业务边界，不新增面向群聊的文件读写命令。

## 1. 受众、代与水位

| 字段 | 含义 |
| --- | --- |
| `audience` | 三元组 `{character_id,stream_id,conversation_id}`。角色与流来自握手，会话取自阶段一的受信信封。读端和写端都检查现行白名单。 |
| `generation_id`、`base_generation_id` | 本代不可复用的 UUID、冻结时已发布的上一代 UUID（首次为 null）。同一代重试复用其标识与全部冻结字节；重新生成任何正文都用新 UUID。 |
| `revision` | 本受众的发布版次，首次为 1，之后为基准版次加 1。Memory 自己的 record revision 是另一个字段。 |
| `fact_watermark` | 已处理到的本受众连续事实变更序号，从 0 起。3B 为每项已确认、会影响文档的变更持久分配递增序号。同一变更在同一受众只登记一次。 |
| `read_seq` | Memory 某次受众读取的实际水位，与 stream_id 成对记录。它可因别的会话、授权、派生写入而增长，不能代替 fact_watermark。 |
| `RecordRef` | `{record_id,revision}`，64 位小写十六进制 ID 与正整数修订号。所有事实依赖精确的原文修订。 |

`current(audience)` 返回 ABSENT（从未发布）、EMPTY（已处理到水位，范围内没有可发布事实）或 PUBLISHED（完整的不可变清单）。读取时固定一代；后续读取不混用两代的文件。EMPTY 是可恢复的发布结果，有代和水位，但没有索引文件，也不向 Memory 发送空 source_refs。生成中的资料不从 current 返回。

阶段三以阶段一的稳定事件键保存首次确认的 `classification`，取 `FACT`、`QUESTION`、`MIXED` 或 `TASK`。纯执行请求归为 TASK，交由阶段二前台执行。TASK 和 QUESTION 完成归类后都可推进已确认的入站前缀，事实变更数与事实水位保持原值。MIXED 的 fact_spans 用原文 Unicode 码点的零基半开区间 [start,end) 标出本条新增陈述；区间非空、有序、互不重叠且落在原文内。引用始终指向整条原文。3A 负责此归类。3B 的登记接口按事件键及变更身份去重，并在同一事务内为受影响受众登记变更；MIXED 在本条问题进入路由前完成登记。

读侧用 `pendingFor(audience,after_watermark,through_watermark)` 取得范围 (after,through] 内已登记的变更元数据，按本受众序号升序分页。每项含序号、来源或失效目标的精确 ref、该修订的原文字数（未知为 null）、受信关联标识；无关联时可以为空。分页固定上界，计入本问的变动与未读余额均可追溯。该接口不返回正文，也不发起 Memory 搜索。3B 持久化此日志，3A 只通过共享接口取得已知引用和判断缺口所需的元数据。

## 2. 专题清单和页面

每代的 UTF-8 `manifest.json` 含 `format_version=1,audience,generation_id,base_generation_id,revision,fact_watermark,files`。files 以页名为键。每项含 `kind`（topic 或 index）、`ref`（Memory 中该页的精确 RecordRef）、`sha256`（本页完整 Markdown 字节的小写 SHA-256）、`codepoints`（正文码点数，含末尾换行）、`source_refs`（提交此页的直接依赖）和 `page`（生成同一正文的结构化内容）。PUBLISHED 必有根目录页 `_index`。键均唯一，缺文件、未识别版本或受众不符均不能作为完整代打开。

专题沿用 Wiki 的五个字段：`name,title,description,facts,links`。name 匹配 `[a-z][a-z0-9-]{0,63}`。title、description、各事实 text 都是单行非空白字符串。facts 为有序非空数组，每项 `{text,refs}`，refs 是支持该陈述的一手记录的 RecordRef，顺序保留、去重。渠道发言通常为 observation；其他一手记录只证明自身所记载的事项，例如工具尝试或渠道回执。每条一手记录的 Memory 投影须为 basis=direct，且 source_refs 只有其自身精确 ref。links 为不重复的同代专题名，允许为空。只有明确列出的 links 具有导航意义。页级 source_refs 为按事实和引用首次出现顺序去重的合集；同一来源在本代不能同时以新旧两个修订支持当前事实。

专题 `<name>.md` 的字节格式以 UTF-8、LF、结尾一个 LF 固定。依次写：三横线、`name: <name>`、`description: <JSON字符串>`、`metadata: {revision: <版次>}`、三横线、空行、`# <title>`、空行。每条事实一行 `- <text> 〔S1, S2〕`，其中 S 编号是本页 source_refs 从 1 开始的序号。若有链接，另写空行和一行 `相关专题　[[name]] · [[name]]`（“专题”后是全角空格）。最后写空行、`## 出处`、空行，每个出处一行 `- S1　<record_id>@<revision>`。description 的 JSON 字符串使用 UTF-8 原字符，用短转义表示引号、反斜线、退格、换页、换行、回车及制表符，其余 U+0000–U+001F 用小写四位十六进制转义。事实里的符号、代码和用户文字都是数据。解析端使用清单结构并校验其重新生成的字节，不从自由文本推导权限或引用。

目录页的 page 为 `{name,entries}`，每项 `{name,description}` 指向本代现存子页，按子页名 ASCII 升序排列；直接 source_refs 按相同顺序取这些子页的 Memory ref。目录正文为 `# 专题索引`、空行，随后每项一行 `- [[<name>]]　<description>`。目录只用于选页。每个候选至多 128 个直接依赖，每页最多 16,384 码点。超限专题先拆分；目录超限按上述排序从头装入可容纳的最长一段，分片命名为 `_index-<层>-<序号>`（从叶侧第 1 层、每层从 1 起）。上层目录指向分片，其描述取该分片覆盖的首末专题名，以 `..` 连接。重复分层直到根可容纳，禁止循环。3B 先写子页，再写引用它的目录。一个目录覆盖的原始证据总数可以超过 128。

同一受众的目录与文件位于 Harness 数据目录下的 `wiki/<scope_key>/<generation_id>/`。scope_key 是对角色、流、规范会话标识以单字节 LF 连接后的 UTF-8 字节求小写 SHA-256。只按清单内合法页名打开 `<name>.md`。目录存在或文件写完本身不构成发布。

## 3. 按已知引用读取

| 接口 | 成功结果 | 失败对调用方的意义 |
| --- | --- | --- |
| `readCurrent(audience,expected_refs,as_of,window)` | 按已知 ID 发送 `POST /v2/read`，`kind=HISTORY,use=CITE,as_of_valid=as_of`，targets **省略 revision**，每批最多 128 个。先检查响应的 stream_id 和各批 read_seq，再按 ID 对齐返回项并核对当前 ref 与 expected_ref 相等、ONLINE、citation_scope 等于目标会话。window 以 Unicode 码点给 start、length，单次 length 为 1–16,384。 | 当前版本变更、不可见、撤回或对当前问题失效均不给旧正文；无权与不存在对读者同样不可用。断连、换流或响应损坏是依赖不可用，不能据此宣称“没有事实”。 |
| `openPage(snapshot,name,as_of)` | 在同一受众和固定代内核对页面 ref 的当前性，按**清单明确的 revision**回读 Memory 副本，要求 ONLINE 且可 CITE。比较本地实际字节、页结构渲染字节、Memory 正文 UTF-8 字节及清单哈希和长度。专题的原文另经 readCurrent 核实；目录验证对当前受众的依赖与权限后才能向模型提供描述。 | 清单没登记的名字不打开；字节不符、跨会话、依赖失效或目录不完整时，不向模型提供受影响正文、标题或描述。可独立复核的其他已发布专题仍然可用。 |

清单的 source_refs 是写入该候选时使用的直接依赖；Memory 读取返回的 source_refs 会展开到原始叶子。目录先按清单核对父子 ref，再按叶子集合核对证据，不能把二者的层次或排序混为一谈。完整页回读必须识别多出的尾部。已知长度小于 16,384 时可多读一个码点；恰在上限时用后一窗口确认到尾。长原文允许按已知 ID 分窗，并记录每窗的修订及水位。判定当前事实时若返回 assertion_active 或 evidence_active，要求为 true，并检查有效期。遇到新变更，用阶段二的变更游标重新核验受影响项；旧批次不能覆盖新水位。最后投递仍走阶段二的受众复核。

## 4. 发布边界和黑盒观察

写端以 `activate(audience,expected_base,verified_manifest)` 提交。只有双份回读通过、事实水位前进、预期基准仍是当前代、相关依据与本次构建仍有效，才在本地 SQLite 同一事务中切换活动指针、更新已消费水位和清除本批待办。文件先完整持久化。读端始终由活动指针取清单，不扫描磁盘选“最新”。进入新读请求时看到旧完整代、新完整代或 EMPTY；读到不同代时从同一快照重取。

本地受信适配器的只读 JSONL 请求 `{op:"wiki_status",account_id,chat_type,chat_id}` 返回 `{type:"result",op,state,generation_id,revision,fact_watermark,pending_count,oldest_pending_ms,worker_state}`。state 取 ABSENT、EMPTY、PUBLISHED；首发前代 ID 为 null、版次和水位为 0。无待办时 oldest_pending_ms 为 null。worker_state 取 IDLE、WAITING、BUILDING、VERIFYING 或 BACKOFF。名单外只返回阶段一的 ignored，不泄露其他受众。状态查询不制造事实，也不尝试触发整理。

3A 实现 openPage 和 readCurrent，问答路由接收 current 返回的不可变快照。3B 提供 current、activate 和 wiki_status，持久化清单并按同一套回读判据完成发布。两线可分别以已冻结快照和独立读取消费方核对各自的出入口。集成验收从正式 receive 到实际生成、选页和交付，无须为填充清单或强行激活新增测试开关。[Wiki 参考格式](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/d2798fee2f0266a381afd366e631770ebab6b0cb/lab/memory-wiki/wiki.py) · [补丁前的 Memory v2 OpenAPI](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/a32faca8c609264787957513a256115f18a381a1/contracts/v2/openapi.json)
