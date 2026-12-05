#!/usr/bin/env python3
"""Prepare deterministic local A/V input for the guarded near-5 GB Android probe.

Nothing is fetched or copied from a device. Run only when the device-test phase starts.
"""
import argparse
import hashlib
import json
import os
import re
from pathlib import Path
import shutil
import subprocess
import tempfile

PACKET = 188
LIMIT = 4_999_999_872
DURATION = 4274.100
NULL_PACKET = b"\x47\x1f\xff\x10" + b"\xff" * 184
NAME = "anything-near-5gb-hls.ts"


def run(command):
    subprocess.run(command, check=True, stdin=subprocess.DEVNULL)


def verify_media(ffprobe, media):
    command = [
        ffprobe, "-v", "error", "-show_entries",
        "stream=codec_type,codec_name,width,height,channels,duration:format=duration",
        "-of", "json", str(media),
    ]
    data = json.loads(subprocess.check_output(command, stdin=subprocess.DEVNULL))
    video = [s for s in data["streams"] if s.get("codec_type") == "video"]
    audio = [s for s in data["streams"] if s.get("codec_type") == "audio"]
    if len(video) != 1 or len(audio) != 1:
        raise RuntimeError("Expected one video and one audio stream.")
    v, a = video[0], audio[0]
    if (v.get("codec_name"), v.get("width"), v.get("height")) != ("h264", 1920, 1080):
        raise RuntimeError("Expected 1920×1080 AVC.")
    if (a.get("codec_name"), a.get("channels")) != ("aac", 2):
        raise RuntimeError("Expected stereo AAC.")
    for stream in (v, a):
        duration = float(stream.get("duration", data["format"]["duration"]))
        if abs(duration - DURATION) > 1.5:
            raise RuntimeError("Fixture track duration does not match the Android probe.")
    return {"video_seconds": float(v.get("duration", data["format"]["duration"])),
            "audio_seconds": float(a.get("duration", data["format"]["duration"]))}


def verify_media_with_ffmpeg(ffmpeg, media):
    """Verify each track independently when only the FFmpeg executable is available."""
    durations = {}
    for kind, specifier in (("video", "v"), ("audio", "a")):
        checked = subprocess.run([
            ffmpeg, "-hide_banner", "-v", "info", "-nostdin", "-nostats",
            "-progress", "pipe:1", "-i", str(media), "-map", f"0:{specifier}:0",
            "-c", "copy", "-f", "null", "-",
        ], stdin=subprocess.DEVNULL, capture_output=True, text=True,
           encoding="utf-8", errors="replace", check=True)
        if "Stream mapping:" not in checked.stderr:
            raise RuntimeError("FFmpeg did not report the fixture tracks.")
        source = checked.stderr.split("Stream mapping:", 1)[0]
        video = re.findall(r"^\s*Stream #0:[^\r\n]*?: Video: (.+)$", source, re.M)
        audio = re.findall(r"^\s*Stream #0:[^\r\n]*?: Audio: (.+)$", source, re.M)
        if len(video) != 1 or len(audio) != 1:
            raise RuntimeError("Expected one video and one audio stream.")
        if not (re.match(r"h264\b", video[0]) and re.search(r"\b1920x1080\b", video[0])):
            raise RuntimeError("Expected 1920x1080 AVC.")
        if not (re.match(r"aac\b", audio[0]) and re.search(r"\bstereo\b", audio[0])):
            raise RuntimeError("Expected stereo AAC.")
        times = re.findall(r"^out_time_us=(\d+)$", checked.stdout, re.M)
        if not times or "progress=end" not in checked.stdout.splitlines():
            raise RuntimeError("FFmpeg did not complete the fixture track scan.")
        seconds = int(times[-1]) / 1_000_000
        if abs(seconds - DURATION) > 1.5:
            raise RuntimeError("Fixture track duration does not match the Android probe.")
        durations[kind + "_seconds"] = seconds
    return durations


def digest(path):
    sha = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(2 * 1024 * 1024), b""):
            sha.update(chunk)
    return sha.hexdigest()


def generate(ffmpeg, ffprobe, destination):
    if destination.name != NAME or destination.exists() or destination.is_symlink():
        raise ValueError("Choose a new file named " + NAME)
    parent = destination.parent.resolve(strict=True)
    destination = parent / destination.name
    if shutil.disk_usage(parent).free < 12_000_000_000:
        raise RuntimeError("At least 12 GB of local free space is required.")
    with tempfile.TemporaryDirectory(prefix="anything-hls-fixture-", dir=parent) as work:
        base = Path(work) / "base.ts"
        source_list = Path(work) / "concat.txt"
        staged = Path(work) / NAME
        run([
            ffmpeg, "-v", "error", "-nostdin", "-n",
            "-f", "lavfi", "-i", "testsrc2=size=1920x1080:rate=24",
            "-f", "lavfi", "-i", "aevalsrc=0.095*sin(2*PI*440*t)|0.095*sin(2*PI*660*t):s=48000",
            "-t", "10", "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
            "-g", "48", "-bf", "0", "-b:v", "8250k", "-minrate", "8250k", "-maxrate", "8250k",
            "-bufsize", "16500k", "-x264-params", "nal-hrd=cbr:force-cfr=1",
            "-c:a", "aac", "-b:a", "192k", "-ac", "2", "-f", "mpegts", str(base),
        ])
        source_list.write_text("".join("file 'base.ts'\n" for _ in range(430)), encoding="ascii")
        run([
            ffmpeg, "-v", "error", "-nostdin", "-n", "-f", "concat", "-safe", "1",
            "-i", str(source_list), "-map", "0:v:0", "-map", "0:a:0", "-c", "copy",
            "-t", f"{DURATION:.3f}", "-muxrate", "9000000", "-f", "mpegts", str(staged),
        ])
        payload = staged.stat().st_size
        if payload <= (1 << 32) or payload > LIMIT or payload % PACKET:
            raise RuntimeError(f"Generated transport size {payload} did not meet the boundary preconditions.")
        media = (verify_media(ffprobe, staged) if ffprobe else
                 verify_media_with_ffmpeg(ffmpeg, staged))
        reference = Path(work) / "reference.mp4"
        run([
            ffmpeg, "-v", "error", "-nostdin", "-n", "-i", str(staged),
            "-map", "0:v:0", "-map", "0:a:0", "-c", "copy", str(reference),
        ])
        reference_bytes = reference.stat().st_size
        if not ((1 << 32) < reference_bytes < LIMIT):
            raise RuntimeError(f"Reference MP4 size {reference_bytes} is not above 4 GiB and below the cap.")
        with staged.open("ab") as output:
            remaining = (LIMIT - payload) // PACKET
            while remaining:
                chunk = min(remaining, 4096)
                output.write(NULL_PACKET * chunk)
                remaining -= chunk
            output.flush()
            os.fsync(output.fileno())
        if staged.stat().st_size != LIMIT:
            raise RuntimeError("Synthetic fixture length changed.")
        sha = digest(staged)
        # An atomic no-clobber link keeps a partial fixture from being mistaken for the approved file.
        os.link(staged, destination)
    return dict(path=str(destination), bytes=LIMIT, sha256=sha,
                reference_mp4_bytes=reference_bytes, **media)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, help="new anything-near-5gb-hls.ts path")
    args = parser.parse_args()
    ffmpeg, ffprobe = shutil.which("ffmpeg"), shutil.which("ffprobe")
    if not ffmpeg:
        parser.error("Install FFmpeg with libx264/AAC first.")
    print(json.dumps(generate(ffmpeg, ffprobe, args.output), indent=2))


if __name__ == "__main__":
    main()
