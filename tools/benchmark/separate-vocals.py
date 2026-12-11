#!/usr/bin/env python3
"""Benchmark vocal separation on frozen, local mono clips using desktop runtimes."""
import argparse
import csv
import json
from pathlib import Path
import subprocess
import time

import mir_eval
import numpy as np
import soundfile as sf
from scipy.signal import resample_poly

from evaluate import RATE, note_curve, sha


def load_spleeter(checkpoint):
    import tensorflow as tf

    tf.compat.v1.disable_eager_execution()
    graph = tf.Graph()
    with graph.as_default():
        saver = tf.compat.v1.train.import_meta_graph(str(checkpoint) + ".meta", clear_devices=True)
    config = tf.compat.v1.ConfigProto(intra_op_parallelism_threads=2, inter_op_parallelism_threads=2)
    session = tf.compat.v1.Session(graph=graph, config=config)
    saver.restore(session, str(checkpoint))
    input_audio = graph.get_tensor_by_name("waveform:0")
    vocals = graph.get_tensor_by_name("strided_slice_13:0")
    training = graph.get_tensor_by_name("keras_learning_phase:0")

    def separate(samples):
        stereo = np.repeat(samples[:, None], 2, axis=1)
        return session.run(vocals, {input_audio: stereo, training: False}).mean(axis=1)

    return separate


def load_open_unmix():
    import torch
    from openunmix import umx

    torch.set_num_threads(2)
    separator = umx(targets=["vocals"], residual=True, niter=0, device="cpu").eval()

    def separate(samples):
        with torch.inference_mode():
            tensor = torch.from_numpy(samples).float()[None, None].expand(1, 2, -1)
            return separator(tensor)[0, 0].mean(dim=0).numpy()

    return separate


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("method", choices=["spleeter", "open-unmix"])
    parser.add_argument("--checkpoint", type=Path, help="Spleeter 2-stems checkpoint prefix, e.g. 2stems/model")
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--model", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--classpath", required=True)
    parser.add_argument("--java", default="java")
    args = parser.parse_args()
    if args.method == "spleeter" and args.checkpoint is None:
        parser.error("--checkpoint is required for Spleeter.")
    separator = load_spleeter(args.checkpoint) if args.method == "spleeter" else load_open_unmix()
    args.output.mkdir(parents=True, exist_ok=True)
    data = json.loads(args.manifest.read_text())
    if sha(args.model) != data["model_sha256"]:
        raise ValueError("The Basic Pitch checkpoint differs from the frozen benchmark.")
    with (args.output / "scores.csv").open("w", newline="") as output:
        writer = csv.writer(output)
        writer.writerow(["id", "split", "condition", "separation_seconds", "estimated_notes",
                         "Raw Pitch Accuracy", "Raw Chroma Accuracy", "Overall Accuracy"])
        for case in data["cases"]:
            if case["group"] != "vocal":
                continue
            original = args.manifest.parent / case["audio"]
            pitch_reference = case["reference"]["pitch"]
            reference = args.manifest.parent / pitch_reference["file"]
            if sha(original) != case["sha256"] or sha(reference) != pitch_reference["sha256"]:
                raise ValueError(f"Frozen input or reference changed for {case['id']}")
            samples, rate = sf.read(original, dtype="float32")
            if rate != RATE:
                raise ValueError("Expected the frozen 16 kHz mono benchmark.")
            source = resample_poly(samples, 441, 160).astype(np.float32)
            tick = time.perf_counter()
            vocals = separator(source)
            elapsed = time.perf_counter() - tick
            isolated = resample_poly(vocals, 160, 441)
            if abs(len(isolated) - len(samples)) > RATE // 100:
                raise ValueError(f"Stem length changed by {len(isolated) - len(samples)} samples.")
            isolated = np.pad(isolated[:len(samples)], (0, max(0, len(samples) - len(isolated))))
            destination = args.output / case["id"]
            destination.mkdir(exist_ok=True)
            wave = destination / "vocals.wav"
            peak = float(np.max(np.abs(isolated)))
            sf.write(wave, isolated / max(1.0, peak / .98), rate, subtype="PCM_16")
            subprocess.run([args.java, "-cp", args.classpath, "org.guitarcompanion.TranscribeExcerptKt",
                            str(args.model), "mixed", str(wave), str(destination)], check=True)
            with (destination / "notes.csv").open() as handle:
                notes = [(int(r["pitch"]), int(r["onset_ms"]), int(r["duration_ms"])) for r in csv.DictReader(handle)]
            expected = np.loadtxt(reference, delimiter=",", skiprows=1)
            actual = note_curve(notes, len(samples))
            metrics = mir_eval.melody.evaluate(expected[:, 0], expected[:, 1], actual[:, 0], actual[:, 1])
            writer.writerow([case["id"], case["split"], case["condition"], round(elapsed, 3), len(notes),
                             *(metrics[name] for name in ("Raw Pitch Accuracy", "Raw Chroma Accuracy", "Overall Accuracy"))])
            output.flush()
            print(case["id"], round(elapsed, 3), round(metrics["Overall Accuracy"], 3), flush=True)


if __name__ == "__main__":
    main()
