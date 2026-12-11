#!/usr/bin/env python3
"""Compare timestamped vocal notes at their original positions in the input."""
import argparse
import csv
import json
from pathlib import Path

import mir_eval
import numpy as np

from evaluate import note_curve


def load(path):
    with path.open() as source:
        return [(int(row["pitch"]), int(row["onset_ms"]), int(row["duration_ms"]))
                for row in csv.DictReader(source)]


def arrays(notes):
    intervals = np.array([[start / 1000, (start + duration) / 1000]
                          for _, start, duration in notes]).reshape(-1, 2)
    hz = np.array([440 * 2 ** ((pitch - 69) / 12) for pitch, _, _ in notes])
    return intervals, hz


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reference", type=Path)
    parser.add_argument("candidate", type=Path)
    parser.add_argument("--samples", type=int, required=True, help="Number of mono 16 kHz input samples")
    args = parser.parse_args()
    reference = load(args.reference)
    candidate = load(args.candidate)
    notes = mir_eval.transcription.precision_recall_f1_overlap(
        *arrays(reference), *arrays(candidate), onset_tolerance=.05, pitch_tolerance=50, offset_ratio=None)
    curve = mir_eval.melody.evaluate(*note_curve(reference, args.samples).T, *note_curve(candidate, args.samples).T)
    print(json.dumps({
        "reference_notes": len(reference), "candidate_notes": len(candidate),
        "note_precision": notes[0], "note_recall": notes[1], "note_onset_f1": notes[2], **curve,
    }, indent=2))


if __name__ == "__main__":
    main()
