# Windows 0x1CC 与应用等待审计

审计基线为 AttentionDrivenHarnessPrototype 的 `a45139a`，复测环境为 Windows、Zulu JDK 21.0.3。使用重新打包的 JAR、进程内测试替身和本机回环服务。未连接真实模型、玩家房间或生产数据库。故障机运行的版本尚未确认。

## 修复后的复核

以下为基线之后的工作区改动和本机结果。后文的审计记录及行号保留修复前的状态。

| 场景 | 修复与验证 |
| --- | --- |
| 模型只返回首字节 | [模型客户端](../src/main/java/dev/attention/AlphaModel.java) 对完整响应计时。[前台调度](../src/main/java/dev/attention/AlphaToolQueue.java) 在接收结果时再次检查截止时间。放行第一次迟到响应时已过去 64.5 秒，适配器仅领到第二次响应，再次领取返回 `empty`。 |
| 宿主暂停读取 stdout | [输出线程](../src/main/java/dev/attention/AlphaOutput.java) 按序写回。暂停后恢复时收齐 192 条响应。持续停读时进程以 `OUTPUT_UNAVAILABLE` 非零退出，同一目录可重新启动。缓冲上限和恢复方式见[会话入口](alpha-stage1-session-contract.md)。 |
| VRlite 桥接不读请求 | [RPC 客户端](../src/main/java/dev/attention/VrliteClient.java) 的写入、刷新与响应共用 2 秒。最终复测时，8 字节和 16 KiB 会话标识两组分别在 2.25 秒和 2.27 秒后超时退出，含 JVM 启动。部分写入时废弃连接，避免重复动作。测试使用本机桥接替身。 |
| Studio 慢客户端 | [串行模式](../src/main/java/dev/attention/Studio.java) 只锁住运行资格校验和状态修改。第一个 POST 保留最后一个字节时，第二个 POST 成功返回 201，补齐首个请求后也返回 201。 |
| 后台整理慢读 | [专题整理](../src/main/java/dev/attention/AlphaDreaming.java) 在账本线程冻结受众和引用，后台读取材料、提交候选和回读。逐页回执和最终切换仍由账本线程完成。第 32 条消息触发的读取尚未放行时，`wiki_status` 在 1.2 秒测试期限内返回。迟到的已抢占任务不能激活。启动阶段对历史暂存代的恢复仍可能等待 Memory。 |
| 密集状态轮询 | [入口队列](../src/main/java/dev/attention/AlphaSession.java) 连续处理 16 条只读查询后允许推进定时任务。实测连续写入 3,000 条进度查询并在途中放行模型响应，查询流结束前已出现 `QUEUED`，最终只领到一条回复。另有单元测试核对排队中的控制命令、输入和发送回执仍优先。 |

回归入口为 `./mvnw.cmd "-DforkCount=4" verify`。新增 [I/O 回归测试](../src/test/java/dev/attention/IoDeadlineTest.java)，沿用 [M6 后台整理测试](../src/test/java/dev/attention/alpha/AlphaMcp6BackgroundAnalysisAndDreamingTest.java) 验证慢读期间的响应。模型模拟服务按[已确认的工具协议](alpha-mcp/01-alpha.md)执行。旧评分、强制引用清单和 JSON Mode 测试已迁移到工具调用纠错、可见证据和交付内容检查。历史账本仍使用真实的 `f23d772` 字节码做升级检查。

### 最终验证

- 2026-12-20 在 Windows 上运行 `./mvnw.cmd "-DforkCount=4" verify`，58 个测试类共 182 项通过，失败、错误和跳过均为 0。确认 58 份测试报告均由本次运行生成。主程序以 JDK 21 执行 `javac --release 21 -Xlint:all -Werror` 也通过。
- 对照用的 `a45139a` 源码快照共 175 项测试，其中 113 项失败。基线包含过期的协议配置、Windows 路径转义、旧模型桩和历史源码导出环境问题。新结果包含按现行契约迁移的断言和新增的 7 项 I/O 测试，不能把差额换算成产品缺陷数量。
- 执行 `./tools/test-vrlite.ps1`，本机 VRlite 服务端和无头 Actor 通过 QUIC 完成回环联调，记录 449 次自身姿态，聊天、抓取和退房均通过。未使用真实玩家房间或 VR 设备，草案桥接未连真实客户端。
- Maven Shade 仍提示依赖包中的清单、模块描述符、LICENSE 和 NOTICE 有重复项。构建、JAR 启动和回环验证成功。保留了原打包规则。

## 截图能证明什么

截图来自另一台机器。微软将 [0x1CC EXRESOURCE_TIMEOUT_LIVEDUMP](https://learn.microsoft.com/zh-cn/windows-hardware/drivers/debugger/bug-check-0x1cc--exresource-timeout-livedump) 定义为 Windows 内核 ERESOURCE 等待超时。严重竞争或死锁均可能触发，事件本身不能确定责任进程。事件 ID 1001 及记录号 36478 也无法标识持锁者。

当前仓库没有发现自带的 Windows 内核驱动实现或直接操作 ERESOURCE 的代码。文件、SQLite、网络和管道调用仍会经过操作系统。本次观察到的 Java 线程等待能解释局部停顿，尚无证据将它们与截图的内核事件关联。未发现可以确认的循环等待。

## 基线已验证的等待路径

### 1. Alpha 模型调用可越过 60 秒上限，优先处理

[模型契约](alpha-mcp/03-model.md)规定单次模型请求最多 60 秒。[AlphaModel.java](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/a45139aa69fdb014214e5bed0933e6c6ab304455/src/main/java/dev/attention/AlphaModel.java#L39) 给请求设置超时后同步接收整个正文。[AlphaToolQueue.java](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/a45139aa69fdb014214e5bed0933e6c6ab304455/src/main/java/dev/attention/AlphaToolQueue.java#L440) 在模型 Future 未完成时直接返回，未独立裁决截止时间。读取工具分支另有计时逻辑。[后台整理](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/a45139aa69fdb014214e5bed0933e6c6ab304455/src/main/java/dev/attention/AlphaToolDream.java#L30) 也复用该调用。

本机模拟模型立即发回响应头与首字节，63 秒后补齐有效工具结果。在第 63 秒，模型请求仍只有一次，控制命令 `next_send` 仍可返回 `empty`。补齐正文后，同一结果进入 `QUEUED` 并可领取。另一次直接调用把预算设为 1 秒，2.878 秒后仍返回 HTTP 200。以上证明本机 JDK 下响应体等待可超过预算。受影响的是模型槽和结果时效，未观察到整个进程死锁。

建议用单调时钟覆盖整个调用与正文接收，参考 [AlphaMemory.java](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/a45139aa69fdb014214e5bed0933e6c6ab304455/src/main/java/dev/attention/AlphaMemory.java#L180) 的异步等待和取消。对超时调用撤销结果提交资格，按现有重试和步骤预算处理。回归应同时检查前台、后台、控制消息可用性及迟到结果被丢弃。

### 2. Alpha 输出管道写满后账本线程停止推进

[AlphaSession.java](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/a45139aa69fdb014214e5bed0933e6c6ab304455/src/main/java/dev/attention/AlphaSession.java#L121) 用 `tryLock()` 保证单写者，在会话期间持有目录锁。[同一线程](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/a45139aa69fdb014214e5bed0933e6c6ab304455/src/main/java/dev/attention/AlphaSession.java#L160) 同步输出回执。测试宿主发送 192 条缺少事件 ID 的状态查询，暂缓消费输出。主线程栈停在 `PrintWriter.println → FileOutputStream.writeBytes`。第二个进程尝试同目录时立即返回 `LOCAL_STORAGE_UNAVAILABLE`。恢复读取后收齐 192 条响应，首进程退出码为 0，再次启动成功。

目录互斥按预期生效。风险是宿主停止读取后，控制消息、对账与定时工作一起停顿。宿主应持续消费 stdout 和 stderr。会话应保留回执顺序、限制积压并处理输出断开和长时间无进展。不能靠删除锁文件或提前释放目录锁恢复。

### 3. VRlite 草案桥接的两秒超时没有覆盖写入

[VrliteClient.java](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/a45139aa69fdb014214e5bed0933e6c6ab304455/src/main/java/dev/attention/VrliteClient.java#L118) 在同步写入和刷新后才开始计时。模拟桥接进程完成握手后暂停读取 5.3 秒。8 字节会话标识的对照组约 2.38 秒超时退出。刻意放大的 16 KiB 会话标识使主线程在第 3 秒仍持有客户端监视器并停在第 123 行的管道写入，最终约 5.66 秒成功返回。耗时含 JVM 启动。

这是大帧与读端停顿组合下的边界测试，未证明正常短消息或实际游戏会触发。该路径仅涉及 `--bridge`，独立的 [Actor 启动流程](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/a45139aa69fdb014214e5bed0933e6c6ab304455/src/main/java/dev/attention/Vrlite.java#L26) 不经过此客户端。建议限制帧大小，为读写共用一个截止时间，并由独立控制路径终止无响应的桥接子进程。写入结果未知时保留原动作 ID，避免重复执行。

### 4. Studio 串行模式在请求读写期间占用全局锁

[Studio.java](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/a45139aa69fdb014214e5bed0933e6c6ab304455/src/main/java/dev/attention/Studio.java#L80) 在 `synchronized (runs)` 内调用 `handle`，覆盖读取正文和写回响应。用两个进程内 HttpExchange 替身分别模拟慢读和正常请求。第二个线程在第 86 行处于 `BLOCKED`，线程管理接口确认锁由第一个线程持有。结束首个模拟读取后，第二个请求返回 201。

影响范围是串行演示台的其他 POST。建议把请求读取与响应写出移到锁外，在锁内重新校验运行资格并原子更新共享状态。保留串行运行约束。

## Gemini Neon XHigh 独立审计与交叉核对

Neon 审阅了当前提交的 Java 主程序、构建配置、联调脚本和部分实验代码，快照共 50 个文件，已逐一核对哈希。它未接触故障机日志或转储。首轮命令超时并返回部分静态审计意见，随后在同一会话提交脱敏的实测摘要，最终复核成功。Neon 将 Alpha 模型超时列为高优先级，指出 Studio 锁竞争及两处管道阻塞均不足以证明内核死锁。本地 Studio 实验只直接验证两个 POST 间的竞争，未测试时钟或其他回调阻塞。

以下两项经源码核对，尚未用负载实验确认影响时长。

- [AlphaDreaming.java](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/a45139aa69fdb014214e5bed0933e6c6ab304455/src/main/java/dev/attention/AlphaDreaming.java#L289) 在会话线程执行调度、材料读取和发布。长原文的 [长度计算](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/a45139aa69fdb014214e5bed0933e6c6ab304455/src/main/java/dev/attention/AlphaDreaming.java#L1192) 与 [全文读取](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/a45139aa69fdb014214e5bed0933e6c6ab304455/src/main/java/dev/attention/AlphaDreaming.java#L1331) 可分别多次同步调用 Memory。每次有两秒上限，连续多次仍可能拖延后续控制帧。优先把网络等待拆为可恢复步骤，保留单写线程上的授权校验和事务提交。
- [AlphaSession.java](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/a45139aa69fdb014214e5bed0933e6c6ab304455/src/main/java/dev/attention/AlphaSession.java#L165) 在输入持续积压时跳过调度，可能推迟 [检索额度确认](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/a45139aa69fdb014214e5bed0933e6c6ab304455/src/main/java/dev/attention/AlphaToolQueue.java#L386)。应度量最久未调度时间，保留撤权和更正优先。已进入队列的帧按接收时间结算，不能仅凭主线程处理慢就断言回执被误判超时。

核对首轮意见时另查了 [Alpha 的 SQLite 初始化脚本](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/a45139aa69fdb014214e5bed0933e6c6ab304455/src/main/resources/sql/alpha-ledger-init.sql#L1)，确认已启用 WAL。没有证据说明 SQLite 发生死锁。模型请求虽然配置超时，第一项实测证明它没有在当前 JDK 上限制完整响应耗时。

## 基线验证边界

共选取 13 项仓库测试。原样运行通过 9 项，包括 6 项 VRlite 与 3 项进程内 MCP 协议测试。另 4 项在启动配置校验阶段退出。两项慢读抢占测试使用本机模拟模型的临时测试密钥后通过。两项旧版握手测试在隔离的测试辅助类副本中补充 `interactionProtocol=alpha-tools/1` 后通过。原测试文件未改动，复测结果不能计作原样全通过。

## 故障机取证

在事件来源机器上核对构建版本、时区和运行入口，保留 WER 事件 XML、对应的 `ResourceTimeout-20261219-2337.dmp` 和同期应用日志。建议由故障机管理员本地使用 WinDbg 检查 `!analyze -v`，按参数 1 查询 [!locks](https://learn.microsoft.com/en-us/windows-hardware/drivers/debuggercmds/-locks---kdext--locks-)，按参数 2 查看检测线程并用 [!thread](https://learn.microsoft.com/en-us/windows-hardware/drivers/debuggercmds/-thread) 核对相关持有者的调用栈。检测线程未必是持有者。结合参数 3 的争用次数与参数 4 的超时秒数，核对具体驱动、I/O 路径和同时段的 JVM 线程栈。若转储缺少相应数据，结论保持未定。转储可能包含敏感内存，无需公开上传。
