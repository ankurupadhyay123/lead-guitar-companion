#!/usr/bin/env python3
"""Compare vocal F0 candidates against a frozen manifest on a workstation."""
import argparse
import csv
import json
import sys
from pathlib import Path

import librosa
import mir_eval
import numpy as np
import soundfile as sf

from evaluate import sha


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("stems", type=Path, help="Directory containing CASE/vocals.wav")
    parser.add_argument("--swift", action="store_true", help="Run the installed upstream SwiftF0 on the same stems")
    parser.add_argument("--rmvpe", type=Path, help="Directory with direct RMVPE CASE.csv files (seconds,hz columns)")
    args = parser.parse_args()
    if args.swift:
        from swift_f0 import SwiftF0
        swift = SwiftF0()
    cases = json.loads(args.manifest.read_text())["cases"]
    output = csv.writer(sys.stdout)
    output.writerow(["id", "split", "condition", "method", "RPA", "RCA", "voicing_recall", "voicing_false_alarm", "OA"])
    for case in cases:
        if case["group"] != "vocal":
            continue
        case_id = case["id"]
        source = args.manifest.parent / case["audio"]
        reference = case["reference"]["pitch"]
        reference_path = args.manifest.parent / reference["file"]
        if sha(source) != case["sha256"] or sha(reference_path) != reference["sha256"]:
            raise ValueError(f"Frozen input or reference changed for {case_id}")
        expected = np.loadtxt(reference_path, delimiter=",", skiprows=1)
        stem, rate = sf.read(args.stems / case_id / "vocals.wav", dtype="float32")
        if rate != 16000 or stem.ndim != 1:
            raise ValueError("Expected a 16 kHz mono vocal stem")
        f0, _, _ = librosa.pyin(stem, fmin=70, fmax=1050, sr=rate, frame_length=1024, hop_length=160)
        predictions = {"umx-pyin": (np.arange(len(f0)) * .01, np.nan_to_num(f0))}
        if args.swift:
            result = swift.detect(stem, rate, fmin=70, fmax=1050)
            predictions["umx-swiftf0"] = (result.timestamps, np.where(result.confidence >= .5, result.pitch_hz, 0))
        if args.rmvpe:
            track = np.loadtxt(args.rmvpe / f"{case_id}.csv", delimiter=",", skiprows=1, ndmin=2)
            predictions["direct-rmvpe"] = (track[:, 0], track[:, 1])
        for method, (time, pitch) in predictions.items():
            scores = mir_eval.melody.evaluate(*expected.T, time, pitch)
            output.writerow([case_id, case["split"], case["condition"], method, *(
                scores[key] for key in ("Raw Pitch Accuracy", "Raw Chroma Accuracy", "Voicing Recall",
                                        "Voicing False Alarm", "Overall Accuracy"))])


if __name__ == "__main__":
    main()
