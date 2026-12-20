"""MCP surface for one autonomous trial. No room state is part of this API."""
import base64
import json
import math
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
ACTION = json.loads((ROOT / "src/main/resources/alpha/tools.json").read_bytes())["ardy_motion"]
PLAN = ACTION["inputSchema"]
TEXT = {"type": "string", "minLength": 1, "maxLength": 420}


def choices(*values):
    return {"type": "string", "enum": list(values)}


def interface(name, description, **props):
    return dict(name=name, description=description, inputSchema=dict(
        type="object", additionalProperties=False, properties=props, required=list(props)))


TOOLS = [
    interface("kimi_eyes", "从 Kimi 当前双眼之间拍一张第一人称照片。只返回图像，身体不动。"),
    interface("ardy_motion", ACTION["description"] +
              " turn_deg 和 yaw_deg 向右为正，pitch_deg 低头为负。"
              " 每段独立，需保持手或视线时请再次指定，空数组表示无约束。"
              " 同一轨道关键帧间隔至少 100 毫秒，路程不超过 3 米且平均速度不超过 1.5 米/秒，"
              "关节水平半径不超过 1 米。手的目标是腕部位置，实际可达性由身体决定。"
              " 可在末帧以 hand 的腕部尝试 grab 或 release。object_id 填看见的十进制编号（无前导零），"
              "不交互填 0。support_id 是放置用的支承物编号，地面或不用填 0。"
              " 返回动作后的第一人称照片。seen 简述上一张照片中的可见事实，intent 简述本步目的。",
              seen=TEXT, intent=TEXT, plan=PLAN, interaction=choices("none", "grab", "release"),
              hand=choices("left", "right"), object_id=dict(type="integer", minimum=0, maximum=999),
              support_id=dict(type="integer", minimum=0, maximum=999)),
    interface("visual_verdict", "仅依据眼睛看到的前后变化提交最终判断。提交后结束，无法再行动。",
              goal=TEXT, result=choices("achieved", "failed", "uncertain"), evidence=TEXT),
]
def optional_point(**properties):
    return dict(type="array", maxItems=1, items=dict(
        type="object", additionalProperties=False, properties=properties, required=list(properties)))


def mm(low, high):
    return dict(type="integer", minimum=low, maximum=high)


# B has no timeline, per-joint tracks, inferred targets or scripted gaze.
TEXT_PLAN = interface("plan", "", description_en=TEXT, duration_ms=PLAN["properties"]["duration_ms"],
                      destination=optional_point(right_mm=mm(-3000, 3000), forward_mm=mm(-3000, 3000),
                                                 turn_deg=mm(-180, 180)),
                      wrist=optional_point(hand=choices("left", "right"), right_mm=mm(-950, 950),
                                           up_mm=mm(0, 2100), forward_mm=mm(-750, 950)))["inputSchema"]
B_TOOLS = [TOOLS[0], interface(
    "ardy_motion",
    "Generate one continuous motion. Write a natural English description of the physical movement in "
    "plan.description_en. The body continues from the preceding pose. duration_ms is in milliseconds. "
    "Optional endpoint constraints only: destination=[] or one ground displacement from the starting "
    "body frame (+right, +forward in mm, turn_deg positive right). Max 3 m and 1.5 m/s average. "
    "wrist=[] or one final wrist position relative to the feet at the end (+right, +up, +forward in mm, "
    "horizontal reach <=1000 mm). A wrist without a destination anchors the stance to the starting ground point. "
    "Both arrays may be empty. Interaction is a separate attempt at the end of the motion. Use the visible "
    "number as object_id or 0 for none. support_id is the supporting object's number on release, 0 for "
    "floor or unused. seen describes the last photo. intent states your public goal. Returns only a new image.",
    **{**TOOLS[1]["inputSchema"]["properties"], "plan": TEXT_PLAN}), TOOLS[2]]

SKY_TOOLS = [TOOLS[0], interface(
    "ardy_motion",
    "Describe one continuous ARDY movement in English. Feet-relative endpoints are optional, in mm. "
    "destination=[] or one displacement (+right,+forward,turn_deg positive right). Max 3 m at 1.5 m/s. "
    "wrist=[] or one wrist position relative to the final feet (+right,+up,+forward, radius <=1 m). "
    "A wrist alone anchors the stance. Grab selects one point on the last image as [{x,y}] on the "
    "visible object. Release with [] directly onto the surface under the carried object at the end "
    "of the movement, or choose [{x,y}] on a flat support. Normalized coordinates, (0,0) top left, "
    "(1000,1000) bottom right. The chosen hand must reach it during the generated motion. For none use []. "
    "seen and intent describe your last observation and public goal. Returns only a new first-person image.",
    seen=TEXT, intent=TEXT, plan=TEXT_PLAN, interaction=choices("none", "grab", "release"),
    hand=choices("left", "right"), point=optional_point(x=mm(0, 1000), y=mm(0, 1000))), TOOLS[2]]


def tools_for(mode):
    if mode == "sky":
        return SKY_TOOLS
    if mode == "B":
        return B_TOOLS
    if mode == "numeric":
        return TOOLS
    raise ValueError("Unknown experiment mode")


def check(spec, value, path="arguments"):
    kind = spec["type"]
    if type(value) is not {"object": dict, "integer": int, "string": str, "array": list}[kind]:
        raise ValueError(path + " must be " + kind)
    if kind == "object":
        if set(value) != set(spec["required"]):
            raise ValueError(path + " requires exactly " + ", ".join(spec["required"]))
        for k, v in value.items():
            check(spec["properties"][k], v, path + "." + k)
    if kind == "array":
        if len(value) > spec["maxItems"]:
            raise ValueError(path + " too long")
        for v in value:
            check(spec["items"], v, path + "[]")
    if kind == "integer" and not spec["minimum"] <= value <= spec["maximum"]:
        raise ValueError(path + " out of range")
    if kind == "string" and ("enum" in spec and value not in spec["enum"] or
                             not value.strip() or len(value) > spec.get("maxLength", 420)):
        raise ValueError(path + " invalid string")


def validate(name, args, mode="numeric"):
    schemas = {t["name"]: t["inputSchema"] for t in tools_for(mode)}
    if name not in schemas:
        raise ValueError("Unknown tool")
    check(schemas[name], args)
    if name != "ardy_motion":
        return
    plan = args["plan"]
    ms = plan["duration_ms"]
    op = args["interaction"]
    if mode == "sky":
        if (op == "grab" and not args["point"]) or (op == "none" and args["point"]):
            raise ValueError("Grab requires a point. Release accepts [] or one point. Motion alone requires []")
    elif (op == "none") != (args["object_id"] == 0) or op != "release" and args["support_id"]:
        raise ValueError("Check interaction, object_id and support_id")
    if mode in ("B", "sky"):
        for point in plan["destination"]:
            if math.hypot(point["forward_mm"], point["right_mm"]) > min(3000, 1.5 * ms):
                raise ValueError("Travel exceeds 3 m or 1.5 m/s")
        for point in plan["wrist"]:
            if math.hypot(point["forward_mm"], point["right_mm"]) > 1000:
                raise ValueError("Wrist horizontal radius exceeds 1 m")
        return
    dist = math.hypot(plan["forward_mm"], plan["right_mm"])
    if dist > min(3000, 1.5 * ms):
        raise ValueError("Travel exceeds 3 m or 1.5 m/s")
    if not (dist or plan["turn_deg"] or plan["look"] or plan["targets"]):
        raise ValueError("Missing body command")
    last = {}
    for k in plan["targets"] + plan["look"]:
        joint = k.get("joint", "look")
        if not last.get(joint, -100) + 100 <= k["at_ms"] <= ms:
            raise ValueError("Check keyframe timing for " + joint)
        last[joint] = k["at_ms"]
        if joint != "look":
            r = math.hypot(k["right_mm"], k["forward_mm"])
            y = k["up_mm"]
            if (r > 1000 or joint == "head" and not (650 <= y <= 1950 and r <= 650)
                    or joint.endswith("_foot") and y > 1100):
                raise ValueError("Target outside controller range for " + joint)


def photo(png):
    return {"content": [{"type": "image", "mimeType": "image/png",
                         "data": base64.b64encode(png).decode("ascii")}]}
