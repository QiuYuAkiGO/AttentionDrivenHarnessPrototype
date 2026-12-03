# 跨月群聊中的总结与判断

同一件事前后说了几种做法，哪些是已经结束的阶段，哪条约定今天还适用？Antigravity CLI 编写了三段独立群聊，每段 17 条消息，跨度为 455 至 536 天。10 次提问都要求先概括变化，再给当时的群友一个判断。两版原型在同样的日期看到同一批已发消息。[打开可按日期切换的回放](memory-wiki-longitudinal.html) · [全部原话和冻结的判据](../lab/memory-wiki/fixtures/longitudinal.json) · [出题记录](../lab/memory-wiki/fixtures/longitudinal-authorship.json)

## 本轮结果

**当时该怎么做，两版均通过 9/10。之前一步步怎么变，原生 Memory v2 通过 6/10，印象文档版通过 8/10。** 要求两个维度同时通过时，分别是 6/10 和 7/10。两版各有 6/10 题引齐了预先登记的一组充分出处。分数来自一次完成的配对回放和 Antigravity CLI 的匿名评审。[逐题评分与引用](memory-wiki-longitudinal.html)

- **老周的当时判断正确，两版却都漏掉早期职责。** 原生版把“先收预付款”写成最初做法，印象文档版从 7 月伤停直接讲起。群里最初是老周先垫钱、打完再 AA，3 月才改为预付。原生版在这道题的检索候选中没找到这两条原话。印象文档版已经打开的订场专题记载了最初 AA 和 3 月改时段，但最后回读的六条原话全来自 7 月以后，回答也跳过了这两阶段。[两份回答、检索轨迹与当时的专题](memory-wiki-longitudinal.html#lg01q3)
- **工具箱的摘要会影响实际操作。** 2024 年 2 月借电钻时，原生版把现行登记说成报“房号和借还日期”，群规实际要求报房号和所借工具。印象文档版给对了借法，但漏提最初用纸本登记。9 月再问时，印象文档版补全了从纸本、群接龙到翻磁贴的过程。[2 月借电钻](memory-wiki-longitudinal.html#lg02q2) · [9 月再问](memory-wiki-longitudinal.html#lg02q3)
- **只推进日期，停车与交费的结论能各自更新。** 对照检索规划的输入，两版在两次提问间都只有日期字段变化。两版均答对：8 月 5 日林静不能停，也不用交 8 月的管理费。8 月 25 日她能全天停，仍是车主付 8 月的费用，9 月起她才恢复每月交 80 元。[8 月 5 日](memory-wiki-longitudinal.html#lg03q2) · [8 月 25 日](memory-wiki-longitudinal.html#lg03q3)

逐句复核还发现，车位末题的印象文档版说“2024年11月起林静只在夜间停放”。11 月原话能确定双方谈妥了时段，陈涛说的是下个月开始出差，林静说明天去登记。群里没有记下她第一次实际停车是哪天。盲评认可了五个阶段的先后，这个起始月份仍比原话能确认的更精确。[车位末题与 11 月原话](memory-wiki-longitudinal.html#lg03q4)

首次回放两版各完成 6 题后，整理模型为车位专题取了含中文的文件标识 `b2-088车位借用`。自动重试仍沿用该标识，校验拒绝发布，整轮中断。按原配置重放时复用了 49 个输入完全相同的成功调用，重新请求的整理输出给出了合规标识，随后完成全部 10 题。报告首页保留了两次被拒的原始命名。完整回放共有 78 个模型调用记录，核对了 42 份索引或专题快照。[中断记录与完整结果](memory-wiki-longitudinal.html)

## 三条时间线

- **羽毛球群里的老周，455 天。** 2021 年 12 月，他替大家订场、垫钱，打完再 AA。次年 3 月因加班改订晚场，也开始收预付款。7 月伤停时把订场和收款交给小陈，11 月复出后接的是报名统计和带球。到 2023 年 3 月，他说可能外派，月底才有正式通知。末题要判断现在是否该另找人接手 4 月的工作。[老周最后一次提问](memory-wiki-longitudinal.html#lg01q3)
- **三号楼共用工具箱，525 天。** 2023 年 4 月，邻居在一楼矮柜拿工具，用纸本登记。纸本丢了以后改在群里报房号。刷漆时箱子临时搬到 201 门口，之后先上物业铁货架，再迁入贴了编号的立柜。到 2024 年 9 月，借还还得把对应的磁贴翻红或翻绿。末题要结合郑姨的归还消息，告诉群友 01 号电钻是否在柜里、怎样借。[借电钻](memory-wiki-longitudinal.html#lg02q3)
- **林静借用 B2-088 车位，536 天。** 最初只借夜间，后来可全天停，林静按月交管理费。暑假要暂时腾给车主父母，秋后又改为只借工作日白天。2026 年 4 月车主收回自用。中途把同一句话分别放在 2025 年 8 月 5 日和 25 日，两次都只能看到前十条原话。停车权从 8 月 21 日恢复，林静要到 9 月才恢复交费。[8 月 5 日](memory-wiki-longitudinal.html#lg03q2) · [8 月 25 日](memory-wiki-longitudinal.html#lg03q3) · [收回车位后](memory-wiki-longitudinal.html#lg03q4)

## 实验方法

回放使用两套独立的 NeuralCloud Memory v2 数据库。一套使用原生检索，另一套另外保存并读取短索引和印象专题。两组均串行使用 DeepSeek-V4.1-Flash，每个检索渠道默认最多取五项，每题最多回读六条原话。九种消息前缀对应十个提问时点。车位的两次 8 月提问共用一份已发布的印象文档，两组各自按新的提问日期重新检索并作答。

出题方在回放前为每题分别写下历程与判断的评分标准。语义盲评中，Antigravity CLI 看到截至该日的原话、参考答案和随机排列的两份回答。同一故事的不同日期交给不同会话，评审看不到本故事之后的消息。引用另外核验，要求实际回读的原话覆盖至少一组出题方认定的充分出处。

## 复跑

先准备同版 Memory 服务和已登录的 Antigravity CLI。回放和盲评各使用一个新的输出目录。[服务版本与原型环境](memory-wiki-pilot.md#复跑)

```powershell
python -B -X utf8 lab/memory-wiki/pilot.py --longitudinal --native-view integrated --out runs/my-long-history/integrated
python -B -X utf8 lab/memory-wiki/blind_review.py --run runs/my-long-history/integrated --out runs/my-long-history/review
python -B -X utf8 lab/memory-wiki/report.py --integrated runs/my-long-history/integrated --review runs/my-long-history/review/review.json --out runs/my-long-history/report.html
```

如果此前有因专题输出未通过校验而中断的同配置回放，可为报告命令增加 `--interrupted-wiki-run` 并指定该次输出目录。
