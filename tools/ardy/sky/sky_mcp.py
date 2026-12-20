"""Single-room MCP stdio worker. Only the framebuffer is exposed to the client."""
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import subprocess
import sys
import time

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "pov"))
from server import Trial, main, write


class IslandTrial(Trial):
    def start(self):
        c = self.config
        startup = None
        if os.name == "nt":
            startup = subprocess.STARTUPINFO()
            startup.dwFlags |= subprocess.STARTF_USESHOWWINDOW
            startup.wShowWindow = subprocess.SW_HIDE
        self.actor = subprocess.Popen(
            [c["godot"], "--path", c["project"], "--log-file", str(self.out / "godot.log"),
             "--audio-driver", "Dummy", "--resolution", "960x640", "--position", "-4800,-3400",
             "--max-fps", "60", "--disable-vsync", "--", "--no-registry", "--record-eyes"]
            + (["--salon"] if c["salon"] else []),
            env=dict(os.environ, ARDY_ROOM=str(self.out)), stdin=subprocess.DEVNULL,
            stdout=sys.stderr, stderr=sys.stderr, startupinfo=startup,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        self.stack.callback(self.leave)
        worker = self.stack.enter_context(ThreadPoolExecutor(max_workers=1))
        self.body = worker.submit(self.load_text_body)

    def leave(self):
        if self.actor is None:
            return
        (self.out / "stop").touch()
        try:
            code = self.actor.wait(timeout=12)
        except subprocess.TimeoutExpired:
            self.actor.kill()
            code = self.actor.wait()
        write(self.out / "left.json", {"code": code})
        self.actor = None

    def move(self, step, args):
        write(step / "plan.json", args["plan"])
        motion = self.body.result().generate(args["plan"], step)
        (step / "motion.json").write_bytes(json.dumps(
            motion, separators=(",", ":"), allow_nan=False).encode())
        self.motions += 1

    def capture(self, step):
        args = json.loads((step / "call.json").read_bytes())["arguments"]
        order = {k: args[k] for k in ("hand", "point", "interaction")} if args else {"interaction": "none"}
        write(step / "request.tmp", order)
        (step / "request.tmp").replace(step / "request.json")
        deadline = time.monotonic() + 65
        while not (step / "ready").is_file():
            if self.actor.poll() is not None or time.monotonic() > deadline:
                raise RuntimeError("Sky Island renderer stopped responding. Check godot.log.")
            time.sleep(.035)
        return (step / "eyes.png").read_bytes()


if __name__ == "__main__":
    main(IslandTrial)
