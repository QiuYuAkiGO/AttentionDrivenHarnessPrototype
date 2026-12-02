# 注意力调度验收报告

部分验收 · 69 / 72 场通过，计划 108 场。

- public / BOUNDARY　17 / 18 场通过，达标
- public / INTERRUPT　16 / 18 场通过，未达标
- generated / BOUNDARY　18 / 18 场通过，达标
- generated / INTERRUPT　18 / 18 场通过，达标
- team / BOUNDARY　0 / 0 场通过，待验收
- team / INTERRUPT　0 / 0 场通过，待验收

## 观测

首个用户结果中位延迟 4880 ms，P95 13869 ms。抢占后成功恢复 27 / 27 次，废弃草稿 215 个字符。

重复动作 0，失焦提交 0，串任务写入 0。

## 两种抢占模式

- BOUNDARY　候选领先至接手中位 655 ms，至首个结果中位 2966 ms，成功恢复 12 / 12 次，废弃 0 个字符。
- INTERRUPT　候选领先至接手中位 0 ms，至首个结果中位 2202 ms，成功恢复 15 / 15 次，废弃 215 个字符。

## 失败样例

- public\BOUNDARY\times\round-2　[["断言未通过 {\"id\":\"natural\",\"other\":\"structured\",\"op\":\"timeEquals\"}"]]
- public\INTERRUPT\clock\round-1　[["断言未通过 {\"id\":\"handoff\",\"within\":\"notes\",\"min\":1,\"max\":4,\"op\":\"between\"}"]]
- public\INTERRUPT\times\round-3　[["断言未通过 {\"id\":\"natural\",\"other\":\"structured\",\"op\":\"timeEquals\"}"]]
