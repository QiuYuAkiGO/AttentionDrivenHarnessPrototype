"""Line-delimited MCP stdio. Start a private yard only on the first tool call."""
import contextlib
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import time
import traceback

from protocol import ROOT, photo, tools_for, validate

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))


class RequestError(ValueError):
    pass


def write(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2, allow_nan=False), encoding="utf-8")


def controller(args, state):
    # A speculative grip with an invalid handle must not disconnect the actor.
    # Execute exactly the same motion. A missed grip has no effect on the prop.
    op = args["interaction"]
    key = "box-" + str(args["object_id"])
    support = "box-" + str(args["support_id"]) if args["support_id"] else ""
    owner = state["props"].get(key, {}).get("owner")
    mine = state["self"]["id"]
    legal = ((op == "grab" and owner == 0 and not any(
        p["owner"] == mine for p in state["props"].values())) or
        (op == "release" and owner == mine and
         (not support or state["props"].get(support, {}).get("owner") == 0)))
    if not legal:
        return dict(op="move")
    return dict(op=op, prop=key, support=support, hand=1 if args["hand"] == "left" else 2)


class Trial:
    def __init__(self, config, stack):
        self.config = config
        self.out = Path(config["out"])
        self.stack = stack
        self.count = 0
        self.finished = False
        self.motions = 0
        self.actor = None
        self.mode = config.get("mode", "numeric")
        self.body = None

    def event(self, **info):
        with (self.out / "rpc.jsonl").open("a", encoding="utf-8") as f:
            print(json.dumps(dict(t_ns=time.time_ns(), **info), ensure_ascii=False), file=f)

    def start(self):
        from yard import yard
        c = self.config
        self.actor, self.state = self.stack.enter_context(
            yard(c["server"], c["actor"], self.out, require_echo=self.mode == "B"))
        if self.mode == "B" and self.state["transport"] != "wss":
            raise RuntimeError("Rebuild the body actor with audited pose support")
        self.stack.callback(self.leave)
        self.blender = subprocess.Popen(
            [c["blender"], "--factory-startup", "--disable-autoexec", "-b", c["model"],
             "--python-exit-code", "1", "-P", HERE / "eyes.py", "--", self.out, c["gpu"]],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        self.stack.callback(self.stop_camera)
        if self.mode == "B":
            # Initialize while Neon is observing the first frame. Keep model and
            # history in this one private room for the lifetime of the trial.
            from concurrent.futures import ThreadPoolExecutor
            worker = self.stack.enter_context(ThreadPoolExecutor(max_workers=1))
            self.body = worker.submit(self.load_text_body)

    def load_text_body(self):
        os.environ["HF_HUB_OFFLINE"] = "1"
        os.environ["TRANSFORMERS_OFFLINE"] = "1"
        from continuous import ContinuousBody
        return ContinuousBody.load(self.config["text_dir"])

    def leave(self):
        from yard import send
        if self.actor is not None and self.actor.poll() is None:
            write(self.out / "left.json", send(self.actor, {"op": "leave"}))
        self.actor = None

    def stop_camera(self):
        try:
            self.blender.communicate(b"stop\n", timeout=10)
        except subprocess.TimeoutExpired:
            self.blender.kill()
            self.blender.communicate()

    def move(self, step, args):
        import motion
        from yard import send
        plan = args["plan"]
        write(step / "plan.json", plan)
        if self.mode == "B":
            clip = self.body.result().generate(plan, step)
        else:
            clip = motion.motion(plan)
        (step / "motion.json").write_bytes(json.dumps(
            clip, separators=(",", ":"), allow_nan=False).encode())
        command = controller(args, self.state)
        write(step / "controller.json", command)
        frames = [{k: v for k, v in f.items() if k != "joints_mm"} for f in clip["frames"]]
        self.state = send(self.actor, dict(command, frames=frames))
        if len(frames) != self.state["sent"] or self.state["matched"] != len(frames):
            raise RuntimeError("Incomplete VRlite pose echo")
        self.motions += 1

    def capture(self, step):
        write(step / "world.json", self.state)
        self.blender.stdin.write(step.name.encode() + b"\n")
        self.blender.stdin.flush()
        for line in self.blender.stdout:
            if line.strip() == b"KIMI_EYES_READY " + step.name.encode():
                return (step / "eyes.png").read_bytes()
            sys.stderr.buffer.write(line)
        raise RuntimeError("Camera stopped before observation")

    def call(self, request):
        params = request["params"]
        name, args = params["name"], params.get("arguments", {})
        if name == "kimi_eyes" and args is None:
            args = {}
        try:
            validate(name, args, self.mode)
        except ValueError as exc:
            raise RequestError(str(exc)) from exc
        if self.finished or self.count >= 24:
            raise RequestError("Trial closed")
        if not self.count and name != "kimi_eyes":
            raise RequestError("Begin with kimi_eyes")
        if name == "ardy_motion" and self.motions >= self.config["limit"]:
            raise RequestError("Action budget used. Submit your visual verdict")
        if name == "visual_verdict" and not self.motions:
            raise RequestError("No motion has been attempted")
        step = self.out / f"{self.count:02d}"
        step.mkdir()
        self.count += 1
        write(step / "call.json", dict(id=request["id"], name=name, arguments=args))
        self.event(call=name, step=step.name, rpc_id=request["id"])
        if name == "visual_verdict":
            self.finished = True
            write(self.out / "verdict.json", args)
            self.leave()
            return {"content": [{"type": "text", "text": "已记录。"}]}
        if self.actor is None:
            self.start()
        if name == "ardy_motion":
            self.move(step, args)
        png = self.capture(step)
        result = photo(png)
        self.event(reply=step.name, rpc_id=request["id"], content=["image/png"],
                   sha256=hashlib.sha256(png).hexdigest())
        return result

    def dispatch(self, req):
        method = req["method"]
        if method == "initialize":
            params = req["params"]
            version = params.get("protocolVersion", "2025-06-18")
            client = params.get("clientInfo", {})
            self.event(initialize=version, client={k: client.get(k) for k in ("name", "version")})
            return dict(protocolVersion=version, capabilities={"tools": {}},
                        serverInfo=dict(name="kimi-pov", version="1.0.0"))
        if method == "tools/list":
            tools = tools_for(self.mode)
            self.event(listed=[v["name"] for v in tools], mode=self.mode)
            return {"tools": tools}
        if method == "tools/call":
            try:
                return self.call(req)
            except RequestError as exc:
                self.event(rejected=str(exc))
                return {"isError": True, "content": [{"type": "text", "text": str(exc)}]}
        if method == "ping":
            return {}
        raise NotImplementedError


def serve(config, output, trial_type=Trial):
    with contextlib.ExitStack() as stack:
        trial = trial_type(config, stack)
        for line in sys.stdin.buffer:
            req = json.loads(line)
            if "id" not in req or "method" not in req:
                continue
            reply = dict(jsonrpc="2.0", id=req["id"])
            try:
                reply["result"] = trial.dispatch(req)
            except NotImplementedError:
                reply["error"] = dict(code=-32601, message="Unknown method")
            except Exception:
                traceback.print_exc()
                trial.finished = True
                trial.event(aborted=True)
                reply["error"] = dict(code=-32603, message="Trial interrupted")
            output.write(json.dumps(reply, ensure_ascii=False).encode() + b"\n")
            output.flush()


def main(trial_type=Trial):
    config = json.loads(Path(sys.argv[1]).read_bytes())
    os.chdir(ROOT)
    # Keep native libraries, GPU diagnostics and subprocess logs off MCP stdout.
    with os.fdopen(os.dup(1), "wb") as output, open(Path(config["out"]) / "worker.log", "ab") as log:
        os.dup2(log.fileno(), 2)
        os.dup2(log.fileno(), 1)
        serve(config, output, trial_type)


if __name__ == "__main__":
    main()
