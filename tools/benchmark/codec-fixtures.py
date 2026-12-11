#!/usr/bin/env python3
"""Encode the same reference PCM as WAV, MP3 and AAC-in-M4A for codec comparisons."""
import argparse
from fractions import Fraction
from pathlib import Path

import av
import numpy as np
import soundfile as sf


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("wav", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    samples, rate = sf.read(args.wav, dtype="float32")
    if samples.ndim != 1:
        raise ValueError("Use the mono benchmark WAV.")
    sf.write(args.output / "reference.wav", samples, rate, subtype="PCM_16")
    for suffix, codec in [("mp3", "libmp3lame"), ("m4a", "aac")]:
        with av.open(str(args.output / f"reference.{suffix}"), "w") as container:
            stream = container.add_stream(codec, rate=rate)
            stream.layout = "mono"
            stream.bit_rate = 64000
            for start in range(0, len(samples), 1024):
                block = np.ascontiguousarray(samples[None, start:start + 1024])
                frame = av.AudioFrame.from_ndarray(block, format="fltp", layout="mono")
                frame.sample_rate = rate
                frame.pts = start
                frame.time_base = Fraction(1, rate)
                for packet in stream.encode(frame):
                    container.mux(packet)
            for packet in stream.encode():
                container.mux(packet)


if __name__ == "__main__":
    main()
