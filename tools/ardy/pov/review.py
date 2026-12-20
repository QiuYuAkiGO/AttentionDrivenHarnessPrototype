"""Build a local, read-only review from the MCP receipts, after the trial."""
from html import escape
import json
from pathlib import Path
import sys

from verify import read, verify

HEAD = """<!doctype html><html lang="zh-CN"><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Neon 的第一人称交互记录</title>
<style>
*{box-sizing:border-box}body{margin:0 auto;padding:34px 5vw 80px;max-width:1170px;background:#f6f7fa;
color:#142739;font:16px/1.65 "Segoe UI","Microsoft YaHei",sans-serif}
a{color:#145ea2;text-decoration:none}a:hover{text-decoration:underline}
nav{display:flex;flex-wrap:wrap;gap:16px;font-size:14px}
h1,h2{line-height:1.4;margin:10px 0}h1{font-size:clamp(26px,4vw,38px)}h2{font-size:22px}
section,header{background:white;padding:clamp(16px,3vw,32px);border:1px solid #dce3eb;border-radius:16px;margin:22px 0}
small,figcaption{color:#53687e;font-size:14px}b{color:#175b86}p{margin:10px 0 15px}
figure{margin:0;flex:1}img{display:block;width:100%;border-radius:8px;margin:6px 0}
.pair{display:flex;gap:12px}summary{cursor:pointer;color:#145ea2}
details{border-top:1px solid #dce3eb;padding-top:10px}
pre{white-space:pre-wrap;overflow-wrap:anywhere;font:14px/1.4 Consolas,monospace}
aside{padding:12px 16px;margin:14px 0;background:#edf4fa;border-radius:8px}
@media(max-width:580px){.pair{display:block}figure{margin-bottom:12px}}
</style><main id="top"><small>VRlite　 /　 Kimi LC04　 /　 Antigravity Neon</small>
<h1>第一人称交互记录</h1>"""


def picture(folder, caption):
    return (f'<figure><figcaption>{caption} · {folder}</figcaption>'
            f'<a href="{folder}/eyes.png"><img src="{folder}/eyes.png" '
            f'alt="Kimi 第一人称观察 {folder}"></a></figure>')


def generate(out):
    audit = verify(out)
    (out / "audit.json").write_text(json.dumps(audit, indent=2), encoding="utf-8")
    verdict = read(out / "verdict.json")
    actions = audit["actions"]
    client = read(out / "client.json")
    elapsed = (client["ended_ns"] - client["started_ns"]) / 1e9
    label = {"failed": "未完成", "uncertain": "无法确认", "achieved": "已完成"}[verdict["result"]]
    description = ""
    if audit["mode"] == "B":
        description = ("<p><b>方案 B　自然语言与连续姿态</b>　每段读取前一段末尾的身体状态，"
                       "最多沿用 60 帧。仅在动作终点施加可选空间约束。动作描述由 Neon 直接提供。</p>")
    parts = [HEAD, description, f"""<nav><a href="prompt.txt">原始提示词</a><a href="tools.json">工具定义</a>
    <a href="rpc.jsonl">MCP 时序与图片哈希</a><a href="audit.json">逐帧核对</a>
    <a href="client.json">客户端记录</a><a href="verdict.json">原始判断</a></nav>
    <header><small>{escape(client["model"])}　·　{elapsed:.1f} 秒　·　{len(actions)} 次动作　·　
    {audit['observations']} 张眼位图　·　{audit['frames']} 帧回传</small>
    <h2>Neon 判断为{label}</h2><p>{escape(verdict['goal'])}</p>
    <p>{escape(verdict['evidence'])}</p>
    <small>每次动作后的图取自 Kimi 双眼骨骼中点。观察和动作意图来自 Neon 的工具参数。
    服务器记录只用于事后复核。持有期间，画面按抓取瞬间的手腕偏移显示物体，手与控制器可能不重合。</small>
    </header>"""]
    parts.append("<nav>" + "".join(f'<a href="#s{x["step"]}">动作 {x["step"]}</a>' for x in actions) + "</nav>")
    for action in actions:
        num = action["step"]
        before = f"{int(num)-1:02d}"
        current = read(out / num / "call.json")
        args = current["arguments"]
        after = read(out / f"{int(num)+1:02d}" / "call.json")["arguments"]
        statement = after.get("seen", after.get("evidence", ""))
        fields = {"status": "服务器状态", "requested": "交互请求", "submitted": "执行指令",
                  "wrist_target_error_mm": "手腕目标误差（毫米）",
                  "held": "服务器持有物", "rendered_bottom_mm": "渲染箱底离地（毫米，负值为穿地）",
                  "controller_to_box_mm": "控制器到箱体的距离（毫米）",
                  "wrist_to_box_mm": "可见腕骨到箱体的距离（毫米）",
                  "wrist_to_controller_mm": "腕骨和控制器的偏差（毫米）"}
        notes = "　·　".join(f"{k} {escape(str(action[v]))}" for v, k in fields.items() if v in action)
        condition = ""
        if audit["mode"] == "B":
            condition = (f'<aside><small>ARDY 收到的原文　·　{action["history_frames"]} 帧历史　·　'
                         f'<a href="{num}/conditioning.json">文本和姿态核对记录</a></small><br>'
                         f'{escape(args["plan"]["description_en"])}</aside>')
        parts.append(f"""<section id="s{num}">
        <small>动作 {num}　·　ardy_motion　·　{action['matched']} 帧　·　<a href="#top">回到顶部</a></small>
        <h2>{escape(args['intent'])}</h2><p><b>行动前的观察　</b>{escape(args['seen'])}</p>
        {condition}<div class="pair">{picture(before, "行动前")}{picture(num, "行动后")}</div>
        <p><b>Neon 看到结果后　</b>{escape(statement)}</p>
        <aside><small>事后核对，未发送给 Neon</small><br>{notes}</aside>
        <details><summary>展开 Neon 的原始 MCP 参数</summary>
        <pre>{escape(json.dumps(current, ensure_ascii=False, indent=2))}</pre></details>
        <nav><a href="{num}/plan.json">ARDY 输入</a><a href="{num}/motion.json">关节序列</a>
        <a href="{num}/eyes.json">眼位与手腕</a><a href="{num}/world.json">服务器记录</a></nav>
        </section>""")
    (out / "review.html").write_text("".join(parts) + "</main></html>", encoding="utf-8")


if __name__ == "__main__":
    generate(Path(sys.argv[1]))
