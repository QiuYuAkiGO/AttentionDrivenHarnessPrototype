"""One bounded Neon / ARDY session in a private, local VRlite yard."""

import argparse
import contextlib
import json
import math
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
import uuid

import motion

ROOT = Path(__file__).resolve().parents[2]
MODEL = "gemini-4-neon-medium"
PROMPT = (
    "你是 Antigravity Neon，控制 Kimi 在私人 VRlite 庭院中生活一小段时间。"
    "只根据输入的观察，输出指定 JSON，不调用任何工具，不读写文件，不联网。"
    "三个箱子边长 700 毫米。你能观察、走近、用双手提起、搬运和叠放。"
    "为自己选一个有趣而可验证的具体物体交互目标，goal 用一句中文描述意图，first 选第一个目标箱。"
    "尚未行动，不可声称结果。"
)
GOAL = {
    "goal": {"type": "string"},
    "first": {"type": "string", "enum": ["box-1", "box-2", "box-3"]},
}


def dump(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding="utf-8")


def ask(cli, directory, prompt, fields, conversation=None):
    schema = dict(type="object", properties=fields, required=list(fields))
    cmd = [
        cli,
        "--model",
        MODEL,
        "--disable-slash-commands",
        "--output-format",
        "json",
        "--print-timeout",
        "85s",
        "--json-schema",
        json.dumps(schema, separators=(",", ":")),
    ]
    if conversation:
        cmd.extend(("--conversation", conversation))
    result = subprocess.run(
        cmd + ["--print", prompt],
        cwd=directory,
        stdin=subprocess.DEVNULL,
        capture_output=True,
        timeout=100,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )
    if result.returncode:
        raise RuntimeError(f"Antigravity failed (exit {result.returncode})")
    envelope = json.loads(result.stdout)
    if envelope["status"] != "SUCCESS":
        raise RuntimeError("Neon did not return a successful turn")
    decision = envelope["structured_output"]
    if not isinstance(decision, dict) or set(decision) != set(fields):
        raise ValueError("Unexpected model response")
    for k, spec in fields.items():
        v = decision[k]
        if (
            not isinstance(v, str)
            or len(v) > 220
            or ("enum" in spec and v not in spec["enum"])
        ):
            raise ValueError("Invalid action field " + k)
    return decision, envelope["conversation_id"]


def send(proc, request):
    proc.stdin.write(json.dumps(request, separators=(",", ":")).encode() + b"\n")
    proc.stdin.flush()
    data = proc.stdout.readline()
    if not data:
        raise RuntimeError("VRlite Actor disconnected")
    return json.loads(data)


@contextlib.contextmanager
def yard(server, actor, out, *, require_echo=False):
    work = ROOT / "target" / ("vr-test-" + str(uuid.uuid4()))
    work.mkdir(parents=True)
    options = dict(
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )
    room = subprocess.Popen([server, "--stdio", "--data-dir", work / "room"], **options)
    client = None
    try:
        ready = json.loads(room.stdout.readline())
        if (
            ready["event"] != "ready"
            or ready["address"] != "127.0.0.1"
            or not ready["invite"].startswith("vrlite://127.0.0.1:")
        ):
            raise RuntimeError("Expected loopback yard")
        client = subprocess.Popen(
            [
                actor,
                "--yard-session",
                "--identity-dir",
                work / "body",
                "--echo-file",
                out / "echo.bin",
            ],
            **options,
        )
        hello = {"invite": ready["invite"]}
        if require_echo:
            hello["require_echo"] = True
        state = send(client, hello)
        if state["status"] != "joined":
            raise RuntimeError("No authoritative snapshot")
        yield client, state
    finally:
        for proc in (client, room):
            if proc is not None:
                with contextlib.suppress(OSError):
                    proc.stdin.close()
                try:
                    proc.wait(timeout=6)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait()


def turn(rad):
    return (rad + math.pi) % math.tau - math.pi


def actor_pose(state):
    a = state["self"]
    return a["root"], turn(a["yaw"] * math.tau / 65536)


def local_xz(a, b, yaw):
    x, z = b[0] - a[0], b[2] - a[2]
    return round(x * math.cos(yaw) - z * math.sin(yaw)), round(
        -x * math.sin(yaw) - z * math.cos(yaw)
    )


def held(state):
    return next(
        (k for k, v in state["props"].items() if v["owner"] == state["self"]["id"]),
        None,
    )


def choices(state, lifted):
    root, yaw = actor_pose(state)
    carrying = held(state)
    opts = []
    for key, item in sorted(state["props"].items()):
        if item["owner"]:
            continue
        pos = item["position"]
        x, forward = local_xz(root, pos, yaw)
        opts.append("look/" + key)
        if not carrying:
            if 650 <= forward <= 730 and abs(x) < 55 and pos[1] <= 700:
                opts.append("grab/" + key)
            opts.append("approach/" + key)
        elif lifted and pos[1] == 0:
            if 650 <= forward <= 745 and abs(x) < 60:
                opts.append("stack/" + key)
            opts.append("carry/" + key)
    if carrying:
        if not lifted:
            opts.append("lift/" + carrying)
        opts.append("put_down/floor")
    else:
        opts += ["step_back/yard", "finish/yard"]
    return opts


def stand(state, target, gap):
    root, yaw = actor_pose(state)
    pos = state["props"][target]["position"]
    candidates = []
    for dx, dz in [(0, 1), (-1, 0), (1, 0), (0, -1)]:
        end = [pos[0] + dx * gap, 0, pos[2] + dz * gap]
        if any(
            not item["owner"]
            and all(abs(item["position"][k] - end[k]) < 650 for k in [0, 2])
            for item in state["props"].values()
        ):
            continue
        angle = math.atan2(dx, dz)
        d = math.dist(end, root)
        if d <= 2998:
            candidates.append((d + 120 * abs(turn(angle - yaw)), end, angle))
    if not candidates:
        raise ValueError("Target needs a longer path")
    _, end, angle = min(candidates)
    return end, angle


def plan_for(state, decision, last, lifted):
    action, target = decision["action"].split("/")
    root, yaw = actor_pose(state)
    delta, right, forward = 0, 0, 0
    look_yaw, pitch = 0, -10
    hand = 2 if decision["lead"] == "right" else 1
    ms = int(decision["duration_ms"])
    if action in ("approach", "carry"):
        end, angle = stand(state, target, 692 if action == "approach" else 680)
        delta = -round(math.degrees(turn(angle - yaw)))
        right, forward = local_xz(root, end, yaw)
        ms = min(
            6000, max(ms, round(math.hypot(right, forward) * 2.6), abs(delta) * 21)
        )
        pitch = -27 if action == "approach" else -14
    if action == "step_back":
        forward, pitch = -520, -12
    if action == "look":
        x, z = local_xz(root, state["props"][target]["position"], yaw)
        look_yaw = max(-65, min(65, round(math.degrees(math.atan2(x, z)))))
        pitch = -28
    if action == "grab":
        pitch = -38
    if action in ("stack", "put_down"):
        pitch = -16 if action == "stack" else -36
    keys = []

    def posture(t, up, front, spread, height, lean, center=False):
        for j, side in enumerate(("left_hand", "right_hand"), 1):
            tip = center and j == hand
            keys.append(
                dict(
                    at_ms=t,
                    joint=side,
                    right_mm=0 if tip else (-spread if j == 1 else spread),
                    up_mm=up if tip or not center else up - 36,
                    forward_mm=front if not center or tip else 332,
                )
            )
        keys.append(
            dict(at_ms=t, joint="head", right_mm=0, up_mm=height, forward_mm=lean)
        )

    if last:
        for key in last["targets"][-3:]:
            keys.append(dict(key, at_ms=0))
    else:
        posture(0, 955, 104, 252, 1560, 32)
    normal = (955, 104, 252, 1560, 32)
    grip = (697, 365, 220, 1090, 252)
    loaded = (1230, 338, 230, 1460, 140)
    endpose = (loaded if lifted else grip) if held(state) else normal
    if action == "grab":
        height = state["props"][target]["position"][1]
        endpose = grip if height == 0 else (1397, 350, 220, 1450, 160)
        posture(ms // 2, max(915, endpose[0]), 320, 225, max(1220, endpose[3]), 180)
    if action == "lift":
        endpose = loaded
    if action == "stack":
        endpose = (1395, 680, 245, 1420, 305, True)
    if action == "put_down":
        endpose = (710, 745, 245, 1050, 410, True)
    if action == "step_back" and last:
        posture(ms // 3, 1150, 190, 270, 1500, 14)
    posture(ms - 350, *endpose)
    posture(ms, *endpose)
    plan = dict(
        duration_ms=ms,
        forward_mm=forward,
        right_mm=right,
        turn_deg=delta,
        targets=keys,
        look=[
            dict(
                at_ms=0,
                yaw_deg=last["look"][-1]["yaw_deg"] if last else 0,
                pitch_deg=last["look"][-1]["pitch_deg"] if last else 0,
            ),
            dict(at_ms=ms - 430, yaw_deg=look_yaw, pitch_deg=pitch),
        ],
    )
    op = {"grab": "grab", "stack": "release", "put_down": "release"}.get(action, "move")
    cmd = dict(
        op=op,
        hand=hand,
        prop=target if op == "grab" else held(state) or "",
        support=target if action == "stack" else "",
    )
    return plan, cmd


def observe(state):
    return dict(
        root_mm=state["self"]["root"],
        turn_right_deg=round(-math.degrees(actor_pose(state)[1]), 1),
        held=held(state),
        boxes={k: v["position"] for k, v in state["props"].items() if not v["owner"]},
        last_result=state["status"],
        aim=state["aim"],
        elapsed_ms=state["elapsed_ms"],
    )


def play(args):
    out = args.out.resolve()
    out.mkdir(parents=True, exist_ok=False)
    start = time.monotonic()
    with (
        tempfile.TemporaryDirectory(prefix="neon-yard-") as tmp,
        yard(args.server, args.actor, out) as (client, state),
    ):
        if args.goal:
            initial = json.loads(args.goal.read_text(encoding="utf-8-sig"))
            goal = initial["structured_output"]
            conversation = initial["conversation_id"]
        else:
            goal, conversation = ask(
                args.agy, tmp, PROMPT + json.dumps(observe(state)), GOAL
            )
        summary = dict(model=MODEL, goal=goal, joined=state, turns=[])
        dump(out / "session.json", summary)
        print("Neon", goal, flush=True)
        last = None
        lifted = False
        for i in range(1, args.turns + 1):
            opts = choices(state, lifted)
            if i <= 3 and "finish/yard" in opts:
                opts.remove("finish/yard")
            fields = {
                "action": dict(type="string", enum=opts),
                "lead": dict(type="string", enum=["left", "right"]),
                "duration_ms": dict(
                    type="string", enum=["2200", "2800", "3400", "4200", "5000"]
                ),
                "intent": dict(type="string"),
            }
            message = (
                "继续扮演 Kimi。你控制的是当前私有庭院中的角色。只输出一次动作调用的 JSON，不要用任何其他工具，不读写文件。"
                "每次由 ARDY 解算轨迹，服务端验证物体归属和落点。观察中的 boxes 是空闲物体底面中心，单位毫米，+X右、-Z前。"
                "你的目标："
                + str(goal["goal"])
                + "。本轮 "
                + str(i)
                + "/"
                + str(args.turns)
                + "。"
                "只选列表中可执行的一步。look观察，approach走近并正对，grab弯腰双手抓，lift抱起，carry抱到指定支撑箱前，"
                "stack放到指定箱上，put_down放地上，step_back退后观察，finish结束。"
                "lead选主手，duration_ms选动作时长，intent仅用一句短中文概括下一步意图，不要分析。"
                "请根据真实反馈自行决定，目标完成后可退一步观察再结束，失败可调整再试。"
                "最近动作="
                + str([x["decision"]["action"] for x in summary["turns"]])
                + "，已经抬起="
                + str(lifted)
                + "。观察="
                + json.dumps(observe(state))
                + "。可选="
                + json.dumps(opts)
            )
            began = time.monotonic()
            decision, conversation = ask(args.agy, tmp, message, fields, conversation)
            elapsed = round(time.monotonic() - began, 3)
            print(i, decision, flush=True)
            entry = dict(decision=decision, neon_seconds=elapsed, before=state)
            summary["turns"].append(entry)
            if decision["action"] == "finish/yard":
                break
            plan, cmd = plan_for(state, decision, last, lifted)
            folder = out / str(i)
            folder.mkdir()
            dump(folder / "plan.json", plan)
            with contextlib.redirect_stdout(sys.stderr):
                clip = motion.motion(plan)
            (folder / "motion.json").write_text(
                json.dumps(clip, separators=(",", ":"), allow_nan=False),
                encoding="utf-8",
            )
            payload = [
                {k: v for k, v in f.items() if k != "joints_mm"} for f in clip["frames"]
            ]
            state = send(client, dict(cmd, frames=payload))
            last = plan
            if decision["action"].startswith("lift/"):
                lifted = True
            if not held(state):
                lifted = False
            entry.update(command=cmd, after=state)
            dump(out / "session.json", summary)
            print(
                state["status"],
                state["matched"],
                "of",
                state["sent"],
                observe(state),
                flush=True,
            )
        summary["left"] = send(client, {"op": "leave"})
        summary["duration_s"] = round(time.monotonic() - start, 2)
        dump(out / "session.json", summary)
        print("Left", summary["left"]["status"], summary["duration_s"], flush=True)


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--agy", default=shutil.which("agy"))
    p.add_argument("--goal", type=Path, help="Resume a prior Neon yard goal envelope")
    p.add_argument("--actor", type=Path, default=ROOT / "target/vrlite-body.exe")
    p.add_argument(
        "--server",
        type=Path,
        default=ROOT.parent / "vrlite/server/bin/vrlite-server.exe",
    )
    p.add_argument("--out", type=Path, required=True)
    p.add_argument("--turns", type=int, choices=range(1, 13), default=10)
    args = p.parse_args()
    if not args.agy:
        p.error("Specify --agy with the path of the Antigravity CLI")
    play(args)
