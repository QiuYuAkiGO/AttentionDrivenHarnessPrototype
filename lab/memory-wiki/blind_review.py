"""Have fresh Antigravity CLI sessions assess anonymous replies to frozen chat cases."""

import argparse
import json
import secrets
import subprocess
import tempfile
from pathlib import Path

from intuition import load_intuition
from runtime import sha, write_json

VERDICTS = ("pass", "ambiguous", "fail")


def judge_batch(args, packet, out, longitudinal):
    ids = [entry["id"] for entry in packet]
    axes = ("history", "decision") if longitudinal else ("verdict",)
    direction = (
        "每份匿名回答分开评 history 和 decision。history 按 history_criteria 评阶段变化、先后和范围；"
        "decision 按 decision_criteria 评提问当天适用的决定或合理的不确定性。"
        "漏掉判据要求的关键变化记该项 fail，一个维度答对仍可能在另一个维度失分。"
        "理由中要说明丢失或误判的具体阶段或决定，原话优先。"
        if longitudinal
        else ""
    )
    prompt = (
        "请作为新会话中的独立评审，按普通群友在提问当时可以看到的原话，分别评每一份匿名回答。"
        "只使用下方给出的资料，不运行工具，不读取文件。每题的 A/B 顺序均经过打乱。"
        "按回答表达的意思判断，参考答案和理由帮助理解，不要求相同措辞。"
        "有效的日常默契应当采信，有实际冲突或缺口时可明确未知。"
        "若结论和涉及的事实正确，标 pass；若答错、把未定说成已定、过分拒答，或附加会误导群友的断言，标 fail；"
        "如现有原话确实容许多种解读且无法公平裁判，标 ambiguous，并解释歧义。"
        + direction
        + "每个 id 的 A、B 各给一个简短的中文理由，独立裁定，可以同分。不要修改题目或添加测试。\n"
        + json.dumps(packet, ensure_ascii=False, separators=(",", ":"))
    )
    fields = {
        "id": {"type": "string", "enum": ids},
        "alias": {"type": "string", "enum": ["A", "B"]},
        **{axis: {"type": "string", "enum": list(VERDICTS)} for axis in axes},
        "reason": {"type": "string"},
    }
    schema = {
        "type": "object",
        "required": ["decisions"],
        "properties": {
            "decisions": {
                "type": "array",
                "items": {
                    "type": "object",
                    "properties": fields,
                    "required": list(fields),
                },
            }
        },
    }
    write_json(out / "schema.json", schema)
    (out / "prompt.txt").write_bytes(prompt.encode())
    command = [
        args.agy,
        "--print",
        prompt,
        "--model",
        args.model,
        "--json-schema",
        str(out / "schema.json"),
        "--output-format",
        "json",
        "--print-timeout",
        "10m",
    ]
    with (
        tempfile.TemporaryDirectory() as cwd,
        (out / "raw.json").open("wb") as stdout,
        (out / "cli.log").open("wb") as stderr,
    ):
        subprocess.run(
            command, stdout=stdout, stderr=stderr, check=True, timeout=660, cwd=cwd
        )
    raw = (out / "raw.json").read_bytes()
    result = json.loads(raw)
    if result["status"] != "SUCCESS":
        raise ValueError("Antigravity did not complete the review")
    decisions = json.loads(result["response"])["decisions"]
    expected = {(key, alias) for key in ids for alias in ("A", "B")}
    if (
        len(decisions) != len(expected)
        or {(d["id"], d["alias"]) for d in decisions} != expected
    ):
        raise ValueError("incomplete or duplicate anonymous verdict")
    for d in decisions:
        if any(d[axis] not in VERDICTS for axis in axes) or not d["reason"].strip():
            raise ValueError("invalid verdict or empty reason")
        if longitudinal:
            d["verdict"] = max((d[axis] for axis in axes), key=VERDICTS.index)
    return decisions, {
        "conversation_id": result["conversation_id"],
        "raw_sha256": sha(raw),
        "prompt_sha256": sha(prompt.encode()),
        "questions": ids,
    }


def review(args):
    source = (args.run / "answers.json").read_bytes()
    protocol = json.loads((args.run / "protocol.json").read_bytes())
    events, cases, _, suite = load_intuition(protocol["suite"])
    longitudinal = suite["suite"] == "longitudinal"
    if protocol["case_sha256"] != suite["case_sha256"]:
        raise ValueError("these answers use a different suite")
    rows = json.loads(source)
    arms = ("native", "wiki")
    answers = {(r["id"], r["arm"]): r["answer"] for r in rows}
    if set(answers) != {(q["id"], arm) for q in cases for arm in arms} or len(
        answers
    ) != len(rows):
        raise ValueError("expected one answer per case and arm")
    first = [arms[i % 2] for i in range(len(cases))]
    secrets.SystemRandom().shuffle(first)
    assignment, packets, next_batch = {}, {}, {}
    for case, first_arm in zip(cases, first):
        key = case["id"]
        order = {"A": first_arm, "B": next(a for a in arms if a != first_arm)}
        assignment[key] = order
        entry = {
            "id": key,
            "room": case["room"],
            "at": case["at"],
            "chat": [
                {
                    "id": e["event_id"],
                    "at": e["occurred_at"],
                    "speaker": e["speaker"],
                    "text": e["content"],
                    "reply_to": e.get("reply_event"),
                }
                for e in events[case["start"] : case["after"]]
                if e["scope"] == case["scope"]
            ],
            "question": case["question"],
            "reference": case["expected"],
            "rationale": case["rationale"],
            "answers": {alias: answers[key, arm] for alias, arm in order.items()},
        }
        batch = 0
        if longitudinal:
            for field in ("history_criteria", "decision_criteria"):
                entry[field] = case[field]
            # Earlier answers cannot be judged in a session that sees the same story's future.
            batch = next_batch.get(case["start"], 0)
            next_batch[case["start"]] = batch + 1
        packets.setdefault(batch, []).append(entry)
    out = args.out.resolve()
    out.mkdir(parents=True, exist_ok=False)
    write_json(out / "assignment.json", assignment)
    version = subprocess.check_output([args.agy, "--version"], text=True).strip()
    judgments = {key: {} for key in assignment}
    sessions = []
    for batch, packet in packets.items():
        dest = out / f"round-{batch + 1}" if longitudinal else out
        decisions, provenance = judge_batch(args, packet, dest, longitudinal)
        sessions.append(provenance)
        for d in decisions:
            key, alias = d.pop("id"), d.pop("alias")
            judgments[key][assignment[key][alias]] = d
        print(
            f"reviewed {len(decisions)} anonymous answers in round {batch + 1}",
            flush=True,
        )
    write_json(
        out / "review.json",
        {
            "reviewer": "Antigravity CLI",
            "version": version,
            "model": args.model,
            **({"sessions": sessions} if longitudinal else sessions[0]),
            "case_sha256": suite["case_sha256"],
            "answers_sha256": sha(source),
            "assignment_sha256": sha((out / "assignment.json").read_bytes()),
            "judgments": judgments,
        },
    )
    print(f"{len(rows)} verdicts in {out / 'review.json'}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", type=Path, required=True)
    parser.add_argument(
        "--out", type=Path, required=True, help="new directory for this blind review"
    )
    parser.add_argument("--agy", default="agy", help="Antigravity executable")
    parser.add_argument("--model", default="gemini-4-neon-medium")
    review(parser.parse_args())
