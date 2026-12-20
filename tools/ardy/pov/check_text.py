"""Offline control experiment with the actual local encoder and motion model."""
import argparse
import json
import os
from pathlib import Path
import sys

import numpy as np

from protocol import ROOT
from text_assets import DEFAULT_DIR, verify_weights
from verify import read, require, verify_body


def check_text(assets, out):
    os.chdir(ROOT)
    os.environ["HF_HUB_OFFLINE"] = "1"
    os.environ["TRANSFORMERS_OFFLINE"] = "1"
    sys.path.insert(0, str(ROOT / "tools/ardy"))
    from continuous import ContinuousBody

    verify_weights(assets)
    body = ContinuousBody.load(assets)
    out.mkdir(parents=True)

    def trial(engine, key, plan, previous=None):
        folder = out / key
        folder.mkdir()
        clip = engine.generate(plan, folder)
        following, _ = verify_body(folder, plan, clip["frames"], previous)
        receipt = read(folder / "conditioning.json")
        joints = np.array([f["joints_mm"] for f in clip["frames"]])
        return receipt, joints, following

    still = dict(description_en="A person stands still with their arms at their sides.",
                 duration_ms=2000, destination=[], wrist=[])
    wave = dict(still, description_en="A person raises their right hand high and waves it.")
    rest, a, _ = trial(ContinuousBody(body.model), "rest", still)
    raised, b, tail = trial(body, "wave", wave)
    continuation = dict(description_en="A person reaches forward with their right hand.",
                        duration_ms=1500, destination=[dict(forward_mm=0, right_mm=0, turn_deg=0)],
                        wrist=[dict(hand="right", right_mm=180, up_mm=1100, forward_mm=450)])
    following, c, _ = trial(body, "continuation", continuation, tail)
    require(rest["seed"] == raised["seed"] and rest["text_sha256"] != raised["text_sha256"],
            "Text was ignored")
    require(not np.array_equal(a, b), "Different prompts yielded identical poses")
    require(following["history_frames"] == 60 and c.shape[0] == 45, "Unexpected history length")
    idx = body.model.skeleton.bone_index["RightHand"]
    report = dict(same_seed=rest["seed"], rest_text_sha256=rest["text_sha256"],
                  wave_text_sha256=raised["text_sha256"],
                  mean_joint_difference_mm=round(float(np.linalg.norm(a-b, axis=2).mean()), 2),
                  rest_peak_right_wrist_mm=int(a[:, idx, 1].max()),
                  wave_peak_right_wrist_mm=int(b[:, idx, 1].max()),
                  history_frames=following["history_frames"], new_frames=c.shape[0],
                  history_matched=True)
    (out / "check.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--text-dir", type=Path, default=DEFAULT_DIR)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    print(json.dumps(check_text(args.text_dir.resolve(), args.out.resolve()), indent=2))
