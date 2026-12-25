# Attention Harness · 抢占式注意力调度原型

原型默认串行评分和执行，云模式使用 **DeepSeek-V4.1-Flash**。主模型在已提交的现场上同批评估当前焦点与待办，Java 按重要度、紧急度及其变化率计算优先级。发生一次抢占后，普通事件继续入队，满 **30 秒**后在步骤边界重新择优。事件的布尔字段 `isCritical` 默认为 `false`。已到执行时刻的加急事件会立即撤销当前请求并切换焦点。每次实际抢占重新开始冷却，任务自然完成后的接续可以立即发生。[串行原型方案](docs/cognitive-forking.md)

## 分支、相关仓库与实验产物

- **分支约定**：日常开发在 `develop` 分支进行；到达里程碑节点时，通过 Pull Request 将 `develop` 合入 `main`。
- **相关仓库**：Memory v2 长期记忆服务位于独立仓库 [QiuYuAkiGO/neuralcloud-memory](https://github.com/QiuYuAkiGO/neuralcloud-memory)（构建产物为 `neuralcloud-memory-2.0.0-SNAPSHOT.jar`）。本仓库的主线通过 HTTP 接口使用它，不再在侧分支维护该服务的源码。
- **实验产物（`runs/`）**：`runs/` 已移出 Git 跟踪并保留在 `.gitignore` 中。评测与回放命令默认把结果写入本地 `runs/`；下文提到的历史实验报告、轨迹与冻结 JAR 均指本机 `runs/` 下的归档文件，不随仓库克隆分发。

## 启动本次原型

VRlite 已接入[语言模型工具调用与 ARDY 身体控制原型](docs/vrlite-body.md)。用 `vrlite --body "原地挥右手并点头"` 可生成离线全身回放。指定身体 Actor 后可进房验证头和双手的位姿。[原有无头 Actor 与角色 API 草案联调](docs/vrlite.md)仍可用。独立的 `vrlite` 子命令不改变 Alpha 的默认适配器。

克隆后使用 JDK 21 构建。初次运行可用 `--provider mock` 在本地体验。使用云模型时，复制 [config.example.properties](config.example.properties) 为 `attention.local.properties`，设置 `ATTENTION_KEY_FILE` 指向自己的密钥文件。

```powershell
.\mvnw.cmd verify
java -jar target/attention-harness.jar serve --provider cloud --config attention.local.properties
java -jar target/attention-harness.jar evaluate --suite life --provider cloud --config attention.local.properties --out runs/my-serial-life
```

演示台支持投递普通或加急事件，显示冷却剩余秒数、评分批次与已交付动作。`evaluate --suite life` 用 Antigravity CLI 编写的生活及极端场景逐场运行，每题三轮。使用 `--provider mock` 可以在本地复现调度流程。云模式对评分和执行使用同一个 `ATTENTION_EXEC_*` 端点，DeepSeek 官方 API 的模型 ID 是 `deepseek-flash`。[本地演示台](http://127.0.0.1:8765/) · [模型说明](https://api-docs.deepseek.com/quick_start/pricing/)

六个场景在指定云模型上各跑三轮，最终通过 18/18 场。逐轮结果与抢占记录见本地归档 `runs/serial-flash-20261202/verified/report.md`。

群聊观察台可以逐条回放多位群友的发言，也可以手动输入消息。它记录每次执行看到的原文、开始时间和群内回执。六个群聊场景已在同一份串行原型上完成两轮云端实测。[群聊实测与运行方法](docs/group-chat-lab.md)

TEN Turn Detection 的旁路评估复用同一批群聊样本，现有记录区分了原型的实测行为和 TEN 尚待验证的输出。[TEN 接入评估](docs/ten-turn-detection-assessment.md)

## 旧版可运行基线

Java 21 原型的旧版配置用独立评分模型逐个评价事件，由执行模型处理当前焦点。下文使用 `--profile demo` 或 `--profile production` 复现改版前的实验。

最终云测报告、机器可读结果与同一录制的两种策略对照保留在本地归档：`runs/formal-v3/report.md`、`runs/formal-v3/summary.json` 与 `runs/controlled-final/comparison.json`（持有这些归档文件的机器可直接打开）。团队封存题到齐后，在项目目录运行下面的命令即可把最后 36 场写入同一份报告。题包格式见[封存题说明](docs/team-pack.md)。

2026 年 12 月 1 日的最终冻结版通过公开题和自动盲测全部 72 场，25 次抢占均恢复，重复动作、失焦提交和串任务写入均为零。正式云测的评分快照包含 0–2 条其他候选，焦点与目标单列。初版实验（本地归档 `runs/formal/report.md`）保留了时区换算和过早抢占的反例，第二版实验（本地归档 `runs/formal-v2/report.md`）保留了连接中断的反例。最终版本的确定性对照重播同一条云端轨迹，两种模式均提交 8 个相同的用户动作，中途抢占使会议提醒提前 564 毫秒，废弃 36 个模拟草稿字符。

以下历史命令需要原实验归档中的冻结 JAR 和独立提供的团队题包。

```powershell
java -jar runs/formal-v3/frozen-harness.jar evaluate --provider cloud --config attention.local.properties --suite team --team C:/private/team-pack.json --out runs/formal-v3
```

### 启动基线

另有四道由 Antigravity CLI 编写的压力题和一条固定时间线，覆盖后续消息揭示重要性、多项重要工作同时竞争，以及候选更替时的防抖。可从演示台直接选择，命令行用 `evaluate --suite stress` 跑全部 24 场。[题目、判据与复现命令](docs/stress-scenarios.md)。

在本目录用 PowerShell 运行以下命令。首次构建会下载 Maven 和依赖。

```powershell
.\mvnw.cmd verify
java -jar target/attention-harness.jar serve --profile production
```

打开 [本地演示台](http://127.0.0.1:8765/)，选择「行程清单与会议提醒」并开始运行。演示台显示每步清单、提醒、被撤销的草稿和恢复后的焦点。选择「评分请求正文」可以逐项查看现场快照和实际发送的 JSON。手动场景支持投递事件、指定回复对象、发送多行清单和推进业务时钟。

默认使用可分块输出的本地模拟模型。云模式接受 OpenAI 兼容 Chat Completions 接口。评分与执行可以分别设置完整端点、模型名和密钥来源。这个项目的本机配置引用用户提供的密钥文件。可移植的示例见 `config.example.properties`，环境变量优先于配置文件。DeepSeek 适配默认关闭思考模式，评分使用 `deepseek-flash`，执行使用 `deepseek-v4-pro`。[DeepSeek 模型说明](https://api-docs.deepseek.com/quick_start/pricing/)

```powershell
java -jar target/attention-harness.jar serve --profile production --provider cloud --config attention.local.properties --port 8766
java -jar target/attention-harness.jar replay --profile demo --case desk --mode both --out runs/my-demo
java -jar target/attention-harness.jar replay --profile demo --provider cloud --config attention.local.properties --case desk --mode both --out runs/my-cloud-demo
```

回放写入新的目录。每个变体都有 SQLite 数据库、完整事件轨迹、最终状态和判分明细。检查 `state.json` 中的 `actions` 即可读到用户可见的消息与清单结果。录制回放复用外部投递、评分原文和评分就绪时刻，并按录制的首块与提交耗时重播各步骤的完整动作。每步草稿按四块模拟；用户结果和检查点取自原录制。两种模式的切换、首个有用结果时刻和评分时序是否完全一致保存在 `comparison.json`。

```powershell
java -jar target/attention-harness.jar replay --recording runs/my-demo/INTERRUPT/variant-1/trace.jsonl --mode both --out runs/controlled
```

### 基线的一次评分

每次评分都使用独立 HTTP 请求。模型收到固定标尺及 `ScoreRequest` 的五部分。

- 用户明确的目标和偏好、快照时刻与时区。
- 本次待评事件的完整正文、来源、原始接收时间、对应的本地偏移时间、显式关联和已确认的时间事实。模型提取“十分钟后、提前两分钟”中的数量和单位，由 Java 基于原消息的接收时刻换算。
- 被直接引用事件的原文与时间。给旧任务重评时还包括触发重评的新消息原文。引用只展开一层。
- 当前焦点的摘要、已提交步数、剩余事项和分数。若目标就是焦点，进度合并到目标中，其旧分只供审计。
- 每个其他已到达且未结束的待办恰有一行，包含 ID、标题或最多 80 个 Unicode 码点的正文摘录、状态、时刻、两项基础分、修正后的两项分数和综合分。队列按到达顺序排列，未评分项以空分数表示，已登记但未到点的提醒也在队列中。

执行草稿、未来输入、完整对话、调度阈值和判分答案保存在各自的执行或测评环境中。评分请求保留全部待办。默认由服务端判断上下文容量，设置 `ATTENTION_SCORE_MAX_BYTES` 可模拟较小的请求预算。容量错误连同队列长度和输入字节数进入轨迹。

### 基线调度与提交

生产配置的普通防抖窗口默认为 2 分钟。重复催促可以提高原任务的重要度，相对分差和催促的接收时间决定它何时有资格抢占。[生产参数与云测结果](docs/relative-scheduling.md) · [旗舰店停工逐轮时间线](docs/flagship-replay.html)。

评分模型输出基础重要度、基础紧急度、依据和时间事实。结构化时间优先。截止前十分钟，紧急度线性趋近 100。若 `blocksAt` 明确给出阻塞时刻，重要度在同样窗口内趋近 100。有失效时刻的背景事件按剩余有效期衰减，到期退出。综合分取修正后两项分数的平均，同分保持当前焦点。演示配置保留 500 毫秒普通窗口，高分区使用随剩余分值空间缩放的领先门槛。

新消息和它明确关联的旧任务从同一份更新前现场分别打分。评分版本防止迟到结果覆盖较新的判断。业务时钟推进只重新计算时间偏移。云回放的评分独立运行，两个模式各自看到自己的焦点与队列。

每个完整步骤最多向模拟世界写入一个动作。SQLite 事务同时校验焦点版本、提交稳定动作键、模型检查点和任务状态。恢复时重新从数据库读回已提交动作与检查点。中途抢占撤销提交资格并取消旧 HTTP 请求。轨迹区分客户端取消、新请求派发、首个正文块及首个可见结果。服务器返回的用量保存在完整响应对应的记录里。报告中的废弃量以 Java 字符数计算。业务时钟的显式快进和用于测响应的经过时间分别记录。

评分和流式执行使用独立的 HTTP/1.1 连接池。遇到连接重置、超时、部分服务错误或生成流意外结束时，原请求最多重试一次。重试使用同一份冻结输入，之前收到的草稿进入诊断记录。评分单次时限为 15 秒，执行为 35 秒，第二次失败或不可重试错误进入该场报告。

### 基线冻结与验收

```powershell
java -jar target/attention-harness.jar evaluate --profile demo --provider mock --out runs/local-study
java -jar target/attention-harness.jar evaluate --profile demo --provider cloud --config attention.local.properties --parallel 6 --out runs/my-cloud-study
```

一次完整实验有三个题组，每组 6 题、两种抢占模式、各 3 轮，共 108 场。「用户偏好反转」一题内部包含两份用户目标，两份都通过才算该场通过。公开组和自动组可以先独立完成。自动组的独立题型用冻结时生成的种子构造，答案来自场景事实和动作约束。团队组六题待独立出题后导入。

首次运行保存构建内容哈希、模型配置、调度阈值、生成种子和题目。云验收目录还保存冻结的可执行 JAR。重启同一目录时复用已写完的每场结果，包括失败样例。换版本或换题包需要另开实验目录。

```powershell
java -jar target/attention-harness.jar example --out runs/public-format-example.json
java -jar runs/my-cloud-study/frozen-harness.jar evaluate --provider cloud --config attention.local.properties --suite team --team C:/private/team-pack.json --out runs/my-cloud-study
```

团队题包的结构、投递条件和断言见 [封存题格式](docs/team-pack.md)。`report.md` 为可读报告，`summary.json` 包含每模式的接手延迟、恢复次数、废弃字符数，以及按队列长度汇总的评分输入量和延迟。每组每模式至少 17/18 场通过，专门抢占场景须连续三次取得见证，重复动作、失焦提交、串任务写入均须为零。只有三个题组全部完成的云实验可以得到正式通过结论。
