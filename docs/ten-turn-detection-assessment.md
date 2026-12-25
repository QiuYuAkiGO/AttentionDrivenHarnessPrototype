# TEN Turn Detection 接入评估

评估日期为 2026 年 12 月 2 日。技术上可以在群消息进入调度池前调用 TEN，为“这位群友可能还要继续说”提供一个信号。当前建议先离线旁路评估。是否生成任务，还取决于谁在对谁说话、引用的是哪件事，以及足够的要求有没有到齐。

## 两种判断在现有记录中的差异

Antigravity CLI 编写的六份剧本共有 26 条群消息，分属七段标注经历。五条是可以交付成品的末条，十三条属于仍会继续补充的请求，三条是群友闲聊，五条属于直到记录结束仍在等待的预算事项。相同脚本跑两轮时，DeepSeek 的回复和时机可以不同。这 26 条原文各计一次。剧本作者记录（本地归档 `runs/group-chat-20261202/authoring/provenance.json`） · 本次统计（本地归档 `runs/ten-turn-20261202/prepared/summary.json`）

- **读书会改期。** 首句“小助手帮我写一段周六读书会通知”单独看就足以构成一个请求。群友随后分四条确定地点、修订时间并要求带水杯。两轮原型都在末条到达前回复。这是语句已经通顺、任务要求仍会变化的例子，TEN 对首句的实际分类尚待实测。读书会第一轮原始日志（本地归档 `runs/group-chat-20261202/cloud/book-club-notice-override/variant-1/round-1/trace.jsonl`）
- **聚餐长停顿。** 群友明说“先别急着整理”，中间另一位群友询问停车，40 秒后才到最终时间、地点和停车规则。这里有明确的等待信号，且等待只针对这份通知。六份剧本里共有四个超过 5 秒的相邻消息间隔，分别为 8.3、8.8、12、40 秒。群聊时间统计（本地归档 `runs/ten-turn-20261202/prepared/summary.json`）
- **徒步清单引用。** 两轮处理催交消息 hk-7 时，群内七条消息均已到达。执行请求只带了 hk-7 的正文及两条历史回执，被引用的 hk-6 只有 ID，而标题和外套要求就在 hk-6 正文里。TEN 的三态输出无法把这段原文添回执行请求。同一剧本中的看球闲聊也说明，群友说完一句话时，助理可能应继续旁听。第一轮逐条日志（本地归档 `runs/group-chat-20261202/cloud/hiking-checklist-with-chitchat/variant-1/round-1/trace.jsonl`） · [执行输入构造](../src/main/java/dev/attention/Engine.java)

既有云端对照是八次多条消息交付均提前开工并产生了回执，两次单条完整请求均一次给齐内容。这些数字属于 DeepSeek 原型。逐场对照报告（本地归档 `runs/group-chat-20261202/review/report.md`）

## 模型和语音示例各提供什么

TEN 使用 Qwen2.5-7B 系列权重，支持中文文本。官方定义的三态为 <code>finished</code>（表达完一个想法并期待回应）、<code>unfinished</code>（话还没说完）和 <code>wait</code>（明确要求助理暂停说话）。官方中文单句测试分别报告 98.90%、92.74%、92% 的分类准确率。官方测试集把每段输入单列在对应类别文件中，衡量群聊提前开工需要另用有时间、引用和发言人的记录。[官方模型卡](https://huggingface.co/TEN-framework/TEN_Turn_Detection) · [官方测试集](https://github.com/TEN-framework/ten-turn-detection/tree/b808d8a2eccc0e771965f31b74a04f136f55113f/TEN-Turn-TestSet)

官方语音示例已经提供 Chat Completions 调用方式。其回合管理代码还有两项独立行为。判为 <code>unfinished</code> 时，默认启动 5,000 毫秒的强制结束计时器。判为 <code>wait</code> 时，清空这轮的转写缓存并结束处理。群聊若照搬这一整套行为，在显式等待后可能丢掉上下文，也可能在长停顿中提前放行。这是根据代码和剧本间隔推导的风险，尚未观察到 TEN 在这些具体消息上输出哪一类。[语音示例配置](https://github.com/TEN-framework/ten-framework/blob/7e7de919def42564a116ffc075a341acefd45e1c/ai_agents/agents/ten_packages/extension/ten_turn_detection/config.py) · [回合处理](https://github.com/TEN-framework/ten-framework/blob/7e7de919def42564a116ffc075a341acefd45e1c/ai_agents/agents/ten_packages/extension/ten_turn_detection/extension.py) · [模型客户端](https://github.com/TEN-framework/ten-framework/blob/7e7de919def42564a116ffc075a341acefd45e1c/ai_agents/agents/ten_packages/extension/ten_turn_detection/turn_detector.py)

## 原型中的接入位置

1. 旁路阶段从既有回放读取消息。第一次只给单条原文，第二种输入只对有显式引用的消息补上此前已到达的引用链。输入使用原始中文和标点，逐次串行发送，原型继续按现有逻辑处理消息。每个输出都可以与该段的末条、首次开工和实际回执对应。
2. 如果旁路有收益，候选接入位置是“记录原始消息”与“创建可执行任务”之间。当前 <code>Engine.arrive</code> 立即创建任务并触发调度。未来若将两步分开，桌面演示和剧本回放要走同一入口。等待状态须与群、发言人及相关事项关联，原文和引用仍保留。<code>finished</code> 只提供可以进一步判断就绪的时机。[事件入口](../src/main/java/dev/attention/Engine.java) · [群聊回放](../lab/group-chat/GroupChatProbe.java)
3. DeepSeek-V4.1-Flash 继续负责注意力评分和实际回复。TEN 是额外模型。如果实验要求只有一个模型，TEN 只能作为离线对照。如果要求是同时只允许一个推理请求，在线接入要把 TEN 也排进同一个串行调用通道，并单测首条正常回复的新增延迟。现有 30 秒限制从实际抢占后开始计时，<code>isCritical</code> 仍由事件入口决定，已到执行时刻的加急事件应保留立即切换通路。[串行运行规格](cognitive-forking.md)

## 实测状态和部署条件

官方参考脚本的一次分类生成一个 token，检测到 CUDA 时用 BF16，CPU 回退使用 FP32。官方权重约 15.2 GB，76.16 亿参数若按 FP32 装载，仅权重就约 28.4 GiB。当前开发机为 Windows ARM64，物理内存约 15.6 GiB，使用 Adreno GPU。官方 Hugging Face Space 在本次检查时为构建失败，该权重的 Hub 推理服务映射为空。本次已有 33 份可投递输入，其中 26 份为单条原文，7 份为显式引用链。尚未取得 TEN 的真实输出、提前放行率和推理延迟。[参考推理代码](https://github.com/TEN-framework/ten-turn-detection/blob/b808d8a2eccc0e771965f31b74a04f136f55113f/inference.py) · [官方权重](https://huggingface.co/TEN-framework/TEN_Turn_Detection/tree/main) · [官方演示状态](https://huggingface.co/spaces/TEN-framework/ten-agent-demo)

模型卡标有 Apache-2.0，官方代码仓库的 LICENSE 另列附加条款，限制在终端用户设备上托管及与 Agora 产品竞争的部署，并规定应用服务对象。自用开发服务器或已获授权的推理端点是优先核查的运行位置。向用户分发桌面内置模型或开放给第三方开发之前，需要结合具体用途确认条款。[官方许可全文](https://github.com/TEN-framework/ten-turn-detection/blob/b808d8a2eccc0e771965f31b74a04f136f55113f/LICENSE)

## 怎样决定是否进主流程

旁路脚本可接收部署方提供的 TEN Chat Completions 完整地址。发送体只含当时可见的文本和模型参数，离线经历标注留在本机。结果保留每次的原始输出、服务返回的模型名和请求耗时。对非标准标签记为未知。[独立旁路脚本](../lab/group-chat/ten_probe.py) · 已准备的输入和离线标注（本地归档 `runs/ten-turn-20261202/prepared/observations.jsonl`）

先计数四段多条消息请求中有几段在末条前就被放行，以及五条应交付的末条有几条被及时放行。再核对等待和闲聊中的误放行，还有最终成稿是否保留了已到达的修订、引用和末条要求。真实模型对照完成后，才能判断新增推理的延迟与误判是否值得。
