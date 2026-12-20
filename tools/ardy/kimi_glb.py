"""Export the active LC04 test take and matching local tracker references for Godot."""
import hashlib
import json
from pathlib import Path
import sys

import bpy

scene = bpy.context.scene
out = Path(sys.argv[sys.argv.index("--")+1]).resolve()
out.mkdir(exist_ok=True, parents=True)
clips = json.loads(scene["ardy_clips"])
refs = []
for clip in clips:
    data = Path(clip["source"]).read_bytes()
    if hashlib.sha256(data).hexdigest() != clip["sha256"]:
        raise ValueError("Motion changed since bake")
    frames = json.loads(data)["frames"]
    refs.append({"start": clip["start"], "gesture": clip["gesture"], "frames": [
        {k: f[k] for k in ("root_mm", "yaw_rad", "trackers_mm")} for f in frames
    ]})

scene.frame_set(1)
bpy.ops.object.select_all(action="DESELECT")
rig, = [o for o in scene.objects if o.type == "ARMATURE"]
for obj in scene.objects:
    if obj == rig or (obj.parent == rig and obj.type == "MESH" and not obj.hide_render):
        obj.hide_select = False
        obj.hide_set(False)
        obj.select_set(True)
bpy.context.view_layer.objects.active = rig
# No stage, cameras or original performance. Morph data and shader effects
# stay in the Blender take. Keep the Godot skin and a single skeleton action.
status = bpy.ops.export_scene.gltf(
    filepath=str(out/"kimi.glb"), export_format="GLB", use_selection=True,
    use_active_scene=True, export_animation_mode="ACTIVE_ACTIONS",
    export_frame_range=True, export_anim_slide_to_zero=True, export_morph=False,
    export_skins=True, export_force_sampling=True, export_cameras=False,
    export_lights=False, export_extras=False, export_yup=True,
)
if "FINISHED" not in status:
    raise RuntimeError("glTF export failed")
(out/"kimi.json").write_text(json.dumps(refs, separators=(",", ":")), encoding="utf-8")
