"""Offline audit, run only after the client exits. Never part of the model context."""
import hashlib
import json
import math
from pathlib import Path
import struct
import sys

from protocol import validate


def read(path):
    return json.loads(path.read_bytes())


def require(condition, message):
    if not condition:
        raise ValueError(message)


def hand_measurement(state, eyes, args):
    aim = state["aim"]
    if not aim:
        return {}
    bone = "Hand.R" if args["hand"] == "right" else "Hand.L"
    x, y, z = eyes["bones"][bone]
    wrist = [-1000*x, 1000*z, 1000*y]
    info = dict(wrist_to_controller_mm=round(math.dist(wrist, aim["origin"]), 1))
    if args["interaction"] == "grab":
        info["controller_to_box_mm"] = round(math.dist(aim["origin"], aim["hit"]), 1)
        center = eyes["objects"]["box-" + str(args["object_id"])]
        info["wrist_to_box_mm"] = round(math.hypot(*(
            max(0, 1000*abs(a-b)-350) for a, b in zip(eyes["bones"][bone], center))), 1)
    return info


def verify_body(step, plan, frames, previous):
    import numpy as np
    receipt = read(step / "conditioning.json")
    with np.load(step / "features.npz", allow_pickle=False) as features:
        embedding, history, current = (features[k] for k in ("text", "history", "new"))
    require(receipt["description_en"] == plan["description_en"] and
            receipt["encoder"] == "LLM2VecEncoder" and receipt["guidance"][0] > 0 and
            embedding.shape == (1, 1, 4096) and np.isfinite(embedding).all() and np.any(embedding) and
            hashlib.sha256(embedding.tobytes()).hexdigest() == receipt["text_sha256"], "Text mismatch")
    n = len(frames)
    require(current.shape[:2] == (1, n) and n == receipt["new_frames"] and np.isfinite(current).all(),
            "Invalid ARDY feature sequence")
    if previous is None:
        previous = current[:, :0]
    require(np.array_equal(history, previous) and history.shape[1] == receipt["history_frames"]
            and hashlib.sha256(history.tobytes()).hexdigest() == receipt["history_sha256"],
            "History does not match preceding generated poses")
    joined = np.concatenate([history, current], axis=1)
    kept = min(60, joined.shape[1]) // 4 * 4
    following = joined[:, -kept:]
    require(receipt["token_frames"] == 4 and kept == receipt["next_history_frames"] and
            hashlib.sha256(following.tobytes()).hexdigest() == receipt["next_history_sha256"],
            "Bad history window")
    constrained = bool(plan["wrist"] or plan["destination"])
    require(receipt["constrained_frames_zero_based"] == ([n-1] if constrained else [])
            and receipt["constraint_count"] == int(constrained) + len(plan["wrist"]),
            "Unexpected conditioning outside the requested endpoint")
    stats = dict(history_frames=history.shape[1], text_sha256=receipt["text_sha256"],
                 endpoint_constraints=receipt["constraint_count"])
    for target in plan["wrist"]:
        tracker = frames[-1]["trackers_mm"][1 if target["hand"] == "left" else 2]
        goal = [target["right_mm"], target["up_mm"], -target["forward_mm"]]
        stats["wrist_target_error_mm"] = round(math.dist(tracker, goal), 1)
    return following, stats


def verify(out):
    client = read(out / "client.json")
    mode = client.get("mode", "numeric")
    previous = None
    events = [json.loads(line) for line in (out / "rpc.jsonl").read_bytes().splitlines()]
    require(client["exit_code"] == 0 and client["status"] == "SUCCESS", "Incomplete CLI turn")
    require(client["source_before"] == client["source_after"], "Source model changed")
    require(any(e.get("client", {}).get("name") == "antigravity-client" for e in events),
            "No Antigravity MCP handshake")
    require(not any("aborted" in e for e in events), "MCP interruption")
    calls = [e for e in events if "call" in e]
    replies = [e for e in events if "reply" in e]
    require(calls[0]["call"] == "kimi_eyes" and calls[-1]["call"] == "visual_verdict"
            and len(replies) + 1 == len(calls), "Unexpected observation sequence")
    packets = (out / "echo.bin").read_bytes()
    seq = 0
    actions = []
    for index, event in enumerate(calls):
        step = out / event["step"]
        call = read(step / "call.json")
        name, args = call["name"], call["arguments"]
        require(call["id"] == event["rpc_id"] and name == event["call"], "MCP id mismatch")
        validate(name, args, mode)
        if name == "visual_verdict":
            require(index == len(replies) and args == read(out / "verdict.json"), "Verdict mismatch")
            break
        receipt = replies[index]
        require(receipt["reply"] == step.name and receipt["rpc_id"] == call["id"] and
                receipt["content"] == ["image/png"] and
                receipt["sha256"] == hashlib.sha256((step / "eyes.png").read_bytes()).hexdigest(),
                "Observation content mismatch")
        require(event["t_ns"] <= receipt["t_ns"] < calls[index+1]["t_ns"],
                "Model invoked the next tool before the previous observation")
        state, eyes = read(step / "world.json"), read(step / "eyes.json")
        midpoint = [(x + y) / 2 for x, y in zip(eyes["bones"]["Eye.L"], eyes["bones"]["Eye.R"])]
        require(math.dist(midpoint, eyes["camera"]) < 1e-6, "Eye midpoint mismatch")
        if name == "ardy_motion":
            plan = read(step / "plan.json")
            clip = read(step / "motion.json")
            require(plan == args["plan"], "Model parameters changed")
            frames = clip["frames"]
            require(clip["model"] == "ARDY-SOMA-RP-30FPS-Horizon60" and clip["fps"] == 30
                    and len(frames) == (plan["duration_ms"] * 30 + 500) // 1000
                    and state["sent"] == state["matched"] == len(frames), "Incomplete motion")
            for f in frames:
                packet = packets[62*seq:62*(seq+1)]
                seq += 1
                require(struct.unpack_from("<H", packet, 5)[0] == seq, "Missing echo")
                trackers = [round(2 * n) for v in f["trackers_mm"] for n in v]
                require(list(struct.unpack_from("<9h", packet, 26)) == trackers, "Tracker mismatch")
            actions.append(dict(step=step.name, requested=args["interaction"],
                                submitted=read(step / "controller.json")["op"],
                                status=state["status"], matched=state["matched"],
                                corrections=state["root_corrections"],
                                **hand_measurement(state, eyes, args)))
            if mode == "B":
                previous, stats = verify_body(step, plan, frames, previous)
                actions[-1].update(stats)
            for key, prop in state["props"].items():
                if prop["owner"] == state["self"]["id"]:
                    actions[-1]["held"] = key
                    actions[-1]["rendered_bottom_mm"] = round(1000 * eyes["objects"][key][2] - 350, 1)
        require(seq == state["seq"] == eyes["frame"], "Stale rendered frame")
    left = read(out / "left.json")
    require(left["status"] == "left" and len(packets) == seq*62 and left["seq"] == seq and seq > 0,
            "Missing final echo or room leave")
    return dict(mode=mode, observations=len(replies), frames=seq, actions=actions,
                model_judgment=read(out / "verdict.json")["result"])


if __name__ == "__main__":
    folder = Path(sys.argv[1])
    report = verify(folder)
    (folder / "audit.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    print(json.dumps(report))
