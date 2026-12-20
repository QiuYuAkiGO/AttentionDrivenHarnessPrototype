"""Blender worker. One resident, unsaved LC04 scene, one view per observation."""
import json
import math
from pathlib import Path
import struct
import sys

import bpy
from mathutils import Quaternion

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from kimi import Transfer, Y, Z, foot_contacts, meters, prepare
from kimi_yard import crate, material, part, read_segment


class Eyes:
    def __init__(self, directory, gpu):
        sys.path.insert(0, str(gpu.parent))
        from configure_cycles_gpu import configure_cycles_gpu

        self.directory = directory
        scene, self.rig = prepare()
        self.scene = scene
        self.pose = Transfer(self.rig, "none")
        self.boxes = {}
        self.grasp = {}
        self.frame = 0
        # A camera inside the skull sees the owner's face and hair from inside.
        # Preserve shadows and the rest of the avatar, including arms and hands.
        for obj in scene.objects:
            if obj.type == "MESH" and obj.parent == self.rig and not obj.name.startswith(
                ("B02", "D62", "S01", "D20", "K11", "K12", "D7", "D10", "D11")
            ):
                obj.visible_camera = False
        part(None, (0, 0, -.056), (60, 60, .11), material("Floor", (.60, .67, .78)), .003)
        cam = bpy.data.objects.new("LC04 eyes", bpy.data.cameras.new("Eyes"))
        scene.collection.objects.link(cam)
        scene.camera = cam
        cam.data.angle = math.radians(102)
        cam.data.clip_start = .025
        cam.rotation_mode = "QUATERNION"
        scene.render.engine = "CYCLES"
        self.gpu = configure_cycles_gpu(scene)
        scene.render.resolution_x, scene.render.resolution_y = 960, 800
        scene.render.resolution_percentage = 100
        scene.render.film_transparent = False
        scene.render.use_persistent_data = True
        scene.render.use_motion_blur = False
        scene.render.image_settings.file_format = "PNG"
        scene.render.image_settings.color_mode = "RGB"
        scene.render.image_settings.color_depth = "8"
        scene.cycles.samples = 8
        scene.cycles.max_bounces = 4
        scene.cycles.use_denoising = True
        scene.cycles.denoiser = "OPTIX"

    def apply(self, path, end):
        raw = (self.directory / "echo.bin").read_bytes()
        packets = {struct.unpack_from("<H", raw, i + 5)[0]: raw[i:i+62]
                   for i in range(0, len(raw), 62)}
        _, frames = read_segment(path, self.frame, packets)
        if self.frame + len(frames) != end:
            raise ValueError("The ARDY clip and VRlite echo sequence disagree")
        contacts, _ = foot_contacts(frames, self.rig.data.bones)
        for i, frame in enumerate(frames):
            self.frame += 1
            self.pose.frame(i, frame, contacts, self.frame)
        self.scene.frame_end = self.frame

    def capture(self, step):
        state = json.loads((step / "world.json").read_bytes())
        if (step / "motion.json").exists():
            self.apply(step / "motion.json", state["seq"])
        scene = self.scene
        scene.frame_set(max(1, self.frame))
        bpy.context.view_layer.update()
        rig = self.rig.evaluated_get(bpy.context.evaluated_depsgraph_get())
        bones = rig.pose.bones
        loc = {k: rig.matrix_world @ bones[k].head for k in
               ("Eye.L", "Eye.R", "Hand.L", "Hand.R")}
        head = bones["Head"]
        turn = head.matrix.to_quaternion() @ head.bone.matrix_local.to_quaternion().inverted()
        cam = scene.camera
        cam.location = (loc["Eye.L"] + loc["Eye.R"]) * .5
        cam.rotation_quaternion = turn @ (-Y).to_track_quat("-Z", "Y")
        heading = Quaternion(Z, state["self"]["yaw"] * math.tau / 65536)
        for key, prop in state["props"].items():
            if key not in self.boxes:
                self.boxes[key] = crate(key)
            obj = self.boxes[key]
            if prop["owner"] == state["self"]["id"]:
                # An owned prop has no free-world anchor. Keep its initial wrist
                # offset until release, without moving a joint toward the prop.
                if key not in self.grasp:
                    request = json.loads((step / "call.json").read_bytes())["arguments"]
                    hand = "Hand.L" if request["hand"] == "left" else "Hand.R"
                    self.grasp[key] = hand, heading.inverted() @ (obj.location - loc[hand])
                hand, offset = self.grasp[key]
                obj.location = loc[hand] + heading @ offset
            else:
                self.grasp.pop(key, None)
                obj.location = meters(prop["position"]) + .35 * Z
        scene.render.filepath = str(step / "eyes.png")
        bpy.ops.render.render(write_still=True)
        metadata = dict(frame=self.frame, camera=list(cam.location),
                        rotation_wxyz=list(cam.rotation_quaternion), fov_x=cam.data.angle_x,
                        bones={k: list(v) for k, v in loc.items()},
                        objects={k: list(o.location) for k, o in self.boxes.items()}, gpu=self.gpu)
        (step / "eyes.json").write_text(json.dumps(metadata, indent=2), encoding="utf-8")


if __name__ == "__main__":
    folder, gpu_file = map(Path, sys.argv[sys.argv.index("--") + 1:])
    eyes = Eyes(folder, gpu_file)
    for line in sys.stdin:
        key = line.strip()
        if not key.isdecimal():
            break
        eyes.capture(folder / key)
        print("KIMI_EYES_READY", key, flush=True)
