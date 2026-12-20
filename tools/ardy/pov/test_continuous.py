"""Offline B contract and coordinate checks. No checkpoint or user session needed."""
import math
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace

import numpy as np
import torch

from protocol import ROOT, tools_for, validate
from verify import verify_body

sys.path.insert(0, str(ROOT / "tools/ardy"))
from continuous import ContinuousBody, sparse_endpoint


def sample():
    return dict(description_en="A person holds out their right hand.", duration_ms=1500,
                destination=[], wrist=[dict(hand="right", forward_mm=420, up_mm=960, right_mm=180)])


class Contract(unittest.TestCase):
    def test_mode_isolation(self):
        args = dict(seen="远处物体", intent="抬手", plan=sample(), interaction="none",
                    hand="right", object_id=0, support_id=0)
        validate("ardy_motion", args, "B")
        with self.assertRaises(ValueError):
            validate("ardy_motion", args)
        for delta in (dict(description_en="  "), dict(wrist=sample()["wrist"] * 2),
                      dict(destination=[dict(right_mm=0, forward_mm=2500, turn_deg=0)]),
                      dict(look=[]), dict(targets=[])):
            with self.subTest(delta=delta), self.assertRaises(ValueError):
                validate("ardy_motion", dict(args, plan=dict(sample(), **delta)), "B")
        self.assertNotEqual(tools_for("B")[1], tools_for("numeric")[1])

    def test_endpoint_after_turn(self):
        skel = SimpleNamespace(bone_index={"RightHand": 3})
        plan = dict(sample(), destination=[dict(right_mm=0, forward_mm=500, turn_deg=90)])
        # SOMA forward is +Z and the actor's right is -X. Start facing right,
        # walk 500 mm, rotate another 90 degrees, then reach relative to the feet.
        dest, wrist = sparse_endpoint(skel, plan, 87, np.array([1., 0., 2.]), -math.pi/2)
        np.testing.assert_allclose(dest.root_2d.numpy(), [[.5, 2.]])
        np.testing.assert_allclose(wrist.position.numpy(), [[.68, .96, 1.58]])
        self.assertEqual(wrist.index.tolist(), [[87, 3]])
        self.assertEqual(sparse_endpoint(skel, dict(sample(), wrist=[], destination=[]), 44,
                                         np.zeros(3), 0.), [])

    def test_history_is_not_replayed_or_redecoded(self):
        class Representation:
            def create_conditions_from_constraints_batched(self, constraints, lengths, **kwargs):
                mask = torch.zeros(1, int(lengths[0]), 4)
                mask[:, -1] = 1
                return mask, mask

            def inverse(self, feat, is_normalized):
                n = feat.shape[1]
                joints = torch.zeros(1, n, 4, 3)
                return dict(posed_joints=joints, global_rot_mats=torch.eye(3).expand(1, n, 4, 3, 3),
                            global_root_heading=torch.tensor([1., 0.]).expand(1, n, 2),
                            root_positions=joints[:, :, 0])

        class Recorder:
            device = "cpu"
            skeleton = SimpleNamespace(root_idx=0, bone_index={
                "Head": 1, "LeftHand": 2, "RightHand": 3}, bone_order_names=["Hips","Head","LeftHand","RightHand"],
                joint_parents=np.array([-1, 0, 0, 0]))
            motion_rep = Representation()
            diffusion = SimpleNamespace(num_base_steps=10)
            num_frames_per_token = 4
            text_encoder = type("LLM2VecEncoder", (), {})()
            received = []

            def __call__(self, **kwargs):
                Recorder.received.append(kwargs)
                n = kwargs["num_frames"]
                result = torch.arange(n)[None, :, None].float().expand(1, n, 4).clone()
                prior = kwargs["init_history_sequence"]
                if prior is not None:
                    result[:, :prior.shape[1]] = -99  # simulated lossy re-decoding
                return result, {"x": torch.ones(1, 1, 4096), "mask": torch.ones(1, 1)}

        with tempfile.TemporaryDirectory() as tmp:
            body = ContinuousBody(Recorder())
            previous = None
            for i, h in enumerate([0, 44, 60]):
                folder = Path(tmp) / str(i)
                folder.mkdir()
                plan = sample()
                clip = body.generate(plan, folder)
                request = Recorder.received[-1]
                self.assertEqual(request["texts"], [plan["description_en"]])
                self.assertEqual(request["num_frames"], 45+h)
                self.assertEqual(len(clip["frames"]), 45)
                past = request["init_history_sequence"]
                if h:
                    self.assertIsNone(request["first_heading_angle"])
                    np.testing.assert_array_equal(past.numpy(), previous)
                    self.assertFalse((past == -99).any())
                else:
                    self.assertIsNone(past)
                previous, _ = verify_body(folder, plan, clip["frames"], previous)


if __name__ == "__main__":
    unittest.main()
