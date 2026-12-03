# NeuralCloud Memory v2 印象文档对照

2026 年 12 月 3 日，用同一批 24 条中文群聊记录比较原生 Memory v2 与增加短索引、专题和空闲整理的版本。主模型与整理分支均采用 DeepSeek-V4.1-Flash，服务返回的模型标识为 `deepseek-flash`。[逐题查看检索、回答、出处和当时的印象](memory-wiki-pilot.html)

后续由 Antigravity CLI 另出 8 段生活群聊、10 个提问时点，覆盖日常默契、真实缺口、部分撤回和多次更正。[群聊直觉测试与逐题实录](memory-wiki-intuition.md)

## 当前结果

**完整接入轮和共用原文检索视图的控制轮中，两组均有 9/9 题内容达标，8/9 题列齐必要出处。** 原有八道题的完整接入结果从修复前的 7/8 题内容达标、6/8 题同时答对且引齐，上升至 8/8 和 7/8。新增的一道五事项题，两组都答对且引齐五条原话。[原有八题与判据](../lab/memory-wiki/fixtures/antigravity.json) · [五事项题与判据](../lab/memory-wiki/fixtures/retrieval-five.json)

- **历史有效期。** 11 月 21 日 11:00 询问周六安排时，红色对讲机还有一小时到期。现在从原生目录检索、按版本回读到印象整理，都按 11:00 判断有效。两组均答出 10:00 红杉厅评审、12:00 交还对讲机、15:00 送校样替换页，并引用各自的原话。服务端独立回归还验证了生效前、生效瞬间、有效期内、排他截止瞬间、实时读取和其他会话的可见性。[业务时间契约](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/a32faca8c609264787957513a256115f18a381a1/docs/proposals/neuralcloud-memory-v2-architecture-and-data-contracts.md) · [Antigravity CLI 编写的服务回归](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/blob/a32faca8c609264787957513a256115f18a381a1/tests/historical_retrieval.py)
- **五个事项。** 新题同时问青鹭评审、蓝砂交接、云杉值班、银杏校样和冬令市集。两组各执行了五个主题检索词、打开五张原生卡片，增强组还打开五个专题。两组均回答了冬令市集的安排并引到该事项的群消息。默认上限应用于查询词、原生卡片和专题这三条渠道。每个原生查询最多返回五条候选，每题最多回读六条原话，问题涉及事项较少时按需读取。[检索与作答入口](../lab/memory-wiki/pilot.py)
- **冷藏箱交接。** 小严认领去南门取冷藏箱，后续记录又说明纸单放进绿色文件夹。按本次评审口径，日常交接默认采信相互吻合的认领和后续对话。两组都给出被采信的回答。原有冻结判据还要求引用最初那句“冷藏箱谁去领”，两组都少列了这一条。此题只在出处覆盖上扣分。
- **印象文档与用量。** 完整接入轮的问答输入量为原生组 34,865 tokens、增强组 45,759 tokens。增强组后台整理另有六次模型调用，输入 14,896、输出 2,630 tokens。两组的正确题数相同，本样本支持文档能发布、修订和回源，尚未显示问答准确率收益。

## 实验方法

原生组使用真实的 Java Memory v2、SQLite、CELLS 检索、L0 目录、L1 卡片和按版本读取的 L2 原文。增强组使用同一 JAR、相同模型、相同问答提示和检索额度。整理分支按当时已到达的消息和旧专题生成短索引及小专题，通过 `/v2/candidates` 登记派生记录，再用 `/v2/read` 与本地 Markdown 逐字节核对。主模型先读短索引，按需打开正文。[印象整理与双份发布](../lab/memory-wiki/wiki.py) · [Anthropic 研究](https://www.anthropic.com/research/components-of-agent-memory) · [Dreaming 公开示例](https://platform.claude.com/cookbook/managed-agents-cma-dreaming-with-a-dynamic-workflow)

完整接入轮让两组分别查自己的 v2 库。控制轮让两组共用原生库的原话候选，增强组仍从自己的库读取专题与原话。两轮复用同一套题并反转两组作答顺序，不合并样本数。第一时点只有两条群消息，第二时点已到达全部 24 条。两轮各包含 60 次模型请求。完整接入轮的六次新调用用于新增五事项题，其余 54 个返回来自本轮修复后相同请求的八题实跑。控制轮独立执行。原始日志保存在本机 `runs/memory-wiki-retrieval/`。离线 HTML 自带两轮回答、原话和文档快照。

题目与判据均由 Antigravity CLI 独立编写，日期、发言者和会话范围沿用冻结记录。整理模型只收到截至当前时点的材料，问题和评分标准不进入整理输入。作答模型只收到问题与可查材料。内容分检查可答状态、必需短语和禁用短语，引用分检查必要出处覆盖及实际回读。两项同时达标计为严格通过。[原题编写记录](../lab/memory-wiki/fixtures/authorship.json) · [新增回归编写记录](../lab/memory-wiki/fixtures/retrieval-authorship.json)

## 复跑

需要 JDK 21、Python 3.10 或以上和原型已配置的模型凭据。检索修复的 Memory 服务与原型分别保存在同一私有仓库的评审分支。以下命令假定修复版服务位于原型旁边的 `neuralcloud-memory` 目录。已有该目录时可用 `--memory` 指向另一个服务检出目录。[Memory 服务修订](https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype/commit/a32faca8c609264787957513a256115f18a381a1)

```powershell
# 首次准备服务检出目录
git clone --single-branch --branch codex/memory-v2-historical-retrieval https://github.com/QiuYuAkiGO/AttentionDrivenHarnessPrototype.git ../neuralcloud-memory

.\mvnw.cmd -q -f ../neuralcloud-memory/pom.xml verify
python -B -X utf8 lab/memory-wiki/pilot.py --native-view integrated --reverse-order --with-five-case --out runs/my-memory/integrated
python -B -X utf8 lab/memory-wiki/pilot.py --native-view shared --with-five-case --out runs/my-memory/shared
python -B -X utf8 lab/memory-wiki/report.py --integrated runs/my-memory/integrated --shared runs/my-memory/shared --out runs/my-memory/report.html
```

`--lookup-limit` 默认为 5。`--with-five-case` 在原有八题后追加跨五个事项的题目。每次复跑使用新输出目录和本机回环地址。运行协议记录服务提交、JAR、素材、判据和额度，回答轨迹区分执行的检索词、打开的卡片和专题、回读的原话与最终引用。

服务与配套 Stage 3/4 Harness `dc6500f` 的 20 组既有接口验收全部通过。另用当前对话实验分支的 Harness 验证时，更正与旧快照登记相遇的案例返回 HTTP 502；用修复前的 Memory 重跑也得到相同结果。
