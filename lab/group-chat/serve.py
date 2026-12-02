"""Loopback viewer and free-form group chat backed by the original Studio HTTP API."""

import argparse
import json
import re
import subprocess
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Lock
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import ProxyHandler, Request, build_opener
from uuid import uuid4

from replay import PROJECT, nonempty, write
from report import observations


class LiveGroup:
    def __init__(self, args):
        self.args = args
        self.lock = Lock()
        self.opener = build_opener(ProxyHandler({}))
        self.studio = None
        self.base = None
        self.run = None
        self.group = None
        self.messages = {}
        self.typing = []
        self.active = set()

    def ensure_studio(self):
        if self.studio is not None and self.studio.poll() is None:
            return
        self.dir = self.args.out.resolve() / uuid4().hex
        self.dir.mkdir(parents=True)
        logfile = self.dir / "studio.log"
        cmd = [
            "java",
            "-Dfile.encoding=UTF-8",
            "-jar",
            str(self.args.jar.resolve()),
            "serve",
            "--port",
            "0",
            "--provider",
            self.args.provider,
            "--profile",
            "serial",
            "--out",
            str(self.dir),
        ]
        if self.args.config:
            cmd.extend(["--config", str(self.args.config.resolve())])
        with logfile.open("wb") as log:
            self.studio = subprocess.Popen(
                cmd,
                cwd=PROJECT,
                stdout=log,
                stderr=subprocess.STDOUT,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
        deadline = time.monotonic() + 15
        while self.studio.poll() is None and time.monotonic() < deadline:
            match = re.search(
                r"Attention Harness\s+(http://127\.0\.0\.1:\d+)",
                logfile.read_text(encoding="utf-8", errors="replace"),
            )
            if match:
                self.base = match[1]
                return
            time.sleep(0.07)
        self.close()
        raise ValueError(f"Studio 未能启动，见 {logfile}")

    def request(self, path, body=None):
        data = None if body is None else json.dumps(body, ensure_ascii=False).encode()
        req = Request(
            self.base + path, data=data, headers={"Content-Type": "application/json"}
        )
        try:
            with self.opener.open(req, timeout=15) as response:
                return json.load(response)
        except HTTPError as err:
            detail = json.load(err).get("error", "Studio 请求失败")
            raise ValueError(detail) from err

    def start(self, data):
        group = nonempty(data, "group").strip()
        self.ensure_studio()
        result = self.request(
            "/api/runs",
            {
                "scenario": "manual",
                "goal": "你是群里的个人助理，根据群成员的请求在群内给出有用的中文回复。",
            },
        )
        self.run, self.group = result["id"], group
        self.messages, self.typing, self.active = {}, [], set()
        self.start_at = result["state"]["asOf"]
        self.save_input()
        return {"id": self.run, "group": self.group, "provider": self.args.provider}

    def check_run(self, data):
        if not self.run or data.get("run") != self.run:
            raise ValueError("群聊已切换，请重新加入当前实验")

    def state(self, op="state"):
        return self.request(f"/api/runs/{self.run}/{op}")

    def pack(self):
        script = [
            {
                "atMs": m["atMs"],
                "groupMessage": {
                    k: v for k, v in m.items() if k not in ("atMs", "seq")
                },
                "_seq": m["seq"],
            }
            for m in self.messages.values()
        ]
        for mark in self.typing:
            script.append(
                {
                    "atMs": mark["ms"],
                    "_seq": mark["seq"],
                    "typing": {
                        "groupId": self.group,
                        "sender": mark["sender"],
                        "active": mark["active"],
                    },
                }
            )
        script.sort(key=lambda line: (line["atMs"], line["_seq"]))
        for line in script:
            del line["_seq"]
        variant = {"start": self.start_at, "script": script}
        return {
            "cases": [
                {"id": "manual-" + self.run, "title": self.group, "variants": [variant]}
            ]
        }

    def save_input(self):
        write(self.dir / self.run / "group-input.json", self.pack())

    def send(self, data):
        self.check_run(data)
        sender, text = nonempty(data, "sender").strip(), nonempty(data, "text").strip()
        eid = "m" + str(len(self.messages) + 1)
        event = {
            "id": eid,
            "source": f"群聊/{self.group}/{sender}",
            "type": "message",
            "text": text,
        }
        message = {"id": eid, "groupId": self.group, "sender": sender, "text": text}
        if data.get("replyTo"):
            if data["replyTo"] not in self.messages:
                raise ValueError("引用的群消息不存在")
            event["replyTo"] = message["replyTo"] = data["replyTo"]
        self.request(f"/api/runs/{self.run}/events", event)
        received = next(
            r
            for r in reversed(self.state("trace"))
            if r["kind"] == "arrival" and r["eventId"] == eid
        )
        self.messages[eid] = {
            **message,
            "atMs": received["elapsedMs"],
            "seq": received["seq"],
        }
        self.active.discard(sender)
        self.save_input()
        return {"id": eid}

    def type_signal(self, data):
        self.check_run(data)
        sender, active = nonempty(data, "sender").strip(), data["active"]
        if type(active) is not bool:
            raise ValueError("active 需要布尔值")
        if active != (sender in self.active):
            state = self.state()
            self.typing.append(
                {
                    "kind": "lab_typing",
                    "groupId": self.group,
                    "sender": sender,
                    "active": active,
                    "seq": state["seq"] + 0.5,
                    "ms": state["elapsedMs"],
                    "at": state["asOf"],
                }
            )
            (self.active.add if active else self.active.discard)(sender)
            self.save_input()
        return {"ok": True}

    def snapshot(self):
        if not self.run:
            return {"provider": self.args.provider, "id": None}
        history = self.state("trace")
        # Typing is an observation made between Studio rows. Keep it out of model requests.
        for note in self.typing:
            history.append(
                {
                    "seq": note["seq"],
                    "elapsedMs": note["ms"],
                    "at": note["at"],
                    "kind": "lab_typing",
                    "eventId": None,
                    "data": {
                        "typing": {k: note[k] for k in ("groupId", "sender", "active")}
                    },
                }
            )
        history.sort(key=lambda r: r["seq"])
        timeline, _, _ = observations(history, self.messages)
        return {
            "id": self.run,
            "group": self.group,
            "provider": self.args.provider,
            "sources": self.messages,
            "timeline": timeline,
            "pack": self.pack(),
            "elapsedMs": self.state()["elapsedMs"],
        }

    def close(self):
        if self.studio is not None and self.studio.poll() is None:
            self.studio.terminate()
            try:
                self.studio.wait(timeout=4)
            except subprocess.TimeoutExpired:
                self.studio.kill()
                self.studio.wait()


def serve(args):
    page = args.html.read_bytes()
    live = LiveGroup(args)

    class Handler(BaseHTTPRequestHandler):
        def reply(self, status, value, mime="application/json; charset=utf-8"):
            content = (
                value
                if isinstance(value, bytes)
                else json.dumps(value, ensure_ascii=False).encode()
            )
            self.send_response(status)
            self.send_header("Content-Type", mime)
            self.send_header("Content-Length", str(len(content)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(content)

        def do_GET(self):
            if self.path == "/":
                return self.reply(200, page, "text/html; charset=utf-8")
            if self.path == "/api/live":
                try:
                    with live.lock:
                        return self.reply(200, live.snapshot())
                except (ValueError, OSError) as err:
                    return self.reply(400, {"error": str(err)})
            self.reply(404, {"error": "未知路径"})

        def do_POST(self):
            origin = self.headers.get("Origin")
            if origin and urlsplit(origin).netloc != self.headers.get("Host"):
                return self.reply(403, {"error": "需要从当前实验页面发起请求"})
            actions = {
                "/api/live/start": live.start,
                "/api/live/send": live.send,
                "/api/live/typing": live.type_signal,
            }
            if self.path not in actions:
                return self.reply(404, {"error": "未知操作"})
            try:
                length = int(self.headers.get("Content-Length", 0))
                if (
                    self.headers.get_content_type() != "application/json"
                    or not 0 < length <= 65536
                ):
                    raise ValueError("需要有效 JSON 请求")
                data = json.loads(self.rfile.read(length))
                with live.lock:
                    self.reply(200, actions[self.path](data))
            except (KeyError, ValueError, OSError) as err:
                self.reply(400, {"error": str(err)})

        def log_message(self, fmt, *values):
            pass

    with ThreadingHTTPServer(("127.0.0.1", args.port), Handler) as server:
        print(f"http://127.0.0.1:{server.server_port}/", flush=True)
        try:
            server.serve_forever()
        finally:
            live.close()


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--html", type=Path, required=True)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument(
        "--jar", type=Path, default=PROJECT / "target" / "attention-harness.jar"
    )
    ap.add_argument("--config", type=Path)
    ap.add_argument("--provider", choices=("mock", "cloud"), default="mock")
    ap.add_argument("--port", type=int, default=0)
    serve(ap.parse_args())
