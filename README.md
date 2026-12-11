# Lead Guitar Companion

Lead Guitar Companion is an offline Android practice app designed for TalkBack.

## Start a practice session

1. Install the signed APK on Android 10 or later and enable TalkBack.
2. Open **Today's practice** for a chord warm-up, arpeggio, rhythm drill, scale, or song.
3. In **Chords**, find a fingering or start a change drill. Listen for the next chord before changing on beat one.
4. In **Rhythms**, choose a pattern and hear its counts. Start a steady metronome or use the speed ramp to practise at increasing tempos.
5. In **Lead practice**, choose a key, pentatonic scale, and tempo. Play the drums and bass backing or step through notes to hear the note before its string and fret.
6. In **My songs**, open a built-in practice piece or type a title, chord progression, tempo, and strumming pattern. Save the progression to reopen and loop it.
7. Use **Voice settings** to choose an offline system voice or record your own instruction clips.

**Experimental recordings** contains the existing microphone workflow. Record for up to 30, 45, or 60 seconds, or reopen a saved take. Each recording can be played, exported, or sent to **Find the sung tune**. The original WAV is saved in Music, Lead Guitar Companion, Recordings.

## Development references

The sections below document the earlier experimental recording and MIDI prototypes and their benchmark tools.

## Prepare a guitar or vocal excerpt on a desktop

Use a local recording or a song file you have permission to process. Install Python 3.12 and create a virtual environment. On a Linux desktop with a CPU, install the tested packages with these commands.

```bash
python3.12 -m venv .venv
. .venv/bin/activate
python -m pip install torch==2.5.1 torchaudio==2.5.1 --index-url https://download.pytorch.org/whl/cpu
python -m pip install demucs==4.0.1 soundfile==0.13.1 mir_eval==0.8.2
```

If Python on your computer lacks `ensurepip`, create the environment and install the same packages using the pip zip application.

```bash
python3.12 -m venv --without-pip .venv
curl -fL https://bootstrap.pypa.io/pip/pip.pyz -o .venv/pip.pyz
.venv/bin/python .venv/pip.pyz install torch==2.5.1 torchaudio==2.5.1 --index-url https://download.pytorch.org/whl/cpu
.venv/bin/python .venv/pip.pyz install demucs==4.0.1 soundfile==0.13.1 mir_eval==0.8.2
. .venv/bin/activate
```

Choose the start and end of the phrase in seconds. The desktop tool runs Demucs `htdemucs_6s` on the phrase and up to two seconds of audio on either side. It trims the result to the requested range. The first run downloads the Demucs checkpoint. To use a downloaded copy offline, pass its directory as `--checkpoints`.

```bash
python tools/prepare-lead.py recording.wav --start 5 --end 15 --source guitar --output prepared-solo
```

Use `--source vocals` for a vocal melody you want to play on guitar. Guitar separation can retain both lead and rhythm guitars. Select the passage where the part you want is prominent.

Copy the resulting `excerpt.wav` to your phone. In the app, open **Open a prepared stem**, enter the practice title, and choose the WAV from Files. Basic Pitch analyzes the excerpt locally. You can then hear the generated lead, step through the string and fret instructions, or save the estimate for practice. The selected WAV stays in Files.

To generate a preview and note CSV on the desktop, compile the same analyzer used by the app. Set `ONNXRUNTIME_JAR` to the ONNX Runtime 1.27.0 desktop JAR and use Kotlin 2.3 with JDK 17 or later.

```bash
src=app/src/main/java/org/guitarcompanion
kotlinc "$src"/{Music,MelodyAnalysis,GuitarTranscription,AcousticAttacks,GuitarAudio,WaveAudio}.kt \
  tools/TranscribeExcerpt.kt -classpath "$ONNXRUNTIME_JAR" -include-runtime -d excerpt.jar
python tools/prepare-lead.py recording.wav --start 5 --end 15 --source guitar \
  --classpath "excerpt.jar:$ONNXRUNTIME_JAR" --output preview-solo
python tools/score-lead.py trusted-notes.csv preview-solo/notes.csv
```

The CSV columns are `pitch,onset_ms,duration_ms`. Pitch is a MIDI note number and timestamps are measured from the start of the chosen excerpt. Score a trusted transcription with the same time origin. The score counts pitches that match within 50 cents and start within 50 milliseconds. To measure separation alone, run the same excerpt twice with `--mode mixed`, once with `--source none` and once with `--source guitar`.

### Separation benchmark

Five [GuitarSet](https://guitarset.weebly.com/) acoustic takes supplied the reference notes. Each solo was mixed once with sampled bass, drums and keys and once with its matching rhythm-guitar take. All scores use seconds 5 through 15 and aggregate the 201 in-range annotated note starts across the five excerpts. The full-clip run analyzes the complete recording before scoring those same ten seconds. The next two runs use the same note selection settings.

| Backing | Full clip | Excerpt | Excerpt after guitar separation | App's prepared-stem mode |
| --- | ---: | ---: | ---: | ---: |
| Sampled bass, drums and keys | 0.584 | 0.572 | 0.779 | 0.776 |
| Rhythm guitar | 0.716 | 0.716 | 0.716 | 0.706 |

The five GuitarSet takes are `00_Funk3-112-C#`, `01_SS2-107-Ab`, `02_Jazz3-137-Eb`, `04_Rock2-142-D`, and `04_Funk1-114-Ab`. This comparison uses constructed mixes of acoustic takes. Guitar and vocal estimates from a commercial recording still need validation against a reviewed transcription.

## Open in Android Studio

Open this folder as a Gradle project. The standard configuration uses Gradle 8.13, Android Gradle Plugin 8.13.2, Kotlin 2.3.0, JDK 17, and Android SDK Platform 36. Use the included Gradle wrapper, select JDK 17 under Gradle JDK, and install SDK Platform 36 through Android Studio’s SDK Manager. Sync the project and select **Run**. The first sync downloads dependencies.

The supplied debug APK targets API 36 and supports Android 10 and later. An alternative build without Gradle uses the ONNX Runtime Android 1.27.0 AAR from Maven Central:

```bash
ANDROID_SDK_ROOT=/path/to/Android/Sdk STUDIO_ROOT=/path/to/android-studio \
  ONNXRUNTIME_AAR=/path/to/onnxruntime-android-1.27.0.aar \
  ./tools/build-local.sh /path/to/writable/build-folder
```

## Verification

`tools/CoreChecks.kt` checks the transcription, WAV, and fingering code on the JVM. Compile it with `Music.kt`, `MelodyAnalysis.kt`, `GuitarTranscription.kt`, `AcousticAttacks.kt`, `GuitarAudio.kt`, and `WaveAudio.kt` using the ONNX Runtime 1.27.0 desktop JAR on the classpath. Run `org.guitarcompanion.CoreChecksKt` with the desktop JAR on the classpath and pass `app/src/main/assets/basic-pitch/nmp.onnx` as its argument.

Device checks should cover TalkBack navigation, microphone permission, stopping from the notification, saving while the app is backgrounded or the screen is locked, speech with an installed offline voice, all three playback modes, save and reopen, looping while locked, and headset play or pause.

Basic Pitch v0.4.0 is copyright 2022 Spotify AB, Apache 2.0. The bundled model is `basic_pitch/saved_models/icassp_2022/nmp.onnx` from the official release. Licenses for Basic Pitch and ONNX Runtime are included in the app assets.

## Practice from a recording with TalkBack

1. Open **Record a melody**. Check **Recording has accompaniment** for a song, or clear it for humming and solo playing. Choose a **Recording limit**, then double tap **Start recording**. Use **Stop recording** in the app or its notification to finish early.
2. On the saved take, choose **Find the sung tune**. The phone estimates a vocal stem and turns its melody into single-note guitar practice. **Melody analysis** announces progress and offers **Cancel analysis**. If you leave that screen, open **Melody analysis status** from Home to return.
3. For a shorter passage, open **Recordings**, select the take, and choose **Analyze a section**. Enter the start and end in seconds. Leave the end blank to use the rest of the recording. Choose **Find the sung tune in this section**.
4. Choose **Play guitar phrase** and **Play original section** to compare the estimate with the recording. Use **Slower** and **Loop this section** to practice. Turn on **Metronome** and enter BPM or use **Tap tempo** for a practice click. **Next lead note** plays the note and speaks its string and fret.
5. **Export generated guitar audio** saves the lead WAV. **Export microphone recording** saves a separate copy of the original. **Save for practice** becomes available after guitar playback starts and stores the note sequence in the app.

For the frozen evaluation set, desktop codec tools, and physical-device checks, see [the benchmark guide](tools/benchmark/README.md). The model and sample inventory is in [LICENSES.md](LICENSES.md).

## Import and practice a MIDI song

1. Open **Add a song**, then **Choose MIDI from Files**. Choose a Standard MIDI File ending in `.mid` or `.midi`. 
2. The chooser plays the whole nylon-guitar arrangement first. Use **Play this part for five seconds**, **Next part**, **Use this part**, or **Stop playback**. The app names parts from their MIDI instrument programs and suggests a sustained, mostly single-note part. Drum-only tracks are hidden in the chooser.
3. A file with one melodic track uses the highest sounding pitched note at each moment. If the highest note ends, the next highest sustained note can become audible. A chosen track in a file with several melodic tracks retains the selected track's notes and overlaps. The import uses MIDI note events and the tempo map. The original file stays in Files.
4. Guitar practice keeps the note timing to millisecond precision. If a track fits between E2 and E6 after an octave shift, the app shifts the line together. If its range still exceeds the guitar, it moves individual outlying notes by octaves and announces the adjustment. E flat 6 and E6 need a guitar with a 23rd and 24th fret, respectively.
5. Choose **Play lead**, **Slower**, or **Loop this section**. MIDI playback and WAV export start at the first note of the chosen track. Use **Next lead note** for TalkBack or **Speak lead notes** for the full sequence. Open the saved song again from **My songs**, or use **Delete** beside it to remove the local library entry.

`tools/MidiChecks.kt` verifies Standard MIDI File parsing, timing and guitar output. Compile it with `MidiImport.kt`, `GeneralMidi.kt`, `Music.kt`, `MelodyAnalysis.kt`, `WaveAudio.kt` and `GuitarAudio.kt` using Kotlin 2.3. Run the JAR without arguments for fixtures, or pass song files to print track metadata and the first ten guitar instructions. The runner reports desktop parsing time. For phone verification, read the time announced at the track list and the time announced after saving. Enable TalkBack and verify file selection, track selection, next note, speech, playback, slowing, looping, reopening and deleting.

**Previous lead note** and **Next lead note** play a short guitar preview followed by the position. **Play selected note** repeats it. **Stop speaking lead notes** cancels the spoken sequence.

**Export all MIDI tracks as one WAV** appears in the MIDI track list and on newly saved MIDI entries when Android grants continuing access to the source file. The export mixes all note tracks on their shared timeline, using nylon-guitar samples. For a MIDI entry saved before this feature, choose the original file under **Choose MIDI from Files** and export from the track list.

**Say a song title** uses Android's speech recognition. The title opens a search of your saved songs and built-in lessons. When a song has no lesson, you can open a YouTube reference or record a phrase for a melody estimate. When a MIDI is ready, choose **Open with** or **Share** from the source app and select Lead Guitar Companion, or use **Choose MIDI from Files**. A MIDI file supplies the practice notes.

Under **Practice → Speech settings**, choose an installed English system voice and set its speed, or open **Record my voice**. Hear the prompt, record, review the clip, choose **Keep**, and continue to the next phrase. Choose **Use recorded clips** to hear kept phrases during practice. Missing phrases use the system voice. These settings apply to the app's practice instructions. Android's TalkBack voice is configured in Android accessibility settings.
