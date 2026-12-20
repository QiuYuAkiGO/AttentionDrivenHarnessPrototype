"""Projection and IK checks. No weights, network or GPU needed."""
import json
from pathlib import Path
import unittest

import numpy as np
from scipy.spatial.transform import Rotation

from motion import BASIS, JointPositions, interpolate, project, refine, solve_arm, timeline


class MotionTest(unittest.TestCase):
    def setUp(self):
        self.plan = json.loads(Path(__file__).with_name("wave.json").read_text(encoding="utf-8"))

    def test_right_turn_keeps_local_left_and_forward(self):
        self.plan.update(forward_mm=1000, turn_deg=90, targets=[
            dict(at_ms=1000, joint="left_hand", right_mm=-400, up_mm=1400, forward_mm=420)])
        root, yaw, tracks = timeline(self.plan)
        self.assertEqual(len(yaw), 90)
        self.assertAlmostEqual(yaw[-1], -np.pi / 2)
        np.testing.assert_allclose(root[-1], [0, 0, -1])
        expected = [-.4, 1.4, -.42]
        np.testing.assert_allclose(tracks["LeftHand"][89], expected)
        facing = Rotation.from_euler("y", yaw).as_matrix()
        skel = type("Skeleton", (), {"bone_index": {"LeftHand": 1, "RightHand": 2}})
        sparse = JointPositions(skel, root, facing, tracks)
        pos = sparse.positions[sparse.indices.index([89, 1])]
        np.testing.assert_allclose(BASIS @ pos, [.42, 1.4, -1.4])
        world = root + facing @ expected
        joints = np.repeat(world[:, None, :], 3, axis=1)
        rotations = np.repeat(facing[:, None, :, :], 3, axis=1)
        frames = project(root, yaw, facing, [0, 1, 2], joints, rotations)
        for frame in frames:
            self.assertEqual(frame["trackers_mm"][1], [-400., 1400., -420.])
            np.testing.assert_allclose(frame["rotations_xyzw"][1], [0, 0, 0, 1])

    def test_ik_keeps_lengths_and_limits_unreachable_target(self):
        shoulder = np.array([.16, 1.46, 0])
        elbow = shoulder + [.28, 0, 0]
        wrist = elbow + [.27, 0, 0]
        for target in (np.array([.4, 1.6, -.25]), np.array([.9, 2., -.7]), shoulder):
            bend, end = solve_arm(shoulder, elbow, wrist, target, np.array([.31, -.35, .46]))
            self.assertAlmostEqual(np.linalg.norm(bend - shoulder), .28)
            self.assertAlmostEqual(np.linalg.norm(end - bend), .27)
            if target[0] == .4:
                np.testing.assert_allclose(end, target)

    def test_nod_and_interpolation_do_not_change_root(self):
        self.plan.update(targets=[])
        root, yaw, tracks = timeline(self.plan)
        facing = Rotation.from_euler("y", yaw).as_matrix()
        positions = np.zeros((90, 4, 3))
        positions[:, 1:, 2] = -.1
        matrices = np.tile(np.eye(3), (90, 4, 1, 1))
        refine(self.plan, root, facing, tracks, {"Head": 0, "LeftEye": 1, "RightEye": 2, "Jaw": 3},
               positions, matrices)
        self.assertTrue((root == 0).all())
        self.assertLess(positions[23, 1, 1], -.03)
        np.testing.assert_allclose(matrices[-1, 0], np.eye(3))
        for track in tracks.values():
            curve = interpolate(track, 90)
            for frame, position in track.items():
                np.testing.assert_allclose(curve[frame], position)

    def test_wrist_keeps_continuous_roll_through_opposed_samples(self):
        self.plan.update(look=[], targets=[dict(at_ms=0, joint="right_hand", right_mm=400,
                                                up_mm=1600, forward_mm=250)])
        root, yaw, tracks = timeline(self.plan)
        facing = Rotation.from_euler("y", yaw).as_matrix()
        bones = dict(RightArm=0, RightForeArm=1, RightHand=2, RightHandThumbEnd=3, RightHandMiddleEnd=4)
        positions = np.tile([[.16, 1.46, 0], [.44, 1.46, 0], [.71, 1.46, 0],
                             [.83, 1.43, -.05], [.90, 1.46, 0]], (90, 1, 1))
        rotations = np.tile(np.eye(3), (90, 5, 1, 1))
        rotations[1::2, 2] = Rotation.from_euler("x", np.pi).as_matrix()
        positions[1::2, 3] = [.83, 1.49, .05]
        refine(self.plan, root, facing, tracks, bones, positions, rotations)
        np.testing.assert_allclose(rotations[::2, 2], rotations[1::2, 2], atol=1e-6)
        np.testing.assert_allclose(positions[::2, 3:], positions[1::2, 3:], atol=1e-6)


if __name__ == "__main__":
    unittest.main()
