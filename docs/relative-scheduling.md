# 重复催促、相对优先级与生产防抖

同事最初说“有空帮忙核对确认单”，随后说明施工队已停工，之后又来追问。三条消息可以各自携带新事实，需要交付的仍是同一张确认单。调度器把催促记到原单上，并继续把它与所有可执行工作比较。

## 催促如何提高原任务的重要度

1. 结构化事件使用 `type=nudge`，以 `replyTo` 或 `relatedIds` 指向原任务，收到时即可登记。普通消息由评分模型判断其原文是否确实在催办，并返回 `nudgeTargets` 和 `contextOnly`。Java 只接受该消息明确关联且仍未结束的原任务。普通引用、致谢和澄清可以触发事实重评。只有经确认的催促才给计数加一。
2. SQLite 以原任务 ID 和来源事件 ID 组成唯一键。同一次投递重试只计一次，同一个人再次发来的独立催促可以再计。计数使用每条消息原始接收时刻，取最近 30 分钟。过期逐条退出，模型返回得晚也按原始时刻计算。
3. 先从基础分算出时间修正后的重要度。窗口中有一次、两次、三次及以上催促时，重要度分别增加最多 4、28、40 分，催促最多将该轴推到 96 分。原本超过 96 的重要度保留。紧急度由事实和截止时间决定。两轴的平均值仍是可执行队列的排序依据。
4. 纯催办作为原任务的上下文保存。后续派发该任务时，执行模型会收到已经到达的直接关联更新和旧检查点，按更新后的事实产生原任务的结果。包含独立行动请求的消息仍可以单独执行。

## 什么时候允许切换

生产配置的普通防抖窗口默认 **2 分钟**。候选必须连续领先，领先者更替、回落到门槛以下或打平会重新计时。同分保留当前焦点。进入高分区时，固定 10 分差可能超过整个量表剩余空间，因此门槛随当前焦点综合分 `F` 缩放。

- 取 `s = min(1, (100 − F) / 30)`。普通领先门槛为 `10 × s`，明显领先门槛通常为 `25 × s`。有至少两次有效催办，或候选自身的基础重要度与紧急度都达到 95 时，明显领先门槛为 `15 × s`。
- 当前最佳可执行候选若达到明显领先门槛，可以提前切换。另一个提前切换条件是**同时**达到普通相对分差，且该原任务至少两条仍有效的催促，其最早与最晚接收时间相隔已满一个生产窗口。这是对持续催办的独立证据。计时字段分别记录实际领先多久和催促跨度。
- 一阵连发只提高重要度。即使业务钟随后快进，两条消息原来的接收间隔也不会变长。仍未到执行时刻的任务不参与抢占。任一时刻，分数更高的其他候选都可以竞争。边界模式在当前步骤提交后重新比较，中途模式可以撤销正在生成的步骤。

本页记录旧版 Java 策略。用 `--profile production` 复现生产窗口，用 `--profile demo` 复现 500 毫秒演示窗口。旧版生产配置项 `ATTENTION_DEBOUNCE_MINUTES` 接受正整数分钟。新版三个入口默认使用串行调度，普通抢占后的冷却为 30 秒。回放记录实际配置、等待时长、分差和切换原因。比较不同版本时使用各自冻结的 JAR 和独立的结果目录。[本次实施修订](cognitive-forking.md)

```powershell
java -jar target/attention-harness.jar serve --profile production --provider cloud --config attention.local.properties --port 8768
java -jar target/attention-harness.jar evaluate --suite escalation --profile production --provider cloud --config attention.local.properties --out runs/my-escalation
java -jar target/attention-harness.jar replay --case flagship-opening-permit-hold --profile production --mode both --provider cloud --config attention.local.properties --out runs/my-flagship
```

## 旗舰店停工题的原始经过

旧版步骤边界第一轮在第 **3.420 秒**收到宣传文案、物业确认单、会员名单和媒体接待四件事。主清单的综合分为 86.5，确认单初评为 75。第 **6.150 秒**，主清单已经做完两项，现场人员回复原单，说明物业叫停施工，十几名工人和物料车正在等回传件。

第 **7.371 秒**，停工消息本身得到 90 分。第 **7.431 秒**，原单被重新评为重要度 88、紧急度 95，综合分 **91.5**。它超过主清单 **5 分**，当时的普通抢占门槛是 10 分，计时尚未开始。主清单继续完成了剩余五项，第 **18.732 秒**才交出焦点。第 **21.199 秒**，用户收到提示去核对并回传确认件。这里测到的是消息写入助理的本地消息箱，真实物业回传和复工情况没有观测数据。

旧版六轮的确认单都在主清单完成后才获得处理。从停工消息到原单首个用户可见结果，耗时 **15.049 至 21.649 秒**。原题只有一条明确的停工消息；另外四个并行工作不能计作四次催促。六轮原始判分（本地归档 `runs/stress-final/report.md`） · 第一轮原始轨迹（本地归档 `runs/stress-final/stress/BOUNDARY/flagship-opening-permit-hold/round-1/variant-1/trace.jsonl`）。

## 修改后实际发生了什么

同一道单次停工通知原题，用最终版本和 2 分钟生产窗口复跑六轮，仍有 **0/6** 在主清单完成前处理确认单。即使第一条消息已经说明多人停工，这次云测中仅凭一次说明仍未触发抢占。[四组共 24 场的逐轮时间线](flagship-replay.html)。

Antigravity CLI 编写的多次催办变体中，原委托是下班前核对联系人并回传。第一次催办说明物业暂扣材料，第二次说明十几名工人和两车物料已经在等，第三次说明保安要求物料车清场，当天门头搭建可能延误。三条消息的接收时刻跨了 17 个场景分钟。[场景原文](../src/main/resources/scenarios/attention-escalation.json)。

第一版仅累计重要度，六轮都等到主清单结束。加入持续催办的切换条件后，步骤边界模式通过 **3/3**，生成中途模式通过 **2/3**。边界第一轮在主清单第 3 项提交后切换，第 12.237 秒写入确认单消息，然后回来完成第 4 至 6 项。生成中途失败的一轮，三次催办后确认单为 92 分，主清单为 89 分，实际领先 3 分，门槛约为 3.67 分。第一版云测（本地归档 `runs/relative-production/escalation/report.md`） · 成功轮轨迹（本地归档 `runs/relative-final/escalation/escalation/BOUNDARY/flagship-fitout-nudge-escalation/round-1/variant-1/trace.jsonl`） · 失败轮轨迹（本地归档 `runs/relative-final/escalation/escalation/INTERRUPT/flagship-fitout-nudge-escalation/round-2/variant-1/trace.jsonl`）。

在另一题中，团建报价被催三次，同时出现线上支付故障。故障在 **6/6** 场都先获处理。最终版两个新增场景合计 **11/12** 场通过，11 次抢占后都恢复并完成了原任务，重复动作、失焦提交和串任务写入均为 0。这是两个专项场景的结果，正式盲测仍待团队导入封存题。专项验收报告（本地归档 `runs/relative-final/escalation/report.md`） · Antigravity CLI 的案例与测试原稿（本地归档 `runs/relative-final/antigravity-authorship.json`）。
