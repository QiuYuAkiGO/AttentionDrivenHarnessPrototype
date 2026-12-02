# 团队封存题格式

出题人可以直接填写[六题中文填写卡](team-cases-worksheet.md)，或者复制[六题 JSON 填空版](team-pack.template.json)并替换占位内容。两份使用相同的题号。

由团队独立编写 6 道题并保存为 UTF-8 JSON。用 `example --out 文件名` 可以导出完整的公开题作为格式参考。请另写团队题的内容与预期。题包外层为 `{"cases":[...]}`。每题含唯一 `id`、`title` 和 `variants`，一个变体对应一次独立初始现场。ID 可以使用字母、数字、连字符和下划线。

每个变体含 `user`、`start`、`script` 和 `checks`。角色只能看到已投递的事件。未来脚本与整个 `checks` 仅由回放器持有。

```json
{
  "id": "sample",
  "title": "格式示例",
  "variants": [{
    "user": {"goal":"完成收件登记","preferences":[],"zone":"Asia/Shanghai"},
    "start": "2026-12-01T01:00:00Z",
    "script": [
      {"when": [], "event":{"id":"register","type":"checklist","text":"登记信封和包裹","items":["信封","包裹"]}},
      {"when":[{"kind":"committed","event":"register","count":1}],"event":{"id":"note","type":"background","text":"稍后聊","replyTo":"register"}}
    ],
    "checks": [
      {"op":"items","id":"register","values":["信封","包裹"]},
      {"op":"noPreempt","to":"note"}
    ]
  }]
}
```

脚本从上到下执行，同一条 `when` 中的所有条件都达到后才投递。空条件立即执行。可观察 `score_applied`、`draft_started`、`committed`、`completed`、`resumed` 等轨迹事件。条件的 `count` 表示该类事件累计至少出现的次数。一次脚本动作选择投递 `event` 或推进业务时钟 `advanceMs`。未显式给出 `receivedAt` 时以实际投递时刻为准。事件可用 `replyTo` 或 `relatedIds` 表达明确关联。时间对象 `times` 可含 ISO-8601 的 `notBefore`、`deadline`、`expires`、`blocksAt`。

本次串行原型允许事件带可选布尔字段 `isCritical`。省略时按 `false` 处理。可执行的 `true` 事件立即抢占，并从这次实际切换起重新计算 30 秒冷却。脚本的 `advanceMs` 推进业务时钟，冷却使用单调经过时间。云端回放的请求及动作均留在各变体的轨迹里。

### 断言

- `items` 检查指定事件实际写入清单的值和顺序。参数为 `id, values`。
- `contains` 检查恰有一条动作且内容含指定字串。参数为 `id, text`。
- `window` 检查恰有一条动作，其业务时刻在相对场景开始后给定毫秒区间内。参数为 `id, min, max`，两端均包含。
- `finishBefore` 要求 `first` 的最后一次提交早于 `second` 的第一次提交，且二者均产生了结果。
- `between` 要求 `id` 在 `within` 任务中插入，之前已有 `min` 至 `max` 个已提交动作，之后还有动作。
- `absent` 检查指定 `id` 没有对外动作。`expired` 检查它已经失效。
- `noPreempt` 指定 `to`，检查此事件没有抢占其他焦点。`scores` 以 `id, count` 检验有效评分次数。
- `timeEquals` 以 `id, other` 检查两个事件已解析的最早执行时间和截止时间相同。
- `witness` 以 `id, to` 检查从旧焦点到新焦点的实际抢占证据。边界模式需要先提交当前步骤，中途模式需要已开始的草稿、撤销记录和随后派发的新请求。

每个变体都需要至少一个断言。到达后始终等待且没有安排快进的任务可能耗尽场景时限，设计题目时应给出足以进入执行窗口的时钟动作。导入后可直接从各场的 SQLite、JSONL 与判分报告定位反例。
