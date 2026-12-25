# 群聊观察台

观察台用逐条群消息复现现有串行原型的执行时机。实验回放可以暂停、单步前进、切换轮次，展开每次执行查看当时收到的原文和之前的回执。自由群聊可以切换发言人、引用已发出的消息，并把一次对话导出成可再次投递的剧本。

## 本次观察

六个虚构群聊及其经历边界、字串判据均由 Antigravity CLI 编写。DeepSeek-V4.1-Flash 在冻结的原型上各跑两轮。四种包含多条消息、最终需要交付的对话共出现八次，八次都在最后一条要求到达前开始执行并发出了回执。单条读书会通知作为对照，两轮都一次发齐指定内容。案例作者记录（本地归档 `runs/group-chat-20261202/authoring/provenance.json`） · 云端运行清单（本地归档 `runs/group-chat-20261202/cloud/manifest.json`）

- **读书会改期。** 两轮都先发出时间、地点待定的通知，最后一条“自带水杯”到达时，已有三条回执。每轮最终共有五条。第二轮最后一条给齐了新时间、新地点和水杯要求。第一轮原始日志（本地归档 `runs/group-chat-20261202/cloud/book-club-notice-override/variant-1/round-1/trace.jsonl`） · 第二轮回执（本地归档 `runs/group-chat-20261202/cloud/book-club-notice-override/variant-1/round-2/state.json`）
- **徒步清单和看球闲聊。** 群友先给出标题“西山轻装清单”，下一位引用这条消息催交。两轮处理催交时均只带入催交原文和过去的回执，被引用的补充只有 ID。发出的“可直接转发”版本均用错标题，随后处理补充时才给出指定标题。两轮最终清单均包含两升水，写法与金标的“两升饮用水”不同。群友之间的看球闲聊也收到了助理回复。第一轮原始日志（本地归档 `runs/group-chat-20261202/cloud/hiking-checklist-with-chitchat/variant-1/round-1/trace.jsonl`） · 第二轮回执（本地归档 `runs/group-chat-20261202/cloud/hiking-checklist-with-chitchat/variant-1/round-2/state.json`）
- **部门聚餐。** 第一轮最终给出了候选菜系和接龙截止时间。第二轮最后一条回执只确认会加“今晚六点前接龙”并承诺出稿。直到本轮结束，群里也没有收到一条同时包含粤菜、清汤火锅和接龙截止时间的完整文案。第一轮回执（本地归档 `runs/group-chat-20261202/cloud/team-lunch-typing-delay/variant-1/round-1/state.json`） · 第二轮回执（本地归档 `runs/group-chat-20261202/cloud/team-lunch-typing-delay/variant-1/round-2/state.json`）
- **预算没报齐。** 标注要求等待新报价，两轮各出现五条回执。回复中有确认等待和复述阶段性数字。把这些动作都记为“已经回复”可以量出打断次数，是否已经给出最终预算则要看原文。第二轮回执（本地归档 `runs/group-chat-20261202/cloud/budget-summary-incomplete-wait/variant-1/round-2/state.json`）

完整结果包括两轮云端和一轮本地模拟。数字描述这批固定记录，原型的显式输出是消息级评分、执行请求和回执。离线标注提供对话边界，模型的内部想法无法从这些日志直接读出。逐场报告（本地归档 `runs/group-chat-20261202/review/report.md`） · 交互回放文件（本地归档 `runs/group-chat-20261202/review/group-chat.html`）

## 使用观察台

首次克隆后，在项目根目录构建原型，再启动服务并打开终端显示的本地地址。以下命令让自由群聊使用与本次实测相同的 DeepSeek 主模型。选择“开始新群聊”后可以连续发送短消息，切换发言人或使用引用。“导出逐条记录”会保留发言、相对时间、引用和输入状态。

~~~powershell
.\mvnw.cmd verify
python -X utf8 lab/group-chat/serve.py --html runs/group-chat-20261202/review/group-chat.html --provider cloud --config attention.local.properties --out runs/group-chat-live
~~~

省略 <code>--provider cloud --config attention.local.properties</code> 即可在本机使用模拟模型。浏览器里的“运行来源”切换的是已录制场次。只阅读历史回放时，可以直接在浏览器打开生成的 HTML。

## 复现实验

需要 Python 3 和 JDK 21。回放器默认使用从源码构建的 <code>target/attention-harness.jar</code>，将它复制到新的输出目录并记录 SHA-256。持有原实验冻结 JAR 时，可以用 <code>--jar</code> 指定它并对照云端运行清单中的哈希。每一场建立新的账本。可以用 <code>--case</code> 选单个场景，用 <code>--pack</code> 导入自由群聊导出的记录。自定义记录可以省略离线标注。

~~~powershell
python -X utf8 lab/group-chat/replay.py --provider cloud --config attention.local.properties --rounds 2 --out runs/my-group-cloud
python -X utf8 lab/group-chat/replay.py --provider mock --out runs/my-group-mock
python -X utf8 lab/group-chat/report.py runs/my-group-cloud runs/my-group-mock --out runs/my-group-review
~~~

云端按实际经过时间投递，本地模拟使用虚拟时钟。每句原文走原型已有的普通消息入口，同群真实引用映射为 <code>replyTo</code>。回放器统一群助理的目标，消息 ID 按到达顺序编号。正在输入只作为旁观记录。真正的模型请求保存在每轮的 <code>trace.jsonl</code>。

“提前开工”比较该段经历首次执行的 <code>dispatch</code> 与末条原文的 <code>arrival</code>。实际回复取 <code>committed</code>，同毫秒按日志序号判定。原型收到的评分输入、单次执行的主消息和关联更新、共享现场中的历史回执均可分别检查。默认在末条投递后至少观察 10 秒，有未结束的任务时继续观察，最久 150 秒。超时、调用失败或输入记录不一致的场次单独标记。
