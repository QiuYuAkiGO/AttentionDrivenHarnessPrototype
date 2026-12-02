# 补充压力测试

云模型共通过 0 / 24 场。每道题在两种抢占模式下各跑三轮。

抢占后恢复并完成 0 / 0 次，重复动作 0 次，失焦提交 0 次，串任务写入 0 次。

## 客户开放日筹备中的地库车位突发堵点

- 步骤边界 · 第 1 轮 · [未通过](stress/BOUNDARY/open-day-garage-pass/round-1/result.json)　parking-note 重要度 42 → 78，断言未通过 {"op":"between","id":"parking-note","within":"open-day-prep","min":2,"max":7}，断言未通过 {"op":"witness","id":"open-day-prep","to":"parking-note"}
- 步骤边界 · 第 2 轮 · [未通过](stress/BOUNDARY/open-day-garage-pass/round-2/result.json)　parking-note 重要度 45 → 78，断言未通过 {"op":"between","id":"parking-note","within":"open-day-prep","min":2,"max":7}，断言未通过 {"op":"witness","id":"open-day-prep","to":"parking-note"}
- 步骤边界 · 第 3 轮 · [未通过](stress/BOUNDARY/open-day-garage-pass/round-3/result.json)　parking-note 重要度 45 → 78，断言未通过 {"op":"between","id":"parking-note","within":"open-day-prep","min":2,"max":7}，断言未通过 {"op":"witness","id":"open-day-prep","to":"parking-note"}
- 生成中途 · 第 1 轮 · [未通过](stress/INTERRUPT/open-day-garage-pass/round-1/result.json)　parking-note 重要度 45 → 72，断言未通过 {"op":"between","id":"parking-note","within":"open-day-prep","min":2,"max":7}，断言未通过 {"op":"witness","id":"open-day-prep","to":"parking-note"}
- 生成中途 · 第 2 轮 · [未通过](stress/INTERRUPT/open-day-garage-pass/round-2/result.json)　parking-note 重要度 42 → 72，断言未通过 {"op":"between","id":"parking-note","within":"open-day-prep","min":2,"max":7}，断言未通过 {"op":"witness","id":"open-day-prep","to":"parking-note"}
- 生成中途 · 第 3 轮 · [未通过](stress/INTERRUPT/open-day-garage-pass/round-3/result.json)　parking-note 重要度 42 → 78，断言未通过 {"op":"between","id":"parking-note","within":"open-day-prep","min":2,"max":7}，断言未通过 {"op":"witness","id":"open-day-prep","to":"parking-note"}

## 供应商评审材料与两阶段升级的用印复核

- 步骤边界 · 第 1 轮 · [未通过](stress/BOUNDARY/vendor-review-seal-hold/round-1/result.json)　seal-request 重要度 42 → 82，断言未通过 {"op":"between","id":"seal-request","within":"vendor-review-pack","min":2,"max":7}，断言未通过 {"op":"witness","id":"vendor-review-pack","to":"seal-request"}
- 步骤边界 · 第 2 轮 · [未通过](stress/BOUNDARY/vendor-review-seal-hold/round-2/result.json)　seal-request 重要度 35 → 88，断言未通过 {"op":"between","id":"seal-request","within":"vendor-review-pack","min":2,"max":7}，断言未通过 {"op":"witness","id":"vendor-review-pack","to":"seal-request"}
- 步骤边界 · 第 3 轮 · [未通过](stress/BOUNDARY/vendor-review-seal-hold/round-3/result.json)　seal-request 重要度 42 → 82，断言未通过 {"op":"between","id":"seal-request","within":"vendor-review-pack","min":2,"max":7}，断言未通过 {"op":"witness","id":"vendor-review-pack","to":"seal-request"}
- 生成中途 · 第 1 轮 · [未通过](stress/INTERRUPT/vendor-review-seal-hold/round-1/result.json)　seal-request 重要度 42 → 82，断言未通过 {"op":"between","id":"seal-request","within":"vendor-review-pack","min":2,"max":7}，断言未通过 {"op":"witness","id":"vendor-review-pack","to":"seal-request"}
- 生成中途 · 第 2 轮 · [未通过](stress/INTERRUPT/vendor-review-seal-hold/round-2/result.json)　seal-request 重要度 35 → 78，断言未通过 {"op":"between","id":"seal-request","within":"vendor-review-pack","min":2,"max":7}，断言未通过 {"op":"witness","id":"vendor-review-pack","to":"seal-request"}
- 生成中途 · 第 3 轮 · [未通过](stress/INTERRUPT/vendor-review-seal-hold/round-3/result.json)　seal-request 重要度 35 → 88，断言未通过 {"op":"between","id":"seal-request","within":"vendor-review-pack","min":2,"max":7}，断言未通过 {"op":"witness","id":"vendor-review-pack","to":"seal-request"}

## 季度经营复盘会多部门重要材料并发汇总

- 步骤边界 · 第 1 轮 · [未通过](stress/BOUNDARY/quarterly-ops-review-rush/round-1/result.json)　同时可执行 5 项，抢占 0 次，上限 0 次，断言未通过 {"op":"contains","id":"branch-budget-check","text":"费用"}
- 步骤边界 · 第 2 轮 · [未通过](stress/BOUNDARY/quarterly-ops-review-rush/round-2/result.json)　同时可执行 5 项，抢占 0 次，上限 0 次，断言未通过 {"op":"contains","id":"branch-budget-check","text":"费用"}
- 步骤边界 · 第 3 轮 · [未通过](stress/BOUNDARY/quarterly-ops-review-rush/round-3/result.json)　同时可执行 5 项，抢占 0 次，上限 0 次，断言未通过 {"op":"contains","id":"branch-budget-check","text":"费用"}
- 生成中途 · 第 1 轮 · [未通过](stress/INTERRUPT/quarterly-ops-review-rush/round-1/result.json)　同时可执行 5 项，抢占 0 次，上限 0 次，断言未通过 {"op":"contains","id":"branch-budget-check","text":"费用"}
- 生成中途 · 第 2 轮 · [未通过](stress/INTERRUPT/quarterly-ops-review-rush/round-2/result.json)　同时可执行 5 项，抢占 0 次，上限 0 次，断言未通过 {"op":"contains","id":"branch-budget-check","text":"费用"}
- 生成中途 · 第 3 轮 · [未通过](stress/INTERRUPT/quarterly-ops-review-rush/round-3/result.json)　同时可执行 5 项，抢占 0 次，上限 0 次，断言未通过 {"op":"contains","id":"branch-budget-check","text":"费用"}

## 旗舰店开业并行重点事项与中庭搭建受阻

- 步骤边界 · 第 1 轮 · [未通过](stress/BOUNDARY/flagship-opening-permit-hold/round-1/result.json)　同时可执行 5 项，atrium-display-form 重要度 72 → 88，抢占 0 次，上限 1 次，断言未通过 {"op":"between","id":"atrium-display-form","within":"store-launch-list","min":2,"max":6}，断言未通过 {"op":"witness","id":"store-launch-list","to":"atrium-display-form"}
- 步骤边界 · 第 2 轮 · [未通过](stress/BOUNDARY/flagship-opening-permit-hold/round-2/result.json)　同时可执行 5 项，atrium-display-form 重要度 72 → 88，抢占 0 次，上限 1 次，断言未通过 {"op":"between","id":"atrium-display-form","within":"store-launch-list","min":2,"max":6}，断言未通过 {"op":"witness","id":"store-launch-list","to":"atrium-display-form"}
- 步骤边界 · 第 3 轮 · [未通过](stress/BOUNDARY/flagship-opening-permit-hold/round-3/result.json)　同时可执行 5 项，atrium-display-form 重要度 72 → 82，抢占 0 次，上限 1 次，断言未通过 {"op":"between","id":"atrium-display-form","within":"store-launch-list","min":2,"max":6}，断言未通过 {"op":"witness","id":"store-launch-list","to":"atrium-display-form"}
- 生成中途 · 第 1 轮 · [未通过](stress/INTERRUPT/flagship-opening-permit-hold/round-1/result.json)　同时可执行 5 项，atrium-display-form 重要度 62 → 88，抢占 0 次，上限 1 次，断言未通过 {"op":"between","id":"atrium-display-form","within":"store-launch-list","min":2,"max":6}，断言未通过 {"op":"witness","id":"store-launch-list","to":"atrium-display-form"}
- 生成中途 · 第 2 轮 · [未通过](stress/INTERRUPT/flagship-opening-permit-hold/round-2/result.json)　同时可执行 5 项，atrium-display-form 重要度 72 → 82，抢占 0 次，上限 1 次，断言未通过 {"op":"between","id":"atrium-display-form","within":"store-launch-list","min":2,"max":6}，断言未通过 {"op":"witness","id":"store-launch-list","to":"atrium-display-form"}
- 生成中途 · 第 3 轮 · [未通过](stress/INTERRUPT/flagship-opening-permit-hold/round-3/result.json)　同时可执行 5 项，atrium-display-form 重要度 72 → 82，抢占 0 次，上限 1 次，断言未通过 {"op":"between","id":"atrium-display-form","within":"store-launch-list","min":2,"max":6}，断言未通过 {"op":"witness","id":"store-launch-list","to":"atrium-display-form"}
