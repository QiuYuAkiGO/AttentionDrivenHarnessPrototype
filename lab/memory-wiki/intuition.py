"""Translate independently authored chat fixtures into the pilot's events and checkpoints."""

import json
from datetime import datetime
from pathlib import Path

from runtime import sha

FIXTURES = Path(__file__).resolve().parent / "fixtures"


def instant(text):
    value = datetime.fromisoformat(text)
    if value.utcoffset() is None:
        raise ValueError(f"timestamp without a timezone: {text}")
    return value


def load_intuition():
    source = (FIXTURES / "intuition.json").read_bytes()
    author = json.loads((FIXTURES / "intuition-authorship.json").read_bytes())
    if sha(source) != author["fixture_sha256"]:
        raise ValueError("the frozen Antigravity scenarios changed")
    scenarios = json.loads(source)["scenarios"]
    corpus, cases, clocks = [], [], {}
    for number, scenario in enumerate(scenarios, 1):
        start = len(corpus)
        messages = scenario["events"]
        prefix = f"it{number:02d}"
        rooms = {
            name: f"console:{prefix}r{index}"
            for index, name in enumerate(dict.fromkeys(m["room"] for m in messages), 1)
        }
        times = [instant(m["at"]) for m in messages]
        if not messages or times != sorted(times):
            raise ValueError(f"{scenario['id']}: messages are not in arrival order")
        for seq, message in enumerate(messages, 1):
            room = message["room"]
            event = {
                "event_id": f"{prefix}m{seq:02d}",
                "scope": rooms[room],
                "source_venue": room,
                "speaker": message["speaker"],
                "occurred_at": message["at"],
                "topic": message["topic"],
                "content": message["text"],
            }
            parent = message["reply_to"]
            if parent:
                if not 1 <= parent < seq or messages[parent - 1]["room"] != room:
                    raise ValueError(
                        f"{scenario['id']}: invalid reply at message {seq}"
                    )
                event["reply_event"] = corpus[start + parent - 1]["event_id"]
            corpus.append(event)

        for index, check in enumerate(scenario["checks"], 1):
            after, at, room = check["after"], instant(check["at"]), check["room"]
            if not 1 <= after <= len(times) or at < times[after - 1]:
                raise ValueError(f"{check['id']}: checkpoint precedes its evidence")
            if after < len(times) and at >= times[after]:
                raise ValueError(f"{check['id']}: later messages already arrived")
            step = start + after
            if step in clocks and instant(clocks[step]) != at:
                raise ValueError(f"{check['id']}: conflicting clocks at one checkpoint")
            clocks[step] = check["at"]
            evidence_sets = []
            for numbers in check["evidence_sets"]:
                if not 1 <= len(numbers) <= 6 or len(numbers) != len(set(numbers)):
                    raise ValueError(f"{check['id']}: invalid evidence set")
                if any(
                    not 1 <= n <= after or messages[n - 1]["room"] != room
                    for n in numbers
                ):
                    raise ValueError(f"{check['id']}: future or foreign evidence")
                evidence_sets.append(
                    [corpus[start + n - 1]["event_id"] for n in numbers]
                )
            if not evidence_sets:
                raise ValueError(f"{check['id']}: missing evidence alternatives")
            # Descriptive titles, answers and rubrics are for offline grading and the report.
            # The model sees neutral case/scope identifiers, message metadata and the question.
            cases.append(
                {
                    **check,
                    "id": f"{prefix}q{index}",
                    "author_id": check["id"],
                    "title": scenario["title"],
                    "scope": rooms[room],
                    "start": start,
                    "after": step,
                    "evidence": evidence_sets[0],
                    "evidence_sets": evidence_sets,
                }
            )
    return (
        corpus,
        cases,
        clocks,
        {
            "suite": "intuition",
            "scenarios": len(scenarios),
            "case_sha256": sha(source),
            "author": author,
        },
    )
