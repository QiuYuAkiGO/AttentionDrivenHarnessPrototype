"""Local NeuralCloud Memory v2 process and the prototype's configured chat endpoint."""

import hashlib
import json
import os
import re
import secrets
import socket
import sqlite3
import subprocess
import time
from contextlib import contextmanager
from http.client import IncompleteRead
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import ProxyHandler, Request, build_opener

ROOT = Path(__file__).resolve().parents[2]
LOCAL_HTTP = build_opener(ProxyHandler({}))


def write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(
        json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )


def sha(data):
    return hashlib.sha256(data).hexdigest()


def ctx(scope, role="MASTER"):
    return {
        "character_id": "misty-dev",
        "session_id": scope,
        "conversation_id": scope,
        "actor_id": role,
        "role": role,
    }


class Memory:
    def __init__(self, url, token):
        self.url = url
        self.token = token
        self.refs = {}
        self.labels = {}

    def call(self, route, data=None):
        payload = (
            json.dumps(data, ensure_ascii=False).encode() if data is not None else None
        )
        req = Request(
            self.url + route,
            data=payload,
            headers={
                "Content-Type": "application/json",
                "Authorization": "Bearer " + self.token,
            },
        )
        try:
            with LOCAL_HTTP.open(req, timeout=20) as response:
                return json.load(response)
        except HTTPError as exc:
            raise RuntimeError(
                f"Memory {route}: {exc.code} {exc.read().decode()[:1000]}"
            ) from exc

    def ingest(self, row):
        data = dict(row)
        scope = data.pop("scope")
        label = data["event_id"]
        receipt = self.call(
            "ingest",
            dict(
                data,
                context=ctx(scope, "ROUTER"),
                kind="observation",
                source_instance="neuralcloud-java",
            ),
        )
        if receipt["status"] != "DURABLE":
            raise ValueError(receipt)
        ref = {k: receipt[k] for k in ("record_id", "revision")}
        self.refs[label] = ref
        self.labels[(ref["record_id"], ref["revision"])] = label
        return ref

    def read(self, scope, refs, at):
        if not refs:
            return []
        return self.call(
            "read",
            {
                "context": ctx(scope),
                "kind": "HISTORY",
                "use": "CITE",
                "as_of_valid": at,
                "targets": refs,
                "start": 0,
                "length": 16384,
            },
        )["items"]

    def source(self, item):
        ref = item.get("ref", {})
        label = self.labels.get((ref.get("record_id"), ref.get("revision")))
        if not label or item["status"] != "ONLINE":
            return None
        # Preserve v2's own subject, temporal fields, typed evidence and versioned references.
        return {"id": label, **item}

    def organize_cards(self, scope):
        while True:
            row = self.call(
                "organize", {"context": ctx(scope, "ORCHESTRATOR"), "limit": 64}
            )
            if row["organized_seq"] == row["read_seq"]:
                return
            if not row["processed"]:
                raise RuntimeError("Memory card organization made no progress")


@contextmanager
def service(jar, directory, restore=None):
    directory.mkdir(parents=True)
    if restore is not None:
        ledger = directory / "ledger"
        ledger.mkdir()
        with (
            sqlite3.connect(restore.as_uri() + "?mode=ro", uri=True) as origin,
            sqlite3.connect(ledger / "memory.sqlite") as copy,
        ):
            origin.backup(copy)
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
    token = secrets.token_urlsafe(36)
    config = directory / "memory.properties"
    config.write_text(
        f"port={port}\ndataDirectory=./ledger\ncharacterId=misty-dev\n"
        "sourceInstance=neuralcloud-java\naccessTokenEnv=NC_WIKI_PILOT_TOKEN\n"
        "retrievalMode=CELLS\norganizeIntervalSeconds=0\n",
        encoding="utf-8",
    )
    api = Memory(f"http://127.0.0.1:{port}/v2/", token)
    logpath = directory / "service.log"
    with logpath.open("wb") as log:
        proc = subprocess.Popen(
            ["java", "-jar", str(jar), "--config", str(config), "--stop-on-eof"],
            cwd=directory,
            stdin=subprocess.PIPE,
            stdout=log,
            stderr=log,
            env=dict(os.environ, NC_WIKI_PILOT_TOKEN=token),
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        try:
            for _ in range(150):
                if proc.poll() is not None:
                    raise RuntimeError(
                        logpath.read_text(encoding="utf-8", errors="replace")[-1800:]
                    )
                try:
                    api.health = api.call("health")
                    break
                except (URLError, ConnectionError):
                    time.sleep(0.08)
            else:
                raise TimeoutError(str(logpath))
            yield api
        finally:
            proc.stdin.close()
            try:
                proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.terminate()
                proc.wait(timeout=10)


class Chat:
    """Persist model input and usage for the comparison, excluding authorization headers."""

    def __init__(self, trace, previous_trace=None):
        self.trace = trace
        self.calls = []
        self.previous = {}
        self.reused_ms = 0
        if previous_trace:
            for line in previous_trace.read_text(encoding="utf-8").splitlines():
                entry = json.loads(line)
                if entry["finish"] == "stop":
                    self.previous[entry["tag"]] = entry
        config = ROOT / "attention.local.properties"
        props = {}
        if config.exists():
            for s in config.read_text(encoding="utf-8-sig").splitlines():
                if s.strip() and not s.lstrip().startswith(("#", "!")) and "=" in s:
                    k, val = s.split("=", 1)
                    props[k.strip()] = val.strip()

        def setting(k, default=""):
            return os.environ.get(k, props.get(k, default))

        self.url = setting(
            "ATTENTION_EXEC_URL", "https://api.deepseek.com/chat/completions"
        )
        self.model = setting("ATTENTION_EXEC_MODEL", "deepseek-flash")
        self.deepseek = urlsplit(self.url).hostname == "api.deepseek.com"
        if self.deepseek and self.model.lower() == "deepseek-v4.1-flash":
            self.model = "deepseek-flash"
        self.key = setting("ATTENTION_EXEC_KEY")
        if not self.key:
            path = setting("ATTENTION_EXEC_KEY_FILE", setting("ATTENTION_KEY_FILE"))
            if not path:
                raise ValueError("Configure ATTENTION_EXEC_KEY or ATTENTION_KEY_FILE")
            val = Path(path).read_text(encoding="utf-8-sig").strip()
            match = re.search(r"sk-[A-Za-z0-9_-]+", val)
            self.key = match.group() if match else val
        self.http = build_opener()

    def ask(self, tag, instruction, material, max_tokens=1000):
        messages = [
            {"role": "system", "content": instruction},
            {
                "role": "user",
                "content": json.dumps(
                    material, ensure_ascii=False, separators=(",", ":")
                ),
            },
        ]
        payload = {
            "model": self.model,
            "messages": messages,
            "temperature": 0,
            "max_tokens": max_tokens,
            "stream": False,
            "response_format": {"type": "json_object"},
        }
        if self.deepseek:
            payload["thinking"] = {"type": "disabled"}
        saved = self.previous.get(tag)
        if (
            saved
            and saved["model"] == self.model
            and saved["messages"] == messages
            and saved.get("max_tokens", max_tokens) == max_tokens
        ):
            self.reused_ms += saved["elapsed_ms"]
            return self.record(dict(saved, reused=True))
        req = Request(
            self.url,
            data=json.dumps(payload, ensure_ascii=False).encode(),
            headers={
                "Content-Type": "application/json",
                "Authorization": "Bearer " + self.key,
            },
        )
        start = time.monotonic()
        for attempt in range(3):
            try:
                with self.http.open(req, timeout=120) as response:
                    data = json.load(response)
                break
            except (
                HTTPError,
                URLError,
                TimeoutError,
                ConnectionError,
                IncompleteRead,
            ) as exc:
                if (
                    isinstance(exc, HTTPError)
                    and exc.code not in (408, 429, 500, 502, 503, 504)
                ) or attempt == 2:
                    raise
                time.sleep(2**attempt)
        choice = data["choices"][0]
        entry = {
            "tag": tag,
            "model": data["model"],
            "usage": data.get("usage", {}),
            "elapsed_ms": round((time.monotonic() - start) * 1000),
            "finish": choice.get("finish_reason"),
            "max_tokens": max_tokens,
            "messages": messages,
            "output": choice["message"]["content"],
        }
        return self.record(entry)

    def record(self, entry):
        self.calls.append(entry)
        with self.trace.open("a", encoding="utf-8") as f:
            f.write(json.dumps(entry, ensure_ascii=False) + "\n")
        if entry["finish"] != "stop":
            raise ValueError(f"{entry['tag']}: finish={entry['finish']}")
        return json.loads(entry["output"])
