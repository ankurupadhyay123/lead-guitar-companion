#!/usr/bin/env python3
"""Compare two note CSVs with the same time origin using mir_eval."""

import argparse
import csv
from pathlib import Path

from mir_eval.transcription import match_notes
import numpy as np


def load_notes(path):
    with path.open(newline="") as handle:
        reader = csv.DictReader(handle)
        if reader.fieldnames != ["pitch", "onset_ms", "duration_ms"]:
            raise ValueError(f"{path}: expected pitch,onset_ms,duration_ms")
        rows = np.array([
            (int(row["pitch"]), int(row["onset_ms"]), int(row["duration_ms"]))
            for row in reader
        ]).reshape((-1, 3))
    pitch, onset, duration = rows.T
    if ((pitch < 0) | (pitch > 127) | (onset < 0) | (duration <= 0)).any():
        raise ValueError(f"{path}: expected MIDI pitches, nonnegative onsets and positive durations")
    intervals = np.column_stack((onset, onset + duration)) / 1000
    return intervals, 440 * 2.0 ** ((pitch - 69) / 12)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reference", type=Path)
    parser.add_argument("estimate", type=Path)
    args = parser.parse_args()
    try:
        reference = load_notes(args.reference)
        estimate = load_notes(args.estimate)
    except (OSError, ValueError) as error:
        parser.exit(1, f"{error}\n")
    expected, predicted = len(reference[0]), len(estimate[0])
    matched = len(match_notes(*reference, *estimate, offset_ratio=None))
    print(f"{matched} matched, {predicted} predicted, {expected} reference notes")
    print(f"Precision {matched / max(predicted, 1):.3f}  Recall {matched / max(expected, 1):.3f}"
          f"  F1 {2 * matched / max(expected + predicted, 1):.3f}")


if __name__ == "__main__":
    main()
