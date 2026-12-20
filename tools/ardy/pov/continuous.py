"""ARDY B trial. Native text + optional end constraints + the actual preceding motion."""
import hashlib
import json
import math
from pathlib import Path

import numpy as np
from scipy.spatial.transform import Rotation
import torch

import motion
from text_assets import encoder

HISTORY = 60  # up to the last two seconds of generated poses, on a token boundary
GUIDANCE = (2.0, 2.0)


def digest(array):
    return hashlib.sha256(np.ascontiguousarray(array).tobytes()).hexdigest()


def array(tensor):
    return tensor.detach().float().cpu().numpy()


def sparse_endpoint(skeleton, plan, frame, origin, yaw):
    """Express only Neon's end constraints in the persistent SOMA coordinate frame."""
    from ardy.constraints import Root2DConstraintSet

    if not plan["destination"] and not plan["wrist"]:
        return []
    final = origin.copy()
    facing = yaw
    for waypoint in plan["destination"]:
        delta = np.array([-waypoint["right_mm"], 0, waypoint["forward_mm"]]) / 1000
        final += Rotation.from_euler("y", yaw).apply(delta)
        facing -= math.radians(waypoint["turn_deg"])
    # ARDY requires a 2D root reference at any constrained global joint.
    constraints = [Root2DConstraintSet(skeleton, torch.tensor([frame]),
                                      torch.tensor(final[[0, 2]][None], dtype=torch.float32),
                                      torch.tensor([facing], dtype=torch.float32))]
    for target in plan["wrist"]:
        hand = target["hand"].capitalize() + "Hand"
        offset = np.array([-target["right_mm"], target["up_mm"], target["forward_mm"]]) / 1000
        world = final + Rotation.from_euler("y", facing).apply(offset)
        constraints.append(Wrist(frame, skeleton.bone_index[hand], world))
    return constraints


class Wrist:
    def __init__(self, frame, index, position):
        self.index = torch.tensor([[frame, index]], dtype=torch.long)
        self.position = torch.tensor(position[None], dtype=torch.float32)

    def update_constraints(self, data, indices):
        indices["global_joints_positions"].append(self.index)
        data["global_joints_positions"].append(self.position)


def actor_frames(skel, decoded, origin, yaw):
    """Change bases, without changing generated joints, trajectory or timing."""
    basis = Rotation.from_euler("y", -yaw).as_matrix() @ motion.BASIS
    joints = (array(decoded["posed_joints"][0]) - origin) @ basis.T
    rotations = basis @ array(decoded["global_rot_mats"][0]) @ motion.BASIS
    root = joints[:, skel.root_idx].copy()
    root[:, 1] = 0.0
    direction = array(decoded["global_root_heading"][0])
    angles = np.arctan2(direction[:, 1], direction[:, 0])
    angles_local = (angles - yaw + np.pi) % (2 * np.pi) - np.pi
    facing = Rotation.from_euler("y", angles_local).as_matrix()
    ids = [skel.bone_index[k] for k in ("Head", "LeftHand", "RightHand")]
    frames = motion.project(root, angles_local, facing, ids, joints, rotations)
    if np.max(np.linalg.norm(root, axis=-1)) > 3.0005:
        raise ValueError("Generated motion exceeds the actor's 3 m command radius")
    next_origin = array(decoded["root_positions"][0, -1]).astype(np.float64)
    next_origin[1] = 0.0
    return frames, next_origin, float(angles[-1])


class ContinuousBody:
    def __init__(self, model):
        self.model = model
        self.history = None
        self.origin = np.zeros(3)
        self.yaw = 0.
        self.index = 0

    @classmethod
    def load(cls, assets):
        from ardy.model import load_model
        if not torch.cuda.is_available():
            raise RuntimeError("This local LLM2Vec configuration requires CUDA")
        text = encoder(Path(assets))
        model = load_model(motion.MODEL, device="cuda",
                           checkpoints_dir=str(Path(".vrlite/checkpoints").resolve()),
                           text_encoder=text)
        if model.text_encoder is not text:
            raise RuntimeError("Expected ARDY's local LLM2Vec encoder")
        model.eval()
        return cls(model)

    @torch.no_grad()
    def generate(self, plan, step):
        model = self.model
        device = model.device
        n = (plan["duration_ms"] * 30 + 500) // 1000
        previous = self.history
        h = 0 if previous is None else previous.shape[1]
        size = n + h
        constraints = sparse_endpoint(model.skeleton, plan, size - 1, self.origin, self.yaw)
        observed, mask = model.motion_rep.create_conditions_from_constraints_batched(
            constraints, torch.tensor([size], device=device), to_normalize=True, device=device)
        active = mask[0].any(dim=-1).nonzero().flatten().tolist()
        if active != ([size - 1] if constraints else []):
            raise ValueError("Unexpected dense conditioning")
        seed = 42 + self.index
        torch.manual_seed(seed)
        # ARDY encodes the exact MCP string itself. Never supply a zero embedding
        # or an initial heading on top of a previous body sequence.
        samples, text = model(
            texts=[plan["description_en"]], num_frames=size,
            num_denoising_steps=int(model.diffusion.num_base_steps),
            pad_mask=torch.ones((1, size), device=device, dtype=torch.bool),
            first_heading_angle=torch.zeros(1, device=device) if previous is None else None,
            motion_mask=mask, observed_motion=observed, cfg_weight=GUIDANCE,
            init_history_sequence=previous, return_text_embeddings_x_dict=True,
            progress_bar=lambda steps: steps)
        current = samples[:, h:h+n].contiguous()
        embedding = array(text["x"])
        if (not text["mask"].all().item() or embedding.shape != (1, 1, 4096) or
                not np.isfinite(embedding).all() or not np.any(embedding)):
            raise RuntimeError("ARDY did not receive a usable text embedding")
        if not torch.isfinite(current).all() or current.shape[1] != n:
            raise RuntimeError("Invalid ARDY output")
        decoded = model.motion_rep.inverse(current, is_normalized=True)
        frames, new_origin, new_yaw = actor_frames(model.skeleton, decoded, self.origin, self.yaw)
        # Never play back or replace the prior frames reconstructed by the
        # decoder. Retain the original features followed by just the new frames.
        joined = current if previous is None else torch.cat([previous, current], dim=1)
        token = model.num_frames_per_token
        kept = min(HISTORY, joined.shape[1]) // token * token
        past = array(previous) if previous is not None else array(current[:, :0])
        now = array(current)
        np.savez_compressed(step / "features.npz", text=embedding, history=past, new=now)
        receipt = {
            "description_en": plan["description_en"], "encoder": type(model.text_encoder).__name__,
            "text_sha256": digest(embedding), "text_l2": float(np.linalg.norm(embedding)),
            "guidance": GUIDANCE, "seed": seed, "history_frames": h,
            "history_sha256": digest(past), "new_frames": n, "token_frames": token,
            "next_history_frames": kept, "next_history_sha256": digest(array(joined[:, -kept:])),
            "constrained_frames_zero_based": [k - h for k in active],
            "constraint_count": len(constraints), "start_xyz": self.origin.tolist(),
            "end_xyz": new_origin.tolist(), "start_yaw": self.yaw, "end_yaw": new_yaw,
        }
        (step / "conditioning.json").write_text(json.dumps(receipt, ensure_ascii=False, indent=2),
                                                encoding="utf-8")
        self.history = joined[:, -kept:].clone()
        self.origin, self.yaw = new_origin, new_yaw
        self.index += 1
        return dict(model=motion.MODEL, fps=30, joints=model.skeleton.bone_order_names,
                    parents=model.skeleton.joint_parents.tolist(), frames=frames)
