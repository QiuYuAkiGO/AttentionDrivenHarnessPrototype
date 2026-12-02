"""Compare a TEN text detector with the existing group-chat episode annotations, offline."""

import argparse
import hashlib
import json
import os
import time
from collections import Counter
from pathlib import Path
from urllib.request import Request, urlopen

from replay import HERE, prepare, read, write

STATES = {"finished", "unfinished", "wait"}


def samples(variant, case_id, variant_index):
    _, sources = prepare(variant)
    labels = {}
    for check in variant["checks"]:
        members = check["members"]
        for i, local_id in enumerate(members):
            target = check["status"]
            if target == "DONE" and i < len(members) - 1:
                target = "PREFIX"
            labels[(check["groupId"], local_id)] = (target, members[0])
    seen = {}
    for msg in sources.values():
        group, local_id = msg["groupId"], msg["id"]
        key = (group, local_id)
        ancestry = []
        parent = msg.get("replyTo")
        while parent:
            ancestor = seen[(group, parent)]
            ancestry.append(ancestor)
            parent = ancestor.get("replyTo")
        seen[key] = msg
        target, first = labels[key]
        common = {
            "case": case_id,
            "variant": variant_index,
            "group": group,
            "id": local_id,
            "atMs": msg["atMs"],
            "sender": msg["sender"],
            "episodeFirst": first,
            "offlineTarget": target,
        }
        yield {
            **common,
            "format": "single",
            "inputIds": [local_id],
            "input": msg["text"],
        }
        if ancestry:
            chain = [*reversed(ancestry), msg]
            yield {
                **common,
                "format": "quoted",
                "inputIds": [m["id"] for m in chain],
                "input": "\n".join(f"{m['sender']}：{m['text']}" for m in chain),
            }


def model_request(text, model):
    # The system and user messages match the reference inference.py template.
    return {
        "model": model,
        "messages": [
            {"role": "system", "content": ""},
            {"role": "user", "content": text},
        ],
        "temperature": 0,
        "max_tokens": 1,
        "stream": False,
    }


def classify(endpoint, payload, token, timeout):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    request = Request(endpoint, data=body, headers=headers, method="POST")
    start = time.perf_counter()
    with urlopen(request, timeout=timeout) as response:
        result = json.load(response)
    elapsed_ms = round((time.perf_counter() - start) * 1000, 1)
    raw = result["choices"][0]["message"]["content"]
    state = raw.strip().lower() if isinstance(raw, str) else ""
    return {
        "raw": raw,
        "state": state if state in STATES else "unknown",
        "reportedModel": result.get("model"),
        "latencyMs": elapsed_ms,
    }


def metrics(rows):
    single = [r for r in rows if r["format"] == "single"]
    targets = Counter(r["offlineTarget"] for r in single)
    result = {
        "messages": len(single),
        "directQuoteMessages": len(rows) - len(single),
        "targets": targets,
        "requestsCompleted": sum("ten" in r for r in rows),
    }
    gaps = []
    previous = {}
    for r in single:
        key = (r["case"], r["variant"], r["group"])
        prior = previous.get(key)
        if prior and r["atMs"] - prior["atMs"] > 5000:
            gaps.append(
                {
                    "case": r["case"],
                    "variant": r["variant"],
                    "group": r["group"],
                    "before": prior["id"],
                    "after": r["id"],
                    "gapMs": r["atMs"] - prior["atMs"],
                }
            )
        previous[key] = r
    result["interMessageGapsOver5s"] = gaps
    if single and all("ten" in r for r in single):
        result["singleFinishedByTarget"] = {
            group: sum(
                r["offlineTarget"] == group and r["ten"]["state"] == "finished"
                for r in single
            )
            for group in targets
        }
        result["singleUnknown"] = sum(r["ten"]["state"] == "unknown" for r in single)
        result["prematureEpisodes"] = len(
            {
                (r["case"], r["variant"], r["group"], r["episodeFirst"])
                for r in single
                if r["offlineTarget"] == "PREFIX" and r["ten"]["state"] == "finished"
            }
        )
    return result


def run(args):
    if args.timeout <= 0:
        raise ValueError("timeout 必须为正数")
    paths = args.pack or sorted((HERE / "fixtures").glob("*.json"))
    rows, identities = [], set()
    for path in paths:
        for case in read(path)["cases"]:
            if case["id"] in identities:
                raise ValueError("重复的场景 ID")
            identities.add(case["id"])
            for index, variant in enumerate(case["variants"], 1):
                rows.extend(samples(variant, case["id"], index))
    if not rows:
        raise ValueError("没有可评估的已标注消息")
    args.out.mkdir(parents=True, exist_ok=True)
    if any(args.out.iterdir()):
        raise ValueError("请使用新的输出目录以保留原始记录")
    digests = {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in paths}
    protocol = {
        "modelRequested": args.model,
        "mode": "inference" if args.endpoint else "prepare-only",
        "fixtureSha256": digests,
    }
    write(args.out / "protocol.json", protocol)
    token = os.environ.get(args.key_env) if args.key_env else None
    if args.endpoint and args.key_env and not token:
        raise ValueError("指定的凭证环境变量为空")
    with (args.out / "observations.jsonl").open("w", encoding="utf-8") as stream:
        for row in rows:
            if args.endpoint:
                row["ten"] = classify(
                    args.endpoint,
                    model_request(row["input"], args.model),
                    token,
                    args.timeout,
                )
            stream.write(json.dumps(row, ensure_ascii=False) + "\n")
            stream.flush()
    result = metrics(rows)
    write(args.out / "summary.json", result)
    print(json.dumps(result, ensure_ascii=False))


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--pack", type=Path, action="append")
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--endpoint", help="已获准使用的 TEN chat/completions 完整地址")
    ap.add_argument("--model", default="TEN_Turn_Detection")
    ap.add_argument("--key-env", help="端点要求的凭证环境变量名")
    ap.add_argument("--timeout", type=float, default=30)
    run(ap.parse_args())
