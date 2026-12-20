"""One validated ardy_motion plan on stdin, one VRlite clip on stdout."""
import contextlib
from functools import lru_cache
import json
import os
from pathlib import Path
import sys

import numpy as np
from scipy.interpolate import PchipInterpolator
from scipy.spatial.transform import Rotation

MODEL = "ARDY-SOMA-RP-30FPS-Horizon60"
NAMES = {"left_hand": "LeftHand", "right_hand": "RightHand", "head": "Head",
         "left_foot": "LeftFoot", "right_foot": "RightFoot"}
# SOMA faces +Z. Rotate the basis by pi about Y so the character faces -Z.
BASIS = np.diag([-1., 1., -1.])


def timeline(plan):
    n = (plan["duration_ms"] * 30 + 500) // 1000
    t = np.linspace(0, 1, n)
    ease = t * t * (3 - 2 * t)
    root = ease[:, None] * np.array([plan["right_mm"], 0, -plan["forward_mm"]]) / 1000
    yaw = -np.deg2rad(plan["turn_deg"]) * ease
    tracks = {}
    for key in plan["targets"]:
        frame = round((n - 1) * key["at_ms"] / plan["duration_ms"])
        target = np.array([key["right_mm"], key["up_mm"], -key["forward_mm"]]) / 1000
        tracks.setdefault(NAMES[key["joint"]], {})[frame] = target
    # Start from rest when there is time, then hold the last commanded wrist position.
    for side, sign in (("LeftHand", -1), ("RightHand", 1)):
        points = tracks.setdefault(side, {})
        rest = np.array([sign * .26, .95, -.10])
        if not points or min(points) >= 6:
            points[0] = rest
        points[n - 1] = points[max(points)]
        # Arc forward when lifting or lowering a hand through shoulder height.
        keys = sorted(points)
        for a, b in zip(keys, keys[1:]):
            mid = (points[a] + points[b]) / 2
            if (b - a >= 3 and abs(points[a][1] - points[b][1]) > .4
                    and abs(mid[0] - sign * .17) < .23 and mid[2] > -.21):
                mid[2] = -.22
                points[(a + b) // 2] = mid
    return root, yaw, tracks


class JointPositions:
    """ARDY constraint set containing only the specified (frame, joint) pairs."""

    def __init__(self, skeleton, root, facing, tracks):
        self.indices, self.positions = [], []
        for name, points in tracks.items():
            for frame, pos in points.items():
                self.indices.append([frame, skeleton.bone_index[name]])
                self.positions.append(BASIS @ (root[frame] + facing[frame] @ pos))

    def update_constraints(self, data, indices):
        import torch
        indices["global_joints_positions"].append(torch.tensor(self.indices, dtype=torch.long))
        data["global_joints_positions"].append(torch.tensor(np.array(self.positions), dtype=torch.float32))


@lru_cache(maxsize=1)
def load_body_model(device, checkpoints):
    from ardy.model import load_model
    return load_model(MODEL, device=device, checkpoints_dir=checkpoints, text_encoder=False)


def generate(root, yaw, facing, tracks):
    import torch
    from ardy.constraints import Root2DConstraintSet
    local = Path(".vrlite/checkpoints")
    checkpoints = os.getenv("CHECKPOINTS_DIR") or (str(local) if (local / MODEL).is_dir() else None)
    device = "cuda" if torch.cuda.is_available() else "cpu"
    print(f"{MODEL} on {device}", file=sys.stderr)
    model = load_body_model(device, checkpoints)
    skeleton = model.skeleton
    n = len(yaw)
    constraints = [
        Root2DConstraintSet(skeleton, torch.arange(n),
                            torch.tensor(-root[:, [0, 2]], dtype=torch.float32),
                            torch.tensor(yaw, dtype=torch.float32)),
        JointPositions(skeleton, root, facing, tracks),
    ]
    observed, mask = model.motion_rep.create_conditions_from_constraints_batched(
        constraints, torch.tensor([n], device=device), to_normalize=True, device=device)
    # The language model has already specified the constraints. This is ARDY's
    # empty-text conditioning (zero feature and mask), without loading LLM2Vec.
    torch.manual_seed(42)
    with torch.no_grad():
        motion = model(
            [""], n, num_denoising_steps=int(model.diffusion.num_base_steps),
            pad_mask=torch.ones((1, n), device=device, dtype=torch.bool),
            first_heading_angle=torch.zeros(1, device=device),
            motion_mask=mask, observed_motion=observed, cfg_weight=(0., 1.6),
            text_feat=torch.zeros((1, 1, 4096), device=device),
            text_pad_mask=torch.zeros((1, 1), device=device, dtype=torch.bool),
            progress_bar=lambda steps: steps)
        output = model.motion_rep.inverse(motion, is_normalized=True)
    positions = output["posed_joints"][0].cpu().numpy() @ BASIS
    rotations = BASIS @ output["global_rot_mats"][0].cpu().numpy() @ BASIS
    # A generated hip offset must not cause unrequested travel or vertical teleportation.
    positions += (root - positions[:, skeleton.root_idx] * [1, 0, 1])[:, None, :]
    return skeleton, positions, rotations


def interpolate(points, n):
    ordered = sorted(points)
    if len(ordered) == 1:
        return np.repeat([points[ordered[0]]], n, axis=0)
    curve = PchipInterpolator(ordered, [points[i] for i in ordered])
    return curve(np.clip(np.arange(n), ordered[0], ordered[-1]))


def solve_arm(shoulder, elbow, wrist, target, hint):
    """Two-bone IK. Bias the bend out and back to avoid a straight-arm pole flip."""
    norm = np.linalg.norm
    a, b = norm(shoulder - elbow), norm(elbow - wrist)
    axis = target - shoulder
    if norm(axis) < 1e-6:
        return elbow, wrist
    distance = np.clip(norm(axis), abs(a - b) + .001, a + b - .001)
    axis = axis / norm(axis)
    pole = elbow - shoulder + hint
    pole -= axis * np.dot(pole, axis)
    if norm(pole) < 1e-6:
        pole = np.cross(axis, np.eye(3)[np.argmin(abs(axis))])
    along = (a*a - b*b + distance*distance) / (2 * distance)
    height = np.sqrt(max(0., a*a - along*along))
    return shoulder + axis * along + pole * (height / norm(pole)), shoulder + axis * distance


def refine(plan, root, facing, tracks, bones, positions, rotations):
    n = len(root)
    for side in ("Left", "Right"):
        name = side + "Hand"
        if not any(NAMES[k["joint"]] == name for k in plan["targets"]):
            continue
        shoulder, elbow, wrist = (bones[side + k] for k in ("Arm", "ForeArm", "Hand"))
        tips = [bones[name + "ThumbEnd"], bones[name + "MiddleEnd"]]
        goals = root + np.einsum("nij,nj->ni", facing, interpolate(tracks[name], n))
        sign = 1 if side == "Right" else -1
        hints = facing @ np.array([.31 * sign, -.35, .46])
        for i, (joints, goal) in enumerate(zip(positions, goals)):
            bend, end = solve_arm(joints[shoulder], joints[elbow], joints[wrist], goal, hints[i])
            # Transport the previous palm frame along the forearm. Re-aligning
            # independent samples can flip the roll at antipodal directions.
            original = rotations[i, wrist]
            base = original if i == 0 else facing[i] @ facing[i-1].T @ rotations[i-1, wrist]
            relative = (joints[tips] - joints[wrist]) @ original
            swing, _ = Rotation.align_vectors([end - bend], [base @ relative[1]])
            rotations[i, wrist] = swing.as_matrix() @ base
            joints[tips] = end + relative @ rotations[i, wrist].T
            joints[elbow], joints[wrist] = bend, end

    if plan.get("look"):
        points = {0: [0, 0]}
        for key in plan["look"]:
            frame = round((n - 1) * key["at_ms"] / plan["duration_ms"])
            points[frame] = [-key["yaw_deg"], key["pitch_deg"]]
        look = Rotation.from_euler("YX", interpolate(points, n), degrees=True).as_matrix()
        head = bones["Head"]
        new = facing @ look
        delta = new @ rotations[:, head].transpose(0, 2, 1)
        for child in ("Jaw", "LeftEye", "RightEye"):
            rel = positions[:, bones[child]] - positions[:, head]
            positions[:, bones[child]] = positions[:, head] + np.einsum("nij,nj->ni", delta, rel)
        rotations[:, head] = new


def project(root, yaw, facing, indices, positions, rotations):
    inverse = facing.transpose(0, 2, 1)
    local = np.einsum("nij,nkj->nki", inverse, positions[:, indices] - root[:, None])
    matrices = inverse[:, None] @ rotations[:, indices]
    quats = Rotation.from_matrix(matrices.reshape(-1, 3, 3)).as_quat().reshape(len(yaw), 3, 4)
    return [{
        "root_mm": np.rint(root[i] * 1000).astype(int).tolist(),
        "yaw_rad": round(float(yaw[i]), 7),
        "trackers_mm": (np.rint(local[i] * 2000) / 2).tolist(),
        "rotations_xyzw": quats[i].round(7).tolist(),
        "joints_mm": np.rint(positions[i] * 1000).astype(int).tolist(),
    } for i in range(len(yaw))]


def motion(plan):
    root, yaw, tracks = timeline(plan)
    facing = Rotation.from_euler("y", yaw).as_matrix()
    skel, positions, rotations = generate(root, yaw, facing, tracks)
    if not np.isfinite(positions).all() or not np.isfinite(rotations).all():
        raise ValueError("Non-finite ARDY output")
    refine(plan, root, facing, tracks, skel.bone_index, positions, rotations)
    ids = [skel.bone_index[k] for k in ("Head", "LeftHand", "RightHand")]
    return {"model": MODEL, "fps": 30, "joints": skel.bone_order_names,
            "parents": skel.joint_parents.tolist(),
            "frames": project(root, yaw, facing, ids, positions, rotations)}


if __name__ == "__main__":
    with contextlib.redirect_stdout(sys.stderr):
        clip = motion(json.load(sys.stdin))
    json.dump(clip, sys.stdout, allow_nan=False, separators=(",", ":"))
