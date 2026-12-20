"""Build a standalone copy of the local Sky Island world without editing VRlite."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
PROJECT = ROOT / ".vrlite/sky-b"
WORLD = Path("worlds/sky_island")


def patch(text, before, after, count=1):
    if text.count(before) != count:
        raise ValueError("Incompatible Sky Island source near " + before)
    return text.replace(before, after)


def prepare(source, godot):
    original = source / "client" / WORLD
    target = PROJECT / WORLD
    if original.resolve() == target.resolve() or not (original / "kimi/kimi.scn").is_file():
        raise ValueError("Expected a separate VRlite checkout with Sky Island and Kimi")
    project = (source / "tools/sky-island/preview.godot").read_text("utf-8")
    project = patch(project, "VRlite/SkyIsland/Preview", "VRlite/SkyIsland/ARDYLab")
    project = patch(project, "res://worlds/sky_island/visit.tscn", "res://ardy/scene.tscn")
    scene = (original / "visit.tscn").read_text("utf-8")
    scene = patch(scene, "res://worlds/sky_island/visit.gd", "res://ardy/island.gd")
    carry = (original / "carry.gd").read_text("utf-8")
    # Only the aiming direction changes. All selection, reservation, storage,
    # visibility, collision and commit rules remain the game's own.
    carry = patch(carry, "var actor\n", "var actor\nvar pointer_axis:=Vector3.ZERO\n")
    carry = patch(carry, "var axis:Vector3=-actor.cam.global_basis.z",
                  "var axis:Vector3=pointer_axis if pointer_axis!=Vector3.ZERO else -actor.cam.global_basis.z", 2)
    carry = patch(carry, 'return {"target":r,"error":""}', 'return {"target":r,"error":"","hit":hit.position}')
    visit = (original / "visit.gd").read_text("utf-8")
    visit = patch(visit, 'if DisplayServer.get_name()!="headless": Input.mouse_mode=',
                  'if DisplayServer.get_name()!="headless" and not OS.has_environment("ARDY_ROOM"): Input.mouse_mode=')
    shutil.copytree(original, target, dirs_exist_ok=True)
    (target / "carry.gd").write_text(carry, encoding="utf-8")
    (target / "visit.gd").write_text(visit, encoding="utf-8")
    (PROJECT / "project.godot").write_text(project + "\n[sky_island]\nstandalone_review=true\n", encoding="utf-8")
    scripts = PROJECT / "ardy"
    scripts.mkdir(exist_ok=True)
    (scripts / "scene.tscn").write_text(scene, encoding="utf-8")
    for script in HERE.glob("*.gd"):
        shutil.copy2(script, scripts)
    (PROJECT / "Play.cmd").write_text(
        '@echo off\nset ARDY_ROOM=\nstart "" "' + str(godot) + '" --path "%~dp0." -- --no-registry\n',
        encoding="utf-8")
    completed = subprocess.run([godot, "--headless", "--path", PROJECT, "--import"],
                               creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
                               stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    (PROJECT / "import.log").write_bytes(completed.stdout)
    if completed.returncode or b"SCRIPT ERROR:" in completed.stdout:
        raise RuntimeError("Check " + str(PROJECT / "import.log"))
    print(PROJECT / "Play.cmd")


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("vrlite", type=Path)
    ap.add_argument("--godot", default=shutil.which("godot"))
    args = ap.parse_args()
    prepare(args.vrlite.resolve(), Path(args.godot).resolve(strict=True))
