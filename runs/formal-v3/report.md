# 注意力调度验收报告

部分验收 · 72 / 72 场通过，计划 108 场。

- public / BOUNDARY　18 / 18 场通过，达标
- public / INTERRUPT　18 / 18 场通过，达标
- generated / BOUNDARY　18 / 18 场通过，达标
- generated / INTERRUPT　18 / 18 场通过，达标
- team / BOUNDARY　0 / 0 场通过，待验收
- team / INTERRUPT　0 / 0 场通过，待验收

## 观测

首个用户结果中位延迟 5575 ms，P95 15732 ms。抢占后成功恢复 25 / 25 次，废弃草稿 157 个字符。

重复动作 0，失焦提交 0，串任务写入 0。

## 两种抢占模式

- BOUNDARY　候选领先至接手中位 1338 ms，至首个结果中位 3660 ms，成功恢复 12 / 12 次，废弃 0 个字符。
- INTERRUPT　候选领先至接手中位 0 ms，至首个结果中位 2359 ms，成功恢复 13 / 13 次，废弃 157 个字符。
