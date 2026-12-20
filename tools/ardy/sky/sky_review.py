"""Review Sky Island evidence after the agent has submitted its own verdict."""
import hashlib
from html import escape
import json
import math
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "pov"))
from protocol import validate
from verify import read, require, verify_body
from server import write


def inspect(out, partial=False):
    client = read(out / "client.json")
    require(client["mode"] == "sky", "Not an island session")
    if partial:
        require(client["exit_code"] != 0 and not (out / "verdict.json").exists(), "Expected an unfinished session")
    else:
        require(client["exit_code"] == 0 and client["status"] == "SUCCESS", "Incomplete island session")
        require(read(out / "left.json")["code"] == 0, "Renderer shutdown failed")
    require(client["source_before"] == client["source_after"], "Kimi changed")
    events = [json.loads(s) for s in (out / "rpc.jsonl").read_bytes().splitlines()]
    require(any(e.get("client", {}).get("name") == "antigravity-client" for e in events)
            and not any("aborted" in e for e in events), "Incomplete MCP session")
    calls = [e for e in events if "call" in e]
    replies = [e for e in events if "reply" in e]
    require(calls[0]["call"] == "kimi_eyes" and (partial or calls[-1]["call"] == "visual_verdict")
            and len(calls) == len(replies) + int(not partial), "Unexpected tool order")
    previous, last_frame = None, None
    held = ""
    rows, moves = [], []
    origin = None
    for i, event in enumerate(calls):
        step = out / event["step"]
        call = read(step / "call.json")
        args = call["arguments"]
        require(call["name"] == event["call"] and call["id"] == event["rpc_id"], "MCP mismatch")
        validate(call["name"], args, "sky")
        if call["name"] == "visual_verdict":
            require(i == len(replies) and args == read(out / "verdict.json"), "Wrong verdict")
            break
        r = replies[i]
        next_ns = calls[i+1]["t_ns"] if i+1 < len(calls) else client["ended_ns"]
        require(r["reply"] == step.name and r["rpc_id"] == call["id"] and r["content"] == ["image/png"]
                and r["sha256"] == hashlib.sha256((step / "eyes.png").read_bytes()).hexdigest()
                and event["t_ns"] <= r["t_ns"] < next_ns, "Photo or order mismatch")
        state = read(step / "world.json")
        require(state["held_before"] == held and state["item_count"] > 0, "Lost carry state")
        require(last_frame is None or last_frame == state["frame_start"], "Missing Kimi pose")
        last_frame = state["frame_end"]
        require(state["frame_end"] - state["frame_start"] == state["frames"], "Pose count mismatch")
        data = dict(step=step.name, frames=state["frames"], op=state["op"], error=state["error"],
                    held=state["held"], committed=state["committed"])
        if args:
            if not partial:
                require(state["body_visible"] and len(list((step / "frames").glob("*.jpg"))) == state["frames"],
                        "Incomplete first-person recording")
            order = {k: args[k] for k in ("hand", "interaction", "point")}
            require(order == read(step / "request.json") and args["interaction"] == state["op"],
                    "Interaction changed")
            plan, clip = read(step / "plan.json"), read(step / "motion.json")
            require(plan == args["plan"] and clip["fps"] == 30 and clip["model"] == "ARDY-SOMA-RP-30FPS-Horizon60"
                    and state["frames"] == len(clip["frames"]) == (plan["duration_ms"] * 30 + 500) // 1000,
                    "Wrong ARDY motion")
            previous, stats = verify_body(step, plan, clip["frames"], previous)
            data.update(stats)
        if state["committed"]:
            require(1 <= state["contact_frame"] <= state["frames"], "Contact out of bounds")
            if state["op"] == "grab":
                require(not held and state["mode"] == "held" and state["contact_mm"] <= 135, "Bad grab")
                held = state["item"]
                origin = state["before_mm"]
            else:
                require(state["op"] == "release" and held == state["item"] and state["mode"] == "placed"
                        and state["contact_mm"] <= 200, "Bad release")
                moves.append(dict(item=held, name=state["label"], start_mm=origin, end_mm=state["after_mm"],
                                  distance_mm=round(math.dist(origin, state["after_mm"]))))
                held = ""
        require(held == state["held"], "Uncommanded transfer")
        rows.append(data)
    return dict(model=client["model"], partial=partial, steps=rows,
                poses=sum(t["frames"] for t in rows), held=held, moves=moves)


def generate(out, partial=False):
    audit = inspect(out, partial)
    write(out / "audit.json", audit)
    if partial:
        summary, goal, evidence = "未提交", "", "客户端提前结束。以下仅保留已收到回图的动作记录。"
        link = ""
    else:
        verdict = read(out / "verdict.json")
        summary = {"achieved": "已完成", "failed": "未完成", "uncertain": "不能确认"}[verdict["result"]]
        goal, evidence = escape(verdict["goal"]), escape(verdict["evidence"])
        link = '<a href="verdict.json">原始判断</a>　'
    video = ""
    if (out / "first-person.mp4").exists():
        video = ('<p><video controls playsinline preload="metadata" width="960" style="max-width:100%" '
                 'poster="00/eyes.png" src="first-person.mp4"></video></p>')
    transfers = "、".join(f'{escape(m["name"])} 移动 {m["distance_mm"]} 毫米' for m in audit["moves"])
    if not transfers:
        transfers = "尚未完成拿起再放下"
    if audit["held"]:
        transfers += "，结束时手中仍有物品"
    sections = []
    for row in audit["steps"]:
        key = row["step"]
        step = out / key
        args = read(step / "call.json")["arguments"]
        state = read(step / "world.json")
        details, notes = "", "首次观察"
        if args:
            intent, seen = escape(args["intent"]), escape(args["seen"])
            description = escape(args["plan"]["description_en"])
            notes = f"<b>行动前所见</b><p>{seen}</p><b>Neon 的目标</b><p>{intent}</p>"
            details = (f'<details><summary>查看 ARDY 输入与执行记录</summary><p lang="en">{description}</p>'
                       f'<p>接续 {row["history_frames"]} 帧，新增 {row["frames"]} 帧</p>'
                       f'<a href="{key}/call.json">MCP 请求</a>　<a href="{key}/conditioning.json">文本和历史</a>'
                       f'　<a href="{key}/world.json">Godot 记录</a></details>')
        op = {"grab": "尝试拿起", "release": "尝试放下", "none": "移动或观察"}[row["op"]]
        result = "手中有物品" if row["held"] else "手中无物品"
        if row["committed"]:
            result = ("已拿起" if row["op"] == "grab" else "已放下") + " " + escape(state["label"])
        if row.get("error"):
            reason = {"blocked": "被遮挡", "out_of_hand_range": "手未够到", "not_focused": "未选到物品",
                      "no_surface": "无落点", "empty_hand": "这只手为空", "hands_full": "手中已有物品",
                      "item_unavailable": "物品不可用"}.get(row["error"], row["error"])
            result += " · " + escape(reason)
        if "closest_mm" in state:
            result += f' · 最近 {state["closest_mm"]} 毫米'
        sections.append(f'<article id="s{key}"><div><a href="{key}/eyes.png"><img src="{key}/eyes.png" '
                        f'alt="Kimi 视角 {key}"></a></div><section><small>第 {key} 步</small>'
                        f'<h2>{op}</h2>{notes}<aside>场景核查　{result}</aside>{details}</section></article>')
    nav = "".join(f'<a href="#s{s["step"]}">{s["step"]}</a>' for s in audit["steps"])
    html = f"""<!doctype html><html lang="zh-CN"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>雾蓝庄园 · Kimi 第一人称交互</title>
<style>
*{{box-sizing:border-box}}body{{margin:auto;padding:36px 5vw;font:16px/1.65 'Microsoft YaHei',sans-serif;
max-width:1400px;background:#eff4f4;color:#172f3c}}h1,h2,p{{margin:0 0 12px}}h1{{font-size:clamp(26px,4vw,46px)}}
small,b,a,summary{{color:#00635e}}a{{text-underline-offset:4px}}summary{{cursor:pointer;margin-bottom:10px}}
article{{display:grid;grid-template-columns:minmax(0,1.5fr) 1fr;gap:24px;padding:18px;background:white;
margin:22px auto;border-radius:14px;scroll-margin-top:65px}}section{{padding:8px}}aside{{margin:14px 0;
padding:12px 14px;background:#e7f2f0;border-radius:8px;font-size:14px}}img{{width:100%;display:block;border-radius:8px}}
nav{{position:sticky;top:0;background:#eff4f4ee;padding:10px 0;display:flex;gap:18px;overflow:auto}}
@media(max-width:840px){{article{{grid-template-columns:1fr;gap:8px}}}}
</style><header><small>VRlite　/　天空岛　/　雾蓝庄园　·　{escape(audit['model'])}</small>
<h1>Kimi 眼中的拿放实验</h1><h2>Neon 看图判断　{summary}</h2>
<p>{goal}</p><p>{evidence}</p>
<aside>场景核查　{transfers}。共执行 {audit['poses']} 帧。Neon 每步仅收到下方第一人称原图。场景记录仅供事后核对。</aside>
{link}<a href="audit.json">执行核查</a>　<a href="rpc.jsonl">MCP 记录</a>{video}</header>
<nav>{nav}</nav>{''.join(sections)}</html>"""
    (out / "review.html").write_text(html, encoding="utf-8")


if __name__ == "__main__":
    generate(Path(sys.argv[1]), partial="--partial" in sys.argv[2:])
