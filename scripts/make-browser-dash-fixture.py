#!/usr/bin/env python3
"""Build clear, local AVC/AAC fragments for the offline Android DASH acceptance probe."""
import argparse
from pathlib import Path
import struct
import subprocess
import tempfile

MANIFEST = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT2S">
  <Period>
    <AdaptationSet contentType="video" mimeType="video/mp4" codecs="avc1.42c00a" width="160" height="90">
      <SegmentTemplate timescale="1" duration="1" initialization="video-init.mp4" media="video-$Number$.m4s"/>
      <Representation id="video" bandwidth="140000"/>
    </AdaptationSet>
    <AdaptationSet contentType="audio" mimeType="audio/mp4" codecs="mp4a.40.2">
      <SegmentTemplate timescale="1" duration="2" initialization="audio-init.mp4" media="audio-$Number$.m4s"/>
      <Representation id="audio" bandwidth="96000"/>
    </AdaptationSet>
  </Period>
</MPD>
"""


def boxes(data):
    pos = 0
    while pos < len(data):
        if len(data) - pos < 8:
            raise ValueError("short fixture box")
        size, name = struct.unpack_from(">I4s", data, pos)
        if size < 8 or pos + size > len(data):
            raise ValueError("unexpected fixture box length")
        yield name, data[pos:pos + size]
        pos += size


def write_track(ffmpeg, output, tmp, video):
    if video:
        args = ["-f", "lavfi", "-i", "testsrc2=size=160x90:rate=12",
                "-frames:v", "24", "-an", "-c:v", "libx264", "-preset", "ultrafast",
                "-profile:v", "baseline", "-level:v", "1.0", "-g", "12", "-bf", "0",
                "-pix_fmt", "yuv420p", "-threads", "1"]
        name, fragments = "video", 2
    else:
        args = ["-f", "lavfi", "-i", "aevalsrc=0.08*sin(2*PI*440*t)|0.08*sin(2*PI*660*t):s=48000",
                "-t", "2", "-vn", "-c:a", "aac", "-b:a", "96k", "-ac", "2", "-threads", "1"]
        name, fragments = "audio", 1
    mp4 = tmp / (name + ".mp4")
    subprocess.run([ffmpeg, "-v", "error", "-nostdin", "-n", *args, "-fflags", "+bitexact",
                    "-use_editlist", "0", "-brand", "iso6",
                    "-movflags", "+empty_moov+default_base_moof+frag_keyframe+skip_trailer",
                    str(mp4)], check=True)
    top = list(boxes(mp4.read_bytes()))
    if [name for name, _ in top] != [b"ftyp", b"moov"] + [b"moof", b"mdat"] * fragments:
        raise ValueError("unexpected synthetic fragment layout")
    # FFmpeg may add user metadata the bounded playback format does not use.
    children = list(boxes(top[1][1][8:]))
    moov = b"".join(data for key, data in children if key != b"udta")
    (output / (name + "-init.mp4")).write_bytes(top[0][1] + struct.pack(">I4s", len(moov) + 8, b"moov") + moov)
    for index in range(fragments):
        start = 2 + index * 2
        (output / f"{name}-{index + 1}.m4s").write_bytes(top[start][1] + top[start + 1][1])


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("output", type=Path)
    ap.add_argument("--ffmpeg", default="ffmpeg")
    args = ap.parse_args()
    args.output.mkdir(exist_ok=False)
    with tempfile.TemporaryDirectory() as work:
        write_track(args.ffmpeg, args.output, Path(work), video=True)
        write_track(args.ffmpeg, args.output, Path(work), video=False)
    (args.output / "fixture.mpd").write_bytes(MANIFEST.encode("ascii"))


if __name__ == "__main__":
    main()
