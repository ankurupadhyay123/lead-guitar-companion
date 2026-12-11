package org.guitarcompanion

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/** Measures changes in the fundamental and harmonics of a candidate note in the original WAV. */
internal class AcousticAttacks(
    samples: ShortArray,
    private val frameCount: Int,
    private val pitches: IntRange,
    frameMs: Double,
) {
    private val count = pitches.last - pitches.first + 1
    private val energy = DoubleArray(frameCount * count)
    private val growth = DoubleArray(energy.size)

    init {
        val spectrum = Spectrum(samples, frameMs)
        val bands = pitches.map { pitch ->
            val frequency = 440 * 2.0.pow((pitch - 69) / 12.0)
            HARMONIC_WEIGHTS.indices.map { harmonic ->
                val center = (frequency * (harmonic + 1) * FFT_SIZE / MelodyAnalysis.SAMPLE_RATE).roundToInt()
                val radius = (center * 0.025).roundToInt().coerceAtLeast(3)
                (center - radius).coerceAtLeast(0)..(center + radius).coerceAtMost(FFT_SIZE / 2)
            }
        }
        var strongest = 0.0
        for (frame in 0 until frameCount) {
            val magnitudes = spectrum.at(frame)
            for (index in bands.indices) {
                var sum = 0.0
                for ((harmonic, band) in bands[index].withIndex()) {
                    var peak = 0.0
                    for (bin in band) peak = maxOf(peak, magnitudes[bin])
                    sum += peak * HARMONIC_WEIGHTS[harmonic]
                }
                energy[frame * count + index] = sum
                strongest = maxOf(strongest, sum)
            }
        }

        // Ignore changes near the recording's noise floor.
        val floor = (strongest * 0.012).coerceAtLeast(1.0)
        for (frame in 0 until frameCount) {
            for (pitch in pitches) {
                val before = average(pitch, frame - 5, frame - 1)
                val after = average(pitch, frame + 1, frame + 5)
                growth[offset(pitch, frame)] = ln((after + floor) / (before + floor))
            }
        }
    }

    fun reattack(pitch: Int, frame: Int): Double =
        (frame - 2..frame + 2).maxOf { growth[offset(pitch, it)] }

    fun alignedStart(pitch: Int, eventStart: Int, selectedStart: Int, end: Int): Double {
        val first = (eventStart - 2).coerceAtLeast(0)
        val last = minOf(end - 1, eventStart + 7)
        val nominal = selectedStart + 2.0
        fun rise(at: Int) = energy[offset(pitch, at + 2)] - energy[offset(pitch, at - 2)]
        val anchor = (first..last).maxBy { rise(it) }
        val peak = (eventStart until minOf(end, eventStart + 10)).maxOf { energy[offset(pitch, it)] }
        val estimate = if (peak > 0 && rise(anchor) >= peak * 0.12) {
            val measured = anchor.coerceIn(eventStart - 1, eventStart + 6)
            (eventStart + 2) * 0.28 + measured * 0.72
        } else nominal
        return estimate.coerceIn((selectedStart - 2).coerceAtLeast(0).toDouble(), end - 3.0)
    }

    private fun average(pitch: Int, from: Int, to: Int): Double {
        val start = from.coerceAtLeast(0)
        val end = to.coerceAtMost(frameCount)
        var total = 0.0
        for (frame in start until end) total += energy[offset(pitch, frame)]
        return total / (end - start).coerceAtLeast(1)
    }

    private fun offset(pitch: Int, frame: Int) =
        frame.coerceIn(0, frameCount - 1) * count + pitch - pitches.first

    private class Spectrum(private val samples: ShortArray, frameMs: Double) {
        private val sampleStep = frameMs * MelodyAnalysis.SAMPLE_RATE / 1000
        private val window = DoubleArray(WINDOW_SIZE) { 0.5 - 0.5 * cos(2 * PI * it / (WINDOW_SIZE - 1)) }
        private val bitReversed = IntArray(WINDOW_SIZE) { Integer.reverse(it) ushr FFT_REVERSE_SHIFT }
        private val real = DoubleArray(FFT_SIZE)
        private val imaginary = DoubleArray(FFT_SIZE)
        private val cosines = DoubleArray(FFT_SIZE / 2) { cos(-2 * PI * it / FFT_SIZE) }
        private val sines = DoubleArray(FFT_SIZE / 2) { sin(-2 * PI * it / FFT_SIZE) }
        private val magnitudes = DoubleArray(FFT_SIZE / 2 + 1)

        fun at(frame: Int): DoubleArray {
            real.fill(0.0)
            imaginary.fill(0.0)
            val center = (frame * sampleStep).roundToInt()
            val start = center - WINDOW_SIZE / 2
            for (index in window.indices) {
                val sample = start + index
                if (sample in samples.indices) real[bitReversed[index]] = samples[sample] * window[index]
            }
            var size = 2
            while (size <= FFT_SIZE) {
                val half = size / 2
                val phaseStep = FFT_SIZE / size
                for (base in real.indices step size) {
                    for (index in 0 until half) {
                        val left = base + index
                        val right = left + half
                        val phase = index * phaseStep
                        val r = real[right] * cosines[phase] - imaginary[right] * sines[phase]
                        val i = real[right] * sines[phase] + imaginary[right] * cosines[phase]
                        real[right] = real[left] - r
                        imaginary[right] = imaginary[left] - i
                        real[left] += r
                        imaginary[left] += i
                    }
                }
                size *= 2
            }
            for (bin in magnitudes.indices) magnitudes[bin] = hypot(real[bin], imaginary[bin])
            return magnitudes
        }
    }

    private companion object {
        const val WINDOW_SIZE = 768
        const val FFT_SIZE = 4096
        const val FFT_REVERSE_SHIFT = 20
        val HARMONIC_WEIGHTS = DoubleArray(4) { 1.0 / (it + 1).toDouble().pow(0.65) }
    }
}
