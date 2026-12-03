"""Replay a frozen final-checkpoint case with its original routing decisions and another native lookup budget."""

import argparse
import json
from pathlib import Path
from urllib.parse import quote

from pilot import answer, case_suite, grade, positive_limit
from runtime import ROOT, Chat, service, sha, write_json
from wiki import Wiki


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def replay(args):
    source, out = args.source.resolve(), args.out.resolve()
    repo = args.memory.resolve()
    protocol = read(source / "protocol.json")
    page_limit = protocol.get("lookup_limit", 2)
    corpus = read(repo / "tests/fixtures/stage34-zh.json")["events"]
    case = next(
        c for c in case_suite(protocol.get("extra_case_sha256")) if c["id"] == args.case
    )
    if case["after"] != len(corpus) or protocol.get("native_view") != "integrated":
        raise ValueError("this replay restores the final integrated checkpoint")
    jar = repo / "target/neuralcloud-memory-2.0.0-SNAPSHOT.jar"
    if sha(jar.read_bytes()) != protocol["jar_sha256"]:
        raise ValueError("the service build changed")
    previous = {
        r["arm"]: r for r in read(source / "answers.json") if r["id"] == args.case
    }
    scope = case["scope"]
    dest = source / "wiki" / str(case["after"]) / quote(scope, safe="")
    out.mkdir(parents=True)
    model = Chat(out / "model.jsonl")
    result = {}
    for arm, db in (("native", "native-db"), ("wiki", "wiki-db")):
        with service(jar, out / db, source / db / "ledger/memory.sqlite") as store:
            # Idempotent receipts rebind native message labels to the exact original record revisions.
            for event in corpus:
                store.ingest(event)
            wiki = None
            if arm == "wiki":
                wiki = Wiki(store, model, out)
                wiki.state[scope] = {
                    "dest": dest,
                    "files": read(dest / "manifest.json")["files"],
                }
            row = answer(
                store,
                store,
                wiki,
                model,
                {k: case[k] for k in ("id", "scope", "question")},
                protocol["checkpoints"][str(case["after"])],
                arm,
                frozen_plan=previous[arm]["plan"],
                lookup_limit=args.limit,
                page_limit=page_limit,
            )
            row["grade"] = grade(row, case)
            result[arm] = row
    write_json(
        out / "result.json",
        {
            "case": case["id"],
            "native_limit": args.limit,
            "wiki_page_limit": page_limit,
            "frozen_source_run": source.name,
            "arms": result,
        },
    )
    for arm, row in result.items():
        print(arm, row["grade"], row["cited"], flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, required=True)
    parser.add_argument("--case", required=True)
    parser.add_argument("--limit", type=positive_limit, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument(
        "--memory", type=Path, default=ROOT.parent / "neuralcloud-memory"
    )
    replay(parser.parse_args())
