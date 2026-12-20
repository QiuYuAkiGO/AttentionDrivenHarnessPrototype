"""Rebuild a continuous LC04 yard take from ARDY poses and verified near-tier echoes."""

import argparse
import hashlib
import json
import math
from pathlib import Path
import struct
import sys

import bpy
from mathutils import Vector, Quaternion

sys.path.insert(0, str(Path(__file__).resolve().parent))
from kimi import (
    X,
    Y,
    Z,
    SIDES,
    Transfer,
    aim,
    clamp,
    ease,
    meters,
    prepare,
    read_clip,
    solve,
    swing_phases,
)


def xyz(point):
    return [-point.x, point.z, point.y]


def stance(frames, bones):
    """Anchor both heels at clip boundaries and limit the stride on diagonal turns."""
    n = len(frames)
    travel = (frames[-1][1] - frames[0][1]).length
    rotation = frames[0][2].rotation_difference(frames[-1][2]).angle
    phases = swing_phases(frames)
    moving = travel > 0.04 or rotation > 0.06
    count = max(2, math.ceil(travel / 0.205), round(rotation / 0.53)) if moving else 0
    tracks = {}
    for name, suffix, sign in SIDES:
        rest = bones["Foot" + suffix].head_local

        def anchor(i):
            _, root, yaw, _ = frames[i]
            return root + yaw @ Vector(
                (sign * 0.091, rest.y, rest.z)
            ), yaw @ Quaternion(Z, 0.105 * sign)

        start = anchor(0)
        values = [(*start, 0.0)] * n
        for k in range(count):
            if (-1) ** k * phases[0][2] != sign:
                continue
            a, b = round(k * (n - 1) / count), round((k + 1) * (n - 1) / count)
            goal = anchor(
                n - 1 if k >= count - 2 else round((k + 1.36) * (n - 1) / count)
            )
            lift = clamp(
                max(f[0][name + "Foot"].z for f in frames[a : b + 1]) - 0.07,
                0.023,
                0.046,
            )
            for i in range(a, b + 1):
                t = (i - a) / (b - a)
                h = lift * math.sin(math.pi * t) ** 2
                values[i] = (
                    start[0].lerp(goal[0], ease(t)) + Z * h,
                    start[1].slerp(goal[1], ease(t)),
                    h,
                )
            values[b + 1 :] = [(*goal, 0.0)] * (n - b - 1)
            start = goal
        tracks[sign] = values
    return tracks


def material(name, color):
    mat = bpy.data.materials.new(name)
    mat.diffuse_color = (*color, 1.0)
    mat.roughness = 0.62
    shader = next(n for n in mat.node_tree.nodes if n.type == "BSDF_PRINCIPLED")
    shader.inputs["Base Color"].default_value = (*color, 1.0)
    shader.inputs["Roughness"].default_value = 0.61
    return mat


def part(parent, loc, dims, mat, radius):
    bpy.ops.mesh.primitive_cube_add(size=1)
    obj = bpy.context.object
    obj.name = mat.name
    obj.parent = parent
    obj.location = loc
    for v in obj.data.vertices:
        for i in range(3):
            v.co[i] *= dims[i]
    obj.data.materials.append(mat)
    bev = obj.modifiers.new("Edge", "BEVEL")
    bev.width = radius
    bev.segments = 4
    obj.modifiers.new("Normals", "WEIGHTED_NORMAL")
    return obj


COLORS = {
    "box-1": (0.025, 0.45, 0.385),
    "box-2": (0.94, 0.414, 0.103),
    "box-3": (0.128, 0.22, 0.69),
}


def crate(key):
    obj = bpy.data.objects.new(key, None)
    bpy.context.scene.collection.objects.link(obj)
    color = COLORS.get(key, (0.43, 0.4, 0.53))
    mat = material(key + " / paint", color)
    edge = material(key + " / rim", [x * 0.67 for x in color])
    ink = material("Porcelain lettering", (0.98, 0.98, 1.0))
    part(obj, (0, 0, 0), (0.698,) * 3, edge, 0.032)
    for side in range(4):
        a = side * math.pi / 2
        q = Quaternion(Z, a)
        panel = part(obj, q @ Vector((0, -0.347, 0)), (0.616, 0.008, 0.616), mat, 0.004)
        panel.rotation_euler.z = a
        text = bpy.data.curves.new("Mark", "FONT")
        text.body = key[-1].zfill(2)
        text.align_x = "CENTER"
        text.align_y = "CENTER"
        text.size = 0.245
        text.extrude = 0.0005
        label = bpy.data.objects.new("Mark " + key, text)
        bpy.context.scene.collection.objects.link(label)
        label.data.materials.append(ink)
        label.parent = obj
        label.location = q @ Vector((0, -0.352, 0))
        label.rotation_euler = (math.pi / 2, 0, a)
    part(obj, (0, 0, 0.346), (0.616, 0.616, 0.008), mat, 0.004)
    return obj


class Lift(Transfer):
    def apply(self, i, raw, feet, number, weight, cube, reach):
        self.state = i, raw, feet, weight, cube, reach
        self.frame(i, raw, feet, number)

    def key(self, translation, number):
        i, (j, root, yaw, head), feet, w, cube, reach = self.state
        q, b = self.offsets, self.bones
        hips = b["Hips"].head_local
        # The cube is 70 cm tall. Crouch to reach the rim without scaling any bones.
        bend = clamp((1.205 - (cube.z + 0.35)) / 0.505) * w
        base = hips + translation + yaw @ Vector((0, 0.062 * bend, -0.135 * bend))
        for name, s, sign in SIDES:
            if bend > 0:
                ankle, foot, _ = feet[sign][i]
                hip = base + yaw @ (b["Thigh" + s].head_local - hips)
                a, c = "Thigh" + s, "Shin" + s
                u, v = solve(
                    ankle - hip,
                    foot @ Vector((sign * 0.095, -0.5, 0)),
                    b[a].length,
                    b[c].length,
                )
                q[a] = aim(self.vector(a), u, yaw)
                q[c] = aim(self.vector(c), v, q[a])
        if bend > 0:
            self.skirt(yaw, number)
        # Damp the per-clip changes of the source chest, retaining lean and gaze.
        for key, deg in (("Spine", 32), ("Chest", 42), ("UpperChest", 49)):
            raw_delta = yaw.inverted() @ q[key]
            q[key] = (
                yaw
                @ Quaternion(X, math.radians(deg * bend + 5 * w))
                @ Quaternion().slerp(raw_delta, 0.17 * (1 - w))
            )
        q["Neck"] = q["UpperChest"].slerp(head, 0.45)
        q["Swing.Back"] = yaw.slerp(head, 0.16)
        q["Swing.Front"] = yaw.slerp(head, 0.54)
        # Forward kinematics of the ribcage locates each shoulder socket.
        chest = base.copy()
        for a, c in (("Hips", "Spine"), ("Spine", "Chest"), ("Chest", "UpperChest")):
            chest += q[a] @ (b[c].head_local - b[a].head_local)
        for name, s, sign in SIDES:
            sh, arm, fore, hand = [
                a + s for a in ("Shoulder", "UpperArm", "Forearm", "Hand")
            ]
            q[sh] = q["UpperChest"] @ Quaternion(Y, -sign * 0.055 * w)
            socket = chest + q["UpperChest"] @ (
                b[sh].head_local - b["UpperChest"].head_local
            )
            socket += q[sh] @ (b[arm].head_local - b[sh].head_local)
            # Match the visible grip on the near rim. VRlite uses a single
            # controller's vertical projection to choose the release point.
            touch = cube + yaw @ Vector((sign * 0.214, 0.385, 0.375))
            wrist = yaw.inverted() @ (j[name + "Hand"] - root)
            idle = base + yaw @ Vector((sign * 0.235, -0.144, 0.011))
            reaching = root + yaw @ Vector(
                (
                    sign * 0.226,
                    -min(0.34, abs(wrist.y)),
                    clamp(wrist.z + 0.02, 0.75, 1.36),
                )
            )
            goal = idle.lerp(reaching, reach).lerp(touch, w)
            hint = (
                yaw @ Vector((sign * 0.17, 0.09, -0.31))
                + (j[name + "ForeArm"] - j[name + "Arm"]) * 0.19
            )
            u, v = solve(goal - socket, hint, b[arm].length, b[fore].length)
            q[arm] = aim(self.vector(arm), u, q[sh])
            q[fore] = aim(self.vector(fore), v, q[arm])
            axis = b["Middle.01" + s].head_local - b[hand].head_local
            across = b["Index.01" + s].head_local - b["Little.01" + s].head_local
            direction = yaw @ Vector((-sign * 0.10, -1.0, -0.066)).normalized()
            palm = aim(axis, direction, q[fore])
            span = palm @ across
            span = (span - direction * span.dot(direction)).normalized()
            thumb = direction.cross(Z).normalized() * sign
            roll = math.atan2(direction.dot(span.cross(thumb)), span.dot(thumb))
            control = max(w, reach * 0.72)
            q[hand] = q[fore].slerp(Quaternion(direction, roll) @ palm, control)
            self.fingers(s, sign, hand, control, False)
        super().key(base - hips, number)


def read_segment(path, offset, echo):
    data = json.loads(path.read_bytes())
    original = read_clip(path)
    frames = []
    for i, (joints, base, yaw, head) in enumerate(original):
        record = echo.get(offset + i + 1)
        if record is None:
            raise ValueError(
                f"Missing echo at {offset + i + 1}. This exact replay requires every sample."
            )
        x, y, z, angle = struct.unpack_from("<iiiH", record, 12)
        root = meters((x, y, z))
        heading = Quaternion(Z, angle * math.tau / 65536)
        adjust = heading @ yaw.inverted()
        world = {k: root + adjust @ (p - base) for k, p in joints.items()}
        frames.append((world, root, heading, adjust @ head))
        f = data["frames"][i]
        f["root_mm"] = [x, y, z]
        f["yaw_rad"] = angle * math.tau / 65536
        f["joints_mm"] = [[round(v * 1000) for v in xyz(p)] for p in world.values()]
        net = struct.unpack_from("<9h", record, 26)
        if any(
            abs(q * 0.5 - v) > 0.251
            for q, v in zip(net, [v for point in f["trackers_mm"] for v in point])
        ):
            raise ValueError("Tracker mismatch")
    return data, frames


def build(source, dest):
    report = json.loads((source / "session.json").read_bytes())
    echo = (source / "echo.bin").read_bytes()
    packets = {
        struct.unpack_from("<H", echo, i + 5)[0]: echo[i : i + 62]
        for i in range(0, len(echo), 62)
    }
    if report["left"]["status"] != "left" or report["left"]["seq"] != len(packets):
        raise ValueError("Incomplete yard session")
    scene, rig = prepare()
    objects = {key: crate(key) for key in report["joined"]["props"]}
    poses = Lift(rig, "none")
    serial = []
    keys = []
    chapters = []
    frame_id = 1
    holding = None
    last_pose = {}
    for k, entry in enumerate(report["turns"], 1):
        if "after" not in entry:
            continue
        before, after = entry["before"], entry["after"]
        action, subject = entry["decision"]["action"].split("/")
        data, frames = read_segment(
            source / str(k) / "motion.json", frame_id - 1, packets
        )
        serial.extend(data["frames"])
        if len(serial) != after["seq"]:
            raise ValueError("Clip sequence mismatch")
        releasing = (
            entry["command"]["op"] == "release" and after["status"] == "confirmed"
        )
        grabbing = entry["command"]["op"] == "grab" and after["status"] == "confirmed"
        chapters.append(
            dict(
                start=frame_id,
                end=len(serial),
                action=action,
                subject=subject,
                intent=entry["decision"]["intent"],
                status=after["status"],
            )
        )
        scene.timeline_markers.new(f"{k:02}  {action}  /  {subject}", frame=frame_id)
        feet = stance(frames, rig.data.bones)
        stationary = {
            name: meters(obj["position"]) + Z * 0.35
            for name, obj in before["props"].items()
        }
        for i, raw in enumerate(frames):
            t = i / (len(frames) - 1)
            j, root, yaw, _ = raw
            pickup = action == "grab"
            w = 1.0 if holding else 0.0
            reach = 0.0
            if pickup:
                w = ease((t - 0.30) / 0.54)
                reach = ease(t / 0.48)
            elif action == "step_back" and last_pose.get("dropped"):
                w = 1 - ease(t / 0.19)
                reach = 1 - ease(t / 0.45)
            cube = stationary.get(subject, Vector((0.0, 0.0, 0.35)))
            drawn = {}
            for key, pos in stationary.items():
                rotation = 0.0
                if key == holding:
                    rotation = math.atan2((yaw @ X).y, (yaw @ X).x)
                    up = (j["LeftHand"].z + j["RightHand"].z) * 0.5
                    h = clamp(up - 0.347, 0.35, 0.91)
                    if action == "carry":
                        h = 0.883 + 0.235 * ease(t / 0.48)
                    if releasing:
                        final = meters(after["props"][key]["position"]) + Z * 0.35
                        h = last_pose["cube"].z + (
                            final.z - last_pose["cube"].z
                        ) * ease(t / 0.88)
                    pos = root + yaw @ Vector((0, -0.692, h))
                    if action == "lift":
                        pos = last_pose["cube"].lerp(pos, ease(t / 0.12))
                    if releasing:
                        pos = pos.lerp(final, ease(t / 0.84))
                    cube = pos
                elif pickup and key == subject:
                    cube = pos
                if (
                    not holding
                    and last_pose.get("dropped")
                    and key == last_pose["dropped"]
                ):
                    cube = pos
                obj = objects[key]
                obj.location = pos
                obj.rotation_euler.z = rotation
                obj.keyframe_insert("location", frame=frame_id)
                obj.keyframe_insert("rotation_euler", frame=frame_id)
                drawn[key] = [xyz(pos), rotation]
            keys.append(drawn)
            poses.apply(i, raw, feet, frame_id, w, cube, reach)
            frame_id += 1
        last_pose = {"cube": cube, "dropped": holding if releasing else None}
        if grabbing:
            holding = subject
        if releasing:
            holding = None
    scene.frame_end = frame_id - 1
    rig.animation_data.action.name = "Neon / Yard"
    # Native expressions are local to Blender; the VRlite skin has no morph tracks.
    face = scene.objects["Face"].data.shape_keys
    for chapter in chapters:
        mid = (chapter["start"] + chapter["end"]) // 2
        for dt, value in ((-4, 0.0), (0, 1.0), (4, 0.0)):
            blink = face.key_blocks["vrc.Blink"]
            blink.value = value
            blink.keyframe_insert("value", frame=mid + dt)
    scene.frame_set(1)
    dest.mkdir(parents=True, exist_ok=False)
    path = dest / "world-motion.json"
    data["frames"] = serial
    path.write_text(json.dumps(data, separators=(",", ":")), encoding="utf8")
    scene["ardy_clips"] = json.dumps(
        [
            dict(
                source=str(path),
                sha256=hashlib.sha256(path.read_bytes()).hexdigest(),
                start=1,
                end=len(serial),
                gesture="yard",
            )
        ]
    )
    (dest / "yard.json").write_text(
        json.dumps(dict(chapters=chapters, props=keys), ensure_ascii=False),
        encoding="utf8",
    )
    stage(scene, chapters)
    bpy.context.preferences.filepaths.save_version = 0
    bpy.ops.wm.save_as_mainfile(filepath=str(dest / "Neon-Kimi.blend"), compress=True)
    print("Baked", len(serial), "frames")


def stage(scene, chapters):
    scene.render.resolution_x, scene.render.resolution_y = 1280, 800
    scene.render.resolution_percentage = 100
    scene.render.film_transparent = False
    scene.render.use_persistent_data = True
    scene.render.use_motion_blur = False
    scene.render.image_settings.file_format = "PNG"
    scene.render.image_settings.color_mode = "RGB"
    scene.render.image_settings.color_depth = "8"
    scene.render.filepath = "//frames/"
    scene.cycles.samples = 10
    scene.cycles.max_bounces = 4
    scene.cycles.use_denoising = True
    scene.cycles.denoiser = "OPTIX"
    part(
        None,
        (0, 0, -0.056),
        (60, 60, 0.11),
        material("Studio", (0.60, 0.67, 0.78)),
        0.003,
    )
    camera = bpy.data.objects.new("Neon / camera", bpy.data.cameras.new("Yard"))
    scene.collection.objects.link(camera)
    camera.data.type = "ORTHO"
    scene.camera = camera
    transport = next((c for c in chapters if c["action"] == "carry"), None)
    cut = (
        round(0.53 * transport["start"] + 0.47 * transport["end"])
        if transport
        else scene.frame_end // 2
    )
    camera.data.ortho_scale = 4.38
    shots = [
        (1, -13, -0.75, -0.63),
        (cut - 1, -6, -0.63, -0.76),
        (cut, -102, -0.04, -1.19),
        (scene.frame_end, -83, -0.05, -1.52),
    ]
    for number, degrees, x, y in shots:
        angle = math.radians(degrees)
        center = Vector((x, y, 0.72))
        camera.location = center + Vector(
            (4 * math.sin(angle), -4 * math.cos(angle), 1.44)
        )
        camera.rotation_euler = (
            (center - camera.location).to_track_quat("-Z", "Y").to_euler()
        )
        camera.keyframe_insert("location", frame=number)
        camera.keyframe_insert("rotation_euler", frame=number)
    scene.frame_set(1)
    for area in bpy.context.screen.areas:
        if area.type == "VIEW_3D":
            space = area.spaces.active
            space.region_3d.view_perspective = "CAMERA"
            space.overlay.show_overlays = False
            space.shading.type = "MATERIAL"


if __name__ == "__main__":
    a = argparse.ArgumentParser()
    a.add_argument("source", type=Path)
    a.add_argument("dest", type=Path)
    args = a.parse_args(sys.argv[sys.argv.index("--") + 1 :])
    build(args.source.resolve(), args.dest.resolve())
