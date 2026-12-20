"""Inspect evaluated LC04 meshes in a saved take, including heel/sole contact."""
import json
import math
from pathlib import Path
import sys

import bpy
from mathutils import Vector
from mathutils.bvhtree import BVHTree
import numpy as np


scene = bpy.context.scene
deps = bpy.context.evaluated_depsgraph_get()
rig, = [obj for obj in scene.objects if obj.type == "ARMATURE"]
clips = json.loads(scene["ardy_clips"])
objects = {name: next(o for o in scene.objects if o.name.startswith(name))
           for name in ("D202 ", "S01 ", "D74.L", "D74.R", "D75.L", "D75.R")}


def vertices(prefix):
    obj = objects[prefix].evaluated_get(deps)
    mesh = obj.data
    coords = np.empty((len(mesh.vertices), 3), "f")
    mesh.vertices.foreach_get("co", coords.ravel())
    world = np.asarray(obj.matrix_world, dtype="f")
    return coords @ world[:3, :3].T + world[:3, 3]


def tree(prefix, cutoff=None):
    mesh = objects[prefix].evaluated_get(deps).data
    triangles = np.empty((len(mesh.loop_triangles), 3), "i")
    mesh.loop_triangles.foreach_get("vertices", triangles.ravel())
    xyz = vertices(prefix)
    if cutoff is not None:
        triangles = triangles[(xyz[:, 2][triangles].max(1) >= cutoff)]
    return BVHTree.FromPolygons(xyz, triangles, all_triangles=True)


def measure(clip):
    bones = rig.pose.bones
    feet = []
    collision = []
    heights = []
    nod = []
    start = None
    for i in range(clip["start"], clip["end"]+1):
        scene.frame_set(i)
        if start is None:
            start = bones["Hips"].head.copy()
        head = bones["Head"]
        rotation = head.matrix.to_quaternion() @ head.bone.matrix_local.to_quaternion().inverted()
        nod.append(math.degrees(math.asin(max(-1., min(1., (rotation @ Vector((0, -1, 0))).z)))))
        heights.append([bones["Hand."+s].head.z for s in "LR"])
        feet.append([min(float(vertices(part+s)[:, 2].min()) for part in ("D74.", "D75.")) for s in "LR"])
        skirt = tree("D202 ")
        tights = tree("S01 ", float(vertices("D202 ")[:, 2].min())-.001)
        if skirt.overlap(tights):
            collision.append(i)
    hips = bones["Hips"]
    turn = (hips.matrix.to_quaternion() @ hips.bone.matrix_local.to_quaternion().inverted()).to_euler().z
    return {
        "start": clip["start"], "end": clip["end"], "gesture": clip["gesture"],
        "motion_sha256": clip["sha256"],
        "travel_m": round((hips.head-start).xy.length, 4),
        "end_turn_right_deg": round(-math.degrees(turn), 3),
        "min_head_pitch_deg": round(min(nod), 3),
        "peak_wrist_height_m_LR": np.max(heights, axis=0).round(4).tolist(),
        "max_support_error_mm": round(float(np.max(np.abs(np.min(feet, axis=1))))*1000, 5),
        "last_sole_z_mm_LR": (np.array(feet[-1])*1000).round(5).tolist(),
        "skirt_tights_intersection_frames": collision,
    }


report = {"fps": scene.render.fps, "frames": scene.frame_end, "bones": len(rig.data.bones),
          "facial_keys": len(scene.objects["Face"].data.shape_keys.key_blocks),
          "takes": [measure(clip) for clip in clips]}
path = Path(sys.argv[sys.argv.index("--")+1])
with path.open("x", encoding="utf8") as output:
    json.dump(report, output, indent=2)
print(report)
if any(c["max_support_error_mm"] > 1 or c["skirt_tights_intersection_frames"] for c in report["takes"]):
    raise RuntimeError("Inspect the ground contacts and garment intersections listed in the report")
