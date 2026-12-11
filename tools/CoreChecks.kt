package org.guitarcompanion

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

fun main(args: Array<String>) {
    val transcription = GuitarTranscription(File(args[0]).readBytes())
    val rate = MelodyAnalysis.SAMPLE_RATE
    val expected = listOf(69, 72, 86)
    val samples = ShortArray(rate * 5)
    for ((index, pitch) in expected.withIndex()) {
        val start = (index + 1) * rate
        val frequency = 440 * 2.0.pow((pitch - 69) / 12.0)
        for (sample in 0 until rate * 3 / 4) {
            samples[start + sample] = (4500 * sin(2 * PI * frequency * sample / rate)).toInt().toShort()
        }
    }
    val analysis = MelodyAnalysis.analyze(samples, samples.size)
    check(analysis is MelodyAnalysis.Result.Lead) { "Expected a lead, got $analysis" }
    check(analysis.notes.map { it.pitch } == expected) { "Unexpected pitches: ${analysis.notes}" }
    check(analysis.notes.zip(expected.indices).all { (note, index) -> kotlin.math.abs(note.startMs - index * 1000) <= 40 })
    check(analysis.notes.first().startMs == 0 && analysis.durationMs < 2900)
    val originalTiming = MelodyAnalysis.analyze(samples, samples.size, keepSourceTiming = true)
    check(originalTiming is MelodyAnalysis.Result.Lead && originalTiming.notes.first().startMs >= 950)
    check(MelodyAnalysis.analyze(ShortArray(rate), rate) == MelodyAnalysis.Result.NoAudio)
    check(MelodyAnalysis.analyze(ShortArray(0), 0) == MelodyAnalysis.Result.TooShort)

    val noise = Random(27)
    val unreliable = ShortArray(rate * 5) { noise.nextInt(-4000, 4001).toShort() }
    for (index in 0 until 2) {
        val start = (index + 1) * rate
        samples.copyInto(unreliable, start, start, start + rate / 6)
    }
    check(MelodyAnalysis.analyze(unreliable, unreliable.size) == MelodyAnalysis.Result.Unclear)
    println("Pitch detector: clean notes including high D, trimmed padding, rejected silence and sparse notes in loud noise")

    val original = ShortArray(3000) { (it * 37 - 12000).toShort() }
    val exported = ByteArrayOutputStream().apply { WaveAudio.write(this, original, 2751, rate) }.toByteArray()
    val wave = ByteBuffer.wrap(exported).order(ByteOrder.LITTLE_ENDIAN)
    check(exported.size == 44 + 2751 * 2 && wave.getInt(24) == rate && wave.getInt(40) == 2751 * 2)
    check((0 until 2751).all { wave.getShort(44 + it * 2) == original[it] })
    check(WaveAudio.readExcerpt(exported.inputStream()).contentEquals(original.copyOf(2751)))
    check(runCatching { WaveAudio.readExcerpt(exported.copyOf(exported.size - 1).inputStream()) }.isFailure)
    val wrongRate = exported.clone()
    ByteBuffer.wrap(wrongRate).order(ByteOrder.LITTLE_ENDIAN).putInt(24, 44100)
    check(runCatching { WaveAudio.readExcerpt(wrongRate.inputStream()) }.isFailure)
    println("Microphone export: valid WAV header and exact captured samples across buffer boundaries")

    val heldNote = ShortArray(rate * 2) { sample ->
        val time = sample.toDouble() / rate
        val previousPick = if (time >= 0.9) 0.9 else 0.18
        val elapsed = time - previousPick
        if (elapsed < 0) 0 else {
            val decay = 5200 * exp(-3.5 * elapsed)
            (decay * (sin(2 * PI * 440 * time) + 0.42 * sin(2 * PI * 880 * time))).toInt().toShort()
        }
    }
    val frameMs = 36164 * 1000.0 / (142 * 22050)
    fun attackFrame(timeMs: Int) = (timeMs / frameMs).roundToInt()
    val attackEvidence = AcousticAttacks(heldNote, attackFrame(2000), 69..69, frameMs)
    check(attackEvidence.reattack(69, attackFrame(510)) < 0.50) { "Sustain looked like a new pick" }
    check(attackEvidence.reattack(69, attackFrame(900)) >= 0.50) { "A repeated pick went undetected" }
    val early = attackFrame(865)
    val aligned = attackEvidence.alignedStart(69, early, early, attackFrame(1100)) * frameMs
    check(abs(aligned - 900) <= 25) { "Pick aligned to $aligned ms" }
    println("Guitar rhythm: held pitch stayed one note, repeated pick detected and aligned to the WAV")

    val songPitches = listOf(64, 67, 69, 65, 72, 69)
    val notesPerSecond = 2
    val drumNoise = Random(27)
    val mix = ShortArray(rate * songPitches.size / notesPerSecond) { index ->
        val time = index.toDouble() / rate
        val beat = (time * notesPerSecond).toInt()
        val elapsed = time - beat.toDouble() / notesPerSecond
        val frequency = 440 * 2.0.pow((songPitches[beat] - 69) / 12.0)
        val envelope = minOf(1.0, elapsed * 100, (0.5 - elapsed) * 100)
        val lead = (1..5).sumOf { harmonic ->
            3500 * envelope * sin(2 * PI * frequency * harmonic * elapsed) / harmonic
        }
        val backing = 1600 * sin(2 * PI * 110 * time) + 1200 * sin(2 * PI * 146.83 * time) +
            800 * sin(2 * PI * 220 * time)
        val drums = 1200 * exp(-70 * (time % 0.25)) * drumNoise.nextDouble(-1.0, 1.0)
        (lead + backing + drums).toInt().toShort()
    }
    val song = transcription.analyze(mix, fullSong = true)
    check(song is MelodyAnalysis.Result.Lead && song.notes.map { it.pitch } == songPitches) { song }
    check(song.notes.all { it.uncertain })
    check(song.notes.zip(songPitches.indices).all { (note, index) -> kotlin.math.abs(note.startMs - index * 500) <= 100 })
    val latePhrase = ShortArray(rate * 30)
    mix.copyInto(latePhrase, destinationOffset = rate * 26)
    val lateLead = transcription.analyze(latePhrase, fullSong = true)
    check(lateLead is MelodyAnalysis.Result.Lead && lateLead.notes.map { it.pitch } == songPitches) { lateLead }
    val sourceTiming = transcription.analyze(latePhrase, fullSong = true, keepSourceTiming = true)
    check(sourceTiming is MelodyAnalysis.Result.Lead && sourceTiming.notes.first().startMs in 25900..26100)
    check(sourceTiming.notes.map { it.copy(startMs = it.startMs - sourceTiming.notes.first().startMs) } == lateLead.notes)
    val noiseMix = ShortArray(rate * 3) { drumNoise.nextInt(-4000, 4001).toShort() }
    check(transcription.analyze(noiseMix, fullSong = true) == MelodyAnalysis.Result.Unclear)
    val solo = transcription.analyze(mix, fullSong = false)
    check(solo is MelodyAnalysis.Result.Lead && solo.notes.map { it.pitch } == songPitches) { solo }
    check(transcription.analyze(ShortArray(rate), fullSong = false) == MelodyAnalysis.Result.NoAudio)
    println("Transcription model: recovered six timed notes over accompaniment and drums in both modes, detected a late phrase in a 30-second clip, rejected noise and silence")

    val high = finger(listOf(Note(95, 0, 300), Note(99, 300, 300)))
    check(high.octaveShift == -24)
    check(high.positions.map { it.pitch() } == high.notes.map { it.pitch })
    for (lesson in Catalog.songs + Catalog.techniques) {
        val fingering = lesson.fingering()
        check(fingering.positions.map { it.pitch() } == fingering.notes.map { it.pitch })
        check(fingering.positions.all { it.string in 1..6 && it.fret in 0..22 })
    }
    val intervalsByQuality = mapOf(
        "major" to setOf(0, 4, 7), "minor" to setOf(0, 3, 7),
        "dominant seventh" to setOf(0, 4, 7, 10), "major seventh" to setOf(0, 4, 7, 11),
        "minor seventh" to setOf(0, 3, 7, 10),
    )
    check(Catalog.chords.size == 60)
    for (chord in Catalog.chords) {
        val quality = intervalsByQuality.keys.sortedByDescending { it.length }.first { chord.name.endsWith(it) }
        val pitches = chord.positions().map { it.pitch() }
        val intervals = pitches.map { Math.floorMod(it - pitches.first(), 12) }.toSet()
        check(intervals == intervalsByQuality[quality]) { "${chord.name}: $intervals" }
    }
    println("Guitar model: correct pitches for catalog, technique fingerings, octave shift, and all 60 chord shapes")

    val piece = Catalog.songs.first()
    val waves = Part.entries.associateWith { part ->
        val file = File.createTempFile("guitar-check", ".wav")
        try {
            GuitarAudio.render(file, piece, part)
            file.readBytes()
        } finally {
            file.delete()
        }
    }
    for ((part, bytes) in waves) {
        check(String(bytes, 0, 4) == "RIFF")
        check(String(bytes, 8, 4) == "WAVE")
        val pcm = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        check(pcm.getInt(24) == 24000)
        check(pcm.getInt(40) == piece.lengthMs * 48)
        check((44 until bytes.size step 2).any { pcm.getShort(it).toInt() != 0 }) { "$part was silent" }
    }
    check(!waves.getValue(Part.LEAD).contentEquals(waves.getValue(Part.CHORDS)))
    check(!waves.getValue(Part.BOTH).contentEquals(waves.getValue(Part.LEAD)))
    check(!waves.getValue(Part.BOTH).contentEquals(waves.getValue(Part.CHORDS)))
    if (args.size == 2) {
        val guitar = GuitarAudio.SampleBank(checkNotNull(File(args[1]).listFiles()).associate { file ->
            val pcm = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            file.nameWithoutExtension.toInt() to ShortArray(pcm.remaining()).also { pcm.get(it) }
        })
        val rendered = ByteArrayOutputStream().apply { GuitarAudio.render(this, piece, Part.LEAD, guitar) }.toByteArray()
        check(rendered.size == waves.getValue(Part.LEAD).size)
        check(!rendered.contentEquals(waves.getValue(Part.LEAD)))
        check(rendered.drop(44).any { it.toInt() != 0 })
        println("Sampled guitar: audible lead of the expected length, distinct from synthesized playback")
    }
    println("Playback renderer: non-silent, distinct Lead, Chords, and Both WAV tracks")
}
