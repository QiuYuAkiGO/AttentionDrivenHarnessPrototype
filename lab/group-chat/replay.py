"""Deliver group messages to an unchanged Attention Harness JAR, one message at a time."""

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
PROJECT = HERE.parents[1]


def read(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def write(path, value):
    path.write_text(
        json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )


def nonempty(obj, key):
    value = obj[key]
    if not isinstance(value, str) or not value.strip():
        raise ValueError(f"需要非空字符串 {key}")
    return value


def prepare(variant):
    # Assign opaque IDs. Only a quote actually present in the chat creates a link.
    ids, sources, deliveries = {}, {}, []
    previous = -1
    for line in variant["script"]:
        at = line["atMs"]
        if type(at) is not int or at < 0 or at < previous:
            raise ValueError("atMs 必须是单调非负整数")
        previous = at
        if ("typing" in line) == ("groupMessage" in line):
            raise ValueError("每次投递必须恰有一种输入")
        if "typing" in line:
            note = line["typing"]
            if type(note["active"]) is not bool:
                raise ValueError("typing.active 需要布尔值")
            deliveries.append(
                {
                    "atMs": at,
                    "typing": {
                        "groupId": nonempty(note, "groupId"),
                        "sender": nonempty(note, "sender"),
                        "active": note["active"],
                    },
                }
            )
            continue
        msg = line["groupMessage"]
        group, local = nonempty(msg, "groupId"), nonempty(msg, "id")
        key = (group, local)
        if key in ids:
            raise ValueError(f"同群内消息 ID 重复 {key}")
        event_id = f"m{len(ids) + 1}"
        event = {
            "id": event_id,
            "type": "message",
            "source": f"群聊/{group}/{nonempty(msg, 'sender')}",
            "text": nonempty(msg, "text"),
        }
        if msg.get("replyTo") is not None:
            ref = (group, nonempty(msg, "replyTo"))
            if ref not in ids:
                raise ValueError(f"被引用的同群消息尚未出现 {ref}")
            event["replyTo"] = ids[ref]
        if "isCritical" in msg:
            if type(msg["isCritical"]) is not bool:
                raise ValueError("isCritical 需要布尔值")
            event["isCritical"] = msg["isCritical"]
        ids[key] = event_id
        sources[event_id] = {"atMs": at, **msg}
        deliveries.append({"atMs": at, "event": event})
    if not sources:
        raise ValueError("回放必须包含至少一条群消息")
    labelled = set()
    for check in variant.get("checks", []):
        if check.get("op") != "groupEpisode" or check.get("status") not in {
            "DONE",
            "WAIT",
            "OBSERVED",
        }:
            raise ValueError("不支持的离线标注")
        members = [(nonempty(check, "groupId"), m) for m in check["members"]]
        if (
            not members
            or any(m not in ids or m in labelled for m in members)
            or len(set(members)) != len(members)
        ):
            raise ValueError(f"无效或交叠的标注成员 {members}")
        if [ids[m] for m in members] != sorted(
            (ids[m] for m in members), key=lambda s: int(s[1:])
        ):
            raise ValueError("标注成员须按消息到达顺序排列")
        for field in ("mustContain", "mustOmit"):
            if not isinstance(check.get(field, []), list) or any(
                not isinstance(t, str) or not t for t in check.get(field, [])
            ):
                raise ValueError(f"无效的文本核对字段 {field}")
        labelled.update(members)
    if variant.get("checks") and labelled != ids.keys():
        raise ValueError("标注须覆盖每条消息；未标注回放可省略 checks")
    return {"start": nonempty(variant, "start"), "deliveries": deliveries}, sources


def run(args):
    packs = args.pack or sorted((HERE / "fixtures").glob("*.json"))
    cases = {}
    for path in packs:
        for case in read(path)["cases"]:
            key = nonempty(case, "id")
            if (
                not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]{0,95}", key)
                or key in cases
                or not case["variants"]
            ):
                raise ValueError(f"无效或重复的场景 ID {key}")
            cases[key] = case
    if not cases:
        raise ValueError("找不到群聊记录")
    selected = args.case or list(cases)
    if len(set(selected)) != len(selected) or any(k not in cases for k in selected):
        raise ValueError("场景选择重复或不存在")
    jobs = [
        (cases[key], index, *prepare(variant), variant.get("checks", []))
        for key in selected
        for index, variant in enumerate(cases[key]["variants"], start=1)
    ]
    if args.rounds < 1 or not 0 <= args.tail_ms < args.timeout_ms:
        raise ValueError("轮数、观察窗口或超时无效")
    if not args.jar.is_file():
        raise ValueError("缺少原型 JAR，请在项目根目录运行 .\\mvnw.cmd package")
    if args.config is not None and not args.config.is_file():
        raise ValueError("找不到配置文件")
    out = args.out.resolve()
    out.mkdir(parents=True, exist_ok=True)
    if any(out.iterdir()):
        raise ValueError("输出目录需要为空，以保留已有的现场记录")
    jar = out / "baseline.jar"
    shutil.copyfile(args.jar, jar)
    classes = out / "observer-classes"
    classes.mkdir()
    subprocess.run(
        [
            "javac",
            "-encoding",
            "UTF-8",
            "-cp",
            str(jar),
            "-d",
            str(classes),
            str(HERE / "GroupChatProbe.java"),
        ],
        check=True,
    )
    manifest = {
        "baselineSha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
        "provider": args.provider,
        "profile": "serial",
        "rounds": args.rounds,
        "packs": {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in packs},
        "runs": [],
    }
    write(out / "manifest.json", manifest)
    for round_no in range(1, args.rounds + 1):
        for case, index, wire, sources, checks in jobs:
            rel = f"{case['id']}/variant-{index}/round-{round_no}"
            dest = out / rel
            dest.mkdir(parents=True)
            write(dest / "input.json", wire)
            write(dest / "labels.json", {"messages": sources, "checks": checks})
            print(
                f"{args.provider} {round_no}/{args.rounds} {case['id']} v{index}",
                flush=True,
            )
            cmd = [
                "java",
                "-Dfile.encoding=UTF-8",
                "-cp",
                os.pathsep.join(map(str, (classes, jar))),
                "dev.attention.GroupChatProbe",
                str(dest / "input.json"),
                str(dest),
                args.provider,
                str(args.config.resolve()) if args.config else "-",
                str(args.tail_ms),
                str(args.timeout_ms),
            ]
            # The model-facing process gets only the timed inputs and the normal runtime configuration.
            with (dest / "process.log").open("w", encoding="utf-8") as log:
                result = subprocess.run(
                    cmd, cwd=PROJECT, stdout=log, stderr=subprocess.STDOUT, check=False
                )
            entry = {
                "caseId": case["id"],
                "title": case["title"],
                "variant": index,
                "round": round_no,
                "path": rel,
                "exitCode": result.returncode,
            }
            manifest["runs"].append(entry)
            write(out / "manifest.json", manifest)
            if result.returncode:
                print(
                    f"运行失败，见 {dest / 'process.log'}", file=sys.stderr, flush=True
                )
    return int(any(entry["exitCode"] for entry in manifest["runs"]))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--provider", choices=("mock", "cloud"), default="mock")
    parser.add_argument("--config", type=Path)
    parser.add_argument(
        "--jar", type=Path, default=PROJECT / "target" / "attention-harness.jar"
    )
    parser.add_argument("--pack", type=Path, action="append")
    parser.add_argument("--case", action="append")
    parser.add_argument("--rounds", type=int, default=1)
    parser.add_argument("--tail-ms", type=int, default=10000)
    parser.add_argument("--timeout-ms", type=int, default=150000)
    parser.add_argument("--out", type=Path, required=True)
    sys.exit(run(parser.parse_args()))
