"""MCP contract checks, with no network, model, Blender or room."""
import base64
from copy import deepcopy
import unittest

from protocol import photo, validate
from server import controller
from verify import hand_measurement


class TestPov(unittest.TestCase):
    def setUp(self):
        self.args = dict(
            seen="物体", intent="观察", hand="left", interaction="none", object_id=0, support_id=0,
            plan=dict(duration_ms=1200, forward_mm=0, right_mm=0, turn_deg=0, targets=[],
                      look=[dict(at_ms=1200, pitch_deg=-20, yaw_deg=5)]))
        self.state = dict(self={"id": 3}, props={"box-4": {"owner": 0}, "box-2": {"owner": 0}})

    def test_only_unmodified_image(self):
        data = b"\x89PNG\r\n\x1a\n"
        msg = photo(data)
        self.assertEqual(msg, {"content": [{"type": "image", "mimeType": "image/png",
                                           "data": base64.b64encode(data).decode("ascii")}]})

    def test_plan_is_not_rewritten(self):
        original = deepcopy(self.args)
        validate("ardy_motion", self.args)
        self.assertEqual(controller(self.args, self.state), {"op": "move"})
        self.assertEqual(original, self.args)

    def test_reject_instead_of_correcting(self):
        for changes in [dict(forward_mm=2000), dict(forward_mm=True), dict(turn_deg=181),
                        dict(look=[]), dict(look=self.args["plan"]["look"] * 2),
                        dict(duration_ms=1100), dict(auto_target=True)]:
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                validate("ardy_motion", dict(self.args, plan=dict(self.args["plan"], **changes)))
        with self.assertRaises(ValueError):
            validate("kimi_eyes", {"show_coordinates": True})

    def test_grab_requires_free_object_and_release_requires_ownership(self):
        self.args.update(interaction="grab", object_id=4)
        self.assertEqual(controller(self.args, self.state),
                         dict(op="grab", prop="box-4", support="", hand=1))
        self.state["props"]["box-4"]["owner"] = 3
        self.assertEqual(controller(self.args, self.state), dict(op="move"))
        self.args.update(interaction="release", support_id=2)
        self.assertEqual(controller(self.args, self.state),
                         dict(op="release", prop="box-4", support="box-2", hand=1))
        self.state["props"]["box-4"]["owner"] = 0
        self.assertEqual(controller(self.args, self.state), dict(op="move"))

    def test_control_and_visible_wrist_are_separate(self):
        self.args.update(interaction="grab", object_id=4)
        state = dict(aim=dict(origin=[0, 700, -1650], hit=[0, 700, -1650]))
        eyes = dict(bones={"Hand.L": [0, -1.65, 1.0]}, objects={"box-4": [0, -2.0, .35]})
        self.assertEqual(hand_measurement(state, eyes, self.args), dict(
            controller_to_box_mm=0.0, wrist_to_box_mm=300.0, wrist_to_controller_mm=300.0))


if __name__ == "__main__":
    unittest.main()
