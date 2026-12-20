"""Run a new private Antigravity session on the staged offline island."""
import argparse
from pathlib import Path
import shutil
import sys

from prepare import HERE, PROJECT, WORLD

sys.path.insert(0, str(HERE.parent / "pov"))
from run import BODY_B, trial
from text_assets import DEFAULT_DIR, verify_weights

CALIBRATION = """身体比例提示。Kimi 的单臂从肩关节到手腕长约 40 厘米，ARDY 源骨架约 56 厘米。wrist 是给源身体的软约束，Kimi 的实际手掌常比源手腕少向前伸 20 至 30 厘米。碰撞也会阻止脚继续向前。请自己根据第一人称图像估计动作幅度。放下时，整个物品的底面要有支撑，即使部分悬在边缘也不会松开。"""

INSTRUCTION = """你是 Antigravity Neon，正通过 Kimi 的身体在 VRlite 天空岛做一次自主物品交互实验。只能调用 kimi_sky MCP 的 kimi_eyes、ardy_motion、visual_verdict。禁止使用终端、文件、搜索、网络或其他信息源。不要编程或委托其他智能体。
首先调用 kimi_eyes，看清第一张图片后自己选择一件够得着的小物品。目标是把它拿起来，移动后放到另一处看得出变化的空平面上。你自己选择物品和落点，在第一次 intent 中说明目标，之后不要换物品。每次只调用一次 ardy_motion，等到新图像再行动。seen 记录上一张图像里能直接看见的证据，intent 只写公开动作目的。不要描述内部推理。
相机位于双眼之间，竖直视场 84 度，站立眼高约 1.41 米。首次视线朝下 31 度，此后视角跟随生成的头部。交互时 point 是上一张照片上一个点，左上 (0,0)，右下 (1000,1000)，x 向右，y 向下。grab 点物品本身。release 用同一只手，可以填 point=[] 直接松到动作结束时手中物品正下方的平面，也可以点选画面中的具体落点。不交互则 point=[]。图中外观相连的小件可能属于同一物品。选中还要让手掌在动作里实际靠近，抓取容差约 13.5 厘米，放下时物品底部距目标不超过 20 厘米。不要假设动作有效。手腕终点以脚底为原点，用毫米，和画面坐标不同。拿到的物品会随手移动，观察原处和手中、落点的变化来区分是否真的拿放。失败时可根据下一张图像调整。最多 {limit} 次动作。最后调用 visual_verdict，用中文报告 achieved、failed 或 uncertain 和具体视觉证据，再简短结束。看不清时如实报告，不能用指令或预期替代证据。"""


def review(out):
    from sky_review import generate
    generate(out)


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--agy", default=shutil.which("agy.exe"))
    ap.add_argument("--godot", default=shutil.which("godot"))
    ap.add_argument("--salon", action="store_true", help="Use the tea table instead of the lab")
    ap.add_argument("--body-scale", action="store_true", help="Include a physical calibration note for Neon")
    ap.add_argument("--limit", type=int, choices=range(2, 17), default=10)
    ap.add_argument("--text-dir", type=Path, default=DEFAULT_DIR)
    opt = ap.parse_args()
    if not opt.agy or not opt.godot:
        ap.error("Please supply --agy and --godot")
    model = (PROJECT / WORLD / "kimi/kimi.scn").resolve(strict=True)
    out = opt.out.resolve()
    out.mkdir(parents=True)
    print(out, flush=True)
    verify_weights(opt.text_dir)
    config = dict(out=str(out), mode="sky", salon=opt.salon, limit=opt.limit, project=str(PROJECT),
                  godot=str(Path(opt.godot).resolve(strict=True)), model=str(model),
                  text_dir=str(opt.text_dir.resolve()))
    trial(str(Path(opt.agy).resolve(strict=True)), config,
          instruction=INSTRUCTION.format(limit=opt.limit) + "\n" + BODY_B +
          ("\n" + CALIBRATION if opt.body_scale else ""), review_fn=review,
          mcp_name="kimi_sky", server_script=HERE / "sky_mcp.py", timeout=180 + opt.limit * 82)
