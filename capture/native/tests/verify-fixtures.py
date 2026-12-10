#!/usr/bin/env python3
"""Independent ffprobe/ffmpeg oracle for freshly generated desktop capture fixtures."""
import json, math, pathlib, struct, subprocess, sys
root = pathlib.Path(sys.argv[1])
for item in json.loads((root / "manifest.json").read_text()):
    path = root / item["file"]
    data = json.loads(subprocess.check_output(["ffprobe", "-v", "error", "-show_format", "-show_streams", "-show_packets", "-of", "json", str(path)]))
    streams = data["streams"]
    assert sum(s["codec_name"] == "aac" for s in streams) == 1
    assert sum(s["codec_name"] == "h264" for s in streams) == int(item["video"])
    audio = next(s for s in streams if s["codec_name"] == "aac")
    assert int(audio["sample_rate"]) == 48000 and audio["channels"] == 1
    # One 30fps video frame + one 1024-sample AAC priming frame + timestamp rounding.
    assert abs(float(data["format"]["duration"]) - item["durationMs"] / 1000) <= 1/30 + 1024/48000 + .002
    for stream in streams:
        packets = [p for p in data["packets"] if p["stream_index"] == stream["index"]]
        pts = [float(p["pts_time"]) for p in packets]
        dts = [float(p["dts_time"]) for p in packets]
        assert pts and all(b >= a for a, b in zip(pts, pts[1:])), "reordered presentation timestamps"
        assert all(b >= a for a, b in zip(dts, dts[1:])), "reordered decode timestamps"
    pcm = subprocess.check_output(["ffmpeg", "-v", "error", "-i", str(path), "-map", "0:a:0", "-f", "s16le", "-ac", "1", "-ar", "48000", "-"])
    values = struct.unpack("<" + "h" * (len(pcm)//2), pcm)
    assert len(values) > 16000 and max(map(abs, values)) > 10000
    # A sine source at 440Hz; sign crossings are independent of the recorder's level code.
    crossings = sum(a <= 0 < b for a,b in zip(values, values[1:]))
    measured = crossings * 48000 / len(values)
    assert abs(measured - 440) <= 3
    if item["video"]:
        video = next(s for s in streams if s["codec_name"] == "h264")
        assert (video["width"],video["height"]) == (640,480)
        first = subprocess.check_output(["ffmpeg", "-v", "error", "-i", str(path), "-map", "0:v:0", "-frames:v", "1", "-f", "rawvideo", "-pix_fmt", "rgba", "-"])
        # Limited-range YUV/H264 conversion permits only a small color-rounding error.
        assert len(first) == 640*480*4
        assert all(abs(first[i] - expected) <= 4 for i,expected in enumerate((17,34,51,255)))
        starts = {}
        for stream in streams:
            packets = [float(p["pts_time"]) for p in data["packets"] if p["stream_index"] == stream["index"]]
            starts[stream["codec_type"]] = min(packets)
        assert abs((starts["audio"]-starts["video"]) - item["audioOffsetMs"]/1000) <= 1024/48000 + 1/30 + .002
print("Fresh desktop AAC/H264 containers, samples, colors and timestamps verified")
