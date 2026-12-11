#!/usr/bin/env python3
"""Prepare and transcribe a local guitar or vocal excerpt on a desktop."""

import argparse
from functools import lru_cache
import math
from pathlib import Path
import subprocess
import wave

import soundfile
import torch
from torchaudio.functional import resample


PROJECT = Path(__file__).resolve().parents[1]
MODEL = PROJECT / "app/src/main/assets/basic-pitch/nmp.onnx"
SAMPLE_RATE = 16000


@lru_cache(maxsize=1)
def separator(checkpoints):
    from demucs.pretrained import get_model

    if checkpoints is not None:
        return get_model("5c90dfd2", repo=checkpoints)
    return get_model("htdemucs_6s")


@torch.inference_mode()
def extract_stem(audio, sample_rate, source, checkpoints):
    from demucs.apply import apply_model

    model = separator(checkpoints)
    audio = resample(audio.expand(model.audio_channels, -1), sample_rate, model.samplerate)
    reference = audio.mean(dim=0)
    level = reference.std()
    if level < 1e-6:
        return torch.zeros_like(audio[0]), model.samplerate
    center = reference.mean()
    normalized = (audio - center) / level
    stems = apply_model(model, normalized[None], device="cpu", shifts=0)
    stem = stems[0, model.sources.index(source)] * level + center
    return stem.mean(dim=0), model.samplerate


def prepare_excerpt(path, start, end, source, checkpoints):
    if not (math.isfinite(start) and math.isfinite(end) and 0 <= start < end and 0.5 <= end - start <= 30):
        raise ValueError("Choose an excerpt between 0.5 and 30 seconds.")
    with soundfile.SoundFile(path) as audio:
        if audio.channels not in (1, 2):
            raise ValueError("Use a mono or stereo audio file.")
        rate = audio.samplerate
        first, last = round(start * rate), round(end * rate)
        if last > audio.frames:
            raise ValueError(f"End must be within the recording ({audio.frames / rate:.3f} seconds).")
        context = 2 * rate if source != "none" else 0
        read_start = max(0, first - context)
        read_end = min(audio.frames, last + context)
        audio.seek(read_start)
        data = torch.from_numpy(audio.read(read_end - read_start, dtype="float32", always_2d=True).T)
    if source == "none":
        return resample(data.mean(dim=0), rate, SAMPLE_RATE)
    stem, stem_rate = extract_stem(data, rate, source, checkpoints)
    start_sample = round((first - read_start) * stem_rate / rate)
    end_sample = round((last - read_start) * stem_rate / rate)
    return resample(stem[start_sample:end_sample], stem_rate, SAMPLE_RATE)


def write_wav(path, samples):
    pcm = samples.mul(32768).round().clamp(-32768, 32767).to(torch.int16).numpy().astype("<i2")
    with wave.open(str(path), "wb") as wav:
        wav.setparams((1, 2, SAMPLE_RATE, 0, "NONE", "not compressed"))
        wav.writeframes(pcm.tobytes())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("audio", type=Path)
    parser.add_argument("--start", type=float, default=0, help="Start in seconds")
    parser.add_argument("--end", type=float, required=True, help="End in seconds")
    parser.add_argument("--source", choices=("guitar", "vocals", "none"), default="guitar")
    parser.add_argument("--mode", choices=("mixed", "solo"), help="Override lead selection for comparison")
    parser.add_argument("--checkpoints", type=Path, help="Directory containing the official Demucs checkpoint")
    parser.add_argument("--output", type=Path, required=True, help="New folder for WAV and notes")
    parser.add_argument("--classpath", help="Compiled excerpt tool JAR and desktop ONNX Runtime JAR")
    parser.add_argument("--java", default="java", help="Java executable")
    args = parser.parse_args()

    torch.set_num_threads(min(torch.get_num_threads(), 4))
    try:
        if args.output.exists():
            raise ValueError(f"Choose a new output folder. {args.output} already exists.")
        samples = prepare_excerpt(args.audio, args.start, args.end, args.source, args.checkpoints)
        args.output.mkdir(parents=True)
        wav = args.output / "excerpt.wav"
        write_wav(wav, samples)
    except (OSError, ValueError, soundfile.LibsndfileError) as error:
        parser.exit(1, f"{error}\n")
    if args.classpath:
        mode = args.mode or ("mixed" if args.source == "none" else "solo")
        result = subprocess.run([
            args.java, "-cp", args.classpath, "org.guitarcompanion.TranscribeExcerptKt",
            str(MODEL), mode, str(wav), str(args.output),
        ])
        return result.returncode
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
