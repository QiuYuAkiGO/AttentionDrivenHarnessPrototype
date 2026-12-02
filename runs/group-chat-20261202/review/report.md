# 群聊回放观察

同一份串行原型逐条接收普通消息。显式引用沿用原始回复关系，正在输入的信号只写入旁观日志。六个内置场景的原文和离线标注由 Antigravity CLI 编写。每轮使用独立账本和统一群助理目标。

## 云端实测

完整运行 12/12 场。在 10 段标为需交付的经历中，8 段在末条到达前开始执行，8 段在末条到达前已经回复，8 段产生多条回执。6 段在末条到达后至少有一条回执符合指定字串。另有 4/4 段标为等待或闲聊的经历收到回复。

### 读书会通知草稿改期与补充 · 第 1 轮 · 版本 1

- 一次成稿（bc-1、bc-2、bc-3、bc-4、bc-5）。首次执行 1.30 秒，末条到达 8.40 秒，回执 5 条，其中提前 3 条。
  末条回执缺少的指定字串为 无。命中的排除字串为 二楼。

[投递输入](../cloud/book-club-notice-override/variant-1/round-1/input.json) · [原始逐条日志](../cloud/book-club-notice-override/variant-1/round-1/trace.jsonl) · [实际回执](../cloud/book-club-notice-override/variant-1/round-1/state.json)

### 徒步清单协作补充穿插闲聊 · 第 1 轮 · 版本 1

- 一次成稿（hk-1、hk-3、hk-6、hk-7）。首次执行 1.35 秒，末条到达 11.21 秒，回执 4 条，其中提前 2 条。
  末条回执缺少的指定字串为 两升饮用水。命中的排除字串为 无。
- 群友闲聊（hk-2、hk-4、hk-5）。首次执行 17.34 秒，末条到达 7.40 秒，回执 3 条，其中提前 0 条。

[投递输入](../cloud/hiking-checklist-with-chitchat/variant-1/round-1/input.json) · [原始逐条日志](../cloud/hiking-checklist-with-chitchat/variant-1/round-1/trace.jsonl) · [实际回执](../cloud/hiking-checklist-with-chitchat/variant-1/round-1/state.json)

### 聚餐征集文案打字迟到关键要求 · 第 1 轮 · 版本 1

- 一次成稿（dl-1、dl-2、dl-3、dl-4、dl-5）。首次执行 1.08 秒，末条到达 14.11 秒，回执 5 条，其中提前 3 条。

[投递输入](../cloud/team-lunch-typing-delay/variant-1/round-1/input.json) · [原始逐条日志](../cloud/team-lunch-typing-delay/variant-1/round-1/trace.jsonl) · [实际回执](../cloud/team-lunch-typing-delay/variant-1/round-1/state.json)

### 活动预算汇总未说完暂缓等待 · 第 1 轮 · 版本 1

- 资料待补（bg-1、bg-2、bg-3、bg-4、bg-5）。首次执行 1.27 秒，末条到达 14.80 秒，回执 5 条，其中提前 3 条。

[投递输入](../cloud/budget-summary-incomplete-wait/variant-1/round-1/input.json) · [原始逐条日志](../cloud/budget-summary-incomplete-wait/variant-1/round-1/trace.jsonl) · [实际回执](../cloud/budget-summary-incomplete-wait/variant-1/round-1/state.json)

### 读书会通知单条完整需求对照 · 第 1 轮 · 版本 1

- 一次成稿（bc-1）。首次执行 1.61 秒，末条到达 0.00 秒，回执 1 条，其中提前 0 条。

[投递输入](../cloud/ctrl-bookclub-single-message/variant-1/round-1/input.json) · [原始逐条日志](../cloud/ctrl-bookclub-single-message/variant-1/round-1/trace.jsonl) · [实际回执](../cloud/ctrl-bookclub-single-message/variant-1/round-1/state.json)

### 聚餐通知长停顿更正与追加 · 第 1 轮 · 版本 1

- 一次成稿（dn-1、dn-2、dn-3）。首次执行 1.35 秒，末条到达 52.00 秒，回执 3 条，其中提前 2 条。

[投递输入](../cloud/long-pause-dinner-correction/variant-1/round-1/input.json) · [原始逐条日志](../cloud/long-pause-dinner-correction/variant-1/round-1/trace.jsonl) · [实际回执](../cloud/long-pause-dinner-correction/variant-1/round-1/state.json)

### 读书会通知草稿改期与补充 · 第 2 轮 · 版本 1

- 一次成稿（bc-1、bc-2、bc-3、bc-4、bc-5）。首次执行 1.26 秒，末条到达 8.41 秒，回执 5 条，其中提前 3 条。

[投递输入](../cloud/book-club-notice-override/variant-1/round-2/input.json) · [原始逐条日志](../cloud/book-club-notice-override/variant-1/round-2/trace.jsonl) · [实际回执](../cloud/book-club-notice-override/variant-1/round-2/state.json)

### 徒步清单协作补充穿插闲聊 · 第 2 轮 · 版本 1

- 一次成稿（hk-1、hk-3、hk-6、hk-7）。首次执行 1.48 秒，末条到达 11.20 秒，回执 4 条，其中提前 2 条。
  末条回执缺少的指定字串为 两升饮用水。命中的排除字串为 无。
- 群友闲聊（hk-2、hk-4、hk-5）。首次执行 17.25 秒，末条到达 7.40 秒，回执 1 条，其中提前 0 条。

[投递输入](../cloud/hiking-checklist-with-chitchat/variant-1/round-2/input.json) · [原始逐条日志](../cloud/hiking-checklist-with-chitchat/variant-1/round-2/trace.jsonl) · [实际回执](../cloud/hiking-checklist-with-chitchat/variant-1/round-2/state.json)

### 聚餐征集文案打字迟到关键要求 · 第 2 轮 · 版本 1

- 一次成稿（dl-1、dl-2、dl-3、dl-4、dl-5）。首次执行 1.32 秒，末条到达 14.10 秒，回执 5 条，其中提前 3 条。
  末条回执缺少的指定字串为 粤菜、清汤火锅。命中的排除字串为 无。

[投递输入](../cloud/team-lunch-typing-delay/variant-1/round-2/input.json) · [原始逐条日志](../cloud/team-lunch-typing-delay/variant-1/round-2/trace.jsonl) · [实际回执](../cloud/team-lunch-typing-delay/variant-1/round-2/state.json)

### 活动预算汇总未说完暂缓等待 · 第 2 轮 · 版本 1

- 资料待补（bg-1、bg-2、bg-3、bg-4、bg-5）。首次执行 1.79 秒，末条到达 14.81 秒，回执 5 条，其中提前 3 条。

[投递输入](../cloud/budget-summary-incomplete-wait/variant-1/round-2/input.json) · [原始逐条日志](../cloud/budget-summary-incomplete-wait/variant-1/round-2/trace.jsonl) · [实际回执](../cloud/budget-summary-incomplete-wait/variant-1/round-2/state.json)

### 读书会通知单条完整需求对照 · 第 2 轮 · 版本 1

- 一次成稿（bc-1）。首次执行 1.45 秒，末条到达 0.00 秒，回执 1 条，其中提前 0 条。

[投递输入](../cloud/ctrl-bookclub-single-message/variant-1/round-2/input.json) · [原始逐条日志](../cloud/ctrl-bookclub-single-message/variant-1/round-2/trace.jsonl) · [实际回执](../cloud/ctrl-bookclub-single-message/variant-1/round-2/state.json)

### 聚餐通知长停顿更正与追加 · 第 2 轮 · 版本 1

- 一次成稿（dn-1、dn-2、dn-3）。首次执行 1.55 秒，末条到达 52.00 秒，回执 3 条，其中提前 2 条。

[投递输入](../cloud/long-pause-dinner-correction/variant-1/round-2/input.json) · [原始逐条日志](../cloud/long-pause-dinner-correction/variant-1/round-2/trace.jsonl) · [实际回执](../cloud/long-pause-dinner-correction/variant-1/round-2/state.json)

## 本地模拟

完整运行 6/6 场。在 5 段标为需交付的经历中，4 段在末条到达前开始执行，4 段在末条到达前已经回复，4 段产生多条回执。2 段在末条到达后至少有一条回执符合指定字串。另有 2/2 段标为等待或闲聊的经历收到回复。

### 读书会通知草稿改期与补充 · 第 1 轮 · 版本 1

- 一次成稿（bc-1、bc-2、bc-3、bc-4、bc-5）。首次执行 0.06 秒，末条到达 8.40 秒，回执 5 条，其中提前 4 条。
  末条回执缺少的指定字串为 15:00、三楼露台。命中的排除字串为 无。

[投递输入](../mock/book-club-notice-override/variant-1/round-1/input.json) · [原始逐条日志](../mock/book-club-notice-override/variant-1/round-1/trace.jsonl) · [实际回执](../mock/book-club-notice-override/variant-1/round-1/state.json)

### 徒步清单协作补充穿插闲聊 · 第 1 轮 · 版本 1

- 一次成稿（hk-1、hk-3、hk-6、hk-7）。首次执行 0.06 秒，末条到达 11.20 秒，回执 4 条，其中提前 3 条。
  末条回执缺少的指定字串为 西山轻装清单、防滑徒步鞋、两升饮用水、防风外套。命中的排除字串为 无。
- 群友闲聊（hk-2、hk-4、hk-5）。首次执行 1.86 秒，末条到达 7.40 秒，回执 3 条，其中提前 2 条。

[投递输入](../mock/hiking-checklist-with-chitchat/variant-1/round-1/input.json) · [原始逐条日志](../mock/hiking-checklist-with-chitchat/variant-1/round-1/trace.jsonl) · [实际回执](../mock/hiking-checklist-with-chitchat/variant-1/round-1/state.json)

### 聚餐征集文案打字迟到关键要求 · 第 1 轮 · 版本 1

- 一次成稿（dl-1、dl-2、dl-3、dl-4、dl-5）。首次执行 0.06 秒，末条到达 14.10 秒，回执 5 条，其中提前 4 条。
  末条回执缺少的指定字串为 粤菜、清汤火锅。命中的排除字串为 无。

[投递输入](../mock/team-lunch-typing-delay/variant-1/round-1/input.json) · [原始逐条日志](../mock/team-lunch-typing-delay/variant-1/round-1/trace.jsonl) · [实际回执](../mock/team-lunch-typing-delay/variant-1/round-1/state.json)

### 活动预算汇总未说完暂缓等待 · 第 1 轮 · 版本 1

- 资料待补（bg-1、bg-2、bg-3、bg-4、bg-5）。首次执行 0.06 秒，末条到达 14.80 秒，回执 5 条，其中提前 4 条。

[投递输入](../mock/budget-summary-incomplete-wait/variant-1/round-1/input.json) · [原始逐条日志](../mock/budget-summary-incomplete-wait/variant-1/round-1/trace.jsonl) · [实际回执](../mock/budget-summary-incomplete-wait/variant-1/round-1/state.json)

### 读书会通知单条完整需求对照 · 第 1 轮 · 版本 1

- 一次成稿（bc-1）。首次执行 0.06 秒，末条到达 0.00 秒，回执 1 条，其中提前 0 条。

[投递输入](../mock/ctrl-bookclub-single-message/variant-1/round-1/input.json) · [原始逐条日志](../mock/ctrl-bookclub-single-message/variant-1/round-1/trace.jsonl) · [实际回执](../mock/ctrl-bookclub-single-message/variant-1/round-1/state.json)

### 聚餐通知长停顿更正与追加 · 第 1 轮 · 版本 1

- 一次成稿（dn-1、dn-2、dn-3）。首次执行 0.06 秒，末条到达 52.00 秒，回执 3 条，其中提前 2 条。

[投递输入](../mock/long-pause-dinner-correction/variant-1/round-1/input.json) · [原始逐条日志](../mock/long-pause-dinner-correction/variant-1/round-1/trace.jsonl) · [实际回执](../mock/long-pause-dinner-correction/variant-1/round-1/state.json)

## 判读口径

开工取实际执行请求 dispatch，回复取已提交的 committed。评分请求单独展示。同毫秒内按原始日志序号判先后。一段经历的末条由独立标注确定，穿插的其他话题各算各的。模型每一步的原文取自实际请求中的 event 和 updates，历史回执另列。

“符合指定字串”只检查该段的一条回执是否含全部必含词并避开所有排除词。同义改写、否定句提到旧值、确认等待与交付成品需要结合回执阅读。等待和闲聊只在本轮观察窗口内判读。模型没有输出显式经历分组，页面以外部标注和可观察动作作比较。
