"""Run the installed Antigravity CLI as MCP client, without registering global tools."""
import argparse
import contextlib
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time

from protocol import ROOT, tools_for
from server import write
from text_assets import DEFAULT_DIR, verify_weights

HERE = Path(__file__).resolve().parent
NEON = "gemini-4-neon-medium"
MCP_NAMES = {"numeric": "kimi_pov", "B": "kimi_pov_b"}
BODY_B = """这是自然语言身体控制实验。你自己选择动作，用 plan.description_en 写一两句英文，描述身体如何动、视线朝向和希望保持的姿势，原文交给 ARDY。身体会接续前一段姿态。在确实需要精确位置时，可在 plan.destination 指定一个移动终点，在 plan.wrist 指定一个手腕终点，不用则各填 []。不要编写逐帧轨迹。抓取或松开另用 interaction 明确请求。请用中文记录 seen、intent 和最终视觉判断。"""
PROMPT = """你是 Antigravity Neon，正通过 Kimi 的身体在 VRlite 中做一次自主交互实验。使用 kimi_pov MCP 的三个工具。只用这些工具与世界交互，禁止终端、文件、搜索、网络或任何其他信息源。不要写程序或委托其他智能体。
先调用 kimi_eyes 观察。根据第一张照片，自己选定一个具体、能用眼睛检查的物体交互目标，在第一次行动的 intent 中写明目标，之后不要更换。你可以在场景内探索，至少亲自尝试一次抓或放。每次只调用一次 ardy_motion，自己提供全部数值，等图像返回后再决定下一步。seen 写上一张照片里实际看见的细节，初见物体尽量描述颜色、可见编号及相对位置。intent 只写公开动作目的。不要描述内部推理。
相机为水平视场 102 度的透视相机，站立眼高约 1.41 米。可交互立方体边长 700 毫米。交互用腕部控制器，抓取需接触物体，松开时按手的水平位置落到选定支承面。尝试指令不代表已成功。可通过移动手、移动身体、改变视线来检验。观察不到的事实不要臆测。
最多 {limit} 次动作。根据最后收到的第一人称画面和此前画面的变化，最后调用 visual_verdict，明确报告 achieved、failed 或 uncertain 和具体视觉证据，再用中文简短结束。若第一张照片无法读取，直接报告无法查看图像并停止，切勿盲操。"""


def digest(path):
    h = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1048576), b""):
            h.update(block)
    return h.hexdigest()


@contextlib.contextmanager
def profile(config, *, mcp_name=None, server_script=HERE / "server.py"):
    # Let the CLI use its own login and native preferences. Only the process's
    # MCP config and empty working directory live in a temporary profile.
    import _winapi
    real = Path.home() / ".gemini" / "antigravity-cli"
    if not real.is_dir():
        raise RuntimeError("Sign in with the local Antigravity CLI first")
    with tempfile.TemporaryDirectory(prefix="kimi-pov-") as temp:
        home = Path(temp).resolve()
        blank = home / "room"
        blank.mkdir()
        gemini = home / ".gemini"
        (gemini / "config").mkdir(parents=True)
        config_file = home / "trial.json"
        write(config_file, config)
        cmd = dict(command=sys.executable, args=[str(server_script), str(config_file)])
        write(gemini / "config/mcp_config.json", {"mcpServers": {mcp_name or MCP_NAMES[config["mode"]]: cmd}})
        link = gemini / "antigravity-cli"
        _winapi.CreateJunction(str(real), str(link))
        try:
            yield blank, dict(os.environ, USERPROFILE=str(home), HOME=str(home), PYTHONUTF8="1")
        finally:
            # Remove only the junction, never walk its destination.
            os.rmdir(link)


def trial(cli, config, *, instruction=None, review_fn=None, timeout=480, **connection):
    out = Path(config["out"])
    mode = config["mode"]
    prompt = instruction or PROMPT.format(limit=config["limit"])
    if mode == "B":
        prompt = prompt.replace("kimi_pov MCP", "kimi_pov_b MCP").replace("自己提供全部数值", "自己描述动作")
        prompt += "\n" + BODY_B
    (out / "prompt.txt").write_text(prompt, encoding="utf-8")
    write(out / "tools.json", tools_for(mode))
    source = Path(config["model"])
    original = digest(source)
    start = time.time_ns()
    with profile(config, **connection) as (blank, env):
        proc = subprocess.run(
            [cli, "--no-server", "--model", NEON, "--disable-slash-commands",
             "--output-format", "json", "--print-timeout", f"{timeout}s", "--print", prompt],
            env=env, cwd=blank, stdin=subprocess.DEVNULL, capture_output=True, timeout=timeout+30,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    report = dict(model=NEON, mode=mode, started_ns=start, ended_ns=time.time_ns(), exit_code=proc.returncode,
                  source=source.name, source_before=original, source_after=digest(source))
    try:
        data = json.loads(proc.stdout)
        for k in ("status", "conversation_id", "result", "response", "text"):
            if isinstance(data.get(k), str):
                report[k] = data[k][:2400]
        report["fields"] = list(data.keys())
    except ValueError:
        print("CLI did not return a JSON envelope.", file=sys.stderr)
    write(out / "client.json", report)
    if proc.returncode or not (out / "verdict.json").exists():
        if proc.stderr:
            print(proc.stderr.decode("utf-8", errors="replace")[-600:], file=sys.stderr)
        raise RuntimeError("Trial incomplete. Check client.json, rpc.jsonl and worker.log.")
    if original != report["source_after"]:
        raise RuntimeError("The source asset changed during this run")
    if review_fn is None:
        from review import generate
        review_fn = generate
    review_fn(out)
    print(out / "review.html")
    print((out / "verdict.json").read_text(encoding="utf-8"))


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", required=True, type=Path)
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--agy", default=shutil.which("agy.exe"))
    ap.add_argument("--server", default=ROOT.parent / "vrlite/server/bin/vrlite-server.exe")
    ap.add_argument("--actor", default=ROOT / "target/vrlite-body.exe")
    body = ROOT.parent / "MistyDigitalBody"
    ap.add_argument("--blender", default=body / ".tools/blender-5.2.2-windows-x64/blender.exe")
    ap.add_argument("--gpu", default=body / "tools/blender/configure_cycles_gpu.py")
    ap.add_argument("--limit", default=10, type=int, choices=range(1, 17))
    ap.add_argument("--mode", default="numeric", choices=list(MCP_NAMES))
    ap.add_argument("--text-dir", type=Path, default=DEFAULT_DIR)
    options = vars(ap.parse_args())
    agy = options.pop("agy")
    if not agy:
        ap.error("Pass --agy with the installed agy.exe path")
    limit = options.pop("limit")
    mode = options.pop("mode")
    text_dir = options.pop("text_dir").resolve()
    if mode == "B":
        verify_weights(text_dir)
    destination = options.pop("out").resolve()
    files = {k: str(Path(v).resolve(strict=True)) for k, v in options.items()}
    destination.mkdir(parents=True)
    print(destination, flush=True)
    trial(str(Path(agy).resolve(strict=True)), dict(out=str(destination), limit=limit,
                                                  mode=mode, text_dir=str(text_dir), **files))
