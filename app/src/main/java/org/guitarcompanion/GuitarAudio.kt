package org.guitarcompanion

import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.random.Random
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

object GuitarAudio {
    internal const val SAMPLE_RATE = 24000
    internal class SampleBank(private val samples: Map<Int, ShortArray>) {
        private data class Voice(val sample: ShortArray, val ratio: Double, val start: Int, val count: Int, val gain: Float) {
            val end get() = start + count

            fun mix(output: FloatArray, offset: Int, length: Int) {
                val release = minOf(480, count)
                for (index in maxOf(0, offset - start) until minOf(count, offset + length - start)) {
                    val position = index * ratio
                    val left = position.toInt()
                    val value = sample[left] + (sample[left + 1] - sample[left]) * (position - left)
                    val fade = ((count - index - 1).toDouble() / release).coerceAtMost(1.0)
                    output[start + index - offset] += (value / 32768 * fade * gain).toFloat()
                }
            }
        }

        fun mix(output: FloatArray, note: Note, gain: Float = .85f) {
            voice(note, output.size, gain).mix(output, 0, output.size)
        }

        private fun voice(note: Note, length: Int, gain: Float = .85f): Voice {
            val root = samples.keys.minBy { abs(it - note.pitch) }
            val sample = samples.getValue(root)
            val ratio = 2.0.pow((note.pitch - root) / 12.0)
            val start = frames(note.startMs)
            val count = minOf(length - start, frames(note.lengthMs), ((sample.size - 1) / ratio).toInt())
            return Voice(sample, ratio, start, count, gain)
        }

        fun renderLead(destination: OutputStream, notes: List<Note>, length: Int, mix: Boolean = false) {
            val voices = notes.sortedBy { it.startMs }.map { voice(it, length) }
            val active = mutableListOf<Voice>()
            val block = FloatArray(4096)
            val pcm = ByteBuffer.allocate(block.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            WaveAudio.writeHeader(destination, length, SAMPLE_RATE)
            var next = 0
            for (offset in 0 until length step block.size) {
                val count = minOf(block.size, length - offset)
                active.removeAll { it.end <= offset }
                while (next < voices.size && voices[next].start < offset + count) active.add(voices[next++])
                block.fill(0f)
                for (voice in active) voice.mix(block, offset, count)
                pcm.clear()
                for (index in 0 until count) {
                    val value = block[index]
                    pcm.putShort(samplePcm(if (mix) value / (1f + abs(value)) else value))
                }
                destination.write(pcm.array(), 0, pcm.position())
            }
        }
    }

    fun render(file: File, piece: Piece, part: Part) {
        file.outputStream().use { render(it, piece, part) }
    }

    fun render(destination: OutputStream, piece: Piece, part: Part) {
        render(destination, piece, part, null)
    }

    internal fun renderMidiMix(destination: OutputStream, piece: Piece, guitar: SampleBank) {
        guitar.renderLead(destination, piece.notes, frames(piece.lengthMs), mix = true)
    }

    internal fun render(destination: OutputStream, piece: Piece, part: Part, guitar: SampleBank?) {
        if (guitar != null && part == Part.LEAD && piece.technique == null) {
            guitar.renderLead(destination, piece.fingering().notes, frames(piece.lengthMs))
            return
        }
        val samples = FloatArray(frames(piece.lengthMs))
        if (part != Part.CHORDS) {
            val fingering = piece.fingering()
            val technique = piece.technique
            if (technique == null) {
                fingering.notes.forEach { note ->
                    if (guitar == null) pluck(samples, note.pitch, note.startMs, note.lengthMs, 0.53)
                    else guitar.mix(samples, note)
                }
            } else {
                val first = fingering.notes.first()
                val delta = (fingering.notes.last().pitch - first.pitch).toDouble()
                pluck(samples, first.pitch, 0, 1300, 0.63) { seconds ->
                    when (technique) {
                        Technique.HAMMER_ON, Technique.PULL_OFF -> if (seconds < 0.55) 0.0 else delta
                        Technique.SLIDE -> delta * ((seconds - 0.38) / 0.20).coerceIn(0.0, 1.0)
                        Technique.BEND -> delta * ((seconds - 0.25) / 0.38).coerceIn(0.0, 1.0)
                        Technique.VIBRATO -> if (seconds < 0.2) 0.0 else 0.29 * sin(2 * PI * 5 * (seconds - 0.2))
                    }
                }
            }
        }
        if (part != Part.LEAD) {
            piece.chords.forEachIndexed { index, change ->
                val nextChange = piece.chords.getOrNull(index + 1)?.startMs ?: piece.lengthMs
                val positions = change.chord.positions()
                strum(samples, if (change.upstroke) positions.asReversed() else positions, change.startMs, nextChange, guitar)
            }
        }
        val pcm = ShortArray(samples.size) { index -> samplePcm(samples[index]) }
        WaveAudio.write(destination, pcm, pcm.size, SAMPLE_RATE)
    }

    internal fun metronomeClick(accent: Boolean): ShortArray {
        val volume = if (accent) .84 else .64
        val frequency = if (accent) 1900.0 else 1450.0
        return ShortArray(frames(58)) { index ->
            val time = index.toDouble() / SAMPLE_RATE
            val attack = (time / .0015).coerceAtMost(1.0)
            val envelope = attack * exp(-75 * time) * (1 - index / frames(58).toDouble())
            val phase = 2 * PI * frequency * time
            samplePcm((volume * envelope * (.8 * sin(phase) + .2 * sin(phase * 1.6))).toFloat())
        }
    }

    private val firstBeatClick by lazy { metronomeClick(true) }
    private val regularBeatClick by lazy { metronomeClick(false) }

    private fun mixClick(output: FloatArray, timeMs: Int, accent: Boolean) {
        val pcm = if (accent) firstBeatClick else regularBeatClick
        val start = frames(timeMs)
        for (i in 0 until minOf(pcm.size, output.size - start)) {
            output[start + i] += pcm[i] / 32768f
        }
    }

    internal fun renderPickedPractice(destination: OutputStream, piece: Piece, bpm: Int, guitar: SampleBank) {
        val output = FloatArray(frames(piece.lengthMs))
        for (note in piece.notes) guitar.mix(output, note, .65f)
        var beat = 0
        while (PracticeExercises.beatMs(bpm, beat.toDouble()) < piece.lengthMs) {
            mixClick(output, PracticeExercises.beatMs(bpm, beat.toDouble()), beat % 3 == 0)
            beat++
        }
        WaveAudio.write(destination, ShortArray(output.size) { samplePcm(output[it]) }, output.size, SAMPLE_RATE)
    }

    internal fun renderExercise(destination: OutputStream, chords: List<Chord>, pattern: PracticeExercises.Pattern?,
                                tempos: List<Int>, bassRoot: Int? = null, scale: List<Note> = emptyList(), countIn: Boolean = false,
                                guitar: SampleBank? = null, strumBars: Int = tempos.size) {
        var elapsedMs = 0
        for (bpm in tempos) elapsedMs += PracticeExercises.beatMs(bpm, 4.0)
        val samples = FloatArray(frames(elapsedMs))
        var barStart = 0
        for ((bar, bpm) in tempos.withIndex()) {
            fun time(beat: Double) = barStart + PracticeExercises.beatMs(bpm, beat)
            for (beat in 0..3) {
                val drum = bassRoot != null
                if (drum) {
                    val pitch = if (beat % 2 == 0) 38 else 66
                    pluck(samples, pitch, time(beat.toDouble()), 95, .25)
                    val bass = checkNotNull(bassRoot) + if (beat == 2) 7 else 0
                    pluck(samples, bass, time(beat.toDouble()), PracticeExercises.beatMs(bpm, .72), .34)
                    drumNoise(samples, time(beat + .5), 32, .10)
                    if (beat % 2 == 1) drumNoise(samples, time(beat.toDouble()), 90, .22)
                } else mixClick(samples, time(beat.toDouble()), beat == 0)
            }
            if (scale.isNotEmpty()) {
                // Demonstrate the scale in eighth notes over the first bar; later bars leave room to practice.
                if (bar == 0) scale.forEachIndexed { index, note ->
                    pluck(samples, note.pitch, time(index / 2.0), PracticeExercises.beatMs(bpm, .43), .38)
                }
            }
            val chordBar = if (countIn) bar - 1 else bar
            if (chords.isNotEmpty() && pattern != null && chordBar in 0 until strumBars) {
                val positions = chords[chordBar % chords.size].positions()
                if (pattern.arpeggio) {
                    for (beat in 0..3) {
                        val pitch = positions[beat % positions.size].pitch()
                        val start = time(beat.toDouble())
                        val duration = minOf(time(4.0) - start, PracticeExercises.beatMs(bpm, 1.8))
                        if (guitar == null) pluck(samples, pitch, start, duration, .32)
                        else guitar.mix(samples, Note(pitch, start, duration), .52f)
                    }
                } else {
                    val attacks = pattern.strokes.indices.filter { pattern.strokes[it] != '-' }
                    attacks.forEachIndexed { index, step ->
                        val order = if (pattern.strokes[step] == 'U') positions.asReversed() else positions
                        val next = attacks.getOrElse(index + 1) { 8 }
                        strum(samples, order, time(step / 2.0), time(next / 2.0), guitar)
                    }
                }
            }
            barStart = time(4.0)
        }
        val pcm = ShortArray(samples.size) { samplePcm(samples[it]) }
        WaveAudio.write(destination, pcm, pcm.size, SAMPLE_RATE)
    }

    private fun strum(samples: FloatArray, positions: List<Position>, startMs: Int, endMs: Int, guitar: SampleBank?) {
        for ((stringIndex, position) in positions.withIndex()) {
            val start = startMs + stringIndex * 9
            if (start >= endMs) break
            val duration = endMs - start
            val pitch = position.pitch()
            if (guitar == null) pluck(samples, pitch, start, duration, .115)
            else guitar.mix(samples, Note(pitch, start, duration), if (stringIndex == 0) .38f else .28f)
        }
    }

    private fun drumNoise(output: FloatArray, startMs: Int, lengthMs: Int, volume: Double) {
        val start = frames(startMs)
        val count = minOf(frames(lengthMs), output.size - start)
        val noise = Random(startMs)
        var previous = 0.0
        for (index in 0 until count) {
            val input = noise.nextDouble(-1.0, 1.0)
            val envelope = exp(-5.0 * index / count)
            output[start + index] += ((input - previous) * envelope * volume).toFloat()
            previous = input
        }
    }

    private fun frames(ms: Int) = (ms.toLong() * SAMPLE_RATE / 1000).toInt()

    private fun samplePcm(value: Float) = (value.coerceIn(-1f, 1f) * 32767).toInt().toShort()

    private fun pluck(
        output: FloatArray,
        pitch: Int,
        startMs: Int,
        durationMs: Int,
        volume: Double,
        shift: (Double) -> Double = { 0.0 },
    ) {
        val start = frames(startMs)
        val length = frames(durationMs).coerceAtMost(output.size - start)
        val fundamental = 440 * 2.0.pow((pitch - 69) / 12.0)
        // Higher harmonics decay more quickly after the pick strikes the string.
        val partialCount = (SAMPLE_RATE * 0.4 / fundamental).toInt().coerceIn(1, 12)
        val gains = DoubleArray(partialCount) { index ->
            val partial = index + 1
            sin(PI * 0.18 * partial) / partial.toDouble().pow(1.25)
        }
        val normalization = gains.sumOf { abs(it) }
        val damping = DoubleArray(partialCount) { index ->
            val partial = index + 1
            exp(-(2.5 + 1.3 * partial * partial) / SAMPLE_RATE)
        }
        val pick = Random(pitch * 31 + startMs)
        var filteredPick = 0.0
        var phase = 0.0
        for (index in 0 until length) {
            val seconds = index.toDouble() / SAMPLE_RATE
            phase += 2 * PI * fundamental * 2.0.pow(shift(seconds) / 12.0) / SAMPLE_RATE
            val attack = (seconds / 0.003).coerceAtMost(1.0)
            val release = ((length - index).toDouble() / (SAMPLE_RATE * 0.035)).coerceAtMost(1.0)
            var tone = 0.0
            for (partial in gains.indices) {
                tone += gains[partial] * sin(phase * (partial + 1))
                gains[partial] *= damping[partial]
            }
            val transient = if (seconds < 0.028) {
                val noise = pick.nextDouble(-1.0, 1.0)
                filteredPick += 0.3 * (noise - filteredPick)
                (noise - filteredPick) * 0.18 * exp(-155 * seconds)
            } else 0.0
            output[start + index] += (volume * attack * release * (tone / normalization + transient)).toFloat()
        }
    }
}
