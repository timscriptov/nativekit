#!/usr/bin/env python3
"""Independent ffprobe/ffmpeg oracle for freshly generated desktop capture fixtures.

Frequency uses a predeclared steady-state window and Schmitt crossings. It does not
count AAC priming/padding near-silence as extra high-frequency source cycles.
"""
import json
import math
import pathlib
import struct
import statistics
import subprocess
import sys
from fractions import Fraction

RATE = 48000
# One 30fps video frame, one 1024-sample AAC priming frame, and timestamp rounding.
TIMING_TOLERANCE = Fraction(1, 30) + Fraction(1024, RATE) + Fraction(2, 1000)


def steady_frequency(values, rate=RATE):
    """Median period between interpolated upward hysteresis crossings, not edge-count/time.

    Fixed central 60% excludes the known AAC start/drain transient regions. The
    amplitude-relative hysteresis re-arms only after a negative excursion, so tiny
    codec ringing around zero cannot create extra periods. No 440Hz band filter,
    frequency-dependent selection, or widened acceptance threshold is used.
    """
    assert len(values) > 16000, "decoded audio fixture is too short"
    window = values[len(values) // 5: len(values) - len(values) // 5]
    rms = math.sqrt(sum(float(value) ** 2 for value in window) / len(window))
    assert rms > 1000, "steady-state source is near silence"
    threshold = max(256.0, rms * 0.1)
    armed = False
    crossings = []
    previous = window[0]
    for index, value in enumerate(window[1:], 1):
        if value <= -threshold:
            armed = True
        if armed and previous < threshold <= value:
            crossings.append(index - 1 + (threshold - previous) / (value - previous))
            armed = False
        previous = value
    assert len(crossings) >= 50, "not enough complete steady-state source periods"
    periods = [b - a for a, b in zip(crossings, crossings[1:])]
    period = statistics.median(periods)
    # Removing a paused interval can splice two sine phases. A finite seam must not
    # count as a different tone, but sustained noisy/nonstationary periods still fail.
    inliers = sum(abs(value - period) <= period * 0.1 for value in periods)
    assert inliers >= len(periods) * 0.95, "unstable/noisy steady-state periods"
    deviation = statistics.median(abs(value - period) for value in periods)
    assert deviation <= period * 0.02, "steady-state frequency has excessive period jitter"
    return rate / period, rms, len(periods)


def inspect(root, item):
    path = root / item["file"]
    data = json.loads(subprocess.check_output(["ffprobe", "-v", "error", "-show_format", "-show_streams", "-show_packets", "-of", "json", str(path)]))
    streams = data["streams"]
    assert sum(stream["codec_name"] == "aac" for stream in streams) == 1
    assert sum(stream["codec_name"] == "h264" for stream in streams) == int(item["video"])
    audio = next(stream for stream in streams if stream["codec_name"] == "aac")
    assert int(audio["sample_rate"]) == RATE and audio["channels"] == 1
    reported = Fraction(item["durationMs"], 1000)
    container_duration = Fraction(data["format"]["duration"])
    assert abs(container_duration - reported) <= TIMING_TOLERANCE, f'{item["file"]}: reported/container duration mismatch: reported={float(reported):.6f}s container={float(container_duration):.6f}s'
    starts = {}
    ends = {}
    for stream in streams:
        packets = [packet for packet in data["packets"] if packet["stream_index"] == stream["index"]]
        unit = Fraction(stream["time_base"])
        pts = [int(packet["pts"]) * unit for packet in packets]
        dts = [int(packet["dts"]) * unit for packet in packets]
        assert pts and all(value >= 0 for value in pts + dts), "missing/negative container timestamps"
        assert all(b >= a for a, b in zip(pts, pts[1:])), "reordered presentation timestamps"
        assert all(b >= a for a, b in zip(dts, dts[1:])), "reordered decode timestamps"
        starts[stream["codec_type"]] = min(pts)
        ends[stream["codec_type"]] = max((int(packet["pts"]) + int(packet["duration"])) * unit for packet in packets)
    # Independently inspect packet extents; a plausible header duration cannot hide rebased tracks.
    assert abs(max(ends.values()) - reported) <= TIMING_TOLERANCE, f'{item["file"]}: packet extent disagrees with reported duration'
    assert abs(container_duration - max(ends.values())) <= TIMING_TOLERANCE, f'{item["file"]}: header and packet extents disagree'
    pcm = subprocess.check_output(["ffmpeg", "-v", "error", "-i", str(path), "-map", "0:a:0", "-f", "s16le", "-ac", "1", "-ar", str(RATE), "-"])
    values = struct.unpack("<" + "h" * (len(pcm) // 2), pcm)
    assert max(map(abs, values)) > 10000
    measured, rms, periods = steady_frequency(values)
    assert abs(measured - 440) <= 3, f'{item["file"]}: steady-state source frequency {measured:.3f}Hz'
    if item["video"]:
        video = next(stream for stream in streams if stream["codec_name"] == "h264")
        assert (video["width"], video["height"]) == (640, 480)
        first = subprocess.check_output(["ffmpeg", "-v", "error", "-i", str(path), "-map", "0:v:0", "-frames:v", "1", "-f", "rawvideo", "-pix_fmt", "rgba", "-"])
        # Limited-range YUV/H264 conversion permits only a small color-rounding error.
        assert len(first) == 640 * 480 * 4
        assert all(abs(first[index] - expected) <= 4 for index, expected in enumerate((17, 34, 51, 255)))
        offset = Fraction(item["audioOffsetMs"], 1000)
        actual = starts["audio"] - starts["video"]
        assert abs(actual - offset) <= TIMING_TOLERANCE, f'{item["file"]}: A/V start offset lost: expected={float(offset):.6f}s actual={float(actual):.6f}s'
    print(f'{item["file"]}: steady={measured:.3f}Hz rms={rms:.1f} periods={periods}; timing/color checks passed')


def main():
    root = pathlib.Path(sys.argv[1])
    for item in json.loads((root / "manifest.json").read_text()):
        inspect(root, item)
    print("Fresh desktop AAC/H264 containers, samples, colors and timestamps verified")


if __name__ == "__main__":
    main()
