# Melody benchmark and decisions

The signed v0.4.0 build and its bundled Basic Pitch model were frozen before the first analyzer change. The original JVM runner measured 50 inputs from 25 excerpts. See [frozen manifest](results/manifest.json), [v0.4.0 scores](results/baseline.csv), [tracker scores](results/tracker.csv), [Spleeter scores](results/spleeter.csv), [Open-Unmix scores](results/open-unmix.csv), and [note and pitch predictions](results/note-predictions.zip).

## Synthetic phrases

These are held-out macro averages. The simulated condition applies a 230–4,300 Hz speaker filter, a seeded room response, and 18 dB signal-to-noise ratio.

| Metric | v0.4.0 direct | v0.4.0 simulated | Tracker direct | Tracker simulated |
| --- | ---: | ---: | ---: | ---: |
| Note F1, pitch and onset | 0.902 | 0.906 | 0.901 | 0.905 |
| Overall melody accuracy | 0.626 | 0.674 | 0.783 | 0.674 |

## Real performances

| Group and metric | v0.4.0 direct | v0.4.0 simulated | Tracker direct | Tracker simulated |
| --- | ---: | ---: | ---: | ---: |
| Acoustic guitar, note F1 | 0.857 | 0.840 | 0.849 | 0.829 |
| Vocal-led, overall melody accuracy | 0.197 | 0.280 | 0.182 | 0.274 |
| Orchestral, overall melody accuracy | 0.293 | 0.189 | 0.172 | 0.136 |

Overall accuracy counts correct voiced pitches and unvoiced frames. Note F1 requires an onset within 50 ms and pitch within 50 cents. The results also include note F1 with offsets where note annotations exist. All headline melody metrics score the final note sequence on the same 10 ms grid. The candidate’s unsegmented pitch score appears separately in its CSV.

The simulator changed which parts dominated. For example, the vocal average improved and the orchestral average fell. Use the per-excerpt pairs to inspect the effect. Simulated conditions have no physical phone or room observations. *Main Koi Aisa Geet Gaoon* and *Light’s Theme A* remain unscored because their exact source audio and independently verified aligned melody references were unavailable for this run.

## Decisions

- The tracker combines Basic Pitch contour and note salience with Kotlin YIN, tuning estimation, Viterbi decoding, and onset-based segmentation. It met the clean-guitar guardrail and regressed on both held-out simulated target groups. Its source remains in the benchmark tools. v0.5.0 uses the v0.4.0 analyzer and monophonic fallback. The release's JVM runner reproduced all 50 baseline note CSVs byte for byte.
- With the same v0.4.0 note selector, Spleeter vocals raised held-out vocal overall accuracy to **0.790 direct and 0.735 simulated**. Open-Unmix UMX vocals with a residual source and no iterative Wiener refinement reached **0.704 direct and 0.730 simulated**. These runs isolate the effect of separation and only cover vocal cases.
- On the Intel Core i5-7200U host, per-clip separation for 7.2–20 second vocal inputs took 0.495–1.465 seconds with TensorFlow CPU 2.17.1 and 0.631–2.422 seconds with PyTorch 2.5.1 CPU and Open-Unmix 1.3.0. Host peak RSS for each Python process was 999 MiB and 723 MiB, respectively. The APK contains neither separator. Android runtime, memory, and output parity are pending. Spleeter checkpoint redistribution terms are also pending.
- The desktop codec check trimmed 0.25–2.25 seconds from matched WAV, MP3, and AAC-in-M4A fixtures. Each decode produced 32,000 samples at 16 kHz. Cross-correlation detected zero sample lag. The analyzer recovered the same 14 pitches for all three formats, with up to 3 ms onset differences relative to WAV. The Android test APK built successfully. Device codec verification is pending.

## Reproduce the desktop benchmark

Run commands from the Android project directory. Use Python 3.12 with `av==16.1.0`, `numpy==2.5.4`, `scipy==1.18.1`, `soundfile==0.13.1` and `mir_eval==0.8.2` or use the versions reported by your environment and verify the resulting manifest hashes. Use Kotlin 2.3, JDK 17 or later, and the desktop ONNX Runtime 1.27.0 JAR.

Supply the GuitarSet mono microphone WAVs and JAMS annotations listed in the manifest, the MedleyDB sample archive, the Orchset archive, and the four MIR-1K WAV and pitch-label pairs named in `evaluate.py`. Keep third-party research audio in a local data directory. The generated fixture hashes detect differences in inputs or numerical libraries. [GuitarSet](https://zenodo.org/records/3371780) · [MedleyDB sample](https://zenodo.org/records/1438309) · [Orchset](https://zenodo.org/records/1289786) · [MIR-1K labels and audio mirror](https://github.com/ryanwhite04/MIR-1K)

```bash
src=app/src/main/java/org/guitarcompanion
model=app/src/main/assets/basic-pitch/nmp.onnx
bench=tools/benchmark
kotlinc "$src"/{Music,MelodyAnalysis,GuitarTranscription,AcousticAttacks,GuitarAudio,WaveAudio}.kt \
  tools/TranscribeExcerpt.kt "$bench"/{PredominantMelody,TrackExcerpt}.kt \
  -classpath "$ONNXRUNTIME_JAR" -include-runtime -d excerpt.jar
python "$bench/evaluate.py" freeze --output frozen --guitar "$GUITARSET" --karaoke "$MIR1K" \
  --orchset "$ORCHSET_ZIP" --medley "$MEDLEYDB_TAR" --apk ../LeadGuitarCompanion-0.4.0-debug.apk \
  --model "$model" --jvm excerpt.jar
python "$bench/evaluate.py" score --manifest frozen/manifest.json --model "$model" \
  --classpath "excerpt.jar:$ONNXRUNTIME_JAR" --output scored
python "$bench/evaluate.py" score --manifest frozen/manifest.json --model "$model" \
  --classpath "excerpt.jar:$ONNXRUNTIME_JAR" --main org.guitarcompanion.TrackExcerptKt --output scored-tracker
```

The archived manifest records the original v0.4.0 runner hash. A rebuild records its own JAR hash. Compare the reproduced input and reference hashes and the per-excerpt scores to the archived values.

For local files, `evaluate.py decode INPUT OUTPUT.wav --start .25 --end 2.25` accepts WAV, MP3, and AAC-in-M4A. For desktop separation, run `separate-vocals.py --help` and supply the frozen manifest, Basic Pitch checkpoint and JVM classpath. Spleeter uses the official v1.4.0 2-stems checkpoint prefix. Run TensorFlow 2.17.1 with NumPy 1.26 and SciPy 1.14 in its own environment. The Open-Unmix runner loads the original UMX vocal weights. [Spleeter checkpoint](https://github.com/deezer/spleeter/releases/tag/v1.4.0) · [Open-Unmix checkpoint](https://zenodo.org/records/3370486)

## Physical phone verification

- Install v0.4.0, record and save a practice result, then upgrade using `adb install -r` with the signed v0.5.0 APK. Verify the original, saved result, both exports, and deletion. Enable TalkBack, dim the screen, record and stop from the notification, try a selected section, switch apps or lock the screen during analysis, and cancel from both the screen and the notification. Check the recording still opens after each attempt.
- Replay one short direct excerpt per group through a speaker, with a short lead-in and tail. Record each on the phone, export the original WAV, and align it locally with `evaluate.py align-capture DIRECT.wav CAPTURE.wav ALIGNED.wav`. Use the source ID, aligned file and SHA-256 plus the phone, speaker, distance and room in a JSON array passed as `--captures` to the scorer. Each entry uses `direct_id`, `audio`, `sha256`, `phone`, `speaker`, `distance`, and `room`. Keep the physical scores in a separate output directory.
- Generate codec fixtures with `codec-fixtures.py frozen/guitar-156-solo-direct.wav codec`. Install the codec test APK signed with the same key as the app. Put the three files under the debug app’s `files/codec-benchmark` directory with `adb shell run-as org.guitarcompanion mkdir -p files/codec-benchmark` and `adb shell run-as org.guitarcompanion tee files/codec-benchmark/reference.mp3 < codec/reference.mp3 > /dev/null`, repeating for the other two files. Run `adb shell am instrument -w org.guitarcompanion.test/org.guitarcompanion.CodecBenchmark`. Compare emitted WAVs and note CSVs with desktop using the same reference and range.
- For the performance check, replace `reference.wav` with the 30-second Holst fixture and run `adb shell am instrument -w -e wavOnly true -e mixed true -e startMs 0 -e endMs 30000 org.guitarcompanion.test/org.guitarcompanion.CodecBenchmark`. Record the phone and Android version, elapsed analysis time, and peak sampled process PSS. Targets are under 120 seconds on a mid-range phone, under 60 seconds on a flagship, and under about 1 GB peak memory.

Both APKs passed signature verification with the same signing certificate as v0.4.0. No Android phone was connected for this release verification. Physical recording, TalkBack, upgrade and device performance checks remain pending.

## On-device sung tune v0.8.0

The [sung-tune scores](results/sung-tune.csv) were measured on a desktop JVM using the Android app's Kotlin and ONNX models. The frozen vocal references and inputs are identified in the existing [manifest](results/manifest.json). The same Open-Unmix checkpoint was run through the desktop PyTorch separator with zero Wiener iterations. Waveform correlation between the Kotlin and PyTorch stems exceeded 0.99999 on every vocal fixture.

| Held-out vocal cases | Full-mix baseline overall accuracy | Kotlin sung-tune overall accuracy | Desktop UMX plus original note selection |
| --- | ---: | ---: | ---: |
| Four direct clips | 19.7% | 70.5% | 70.4% |
| Four simulated speaker/room clips | 28.0% | 72.7% | 73.0% |

Overall accuracy measures correct pitch on voiced frames and correctly identified unvoiced frames. The same Kotlin route returned notes on all four simulated orchestral controls. Treat it as a sung melody estimate and compare the preview with the original section. The attached 30-second phone recording produced 70 notes and rendered a non-silent nylon guitar WAV in the desktop harness. There is no annotated melody for that recording. A paired clean/physical-phone benchmark, the under-two-minute timing check on a midrange phone, offline Android verification, and independent TalkBack use remain open.

## Vocal pitch and rhythm v0.8.1

The [vocal-rhythm scores](results/vocal-rhythm.csv) compare v0.8.0 and v0.8.1 on the same separated stems. The new tracker uses YIN-style pitch estimation on the vocal stem and measures sung note lengths, rests and reattacks. On the four held-out direct vocal clips, overall accuracy was 83.4% versus 70.5% and raw pitch accuracy was 66.4% versus 65.9%. On the four held-out simulated speaker/room vocal clips, overall accuracy was 75.6% versus 72.7% and raw pitch accuracy was 56.5% versus 59.2%. The tracker generated fewer notes on all four instrumental controls. Each still returned some notes.

To reproduce a clip, compile `SungTuneExcerpt.kt` with the app's `Music`, `MelodyAnalysis`, `GuitarAudio`, `WaveAudio`, `VocalSeparator`, `VocalMelody` and `SungTune` Kotlin files and ONNX Runtime Java 1.27.0. Invoke `org.guitarcompanion.SungTuneExcerptKt` with the bundled UMX model, frozen 16 kHz WAV, bundled guitar directory, and output directory. It produces the separated waveform, timestamped pitches, timing, and guitar preview when available. Use the existing evaluation script's `note_curve` and mir_eval to score notes against the frozen pitch reference. The model can be rebuilt using `export-vocal-model.py` with the official UMX vocals checkpoint. Bundled ONNX SHA-256 is `c28d78f2bfa48852eae6e700b07226c6a12b9c549bcbc96f57ed380e38fdb35c`.

## Long recordings and vocal candidates in v0.8.2

The desktop JVM benchmark processed 30-, 45-, and 60-second clips derived from the same microphone take. The longer fixtures repeat its audio to reach the target duration. The vocal WAVs preserved their exact sample lengths and the two longer clips returned notes beyond 30 seconds. A separate 45-second fixture placed a sung phrase across the separator's 28–30-second overlap and kept a 660 ms E5 as one note across the midpoint. Measured desktop analysis times were 9.45 s, 8.61 s, and 8.42 s in that order, with roughly 322–371 MiB peak process RSS across the three runs. These single runs shared the machine with other jobs. Use them as functional smoke tests.

Run the Android instrumentation harness with `-e wavOnly true -e sung true` and `endMs` of 30000, 45000, or 60000 on matching PCM fixtures. Record elapsed time and peak sampled PSS on the target phone. The harness is for repeatable inference measurements. Capture duration, early stop, screen-off behavior, physical WAV export, and TalkBack require separate device checks.

The [candidate scores](results/vocal-pitch-candidates.csv) measure continuous F0, prior to note segmentation. The v0.8.1 benchmark scores rendered note events, so the numbers cannot establish the release gain.

| Candidate | Held-out direct median RPA | Held-out simulated median RPA | Held-out simulated median voicing false alarm |
| --- | ---: | ---: | ---: |
| Direct RMVPE, RVC checkpoint | 96.7% | 90.3% | 44.2% |
| Open-Unmix plus pYIN | 95.4% | 89.8% | 55.7% |
| Open-Unmix plus SwiftF0 | 91.0% | 84.1% | 10.1% |

The desktop RMVPE candidate used the [RVC inference implementation](https://github.com/RVC-Project/Retrieval-based-Voice-Conversion-WebUI/blob/main/infer/rmvpe.py) with the published RVC checkpoint SHA-256 `6d62215f4306e3ca278246188607209f09af3dc77ed4232efdd069798c4ec193` and a voicing threshold of 0.03. SwiftF0 0.3.0 used its upstream wheel's model SHA-256 `6385e8c2ebc3872e82c9ff5946228de44cd3be77a750ea53698b7dbfe94b0a22`. Reproduce scoring with `vocal-pitch.py MANIFEST STEM_DIR --swift --rmvpe DIRECT_RMVPE_CURVE_DIR`. The direct model takes the original 16 kHz mix. The other candidates use the existing Open-Unmix output.

The APK uses the v0.8.1 vocal tracker with overlapping separation for long takes. The physical paired captures, comparison of microphone sources, reference-contour note segmentation scores, and Android/TalkBack acceptance checks remain open.
