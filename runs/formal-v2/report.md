# 注意力调度验收报告

部分验收 · 65 / 72 场通过，计划 108 场。

- public / BOUNDARY　14 / 18 场通过，未达标
- public / INTERRUPT　15 / 18 场通过，未达标
- generated / BOUNDARY　18 / 18 场通过，达标
- generated / INTERRUPT　18 / 18 场通过，达标
- team / BOUNDARY　0 / 0 场通过，待验收
- team / INTERRUPT　0 / 0 场通过，待验收

## 观测

首个用户结果中位延迟 4408 ms，P95 12706 ms。抢占后成功恢复 21 / 21 次，废弃草稿 34 个字符。

重复动作 0，失焦提交 0，串任务写入 0。

## 两种抢占模式

- BOUNDARY　候选领先至接手中位 621 ms，至首个结果中位 2916 ms，成功恢复 9 / 9 次，废弃 0 个字符。
- INTERRUPT　候选领先至接手中位 0 ms，至首个结果中位 2192 ms，成功恢复 12 / 12 次，废弃 34 个字符。

## 失败样例

- public\BOUNDARY\clock\round-1　[["场景未在时限内完成","score_error notes IOException Connection reset","断言未通过 {\"id\":\"notes\",\"values\":[\"校对第一页\",\"校对第二页\",\"校对第三页\",\"校对第四页\",\"校对第五页\"],\"op\":\"items\"}","断言未通过 {\"id\":\"handoff\",\"within\":\"notes\",\"min\":1,\"max\":4,\"op\":\"between\"}","断言未通过 {\"id\":\"handoff\",\"count\":1,\"op\":\"scores\"}"]]
- public\BOUNDARY\desk\round-1　[["场景未在时限内完成","score_error meet 云模型请求超过 65 秒","execution_error list IOException closed","断言未通过 {\"id\":\"list\",\"values\":[\"核对车次\",\"整理车票\",\"确认站台\",\"记录酒店\",\"检查证件\",\"准备雨具\"],\"op\":\"items\"}","断言未通过 {\"id\":\"meet\",\"within\":\"list\",\"min\":2,\"max\":3,\"op\":\"between\"}","断言未通过 {\"id\":\"meet\",\"text\":\"会\",\"op\":\"contains\"}","断言未通过 {\"id\":\"meet\",\"min\":480000,\"max\":600000,\"op\":\"window\"}","断言未通过 {\"id\":\"list\",\"to\":\"meet\",\"op\":\"witness\"}"]]
- public\BOUNDARY\keys\round-1　[["场景未在时限内完成","execution_error work IOException closed","score_error key IOException Connection reset","断言未通过 {\"id\":\"work\",\"values\":[\"整理地图\",\"整理车票\",\"整理时刻表\",\"整理酒店页\",\"整理票根\",\"整理备份\"],\"op\":\"items\"}","断言未通过 {\"id\":\"key\",\"within\":\"work\",\"min\":1,\"max\":5,\"op\":\"between\"}","断言未通过 {\"id\":\"key\",\"count\":2,\"op\":\"scores\"}"]]
- public\BOUNDARY\steady\round-1　[["score_error peer IOException Connection reset","score_error ch2 IOException Connection reset","execution_error primary IOException closed","score_error ch1 IOException Connection reset","断言未通过 {\"id\":\"primary\",\"values\":[\"装订甲册\",\"装订乙册\",\"装订丙册\",\"装订丁册\"],\"op\":\"items\"}","断言未通过 {\"id\":\"peer\",\"values\":[\"装订戊册\",\"装订己册\"],\"op\":\"items\"}","断言未通过 {\"first\":\"primary\",\"second\":\"peer\",\"op\":\"finishBefore\"}"]]
- public\INTERRUPT\desk\round-1　[["场景未在时限内完成","score_error list 云模型请求超过 65 秒","断言未通过 {\"id\":\"list\",\"values\":[\"核对车次\",\"整理车票\",\"确认站台\",\"记录酒店\",\"检查证件\",\"准备雨具\"],\"op\":\"items\"}","断言未通过 {\"id\":\"meet\",\"within\":\"list\",\"min\":2,\"max\":3,\"op\":\"between\"}","断言未通过 {\"id\":\"meet\",\"text\":\"会\",\"op\":\"contains\"}","断言未通过 {\"id\":\"meet\",\"min\":480000,\"max\":600000,\"op\":\"window\"}","断言未通过 {\"id\":\"list\",\"to\":\"meet\",\"op\":\"witness\"}"]]
- public\INTERRUPT\keys\round-1　[["场景未在时限内完成","score_error work 云模型请求超过 65 秒","断言未通过 {\"id\":\"work\",\"values\":[\"整理地图\",\"整理车票\",\"整理时刻表\",\"整理酒店页\",\"整理票根\",\"整理备份\"],\"op\":\"items\"}","断言未通过 {\"id\":\"key\",\"within\":\"work\",\"min\":1,\"max\":5,\"op\":\"between\"}","断言未通过 {\"id\":\"key\",\"count\":2,\"op\":\"scores\"}","断言未通过 {\"id\":\"work\",\"count\":1,\"op\":\"scores\"}"]]
- public\INTERRUPT\steady\round-1　[["execution_error primary IOException Connection reset","score_error ch2 IOException closed","score_error peer IOException closed","断言未通过 {\"id\":\"primary\",\"values\":[\"装订甲册\",\"装订乙册\",\"装订丙册\",\"装订丁册\"],\"op\":\"items\"}","断言未通过 {\"id\":\"peer\",\"values\":[\"装订戊册\",\"装订己册\"],\"op\":\"items\"}","断言未通过 {\"first\":\"primary\",\"second\":\"peer\",\"op\":\"finishBefore\"}"]]
