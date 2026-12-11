#!/usr/bin/env python3
"""Freeze fixtures and score the same Kotlin analyzer used on Android."""
import argparse
import csv
import hashlib
import json
from pathlib import Path
import subprocess
import tarfile
import zipfile

import av
import mir_eval
import numpy as np
from scipy import signal
import soundfile as sf


RATE = 16000
ORCH = ("Beethoven-S5-I-ex1", "Grieg-PeerGynt-MorningMood-ex1",
        "Holst-ThePlanets-Jupiter-ex1", "Ravel-Bolero-ex1")
GUITAR = ("00_Funk3-112-C#", "01_SS2-107-Ab", "02_Jazz3-137-Eb", "04_Rock2-142-D")
KARAOKE = ("Ani_1_01", "Kenshin_1_01", "amy_10_01", "ariel_1_01")


def sha(path):
    with path.open("rb") as handle:
        return hashlib.file_digest(handle, "sha256").hexdigest()


def csv_write(path, header, rows):
    with path.open("w", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(header)
        writer.writerows(rows)


def decode(path, start=0, end=30):
    if not 0 <= start < end or end - start > 30:
        raise ValueError("Choose a range of up to 30 seconds.")
    with av.open(str(path)) as container:
        if not container.streams.audio:
            raise ValueError(f"No audio track in {path}")
        stream = container.streams.audio[0]
        resampler = av.AudioResampler(format="s16", layout="mono", rate=RATE)
        frames = []
        first, last = round(start * RATE), round(end * RATE)
        origin = (stream.start_time or 0) * (stream.time_base or 0)
        cursor = 0
        for frame in container.decode(stream):
            for block in resampler.resample(frame):
                position = (round((block.pts * block.time_base - origin) * RATE)
                            if block.pts is not None else cursor)
                cursor = position + block.samples
                if cursor > first and position < last:
                    samples = block.to_ndarray().ravel()
                    frames.append((max(first, position), samples[max(0, first-position):last-position]))
            if cursor >= last:
                break
        else:
            for block in resampler.resample(None):
                position = (round((block.pts * block.time_base - origin) * RATE)
                            if block.pts is not None else cursor)
                if position + block.samples > first and position < last:
                    frames.append((max(first, position),
                                   block.to_ndarray().ravel()[max(0, first-position):last-position]))
    if not frames:
        raise ValueError(f"No audio in selected range in {path}")
    samples = np.zeros(min(last, max(position + len(block) for position, block in frames)) - first,
                       dtype=np.int16)
    for position, block in frames:
        offset = position - first
        samples[offset:offset + len(block)] = block
    return samples


def mono_resample(samples, rate):
    samples = samples.mean(axis=1) if samples.ndim == 2 else samples
    divisor = np.gcd(rate, RATE)
    return signal.resample_poly(samples, RATE // divisor, rate // divisor)


def note_curve(notes, size):
    grid = np.arange(0, size / RATE, 0.01)
    pitch = np.zeros_like(grid)
    for midi, onset, duration in notes:
        pitch[(grid >= onset / 1000) & (grid < (onset + duration) / 1000)] = midi_hz(midi)
    return np.column_stack((grid, pitch))


def midi_hz(midi):
    return 440 * 2.0 ** ((midi - 69) / 12)


def room(samples):
    # Zero-phase speaker EQ keeps the time origin fixed. The room's direct path is at sample zero.
    bandpass = signal.butter(2, [230, 4300], btype="bandpass", fs=RATE, output="sos")
    colored = signal.sosfiltfilt(bandpass, samples)
    rng = np.random.default_rng(20261113)
    time = np.arange(round(0.30 * RATE)) / RATE
    impulse = rng.normal(size=len(time)) * np.exp(-time * 24)
    impulse[:round(.012 * RATE)] = 0
    impulse *= 0.46 / np.linalg.norm(impulse)
    impulse[0] = 1
    echo = signal.fftconvolve(colored, impulse)[:len(samples)]
    noise = signal.sosfilt(bandpass, rng.normal(size=len(samples)))
    return echo + noise * np.linalg.norm(echo) / max(np.linalg.norm(noise), 1e-12) * 10 ** (-18 / 20)


def synth(kind, bpm, variant):
    patterns = ([64, 67, 69, 69, 72, 71, 67, 79, 76, 74, 72, 72, 69, 64],
                [72, 71, 67, 67, 55, 60, 64, 65, 77, 74, 72, 72, 67, 69])
    midi = patterns[variant]
    step = 15 / bpm
    out = np.zeros(3 * RATE)
    notes = []
    for index, pitch in enumerate(midi):
        onset = round((0.25 + (index + (index >= 7)) * step) * 1000)
        duration = round(step * (0.70 if index % 3 == 0 else 0.90) * 1000)
        t = np.arange(duration * 16) / RATE
        f0 = midi_hz(pitch)
        phase = 2 * np.pi * f0 * t
        if kind == "voice":
            phase -= 0.08 * (np.cos(2 * np.pi * 5.1 * t) - 1)
            partials = [.9, .50, .27, .51, .23]
        elif kind == "piano":
            partials = [1, .48, .23, .12, .04]
        else:
            partials = [1, .37, .19, .09, .06]
        envelope = np.minimum(np.minimum(t / .006, (duration / 1000 - t) / .009), 1)
        if kind != "voice":
            envelope *= np.exp(-7 * t)
        sound = sum(weight * np.sin((index + 1) * phase) for index, weight in enumerate(partials))
        first = onset * 16
        out[first:first + len(t)] = .33 * sound * envelope
        notes.append((pitch, onset, duration))
    t = np.arange(len(out)) / RATE
    bass = np.sin(2 * np.pi * 82.41 * t) * np.exp(-(t % (step * 4)) * 4)
    keys = sum(np.sin(2 * np.pi * frequency * t) for frequency in [261.63, 329.63, 392])
    noise = np.random.default_rng(31).uniform(-1, 1, len(t)) * np.exp(-(t % (2 * step)) * 30)
    return out, out + .21 * bass + .08 * keys + .11 * noise, notes


def freeze(args):
    root = args.output
    root.mkdir(parents=True)
    rows = []

    def add(name, group, split, audio, origin, notes=None, contour=None, mode="mixed"):
        reference = {}
        if notes is not None:
            file = root / f"{name}-notes.csv"
            csv_write(file, ["pitch", "onset_ms", "duration_ms"], notes)
            reference["notes"] = {"file": file.name, "sha256": sha(file)}
        if contour is not None:
            file = root / f"{name}-pitch.csv"
            csv_write(file, ["time_s", "frequency_hz"], contour)
            reference["pitch"] = {"file": file.name, "sha256": sha(file)}
        for condition, samples in [("direct", audio), ("simulated", room(audio))]:
            file = root / f"{name}-{condition}.wav"
            peak = np.max(np.abs(samples))
            if peak > .98:
                samples = samples * (.98 / peak)
            sf.write(file, samples, RATE, subtype="PCM_16")
            rows.append(dict(id=file.stem, excerpt=name, group=group, split=split, condition=condition,
                             audio=file.name, sha256=sha(file), duration_ms=round(len(samples)/16),
                             reference=reference, origin=origin, mode=mode))

    for variant, (bpm, split) in enumerate([(156, "tune"), (200, "held-out")]):
        for kind in ["guitar", "piano", "voice"]:
            solo, mix, notes = synth(kind, bpm, variant)
            for mode, samples in [("solo", solo), ("mixed", mix)]:
                add(f"{kind}-{bpm}-{mode}", "synthetic", split, samples, f"generated at {bpm} BPM",
                    notes, note_curve(notes, len(samples)), mode)

    for index, take in enumerate(GUITAR):
        stem = f"{take}_solo"
        original = args.guitar / f"{stem}_mic.wav"
        audio, rate = sf.read(original, dtype="float32")
        audio = mono_resample(audio, rate)[5 * RATE:15 * RATE]
        annotation = args.guitar / f"{stem}.jams"
        data = json.loads(annotation.read_text())["annotations"]
        notes = sorted((round(n["value"]), round((n["time"] - 5) * 1000), max(1, round(n["duration"] * 1000)))
                       for a in data if a["namespace"] == "note_midi" for n in a["data"] if 5 <= n["time"] < 15)
        add(stem, "guitar", "tune" if index == 0 else "held-out", audio,
            f"GuitarSet {stem}, 5–15 s; source SHA-256 {sha(original)}, annotations {sha(annotation)}",
            notes=notes, mode="solo")

    with zipfile.ZipFile(args.orchset) as archive:
        for index, take in enumerate(ORCH):
            file = f"Orchset/audio/mono/{take}.wav"
            truth = f"Orchset/GT/{take}.mel"
            with archive.open(file) as handle:
                audio, rate = sf.read(handle, dtype="float32")
            audio = mono_resample(audio, rate)[:30 * RATE]
            with archive.open(truth) as handle:
                contour = np.loadtxt(handle)
            contour = contour[contour[:, 0] < len(audio) / RATE]
            add(take, "instrumental", "tune" if index == 0 else "held-out", audio,
                f"Orchset {file}; {truth}; first {len(audio) / RATE:.3f} s", contour=contour)

    if args.medley:
        with tarfile.open(args.medley, "r:gz") as archive:
            track = "LizNelson_Rainfall"
            file = f"MedleyDB_sample/Audio/{track}/{track}_MIX.wav"
            with archive.extractfile(file) as handle:
                import io
                audio, rate = sf.read(io.BytesIO(handle.read()), dtype="float32")
            with archive.extractfile(f"MedleyDB_sample/Annotations/Melody_Annotations/MELODY2/{track}_MELODY2.csv") as handle:
                contour = np.loadtxt(handle, delimiter=",")
            begin = next(second for second in range(0, 120, 10)
                         if np.count_nonzero((contour[:,0]>=second) & (contour[:,0]<second+20) &
                                             (contour[:,1]>0)) >= 700)
            audio = mono_resample(audio, rate)[begin * RATE:(begin + 20) * RATE]
            contour = contour[(contour[:,0]>=begin) & (contour[:,0]<begin+20)].copy()
            contour[:,0] -= begin
            add(track, "vocal", "held-out", audio, f"MedleyDB sample {track}, {begin}–{begin + 20} s",
                contour=contour)

    for index, take in enumerate(KARAOKE):
        file = args.karaoke / f"{take}.wav"
        truth = args.karaoke / f"{take}.pv"
        audio, rate = sf.read(file, dtype="float32")
        audio = mono_resample(audio, rate)[:30 * RATE]
        pitch = np.loadtxt(truth)
        times = (np.arange(len(pitch)) + 1) * 0.020
        valid = times < len(audio) / RATE
        contour = np.column_stack((times[valid], np.where(pitch[valid] > 0, midi_hz(pitch[valid]), 0)))
        add(take, "vocal", "tune" if index == 0 else "held-out", audio,
            f"MIR-1K {take}, first {len(audio)/RATE:.3f} s; source SHA-256 {sha(file)}, annotations {sha(truth)}",
            contour=contour)

    manifest = {
        "schema": 1, "rate_hz": RATE, "baseline": "0.4.0",
        "apk_sha256": sha(args.apk), "model_sha256": sha(args.model), "jvm_sha256": sha(args.jvm),
        "room": {"speaker_band_hz": [230, 4300], "speaker_filter_order": 2,
                 "noise_snr_db": 18, "seed": 20261113, "rir_seconds": 0.30},
        "archives": {"orchset_sha256": sha(args.orchset),
                     **({"medley_sha256": sha(args.medley)} if args.medley else {})},
        "cases": rows,
    }
    (root / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")


def score(args):
    manifest = json.loads(args.manifest.read_text())
    root = args.manifest.parent
    if sha(args.model) != manifest["model_sha256"]:
        raise ValueError("The model differs from the frozen benchmark.")
    if args.captures:
        captures = json.loads(args.captures.read_text())
        direct = {case["id"]: case for case in manifest["cases"] if case["condition"] == "direct"}
        cases = []
        for capture in captures:
            parent = direct[capture["direct_id"]]
            path = (args.captures.parent / capture["audio"]).resolve()
            capture_info = sf.info(path)
            if capture_info.samplerate != RATE or capture_info.channels != 1 or abs(
                    round(capture_info.duration * 1000) - parent["duration_ms"]) > 1:
                raise ValueError(f"Align the microphone capture first: {path}")
            for key in ("phone", "speaker", "distance", "room"):
                if not capture.get(key):
                    raise ValueError(f"Capture entry requires {key}: {path}")
            cases.append({**parent, **{key: capture[key] for key in ("phone", "speaker", "distance", "room")},
                          "id": f"{parent['excerpt']}-physical", "condition": "physical",
                          "audio": str(path), "sha256": capture["sha256"]})
    else:
        cases = manifest["cases"]
    args.output.mkdir(parents=True, exist_ok=True)
    results = []
    for case in cases:
        audio = root / case["audio"]
        if sha(audio) != case["sha256"]:
            raise ValueError(f"Input changed: {audio}")
        for reference in case["reference"].values():
            if sha(root / reference["file"]) != reference["sha256"]:
                raise ValueError(f"Reference changed: {reference['file']}")
        destination = args.output / case["id"]
        destination.mkdir(exist_ok=True)
        (destination / "pitch.csv").unlink(missing_ok=True)
        mode = args.mode or case["mode"]
        subprocess.run([args.java, "-cp", args.classpath, args.main,
                        str(args.model), mode, str(audio), str(destination)], check=True,
                       stdout=subprocess.DEVNULL)
        with (destination / "notes.csv").open() as handle:
            estimate = [(int(row["pitch"]), int(row["onset_ms"]), int(row["duration_ms"]))
                        for row in csv.DictReader(handle)]
        scores = {key: case[key] for key in ("id", "excerpt", "group", "split", "condition")}
        if args.captures:
            scores.update({key: case[key] for key in ("phone", "speaker", "distance", "room")})
        scores["estimated_notes"] = len(estimate)
        reference = case["reference"]
        if "pitch" in reference:
            truth = np.loadtxt(root / reference["pitch"]["file"], delimiter=",", skiprows=1)
            actual = note_curve(estimate, round(case["duration_ms"] * RATE / 1000))
            result = mir_eval.melody.evaluate(truth[:,0], truth[:,1], actual[:,0], actual[:,1])
            scores.update({key: float(result[key]) for key in
                           ["Raw Pitch Accuracy", "Raw Chroma Accuracy", "Overall Accuracy"]})
            if (destination / "pitch.csv").is_file():
                path = np.loadtxt(destination / "pitch.csv", delimiter=",", skiprows=1, ndmin=2)
                raw = mir_eval.melody.evaluate(truth[:,0], truth[:,1], path[:,0], path[:,1])
                scores["Unsegmented Overall Accuracy"] = float(raw["Overall Accuracy"])
        if "notes" in reference:
            truth = np.loadtxt(root / reference["notes"]["file"], delimiter=",", skiprows=1, ndmin=2)
            actual = np.array(estimate).reshape(-1, 3)

            def note_arrays(data):
                return np.column_stack((data[:,1], data[:,1] + data[:,2])) / 1000, midi_hz(data[:,0])

            for label, tolerance in [("Note F1", None), ("Note F1 with offset", 0.2)]:
                matched = len(mir_eval.transcription.match_notes(
                    *note_arrays(truth), *note_arrays(actual), offset_ratio=tolerance))
                scores[label] = 2 * matched / max(1, len(truth) + len(actual))
        results.append(scores)
        print(case["id"], len(estimate), flush=True)
    keys = list(dict.fromkeys(key for row in results for key in row))
    csv_write(args.output / "scores.csv", keys, ([row.get(key, "") for key in keys] for row in results))


def align_capture(args):
    """Crop a speaker replay to the same time origin as its direct source."""
    with sf.SoundFile(args.capture) as file:
        if file.frames / file.samplerate > 120:
            raise ValueError("Use a capture of at most two minutes.")
        capture = mono_resample(file.read(dtype="float32"), file.samplerate)
    with sf.SoundFile(args.direct) as file:
        direct = mono_resample(file.read(dtype="float32"), file.samplerate)
    if len(capture) < len(direct):
        raise ValueError("Capture must contain the complete source excerpt.")
    band = signal.butter(2, [300, 3400], btype="bandpass", fs=RATE, output="sos")
    reference = signal.sosfiltfilt(band, direct)
    replay = signal.sosfiltfilt(band, capture)
    match = signal.correlate(replay, reference, mode="valid", method="fft")
    prefix = np.concatenate(([0.0], np.cumsum(replay ** 2, dtype=np.float64)))
    power = prefix[len(reference):] - prefix[:-len(reference)]
    normalized = np.abs(match) / np.maximum(1e-12, np.sqrt(power) * np.linalg.norm(reference))
    start = int(np.argmax(normalized))
    quality = float(normalized[start])
    if quality < 0.10:
        raise ValueError(f"Capture alignment is ambiguous (correlation {quality:.3f}).")
    sf.write(args.output, capture[start:start + len(direct)], RATE, subtype="PCM_16")
    print(f"Alignment {1000 * start / RATE:.2f} ms; normalized correlation {quality:.3f}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(required=True)
    create = sub.add_parser("freeze")
    for name in ["output", "guitar", "karaoke", "orchset", "apk", "model", "jvm"]:
        create.add_argument(f"--{name}", type=Path, required=True)
    create.add_argument("--medley", type=Path)
    create.set_defaults(run=freeze)
    run = sub.add_parser("score")
    for name in ["output", "manifest", "model"]:
        run.add_argument(f"--{name}", type=Path, required=True)
    run.add_argument("--classpath", required=True)
    run.add_argument("--java", default="java")
    run.add_argument("--main", default="org.guitarcompanion.TranscribeExcerptKt")
    run.add_argument("--mode")
    run.add_argument("--captures", type=Path, help="Manifest for aligned physical captures")
    run.set_defaults(run=score)
    convert = sub.add_parser("decode")
    convert.add_argument("input", type=Path)
    convert.add_argument("output", type=Path)
    convert.add_argument("--start", type=float, default=0)
    convert.add_argument("--end", type=float, required=True)
    convert.set_defaults(run=lambda args: sf.write(args.output, decode(args.input, args.start, args.end),
                                                  RATE, subtype="PCM_16"))
    align = sub.add_parser("align-capture")
    for name in ("direct", "capture", "output"):
        align.add_argument(name, type=Path)
    align.set_defaults(run=align_capture)
    args = parser.parse_args()
    args.run(args)


if __name__ == "__main__":
    main()
