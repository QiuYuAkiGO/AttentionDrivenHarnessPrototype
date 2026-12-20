"""Encode the 30 FPS eye-camera captures, keeping original order and duration."""
import argparse
import json
from pathlib import Path
import shutil
import subprocess
import os


def movie(out, ffmpeg):
    frames = []
    for receipt in sorted(out.glob("*/world.json")):
        n = json.loads(receipt.read_bytes())["frames"]
        for i in range(1, n+1):
            path = receipt.parent / "frames" / f"{i:04d}.jpg"
            if not path.is_file():
                raise FileNotFoundError(path)
            frames.append(path)
    if not frames:
        raise ValueError("No recorded moves")
    target = out / "first-person.mp4"
    cmd = [ffmpeg, "-hide_banner", "-loglevel", "error", "-y", "-f", "image2pipe",
           "-framerate", "30", "-vcodec", "mjpeg", "-i", "pipe:0", "-an",
           "-threads", "4", "-c:v", "libx264", "-crf", "17", "-pix_fmt", "yuv420p",
           "-movflags", "+faststart", str(target)]
    with subprocess.Popen(cmd, stdin=subprocess.PIPE,
                          creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0)) as encoder:
        for frame in frames:
            encoder.stdin.write(frame.read_bytes())
        encoder.stdin.close()
        if encoder.wait() != 0:
            raise RuntimeError("Video encoding failed")
    print(target, len(frames), "frames")
    return target


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("out", type=Path)
    ap.add_argument("--ffmpeg", default=shutil.which("ffmpeg"))
    arg = ap.parse_args()
    if not arg.ffmpeg:
        ap.error("Pass --ffmpeg with a local ffmpeg executable")
    movie(arg.out, arg.ffmpeg)
