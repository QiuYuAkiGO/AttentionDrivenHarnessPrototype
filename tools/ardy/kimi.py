"""Bake a local ARDY/VRlite motion.json onto a Kimi LC04 working copy in Blender 5.2.

Run through bake-kimi.ps1. No scripts from the input file are needed.
"""
import argparse
import hashlib
import json
import math
from pathlib import Path
import sys

import bpy
from mathutils import Matrix, Quaternion, Vector

X, Y, Z = (Vector(v) for v in ((1, 0, 0), (0, 1, 0), (0, 0, 1)))
# VRlite +X is the actor's right. In Kimi's rest frame it is -X.
BASIS = Matrix(((-1, 0, 0), (0, 0, 1), (0, 1, 0))).to_quaternion()
SIDES = (("Left", ".L", 1), ("Right", ".R", -1))


def clamp(x, lo=0.0, hi=1.0):
    return min(hi, max(lo, x))


def ease(t):
    t = clamp(t)
    return t * t * (3 - 2 * t)


def meters(mm):
    x, y, z = mm
    return Vector((-x, z, y)) * .001


def read_clip(path):
    data = json.loads(path.read_bytes())
    if data["fps"] != 30 or not 30 <= len(data["frames"]) <= 180:
        raise ValueError("Expected an ARDY clip of 1–6 s at 30 fps")
    frames = []
    for frame in data["frames"]:
        joints = {k: meters(v) for k, v in zip(data["joints"], frame["joints_mm"], strict=True)}
        root = meters(frame["root_mm"])
        yaw = Quaternion(Z, frame["yaw_rad"])
        x, y, z, w = frame["rotations_xyzw"][0]
        head = yaw @ BASIS @ Quaternion((w, x, y, z)).normalized() @ BASIS.inverted()
        if not all(math.isfinite(v) for vec in [*joints.values(), root, head] for v in vec):
            raise ValueError("Non-finite tracker or joint")
        frames.append((joints, root, yaw, head))
    return frames


def solve(span, pole, a, b):
    """Two-link chain, fixed rest lengths. Return each segment in world space."""
    d = clamp(span.length, abs(a - b) + .002, a + b - .0001)
    axis = span.normalized() if span.length > .0001 else -Z
    bend = pole - axis * pole.dot(axis)
    if bend.length < 1e-5:
        bend = axis.orthogonal()
    along = (a*a - b*b + d*d) / (2*d)
    upper = axis * along + bend.normalized() * math.sqrt(max(0., a*a - along*along))
    return upper, axis * d - upper


def swing_phases(frames):
    """Find the moving ankle from horizontal speed and clearance, with hysteresis."""
    n = len(frames)
    score = {}
    for name, _, sign in SIDES:
        foot = [j[name+"Foot"] for j, *_ in frames]
        floor = min(p.z for p in foot)
        score[sign] = []
        for i, p in enumerate(foot):
            a, b = max(0, i-4), min(n-1, i+4)
            speed = (foot[b]-foot[a]).xy.length / (b-a)
            score[sign].append(speed + .22 * (p.z - floor))
    delta = [l-r for l, r in zip(score[1], score[-1])]
    phase = 1 if sum(delta[:6]) >= 0 else -1
    cuts = [(0, phase)]
    for i in range(6, n-6):
        if i - cuts[-1][0] >= 8 and sum(delta[i-2:i+3]) * phase < -.013:
            phase *= -1
            cuts.append((i, phase))
    # Uneven source contacts can put two steps in rapid succession. Ease
    # boundaries toward an even cadence while keeping the order and count.
    beat = [round(.33*t + .67*i*(n-1)/len(cuts)) for i, (t, _) in enumerate(cuts)]
    beat.append(n-1)
    return [(beat[i], beat[i+1], sign) for i, (_, sign) in enumerate(cuts)]


def foot_contacts(frames, bones):
    """Stabilize a standing or walking clip on a flat floor in LC04 shoes."""
    n = len(frames)
    steps = swing_phases(frames)
    travel = (frames[-1][1] - frames[0][1]).length
    turn = frames[0][2].rotation_difference(frames[-1][2]).angle
    if travel < .04 and turn < .10:
        steps = []
    tracks = {}
    for name, suffix, sign in SIDES:
        rest = bones["Foot"+suffix].head_local
        def anchor(i):
            j, root, yaw, _ = frames[i]
            toe = yaw.inverted() @ (j[name+"ToeBase"] - j[name+"Foot"])
            angle = clamp(math.atan2(toe.x, -toe.y), -.28, .28) * .56
            offset = yaw @ Vector((sign * .083, rest.y, rest.z))
            return root + offset, yaw @ Quaternion(Z, angle)

        start = anchor(0)
        values = [(*start, 0.)] * n
        for k, (a, b, moving) in enumerate(steps):
            if moving != sign:
                continue
            # Set down near the centre of mass, avoiding overstriding in heels.
            end = b
            goal = anchor(end)
            lift = max(f[0][name+"Foot"].z for f in frames[a:b+1])
            height = clamp(lift - .080, .024, .042)
            for i in range(a, b+1):
                t = clamp(((i-a)/(b-a) - .055) / .89)
                h = height * math.sin(math.pi*t)**2
                p = start[0].lerp(goal[0], ease(t)) + Z*h
                values[i] = p, start[1].slerp(goal[1], ease(t)), h
            for i in range(b+1, n):
                values[i] = (*goal, 0.)
            start = goal
        tracks[sign] = values
    return tracks, steps


def aim(rest, goal, parent):
    return (parent @ rest).rotation_difference(goal) @ parent


class Transfer:
    """Compute world rotations relative to rest, then key the local pose channels."""
    def __init__(self, rig, gesture):
        self.rig = rig
        self.bones = rig.data.bones
        self.prev = {}
        self.offsets = {}
        self.gesture = gesture
        skirt = next(o for o in bpy.context.scene.objects if o.name.startswith("D202 "))
        # The corrective bones are shared with other garments. Locate each
        # panel by its actual weights on this skirt, not by the bone's origin.
        centers = {}
        for v in skirt.data.vertices:
            for g in v.groups:
                name = skirt.vertex_groups[g.group].name
                if name.startswith("GC."):
                    p, w = centers.get(name, (Vector(), 0.))
                    centers[name] = p + v.co*g.weight, w+g.weight
        self.panels = {name: p/w for name, (p, w) in centers.items() if w > .001}

    def vector(self, name):
        b = self.bones[name]
        return b.tail_local - b.head_local

    def fingers(self, suffix, sign, hand, raised, point):
        b, q = self.bones, self.offsets
        axis = (b["Middle.01"+suffix].head_local - b[hand].head_local).normalized()
        across = b["Index.01"+suffix].head_local - b["Little.01"+suffix].head_local
        inward = axis.cross(across).normalized() * sign
        width = inward.cross(axis)*sign
        for finger, spread in (("Index", .15), ("Middle", .025), ("Ring", -.10), ("Little", -.24)):
            angles = (4, 8, 14)
            if point:
                angles = (0, 0, 4) if finger == "Index" else (58, 129, 171)
            for i, degrees in enumerate(angles, 1):
                name = f"{finger}.{i:02d}{suffix}"
                angle = math.radians(degrees)
                direction = (axis + width*spread)*math.cos(angle) + inward*math.sin(angle)
                target = self.vector(name).rotation_difference(direction)
                q[name] = q[hand] @ Quaternion().slerp(target, raised)
        for i in range(1, 4):
            name = f"Thumb.{i:02d}{suffix}"
            target = self.vector(name).rotation_difference(axis*.65 + width*.76 + inward*.12)
            q[name] = q[hand] @ Quaternion().slerp(target, raised if not point else 0.)

    def skirt(self, yaw, number):
        # Only pose existing hem controls, preserving LC04 geometry and binding.
        flex = {}
        for _, s, sign in SIDES:
            name = "Thigh"+s
            direction = yaw.inverted() @ self.offsets[name] @ self.vector(name).normalized()
            flex[sign] = max(0., -direction.y-.11)
        for name, p in self.panels.items():
            bone = self.rig.pose.bones[name]
            weight = ease((p.x+.10)/.20)
            forward = (flex[1]*weight + flex[-1]*(1-weight)) * ease(-p.y/.10)
            adjust = Vector((0., -.15*forward, .019*forward))
            bone.location = bone.bone.matrix_local.to_quaternion().inverted() @ adjust
            bone.keyframe_insert("location", frame=number, group="Skirt")

    def frame(self, i, raw, contacts, number):
        joints, root, yaw, head = raw
        q = self.offsets = {"Hips": yaw}
        b = self.bones
        hips = b["Hips"].head_local
        # Counter the weight of the raised leg. Preserve the horizontal path at rest.
        sway = clamp((contacts[-1][i][2] - contacts[1][i][2]) * .45, -.024, .024)
        base = hips + root + yaw @ (X * sway)
        limit = []
        for _, s, sign in SIDES:
            ankle = contacts[sign][i][0]
            hip = base + yaw @ (b["Thigh"+s].head_local - hips)
            length = b["Thigh"+s].length + b["Shin"+s].length
            limit.append(ankle.z + math.sqrt(max(0., length**2 - (ankle-hip).xy.length_squared))
                         - (hip.z-base.z))
        # Smooth the change of the limiting leg to avoid snapping a knee.
        base.z = (sum(limit) - math.hypot(limit[0]-limit[1], .022))*.5 - .002
        for name, s, sign in SIDES:
            ankle, foot, _ = contacts[sign][i]
            hip = base + yaw @ (b["Thigh"+s].head_local - hips)
            thigh, shin = "Thigh"+s, "Shin"+s
            hint = (joints[name+"Shin"] - joints[name+"Leg"]) + foot @ Vector((sign*.054, -.52, 0))
            u, v = solve(ankle-hip, hint, b[thigh].length, b[shin].length)
            q[thigh] = aim(self.vector(thigh), u, yaw)
            q[shin] = aim(self.vector(shin), v, q[thigh])
            q["Foot"+s] = foot
        self.skirt(yaw, number)

        # The SOMA and LC04 spine bends differ. Transfer aggregate lean and shoulder yaw.
        lean = joints["Neck1"] - joints["Hips"]
        shoulders = (joints["LeftArm"] - joints["RightArm"]).normalized()
        torso = aim(X, shoulders, yaw)
        torso = (torso @ Z).rotation_difference(lean) @ torso
        torso = yaw.slerp(torso, .53)
        q["Spine"], q["Chest"], q["UpperChest"] = yaw.slerp(torso, .34), yaw.slerp(torso, .74), torso
        q["Neck"], q["Head"] = torso.slerp(head, .38), head
        # Keep long strands hanging with gravity as the head nods.
        q["Swing.Back"] = torso.slerp(head, .10)
        q["Swing.Front"] = torso.slerp(head, .24)

        for name, s, sign in SIDES:
            shoulder, upper, fore = "Shoulder"+s, "UpperArm"+s, "Forearm"+s
            start, elbow, wrist = [joints[name+part] for part in ("Arm", "ForeArm", "Hand")]
            a, c = b[upper].length, b[fore].length
            ratio = (a+c) / ((elbow-start).length + (wrist-elbow).length)
            span = yaw.inverted() @ (wrist-start) * ratio
            active = self.gesture.startswith(name.lower()+"_")
            point = active and self.gesture.endswith("_point")
            raised = ease((span.z+.20)/(.21 if point else .36))
            # Respect LC04's torso width and leave clearance next to the face.
            span.x = sign * max(span.x*sign, .085 + raised*.035)
            span.y = min(span.y, -.062 - raised*.035)
            pole = (elbow-start) + yaw @ Vector((sign*.13, .10, -.23))
            u, v = solve(yaw @ span, pole, a, c)
            shrug = Quaternion(Y, -sign * ((.08 if point else .22)*raised))
            q[shoulder] = torso @ shrug
            q[upper] = aim(self.vector(upper), u, q[shoulder])
            q[fore] = aim(self.vector(fore), v, q[upper])
            hand = "Hand"+s
            q[hand] = q[fore]
            if active:
                # Optional finger poses are authored on top of the wrist track.
                direction = (v.normalized()*.54 + Z*.72).normalized()
                if point:
                    direction = (v.normalized()*.24 + yaw @ span.normalized()).normalized()
                axis = b["Middle.01"+s].head_local - b[hand].head_local
                palm = aim(axis, direction, q[fore])
                width = b["Index.01"+s].head_local - b["Little.01"+s].head_local
                across = (palm @ width).normalized()
                across = (across-direction*across.dot(direction)).normalized()
                target = (Z-direction*direction.z).normalized() if point else direction.cross(yaw @ Y).normalized()*sign
                twist = math.atan2(direction.dot(across.cross(target)), across.dot(target))
                q[hand] = q[fore].slerp(Quaternion(direction, twist) @ palm, raised)
            self.fingers(s, sign, hand, raised if active else 0., point)
        self.key(base - hips, number)

    def key(self, translation, number):
        for name, delta in self.offsets.items():
            p = self.rig.pose.bones[name]
            rest = p.bone.matrix_local.to_quaternion()
            parent = p.parent
            while parent and parent.name not in self.offsets:
                parent = parent.parent
            parent = self.offsets[parent.name] if parent else Quaternion()
            value = (rest.inverted() @ parent.inverted() @ delta @ rest).normalized()
            if name in self.prev and value.dot(self.prev[name]) < 0:
                value.negate()
            self.prev[name] = value
            p.rotation_quaternion = value
            p.keyframe_insert("rotation_quaternion", frame=number, group=name)
        hips = self.rig.pose.bones["Hips"]
        hips.location = hips.bone.matrix_local.to_quaternion().inverted() @ translation
        hips.keyframe_insert("location", frame=number, group="Hips")


def detach_action(owner):
    if owner.animation_data and owner.animation_data.action:
        owner.animation_data.action.use_fake_user = True
        owner.animation_data.action = None


def prepare():
    scene = next(s for s in bpy.data.scenes if s.name.startswith("Kimi / Render"))
    bpy.context.window.scene = scene
    scene.frame_set(1)
    rig, = [obj for obj in scene.objects if obj.type == "ARMATURE"]
    if rig.matrix_world != Matrix.Identity(4) or len(rig.data.bones) != 268:
        raise ValueError("Expected LC04 with its original armature in the identity transform")
    detach_action(rig)
    for bone in rig.pose.bones:
        bone.matrix_basis = Matrix.Identity(4)
    for obj in scene.objects:
        keys = getattr(obj.data, "shape_keys", None)
        if keys:
            detach_action(keys)
            for key in list(keys.key_blocks)[1:]:
                key.value = 0.
    scene.render.fps, scene.render.fps_base = 30, 1.
    scene.frame_start = 1
    scene.timeline_markers.clear()
    return scene, rig


def studio(scene, info):
    """Frame the two takes with separate stationary cameras and a contact floor."""
    scene.render.resolution_x, scene.render.resolution_y = 960, 1080
    scene.render.resolution_percentage = 100
    scene.render.film_transparent = False
    scene.render.use_motion_blur = False
    scene.render.image_settings.file_format = "PNG"
    scene.render.image_settings.color_mode = "RGB"
    scene.render.image_settings.color_depth = "8"
    scene.render.filepath = "//frames/"
    scene.render.use_persistent_data = True
    scene.cycles.samples = 20
    scene.cycles.use_denoising = True
    plane = bpy.data.meshes.new("Test floor")
    plane.from_pydata([(-60, -60, 0), (60, -60, 0), (60, 60, 0), (-60, 60, 0)], [], [(0, 1, 2, 3)])
    floor = bpy.data.objects.new("ARDY / floor", plane)
    floor.location.z = -.0002
    plane.materials.append(bpy.data.materials.new("Studio / frost"))
    plane.materials[0].diffuse_color = (.64, .73, .84, 1.)
    scene.collection.objects.link(floor)
    for i, clip in enumerate(info):
        angle = math.radians(-38 if clip["distance"] > .10 else -3)
        center = Vector(clip["midpoint"]) + Vector((.04 if clip["distance"] > .1 else 0., 0., .81))
        camera = bpy.data.objects.new(f"ARDY / Take {i+1}", bpy.data.cameras.new("Studio"))
        camera.data.type = "ORTHO"
        camera.data.ortho_scale = max(1.83, 1.02 + clip["distance"]*.90)
        camera.location = center + Vector((4*math.sin(angle), -4*math.cos(angle), .4))
        camera.rotation_euler = (center-camera.location).to_track_quat("-Z", "Y").to_euler()
        scene.collection.objects.link(camera)
        marker = next(m for m in scene.timeline_markers if m.frame == clip["start"])
        marker.camera = camera
        if i == 0:
            scene.camera = camera
    scene.frame_set(1)
    for area in bpy.context.screen.areas:
        if area.type == "VIEW_3D":
            space = area.spaces.active
            space.region_3d.view_perspective = "CAMERA"
            space.region_3d.view_camera_zoom = 5
            space.region_3d.view_camera_offset = (0., 0.)
            space.overlay.show_overlays = False
            space.shading.type = "MATERIAL"


def bake(scene, rig, clips, gestures):
    number = 1
    info = []
    face = scene.objects["Face"].data.shape_keys
    for path, gesture in zip(clips, gestures, strict=True):
        if gesture not in ("none", "left_point", "right_point", "left_wave", "right_wave"):
            raise ValueError(f"Unknown gesture {gesture}")
        frames = read_clip(path)
        contacts, phases = foot_contacts(frames, rig.data.bones)
        transfer = Transfer(rig, gesture)
        scene.timeline_markers.new(f"ARDY {len(info)+1:02} / {path.parent.name}", frame=number)
        for i, raw in enumerate(frames):
            transfer.frame(i, raw, contacts, number+i)
        # A gentle blink in each take using Kimi's existing expression keys.
        for key, value in (("mouth_smile", .40), ("vrc.Blink", 1.)):
            block = face.key_blocks[key]
            mid = len(frames)//2
            for offset, factor in [(0,0.), (mid-3,0.), (mid,1.), (mid+4,0.), (len(frames)-1,0.)]:
                block.value = value * (factor if key == "vrc.Blink" else 1.)
                block.keyframe_insert("value", frame=number+offset)
        info.append(dict(source=str(path), sha256=hashlib.sha256(path.read_bytes()).hexdigest(),
                         midpoint=list((frames[-1][1]+frames[0][1])*.5),
                         distance=round((frames[-1][1]-frames[0][1]).length, 4),
                         start=number, end=number+len(frames)-1, steps=phases, gesture=gesture))
        number += len(frames)
    scene.frame_end = number-1
    rig.animation_data.action.name = "ARDY / Kimi LC04"
    face.animation_data.action.name = "ARDY / Blink"
    scene.frame_set(1)
    return info


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--gestures", type=str)
    parser.add_argument("clips", nargs="+", type=Path)
    args = parser.parse_args(sys.argv[sys.argv.index("--")+1:])
    out = args.out.resolve()
    if out.exists():
        raise FileExistsError(out)
    scene, rig = prepare()
    gestures = args.gestures.split(",") if args.gestures else ["none"]*len(args.clips)
    info = bake(scene, rig, [p.resolve() for p in args.clips], gestures)
    studio(scene, info)
    out.parent.mkdir(exist_ok=True, parents=True)
    scene["ardy_clips"] = json.dumps(info)
    bpy.context.preferences.filepaths.save_version = 0
    bpy.ops.wm.save_as_mainfile(filepath=str(out), compress=True)
    print("Kimi", scene.frame_end, "frames", info)


if __name__ == "__main__":
    main()
