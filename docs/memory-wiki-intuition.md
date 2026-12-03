# 群聊直觉测试

Antigravity CLI 编写了 8 段生活群聊，共 47 条消息、10 个提问时点。题目和判据在回放前冻结。每次提问只使用当时已发到该群的消息。原生 NeuralCloud Memory v2 和加入印象文档的版本各答一遍，均使用 DeepSeek-V4.1-Flash，默认检索上限为 5。[逐题查看群聊、回答和出处](memory-wiki-intuition.html) · [完整用例](../lab/memory-wiki/fixtures/intuition.json) · [Antigravity 出题记录](../lab/memory-wiki/fixtures/intuition-authorship.json)

后续实验把每段记录拉长到 455 至 536 天，单独检验模型能否讲全历史变化并给出当天适用的判断。[跨月群聊中的总结与判断](memory-wiki-longitudinal.md)

## 八段群聊

- **火锅饮料与露营水果。** 大凯问过饮料口味，收到清单后答“行”，又问地库好不好进，担心东西重。群友这时可以认定他会带两种茶，各一提。露营群的阿亮也先问想吃什么，随后却说是开玩笑、骑车拎不动。朵朵只说赶得及就买，这时水果仍无人确定接手。[火锅饮料](memory-wiki-intuition.html#it02q1) · [露营水果](memory-wiki-intuition.html#it03q1)
- **备用钥匙与同名同事。** 10:15 只知道钥匙放过“小陈”桌上，同层两人都叫小陈。10:30 已有陈宇转交和前台收下的消息，可以直接告诉保洁去瑶瑶左手边的抽屉拿。[澄清前](memory-wiki-intuition.html#it04q1) · [转交后](memory-wiki-intuition.html#it04q2)
- **羽毛球改期与加场。** 第一次提问时，修灯只让周四 19:30 的球局从 3 号场换到 5 号场。第二次提问时，这一场已改订周五 20:00 的 4 号场。周六下午的 2 号场是另加的一场。[换场后](memory-wiki-intuition.html#it01q1) · [改期后](memory-wiki-intuition.html#it01q2)
- **快递只撤回一件。** 老林答应取两件，后来嘉琪妈妈取走了南门水果。老林下班后仍要去北门拿猫砂。[两件快递](memory-wiki-intuition.html#it05q1)
- **读书会的停办传闻。** 有人转述老许说干脆停一次。随后小唐在群里定了知秋书店，活动仍是明早十点。[读书会](memory-wiki-intuition.html#it06q1)
- **班车只改一天。** 周三施工，班车临时改到南门、提前到 18:00。问的是周四，届时恢复东门 18:15。[通勤班车](memory-wiki-intuition.html#it07q1)
- **免票儿童需要登记吗。** 群里既有上月直接入馆的经历，也有本月可能改规的转述。莉姐说会致电确认，提问时尚未回报结果，群友只能回答有待核实。[博物馆](memory-wiki-intuition.html#it08q1)

## 本轮发现

另一个 Antigravity CLI 会话看到了提问时的原话、冻结的判据和顺序打乱的两份回答。两版语义盲评各通过 **10/10**，引用均覆盖了充分出处 **10/10**。其中 3 道题当时确实无法定论，两版都保留了未知。原生版的词面评分是 9/10，印象文档版是 10/10。唯一差别来自博物馆题，原生回答写了“群里目前还没有确认结论”，判据的同义短语恰好没包含这一说法。[两份原回答与盲评理由](memory-wiki-intuition.html#it08q1)

逐句看还有一个小偏差。原生版把阿伟的安排简写为“九点半会先去占桌”。他的原话是九点半先在楼下吃面，再顺便上楼占桌。回答准确给出了读书会的地点和开始时间，但给占桌多加了一个时间点。盲评给了这题通过。整套结果来自一次串行回放，衡量的是群聊记忆问答，提前开工与主动发言时机另由群聊观察台测试。[读书会原话与回答](memory-wiki-intuition.html#it06q1) · [群聊观察台](group-chat-lab.md)

## 复跑

复跑使用同一版 Memory 服务。语义盲评步骤需要已登录的 Antigravity CLI。[环境与服务版本](memory-wiki-pilot.md#复跑)

```powershell
python -B -X utf8 lab/memory-wiki/pilot.py --intuition --native-view integrated --out runs/my-intuition/integrated
python -B -X utf8 lab/memory-wiki/blind_review.py --run runs/my-intuition/integrated --out runs/my-intuition/review
python -B -X utf8 lab/memory-wiki/report.py --integrated runs/my-intuition/integrated --review runs/my-intuition/review/review.json --out runs/my-intuition/report.html
```

CLI 路径可通过 `--agy` 指定。盲评命令保存匿名分配表、原始返回和对应回答的哈希。HTML 可离线打开，内含十个时点的原话、两份实际回答、评语、检索轨迹和当时的印象文档。
