package org.guitarcompanion

import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

object MelodyAnalysis {
    const val SAMPLE_RATE = 16000
    const val MAX_SECONDS = 60
    private const val HOP = 320
    private const val MAX_LAG = 245
    private const val MIN_LAG = 12
    private const val COMPARISON_LENGTH = 480
    private const val WINDOW = COMPARISON_LENGTH + MAX_LAG
    private const val MS_PER_FRAME = HOP * 1000 / SAMPLE_RATE

    sealed interface Result {
        data object TooShort : Result
        data object NoAudio : Result
        data object Unclear : Result
        data class Lead(val notes: List<Note>, val durationMs: Int) : Result
    }

    private data class PitchFrame(val pitch: Int, val certainty: Double)

    fun analyze(samples: ShortArray, sampleCount: Int, keepSourceTiming: Boolean = false,
                checkCanceled: () -> Unit = {}): Result {
        if (sampleCount < SAMPLE_RATE / 2) return Result.TooShort
        val differences = DoubleArray(MAX_LAG + 1)
        var audibleFrames = 0
        val frames = (0..sampleCount - WINDOW step HOP).map { offset ->
            if (offset % (HOP * 32) == 0) checkCanceled()
            if (audible(samples, offset)) {
                audibleFrames++
                estimate(samples, offset, differences)
            } else null
        }
        if (audibleFrames * MS_PER_FRAME < 100) return Result.NoAudio
        val notes = mutableListOf<Note>()
        var index = 0
        while (index < frames.size) {
            val first = frames[index]
            if (first == null) {
                index++
                continue
            }
            val start = index
            var certainty = 0.0
            while (index < frames.size && frames[index]?.pitch == first.pitch) {
                certainty += frames[index]!!.certainty
                index++
            }
            val length = index - start
            if (length >= 5) {
                notes.add(Note(first.pitch, start * MS_PER_FRAME, length * MS_PER_FRAME, certainty / length < 0.86))
            }
        }
        val confidentMs = notes.filterNot { it.uncertain }.sumOf { it.lengthMs }
        val audibleMs = audibleFrames * MS_PER_FRAME
        if (notes.size < 2 || confidentMs < 300 || confidentMs < audibleMs * 0.5) return Result.Unclear

        val startMs = if (keepSourceTiming) 0 else notes.first().startMs
        val endMs = notes.last().let { it.startMs + it.lengthMs }
        return Result.Lead(notes.map { it.copy(startMs = it.startMs - startMs) }, endMs - startMs)
    }

    private fun audible(samples: ShortArray, offset: Int): Boolean {
        var power = 0.0
        for (index in offset until offset + COMPARISON_LENGTH) {
            val value = samples[index].toDouble()
            power += value * value
        }
        return sqrt(power / COMPARISON_LENGTH) >= 200
    }

    private fun estimate(samples: ShortArray, offset: Int, differences: DoubleArray): PitchFrame? {
        var accumulated = 0.0
        for (lag in 1..MAX_LAG) {
            var difference = 0.0
            for (index in offset until offset + COMPARISON_LENGTH) {
                val delta = (samples[index].toInt() - samples[index + lag].toInt()).toDouble()
                difference += delta * delta
            }
            accumulated += difference
            differences[lag] = if (accumulated == 0.0) 1.0 else difference * lag / accumulated
        }

        val threshold = 0.23
        val first = (MIN_LAG until MAX_LAG).firstOrNull { differences[it] < threshold } ?: return null
        var lag = first
        while (lag < MAX_LAG && differences[lag + 1] < differences[lag]) lag++
        val period = if (lag < MAX_LAG) {
            val left = differences[lag - 1]
            val center = differences[lag]
            val right = differences[lag + 1]
            val divisor = 2 * (left + right - 2 * center)
            if (divisor > 0) lag + (left - right) / divisor else lag.toDouble()
        } else lag.toDouble()
        val pitch = (69 + 12 * ln(SAMPLE_RATE / period / 440) / ln(2.0)).roundToInt()
        return PitchFrame(pitch, 1 - differences[lag])
    }
}
