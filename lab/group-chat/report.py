"""Read completed prototype traces and render the group-chat observation notebook."""

import argparse
import json
import os
from pathlib import Path

from replay import HERE, read, write


def observations(trace, sources):
    timeline, arrived, typing, issues = [], set(), set(), []
    models = set()
    for row in trace:
        kind, data, eid = row["kind"], row["data"], row["eventId"]
        item = {
            "kind": kind,
            "seq": row["seq"],
            "ms": row["elapsedMs"],
            "at": row["at"],
        }
        if eid in sources:
            item["event"] = eid
        if data.get("reportedModel"):
            models.add(data["reportedModel"])
        if kind == "arrival":
            src = sources[eid]
            arrived.add(eid)
            typing.discard((src["groupId"], src["sender"]))
        elif kind == "lab_typing":
            note = data["typing"]
            key = (note["groupId"], note["sender"])
            (typing.add if note["active"] else typing.discard)(key)
            item.update(note)
        elif kind in ("dispatch", "score_request"):
            messages = data["body"]["messages"]
            request = json.loads(messages[-1]["content"])["input"]
            if kind == "dispatch":
                raw = [request["event"], *request["updates"]]
                shared = json.loads(messages[1]["content"])
                item["priorReplies"] = list(
                    dict.fromkeys(a["eventId"] for a in shared["committed"])
                )
                item["typing"] = sorted(
                    s for g, s in typing if g == sources[eid]["groupId"]
                )
                item["inRoom"] = [
                    key
                    for key, src in sources.items()
                    if key in arrived and src["groupId"] == sources[eid]["groupId"]
                ]
            else:
                raw = [
                    m
                    for candidate in request["candidates"]
                    for m in [candidate["target"], *candidate.get("linkedMessages", [])]
                ]
            item["raw"] = list(dict.fromkeys(m["id"] for m in raw))
            if any(
                m["id"] not in arrived or sources[m["id"]]["text"] != m["text"]
                for m in raw
            ):
                issues.append(f"#{row['seq']} 请求中的原文与当时投递记录不相符")
        elif kind == "committed":
            item["value"] = data["action"]["value"]
        elif kind == "score_applied":
            item.update(
                status=data["state"],
                reason=data["score"]["reason"],
                contextOnly=data["score"].get("contextOnly", False),
            )
        elif kind in {
            "execution_rejected",
            "execution_error",
            "score_error",
            "score_retry",
        }:
            item["reason"] = data.get("error") or data.get("reason", "")
        else:
            continue
        timeline.append(item)
    return timeline, sorted(models), issues


def measure(check, sources, timeline):
    lookup = {(m["groupId"], m["id"]): eid for eid, m in sources.items()}
    members = [lookup[check["groupId"], m] for m in check["members"]]
    entries = [item for item in timeline if item.get("event") in members]
    tail = next(
        item
        for item in entries
        if item["kind"] == "arrival" and item["event"] == members[-1]
    )
    work = [item for item in entries if item["kind"] == "dispatch"]
    replies = [item for item in entries if item["kind"] == "committed"]
    expected, forbidden = check.get("mustContain", []), check.get("mustOmit", [])

    def misses(reply):
        return [token for token in expected if token not in reply]

    def obsolete(reply):
        return [token for token in forbidden if token in reply]

    needs_reply = check["status"] == "DONE"
    matches = [
        item["seq"]
        for item in replies
        if needs_reply
        and item["seq"] > tail["seq"]
        and not misses(item["value"])
        and not obsolete(item["value"])
    ]
    early_work = [r["seq"] for r in work if r["seq"] < tail["seq"]]
    early_replies = [r["seq"] for r in replies if r["seq"] < tail["seq"]]
    agrees = (
        len(replies) == 1 and bool(matches) and not early_work
        if needs_reply
        else not (replies or work)
    )
    first = work[0] if work else None
    return {
        "expected": check["status"],
        "group": check["groupId"],
        "members": members,
        "lastArrivalMs": tail["ms"],
        "lastArrivalSeq": tail["seq"],
        "firstDispatchMs": first["ms"] if first else None,
        "firstDispatchSeq": first["seq"] if first else None,
        "firstRaw": first["raw"] if first else [],
        "firstArrivedOutsideRaw": [
            eid
            for eid in members
            if first and eid in first["inRoom"] and eid not in first["raw"]
        ],
        "earlyDispatches": early_work,
        "earlyReplies": early_replies,
        "dispatchCount": len(work),
        "replySeqs": [r["seq"] for r in replies],
        "mustContain": expected,
        "mustOmit": forbidden,
        "matchingReplySeqs": matches,
        "lastMissing": misses(replies[-1]["value"] if replies else ""),
        "lastForbidden": obsolete(replies[-1]["value"] if replies else ""),
        "absentFromEveryReply": [
            token for token in expected if all(token not in r["value"] for r in replies)
        ],
        "agreement": agrees,
    }


def collect(base):
    manifest = read(base / "manifest.json")
    runs = []
    for meta in manifest["runs"]:
        folder = base / meta["path"]
        item = {
            **meta,
            "provider": manifest["provider"],
            "sha256": manifest["baselineSha256"],
            "folder": str(folder.resolve()),
        }
        if meta["exitCode"]:
            runs.append({**item, "evidence": "PROCESS_ERROR"})
            continue
        label = read(folder / "labels.json")
        with (folder / "trace.jsonl").open(encoding="utf-8") as fh:
            timeline, models, issues = observations(
                (json.loads(line) for line in fh), label["messages"]
            )
        info, state = read(folder / "run.json"), read(folder / "state.json")
        engine_errors = [
            e for e in timeline if e["kind"] in ("execution_error", "score_error")
        ]
        all_sent = set(label["messages"]) == {
            e["event"] for e in timeline if e["kind"] == "arrival"
        }
        if not all_sent:
            issues.append("到达记录缺少脚本中的消息")
        evidence = (
            "COMPLETE"
            if info["settled"]
            and info["allDelivered"]
            and not (issues or engine_errors)
            else "INCOMPLETE"
        )
        runs.append(
            {
                **item,
                "evidence": evidence,
                "endMs": info["endMs"],
                "start": read(folder / "input.json")["start"],
                "models": models,
                "clock": info["clock"],
                "tailMs": info["tailMs"],
                "issues": issues,
                "settled": info["settled"],
                "sources": label["messages"],
                "timeline": timeline,
                "tasks": {t["id"]: t["status"] for t in state["tasks"]},
                "episodes": [
                    measure(c, label["messages"], timeline) for c in label["checks"]
                ],
            }
        )
    return runs


def seconds(ms):
    return f"{ms / 1000:.2f}" if ms is not None else "—"


def scope(runs):
    completed = [r for r in runs if r["evidence"] == "COMPLETE"]
    expected = [e for r in completed for e in r["episodes"]]
    done = [e for e in expected if e["expected"] == "DONE"]
    nonwork = [e for e in expected if e["expected"] != "DONE"]
    return {
        "total": len(runs),
        "complete": len(completed),
        "labelled": len(expected),
        "done": len(done),
        "early": sum(bool(e["earlyDispatches"]) for e in done),
        "earlyReplies": sum(bool(e["earlyReplies"]) for e in done),
        "multiple": sum(len(e["replySeqs"]) > 1 for e in done),
        "postTail": sum(bool(e["matchingReplySeqs"]) for e in done),
        "single": sum(e["agreement"] for e in done),
        "observed": len(nonwork),
        "unsolicited": sum(bool(e["replySeqs"]) for e in nonwork),
    }


def markdown(runs, out):
    lines = [
        "# 群聊回放观察",
        "",
        (
            "同一份串行原型逐条接收普通消息。显式引用沿用原始回复关系，正在输入的信号只写入旁观日志。"
            "六个内置场景的原文和离线标注由 Antigravity CLI 编写。每轮使用独立账本和统一群助理目标。"
        ),
        "",
    ]
    for provider in dict.fromkeys(r["provider"] for r in runs):
        part = [r for r in runs if r["provider"] == provider]
        total = scope(part)
        lines += [
            f"## {'云端实测' if provider == 'cloud' else '本地模拟'}",
            "",
            (
                f"完整运行 {total['complete']}/{total['total']} 场。在 {total['done']} 段标为需交付的经历中，"
                f"{total['early']} 段在末条到达前开始执行，{total['earlyReplies']} 段在末条到达前已经回复，"
                f"{total['multiple']} 段产生多条回执。{total['postTail']} 段在末条到达后至少有一条回执符合指定字串。"
                f"另有 {total['unsolicited']}/{total['observed']} 段标为等待或闲聊的经历收到回复。"
            ),
            "",
        ]
        for r in part:
            rel = Path(os.path.relpath(r["folder"], out)).as_posix()
            lines += [
                f"### {r['title']} · 第 {r['round']} 轮 · 版本 {r['variant']}",
                "",
            ]
            if r["evidence"] != "COMPLETE":
                lines += ["本轮证据不完整，排除在汇总之外。", ""]
            if "episodes" not in r:
                lines += [f"[进程输出]({rel}/process.log)", ""]
                continue
            for e in r["episodes"]:
                ids = "、".join(r["sources"][i]["id"] for i in e["members"])
                flag = {"DONE": "一次成稿", "OBSERVED": "群友闲聊", "WAIT": "资料待补"}[
                    e["expected"]
                ]
                lines.append(
                    f"- {flag}（{ids}）。首次执行 {seconds(e['firstDispatchMs'])} 秒，末条到达 "
                    f"{seconds(e['lastArrivalMs'])} 秒，回执 {len(e['replySeqs'])} 条，其中提前 {len(e['earlyReplies'])} 条。"
                )
                if e["expected"] == "DONE" and (e["lastMissing"] or e["lastForbidden"]):
                    miss = "、".join(e["lastMissing"]) or "无"
                    old = "、".join(e["lastForbidden"]) or "无"
                    lines.append(
                        f"  末条回执缺少的指定字串为 {miss}。命中的排除字串为 {old}。"
                    )
            lines += [
                "",
                f"[投递输入]({rel}/input.json) · [原始逐条日志]({rel}/trace.jsonl) · [实际回执]({rel}/state.json)",
                "",
            ]
    lines += [
        "## 判读口径",
        "",
        (
            "开工取实际执行请求 dispatch，回复取已提交的 committed。评分请求单独展示。同毫秒内按原始日志序号判先后。"
            "一段经历的末条由独立标注确定，穿插的其他话题各算各的。模型每一步的原文取自实际请求中的 event 和 updates，历史回执另列。"
        ),
        "",
        (
            "“符合指定字串”只检查该段的一条回执是否含全部必含词并避开所有排除词。"
            "同义改写、否定句提到旧值、确认等待与交付成品需要结合回执阅读。等待和闲聊只在本轮观察窗口内判读。"
            "模型没有输出显式经历分组，页面以外部标注和可观察动作作比较。"
        ),
        "",
    ]
    return "\n".join(lines)


def render(bases, out):
    out.mkdir(parents=True, exist_ok=True)
    runs = [r for base in bases for r in collect(base)]
    if not runs:
        raise ValueError("没有已结束的运行记录")
    (out / "report.md").write_text(markdown(runs, out), encoding="utf-8")
    for r in runs:
        r["folder"] = Path(os.path.relpath(r["folder"], out)).as_posix()
    data = {
        "runs": runs,
        "totals": {
            p: scope([r for r in runs if r["provider"] == p])
            for p in dict.fromkeys(r["provider"] for r in runs)
        },
    }
    write(out / "observations.json", data)
    embedded = json.dumps(data, ensure_ascii=False, separators=(",", ":")).replace(
        "<", "\\u003c"
    )
    template = (HERE / "viewer.html").read_text(encoding="utf-8")
    template = template.replace(
        "<!--STYLES-->", (HERE / "viewer.css").read_text(encoding="utf-8")
    )
    template = template.replace(
        "<!--SCRIPTS-->", (HERE / "viewer.js").read_text(encoding="utf-8")
    )
    (out / "group-chat.html").write_text(
        template.replace("<!--OBSERVATIONS-->", embedded), encoding="utf-8"
    )
    print(json.dumps(data["totals"], ensure_ascii=False))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("runs", nargs="+", type=Path)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    render(args.runs, args.out.resolve())
