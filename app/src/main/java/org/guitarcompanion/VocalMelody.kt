package org.guitarcompanion

import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Tracks a single fundamental in the vocal stem and keeps its timing in the recording. */
internal object VocalMelody {
    private const val RATE = MelodyAnalysis.SAMPLE_RATE / 2
    private const val FRAME_MS = 10
    private const val HOP = RATE * FRAME_MS / 1000
    private const val WINDOW = 256
    private const val MIN_LAG = 9
    private const val MAX_LAG = 110
    private const val MIN_NOTE = 8

    private data class Frame(val pitch: Double, val clarity: Double, val level: Double)

    fun analyze(mix: ShortArray, stem: ShortArray, checkpoint: (Int) -> Unit): MelodyAnalysis.Result {
        require(mix.size == stem.size)
        if (stem.size < MelodyAnalysis.SAMPLE_RATE / 2) return MelodyAnalysis.Result.TooShort
        val signal = FloatArray(stem.size / 2) { i -> (stem[2 * i].toInt() + stem[2 * i + 1]) * .5f }
        val differences = DoubleArray(MAX_LAG + 1)
        val frameCount = (signal.size + HOP - 1) / HOP
        val frames = Array(frameCount) { frame ->
            if (frame % 32 == 0) checkpoint(50 + frame * 40 / frameCount)
            val center = frame * HOP + HOP / 2
            val from = (center - HOP).coerceAtLeast(0)
            val to = (center + HOP).coerceAtMost(signal.size)
            var stemEnergy = 0.0
            var mixEnergy = 0.0
            for (i in from until to) {
                stemEnergy += signal[i].toDouble() * signal[i]
                val sample = (mix[2 * i].toInt() + mix[2 * i + 1]) * .5
                mixEnergy += sample * sample
            }
            val level = sqrt(stemEnergy / (to - from))
            if (level < 65 || stemEnergy < mixEnergy * .12) null
            else pitchAt(signal, center, differences, level)
        }
        checkpoint(91)
        val tuned = frames.mapNotNull { frame ->
            frame?.takeIf { it.clarity >= .90 }?.let { it.pitch - it.pitch.roundToInt() }
        }.sorted()
        val median = tuned.getOrNull(tuned.size / 2) ?: 0.0
        val tuning = if (tuned.size >= 20 && tuned.count { abs(it - median) < .15 } >= tuned.size * .6)
            median else 0.0
        val pitches = IntArray(frames.size) { i -> frames[i]?.let { (it.pitch - tuning).roundToInt() } ?: 0 }
        smooth(pitches)
        val notes = segment(pitches, frames, mix.size * 1000 / MelodyAnalysis.SAMPLE_RATE)
        checkpoint(96)
        if (notes.size < 2 || notes.sumOf { it.lengthMs } < 280) return MelodyAnalysis.Result.Unclear
        return MelodyAnalysis.Result.Lead(notes, notes.last().let { it.startMs + it.lengthMs })
    }

    private fun pitchAt(signal: FloatArray, center: Int, differences: DoubleArray, level: Double): Frame? {
        val start = (center - (WINDOW + MAX_LAG) / 2).coerceIn(0, signal.size - WINDOW - MAX_LAG)
        var total = 0.0
        for (lag in 1..MAX_LAG) {
            var difference = 0.0
            for (i in start until start + WINDOW) {
                val delta = signal[i] - signal[i + lag]
                difference += delta * delta
            }
            total += difference
            differences[lag] = if (total > 0) difference * lag / total else 1.0
        }
        var lag = (MIN_LAG until MAX_LAG).firstOrNull { differences[it] < .26 } ?: return null
        while (lag < MAX_LAG - 1 && differences[lag + 1] < differences[lag]) lag++
        val bottom = differences[lag]
        val left = differences[lag - 1]
        val right = differences[lag + 1]
        val curvature = left + right - 2 * bottom
        val period = lag + if (curvature > 0) (left - right) / (2 * curvature) else 0.0
        return Frame(69 + 12 * log2(RATE / period / 440), 1 - bottom, level)
    }

    private fun smooth(pitches: IntArray) {
        var start = 0
        while (start < pitches.size) {
            val pitch = pitches[start]
            var end = start + 1
            while (end < pitches.size && pitches[end] == pitch) end++
            val left = pitches.getOrNull(start - 1) ?: 0
            val right = pitches.getOrNull(end) ?: 0
            // Bridge brief tracking dropouts, vibrato and isolated octave slips in a held note.
            val length = end - start
            val distance = abs(pitch - left)
            if (left != 0 && left == right && ((pitch == 0 && length <= 2) ||
                    (distance in 1..2 && length < MIN_NOTE) || (distance == 12 && length <= 5))) {
                pitches.fill(left, start, end)
            }
            start = end
        }
    }

    private fun segment(pitches: IntArray, frames: Array<Frame?>, limit: Int): List<Note> {
        val notes = mutableListOf<Note>()
        fun add(pitch: Int, from: Int, to: Int) {
            if (to - from < MIN_NOTE) return
            val measured = (from until to).mapNotNull { frames[it] }
            val clarity = measured.map { it.clarity }.average()
            val start = from * FRAME_MS
            notes += Note(pitch, start, minOf(limit, to * FRAME_MS) - start,
                uncertain = clarity < .84 || measured.size < (to - from) * .8)
        }

        var start = 0
        while (start < pitches.size) {
            val pitch = pitches[start]
            var end = start + 1
            while (end < pitches.size && pitches[end] == pitch) end++
            if (pitch != 0) {
                var onset = start
                for (i in start + MIN_NOTE until end - MIN_NOTE + 1) {
                    if (i - onset < MIN_NOTE) continue
                    fun level(at: Int) = frames[at]?.level ?: 0.0
                    val valley = maxOf(level(i - 1), level(i))
                    val before = (i - 6..i - 3).maxOf(::level)
                    val after = (i + 2..i + 5).maxOf(::level)
                    if (valley < .34 * minOf(before, after) && level(i) <= level(i - 1) &&
                        level(i) <= level(i + 1)) {
                        add(pitch, onset, i)
                        onset = i
                    }
                }
                add(pitch, onset, end)
            }
            start = end
        }
        return notes
    }
}
