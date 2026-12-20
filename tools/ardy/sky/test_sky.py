"""Isolated protocol tests. No running Godot or network session required."""
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "pov"))
from protocol import tools_for, validate


class Island(unittest.TestCase):
    def setUp(self):
        self.call = dict(seen="a shape", intent="reach down", interaction="grab", hand="left",
                         plan=dict(description_en="Reach down gently", duration_ms=2000,
                                   destination=[], wrist=[]), point=[dict(x=105, y=700)])

    def test_scope(self):
        self.assertEqual([v["name"] for v in tools_for("sky")],
                         ["kimi_eyes", "ardy_motion", "visual_verdict"])
        validate("ardy_motion", self.call, "sky")
        validate("ardy_motion", dict(self.call, interaction="none", point=[]), "sky")
        validate("ardy_motion", dict(self.call, interaction="release"), "sky")
        validate("ardy_motion", dict(self.call, interaction="release", point=[]), "sky")
        with self.assertRaises(ValueError):
            validate("ardy_motion", self.call, "B")

    def test_reject(self):
        for extra in (dict(point=[dict(x=1001, y=0)]), dict(point=[]), dict(interaction="none"),
                      dict(object_id=1), dict(point=self.call["point"] * 2),
                      dict(plan=dict(self.call["plan"], destination=[dict(forward_mm=3000,
                                                                         right_mm=1, turn_deg=0)]))):
            with self.subTest(extra=extra), self.assertRaises(ValueError):
                validate("ardy_motion", dict(self.call, **extra), "sky")


if __name__ == "__main__":
    unittest.main()
