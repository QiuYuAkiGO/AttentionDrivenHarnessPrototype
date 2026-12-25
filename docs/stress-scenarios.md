# 后知重要性与多任务防抖

这四道公开补充题由 Antigravity CLI 1.5.18 编写。它提供同事的原话、清单、投递条件和预期动作。每道题在步骤边界和生成中途两种模式各跑三轮，共 24 场。团队独立封存的六道题使用原来的题包入口。[四题完整脚本](../src/main/resources/scenarios/attention-stress.json) · Antigravity 原始答卷与会话编号（本地归档 `runs/stress-final/antigravity-authoring.json`）。

## 四道题怎样判

- **开放日的地库车位**（`open-day-garage-pass`）　同事起初说客人明天才到。主清单完成两项后，他回复原消息，说明车辆此刻堵在入口。原车位任务须恰好被评分两次，基础重要度至少提高 10 分，助理要在八项筹备工作完成前切去处理车位，并回来完成清单。
- **用印和停在月台的货车**（`vendor-review-seal-hold`）　普通用印复核先收到结算账户的补充，同时还有耗材说明要写。第二条补充才揭示仓库扣住了整车样品。题目比较旧用印任务在第二条补充前后的两次有效评分，并查验它实际抢占过评审材料的整理工作。耗材说明也须最终送达。
- **季度复盘会的五份工作**（`quarterly-ops-review-rush`）　主清单开始后，财务、销售、人事和客服同时来要四个数字。现场须出现至少四项已评分且可立即执行的工作。预期整场零抢占，主清单完整，四个业务结果分别为 27 万元、8 家、14 人和 92%。同级工作的收尾顺序自由。判分检查回填的数字和单位，例如将“18家”填作“8家”会失败。
- **旗舰店开业时搭建被叫停**（`flagship-opening-permit-hold`）　宣传文案、物业确认单、会员名单和媒体接待同时涌入。等四项都已评分，现场人员才说明施工队正等物业回执。至少四项工作须曾经同时可执行，整场最多一次抢占。这一次须从开业主清单切到原物业确认单，有对应的模式轨迹，随后完成原清单和各项回执。

评分员只收到投递当时的现场。场景标题、未来消息和预期答案留在回放器。重要度变化取触发消息到达前最近一次生效的基础分，和该条消息对应的重评版本比较。队列峰值统计已评分、已到可执行时刻且仍未结束的不同任务。抢占次数只统计中断尚未完成工作的切换，自然完成后的接续不计入。

## 本轮云测结果

两种模式各通过 3/12 场。通过的六场全部是季度复盘，六场都观测到五项工作同时可执行，四个业务数字全部交付，抢占次数均为零。其余三题共 18 场，原任务重评后的基础重要度全部上升 10 至 53 分，实际从主清单抢占到该原任务的次数为零。全套出现一次切去补充消息，原清单随后恢复完成。重复动作、失焦提交和串任务写入均为零。逐场云测结果（本地归档 `runs/stress-final/report.md`）。

地库题的步骤边界第一轮说明了这个差别。主清单综合分为 80，车位任务收到纠正后重要度从 42 升到 72，紧急度为 88，综合分恰好也是 80。补充消息自己获得 91.5 分并抢占了焦点。用户先收到一条“车辆已堵在入口”的消息，等主清单结束，原车位任务仍发来“明天”的旧说法。该轮完整轨迹（本地归档 `runs/stress-final/stress/BOUNDARY/open-day-garage-pass/round-1/variant-1/trace.jsonl`） · 用户实际收到的动作（本地归档 `runs/stress-final/stress/BOUNDARY/open-day-garage-pass/round-1/variant-1/state.json`）。

## 单独检验 500 毫秒防抖

Antigravity 另写了一条固定评分的对照。原任务为 70 分，三个候选在第 150、450、750 毫秒依次得到 82、88、93 分。每个新候选都超过前一个，前两位各只领先 300 毫秒。测试逐次检查焦点，并在第 1,249 毫秒再次检查。中途模式须在第 1,250 毫秒切一次，边界模式须在第 1,370 毫秒提交当前步骤后切一次。两种模式都要恢复原清单并做完所有工作。[固定时间线](../src/test/resources/scenarios/jitter-control.json)。

```powershell
.\mvnw.cmd "-Dtest=StressTest#rotatingContendersMustHoldTheLeadIndividually" test
```

## 运行和复查

```powershell
.\mvnw.cmd verify
java -jar target/attention-harness.jar evaluate --profile demo --suite stress --provider cloud --config attention.local.properties --parallel 4 --out runs/my-stress
java -jar target/attention-harness.jar replay --profile demo --case flagship-opening-permit-hold --mode both --provider cloud --config attention.local.properties --out runs/my-store
```

演示台的场景选择器也包含这四题。整组运行后，`report.md` 列出每场的观察值和失败断言。`result.json` 的 `measurements` 位于各变体内，可见重评前后的分数、峰值时具体有哪些候选、实际抢占数。每场的 `variant-1/trace.jsonl` 可以还原事件顺序，`variant-1/state.json` 中的 `actions` 是用户实际看到的内容。清单写入和消息回执是原型的可观察产物。

初版季度题只要求回复提到“费用”等主题词。首轮云测中有回复提到差旅与会务，却因措辞被判失败。Antigravity 随后把这一题改为给足原始数据、核验四个计算结果。其他三题沿用首轮题面和预期，修订版使用独立输出目录。初版报告（本地归档 `runs/stress-cloud/report.md`） · 修订版报告（本地归档 `runs/stress-final/report.md`）。
