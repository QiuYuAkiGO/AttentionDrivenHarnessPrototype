"""Have a fresh Antigravity CLI session assess anonymous replies to the frozen chat cases."""

import argparse
import json
import secrets
import subprocess
import tempfile
from pathlib import Path

from intuition import load_intuition
from runtime import sha, write_json


def review(args):
    events, cases, _, suite = load_intuition()
    source = (args.run / "answers.json").read_bytes()
    protocol = json.loads((args.run / "protocol.json").read_bytes())
    if protocol["case_sha256"] != suite["case_sha256"]:
        raise ValueError("these answers use a different suite")
    rows = json.loads(source)
    answers = {(r["id"], r["arm"]): r["answer"] for r in rows}
    arms = ("native", "wiki")
    if set(answers) != {(q["id"], arm) for q in cases for arm in arms} or len(
        answers
    ) != len(rows):
        raise ValueError("expected one answer per case and arm")
    first = [arms[i % 2] for i in range(len(cases))]
    secrets.SystemRandom().shuffle(first)
    assignment, packet = {}, []
    for case, first_arm in zip(cases, first):
        key = case["id"]
        order = {"A": first_arm, "B": next(a for a in arms if a != first_arm)}
        assignment[key] = order
        packet.append(
            {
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
        )
    prompt = (
        "请作为新会话中的独立评审，按普通群友在提问当时可以看到的原话，分别评每一份匿名回答。"
        "只使用下方给出的资料，不运行工具，不读取文件。每题的 A/B 顺序均经过打乱。"
        "按回答表达的意思判断，参考答案和理由帮助理解，不要求相同措辞。"
        "有效的日常默契应当采信，有实际冲突或缺口时可明确未知。"
        "若结论和涉及的事实正确，标 pass；若答错、把未定说成已定、过分拒答，或附加会误导群友的断言，标 fail；"
        "如现有原话确实容许多种解读且无法公平裁判，标 ambiguous，并解释歧义。"
        "每个 id 的 A、B 各给一个简短的中文理由，独立裁定，可以同分。不要修改题目或添加测试。\n"
        + json.dumps(packet, ensure_ascii=False, separators=(",", ":"))
    )
    fields = {
        "id": {"type": "string", "enum": list(assignment)},
        "alias": {"type": "string", "enum": ["A", "B"]},
        "verdict": {"type": "string", "enum": ["pass", "fail", "ambiguous"]},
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
    out = args.out.resolve()
    out.mkdir(parents=True, exist_ok=False)
    write_json(out / "assignment.json", assignment)
    write_json(out / "schema.json", schema)
    (out / "prompt.txt").write_bytes(prompt.encode())
    version = subprocess.check_output([args.agy, "--version"], text=True).strip()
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
    if len(decisions) != len(rows) or {(d["id"], d["alias"]) for d in decisions} != {
        (key, alias) for key, order in assignment.items() for alias in order
    }:
        raise ValueError("incomplete or duplicate anonymous verdict")
    judgments = {key: {} for key in assignment}
    for d in decisions:
        if d["verdict"] not in fields["verdict"]["enum"] or not d["reason"].strip():
            raise ValueError("invalid verdict or empty reason")
        judgments[d["id"]][assignment[d["id"]][d["alias"]]] = {
            "verdict": d["verdict"],
            "reason": d["reason"],
        }
    write_json(
        out / "review.json",
        {
            "reviewer": "Antigravity CLI",
            "version": version,
            "model": args.model,
            "conversation_id": result["conversation_id"],
            "case_sha256": suite["case_sha256"],
            "answers_sha256": sha(source),
            "prompt_sha256": sha(prompt.encode()),
            "raw_sha256": sha(raw),
            "assignment_sha256": sha((out / "assignment.json").read_bytes()),
            "judgments": judgments,
        },
    )
    print(f"{len(decisions)} verdicts in {out / 'review.json'}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", type=Path, required=True)
    parser.add_argument(
        "--out", type=Path, required=True, help="new directory for this blind review"
    )
    parser.add_argument("--agy", default="agy", help="Antigravity executable")
    parser.add_argument("--model", default="gemini-4-neon-medium")
    review(parser.parse_args())
