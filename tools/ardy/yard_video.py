"""Encode the compact yard review using only the chapter boundaries in the local bake."""

import argparse
import json
from pathlib import Path
import subprocess

HEADER = """[Script Info]
ScriptType: v4.00+
PlayResX: 1280
PlayResY: 800
WrapStyle: 2

[V4+ Styles]
Format: Name,Fontname,Fontsize,PrimaryColour,SecondaryColour,OutlineColour,BackColour,Bold,Italic,Underline,StrikeOut,ScaleX,ScaleY,Spacing,Angle,BorderStyle,Outline,Shadow,Alignment,MarginL,MarginR,MarginV,Encoding
Style: Main,Microsoft YaHei UI,29,&H00FFFFFF,&H00FFFFFF,&H00000000,&H00000000,-1,0,0,0,100,100,0,0,1,0,0,7,0,0,0,1
Style: ID,Segoe UI,19,&H00DDF3AF,&H00FFFFFF,&H00000000,&H00000000,-1,0,0,0,100,100,1,0,1,0,0,7,0,0,0,1

[Events]
Format: Layer,Start,End,Style,Name,MarginL,MarginR,MarginV,Effect,Text
"""
ACTIONS = {
    "look": "观察",
    "approach": "转身走近",
    "grab": "双手抓取",
    "lift": "抬起",
    "carry": "搬到",
    "stack": "叠放到",
    "put_down": "放回地面",
    "step_back": "后退观察",
}


def stamp(frame):
    cs = round(frame * 100 / 30)
    return f"0:{cs // 6000:02}:{cs // 100 % 60:02}.{cs % 100:02}"


def captions(chapters):
    text = HEADER
    held = None
    for i, chapter in enumerate(chapters, 1):
        start, end = stamp(chapter["start"] - 1), stamp(chapter["end"])
        action, subject = chapter["action"], chapter["subject"]
        number = int(subject[4:]) if subject.startswith("box-") else None
        title = ACTIONS[action]
        if number is not None:
            title += f" {number} 号箱"
        if action == "carry":
            title += "前"
        if action == "stack":
            title += "上"
        if action == "step_back" and held == "stacked":
            title = "叠放完成，后退观察"
        if chapter["status"] == "confirmed":
            held = "stacked" if action == "stack" else subject
        panel = (
            r"{\an7\pos(32,30)\p1\1c&H35251B&\1a&H24&}"
            "m 14 0 l 320 0 b 328 0 334 6 334 14 l 334 80 b 334 88 328 94 320 94 "
            "l 14 94 b 6 94 0 88 0 80 l 0 14 b 0 6 6 0 14 0"
        )
        text += f"Dialogue: 0,{start},{end},Main,,0,0,0,,{panel}\n"
        text += (
            rf"Dialogue: 1,{start},{end},ID,,0,0,0,,{{\pos(53,44)}}NEON   /   KIMI      {i:02}  ·  {len(chapters):02}"
            + "\n"
        )
        text += rf"Dialogue: 1,{start},{end},Main,,0,0,0,,{{\pos(53,74)}}{title}" + "\n"
    return text


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("folder", type=Path)
    parser.add_argument("--ffmpeg", default="ffmpeg")
    args = parser.parse_args()
    timeline = json.loads((args.folder / "yard.json").read_bytes())
    count = len(timeline["props"])
    if not all(
        (args.folder / f"frames/{f:04}.png").is_file() for f in range(1, count + 1)
    ):
        raise ValueError("Incomplete render")
    (args.folder / "actions.ass").write_text(
        captions(timeline["chapters"]), encoding="utf-8"
    )
    subprocess.run(
        [
            args.ffmpeg,
            "-hide_banner",
            "-loglevel",
            "error",
            "-n",
            "-framerate",
            "30",
            "-start_number",
            "1",
            "-i",
            "frames/%04d.png",
            "-frames:v",
            str(count),
            "-vf",
            "ass=actions.ass,scale=out_color_matrix=bt709,format=yuv420p",
            "-c:v",
            "libx264",
            "-crf",
            "15",
            "-colorspace",
            "bt709",
            "-color_trc",
            "bt709",
            "-color_primaries",
            "bt709",
            "-movflags",
            "+faststart",
            "Neon-Kimi.mp4",
        ],
        cwd=args.folder,
        check=True,
    )
