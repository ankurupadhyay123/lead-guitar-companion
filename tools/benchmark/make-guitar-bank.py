#!/usr/bin/env python3
"""Convert selected CC0 FreePats Spanish classical guitar samples to mono PCM."""
import argparse
from pathlib import Path

import numpy as np
from scipy.signal import resample_poly
import soundfile as sf


SAMPLES = {40: "E2", 45: "A2", 50: "D3", 55: "G3", 59: "B3", 64: "E4",
           67: "G4", 71: "B4", 76: "E5", 81: "A5", 84: "C6"}
RATE = 24000


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, help="The extracted SpanishClassicalGuitar-SFZ+FLAC-20190618 directory")
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    prepared = {}
    for pitch, name in SAMPLES.items():
        audio, rate = sf.read(args.source / "samples" / f"{name}.flac", always_2d=True)
        divisor = np.gcd(rate, RATE)
        samples = resample_poly(audio.mean(axis=1), RATE // divisor, rate // divisor)[:RATE * 3]
        samples[-240:] *= np.linspace(1, 0, 240)
        prepared[pitch] = samples
    peak = max(np.max(np.abs(samples)) for samples in prepared.values())
    for pitch, samples in prepared.items():
        pcm = np.clip(samples * .78 / peak * 32767, -32768, 32767).astype("<i2")
        (args.output / f"{pitch}.pcm").write_bytes(pcm.tobytes())


if __name__ == "__main__":
    main()
