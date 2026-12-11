package org.guitarcompanion

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** UMX vocals with zero Wiener iterations. The mono recording supplies both model channels. */
internal class VocalSeparator(private val model: ByteArray) {
    fun separate(samples: ShortArray, checkpoint: (Int) -> Unit = {},
                 runOptions: OrtSession.RunOptions? = null): ShortArray {
        require(samples.size in INPUT_RATE / 2..INPUT_RATE * WINDOW_SECONDS)
        checkpoint(0)
        val signal = resample(FloatArray(samples.size) { samples[it] / 32768f }, INPUT_RATE, MODEL_RATE,
            ((samples.size.toLong() * MODEL_RATE + INPUT_RATE - 1) / INPUT_RATE).toInt()) { checkpoint(0) }
        val frames = signal.size / HOP + 1
        val channelSize = BINS * frames
        val input = ByteBuffer.allocateDirect(2 * channelSize * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        val fft = Fourier()
        val window = DoubleArray(FFT_SIZE) { .5 - .5 * cos(2 * PI * it / FFT_SIZE) }

        fun spectrum(frame: Int) {
            val start = frame * HOP - FFT_SIZE / 2
            fft.load { index ->
                val position = start + index
                val reflected = when {
                    position < 0 -> -position
                    position >= signal.size -> 2 * signal.lastIndex - position
                    else -> position
                }
                signal[reflected] * window[index]
            }
            fft.transform()
        }

        for (frame in 0 until frames) {
            if (frame % 32 == 0) checkpoint(0)
            spectrum(frame)
            for (bin in 0 until BINS) {
                val magnitude = hypot(fft.real[bin], fft.imaginary[bin]).toFloat()
                val offset = bin * frames + frame
                input.put(offset, magnitude)
                input.put(channelSize + offset, magnitude)
            }
        }

        checkpoint(25)
        val environment = OrtEnvironment.getEnvironment()
        val separated = FloatArray(signal.size)
        val normalization = FloatArray(signal.size)
        OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(2)
            options.setInterOpNumThreads(1)
            environment.createSession(model, options).use { session ->
                OnnxTensor.createTensor(environment, input, longArrayOf(1, 2, BINS.toLong(), frames.toLong())).use { tensor ->
                    val inputs = mapOf("mixture" to tensor)
                    val prediction = if (runOptions == null) session.run(inputs) else session.run(inputs, runOptions)
                    prediction.use { result ->
                        checkpoint(50)
                        val magnitudes = (result[0] as OnnxTensor).floatBuffer
                        for (frame in 0 until frames) {
                            if (frame % 32 == 0) checkpoint(50)
                            spectrum(frame)
                            for (bin in 0 until BINS) {
                                val offset = bin * frames + frame
                                val magnitude = (magnitudes[offset] + magnitudes[channelSize + offset]) * .5
                                val mixture = input[offset]
                                val gain = if (mixture > 0f) magnitude / mixture else 0.0
                                val real = fft.real[bin] * gain
                                val imaginary = fft.imaginary[bin] * gain
                                fft.real[bin] = real
                                fft.imaginary[bin] = imaginary
                                if (bin in 1 until FFT_SIZE / 2) {
                                    fft.real[FFT_SIZE - bin] = real
                                    fft.imaginary[FFT_SIZE - bin] = -imaginary
                                }
                            }
                            fft.inverse()
                            val start = frame * HOP - FFT_SIZE / 2
                            for (index in maxOf(0, -start) until minOf(FFT_SIZE, signal.size - start)) {
                                separated[start + index] += (fft.real[index] * window[index] / FFT_SIZE).toFloat()
                                normalization[start + index] += (window[index] * window[index]).toFloat()
                            }
                        }
                    }
                }
            }
        }
        for (index in separated.indices) separated[index] /= normalization[index]
        val stem = resample(separated, MODEL_RATE, INPUT_RATE, samples.size) { checkpoint(50) }
        val peak = stem.maxOf { abs(it) }
        val scale = 32768f / maxOf(1f, peak / .98f)
        return ShortArray(stem.size) { (stem[it] * scale).roundToInt().coerceIn(-32768, 32767).toShort() }
    }

    // Band-limited rational resampling using the same Kaiser window as the desktop reference.
    private fun resample(source: FloatArray, from: Int, to: Int, count: Int,
                         checkCanceled: () -> Unit): FloatArray {
        val divisor = 100
        val phases = to / divisor
        val advance = from / divisor
        val cutoff = minOf(1.0, to.toDouble() / from)
        val radius = kotlin.math.ceil(10 / cutoff).toInt()
        val windowScale = bessel(5.0)
        val coefficients = Array(phases) { phase ->
            DoubleArray(2 * radius + 1) { index ->
                val distance = (index - radius - phase.toDouble() / phases) * cutoff
                when {
                    abs(distance) > 10 -> 0.0
                    distance == 0.0 -> cutoff
                    else -> cutoff * sin(PI * distance) / (PI * distance) *
                        bessel(5 * sqrt(1 - distance * distance / 100)) / windowScale
                }
            }
        }
        return FloatArray(count) { output ->
            if (output % 8192 == 0) checkCanceled()
            val position = output * advance
            val center = position / phases
            val weights = coefficients[position % phases]
            var sum = 0.0
            for (offset in maxOf(0, radius - center) until minOf(weights.size, source.size + radius - center)) {
                sum += source[center + offset - radius] * weights[offset]
            }
            sum.toFloat()
        }
    }

    private fun bessel(value: Double): Double {
        var term = 1.0
        var sum = term
        for (order in 1..16) {
            term *= value * value / (4 * order * order)
            sum += term
        }
        return sum
    }

    private class Fourier {
        val real = DoubleArray(FFT_SIZE)
        val imaginary = DoubleArray(FFT_SIZE)
        private val reverse = IntArray(FFT_SIZE) { Integer.reverse(it) ushr 20 }
        private val cosines = DoubleArray(FFT_SIZE / 2) { cos(-2 * PI * it / FFT_SIZE) }
        private val sines = DoubleArray(FFT_SIZE / 2) { sin(-2 * PI * it / FFT_SIZE) }

        fun load(sample: (Int) -> Double) {
            for (index in real.indices) real[reverse[index]] = sample(index)
            imaginary.fill(0.0)
        }

        fun inverse() {
            for (index in real.indices) {
                val other = reverse[index]
                if (index < other) {
                    val savedReal = real[index]
                    val savedImaginary = imaginary[index]
                    real[index] = real[other]
                    imaginary[index] = -imaginary[other]
                    real[other] = savedReal
                    imaginary[other] = -savedImaginary
                } else if (index == other) imaginary[index] = -imaginary[index]
            }
            transform()
        }

        fun transform() {
            var size = 2
            while (size <= FFT_SIZE) {
                val half = size / 2
                val phaseStep = FFT_SIZE / size
                for (start in 0 until FFT_SIZE step size) {
                    for (offset in 0 until half) {
                        val phase = offset * phaseStep
                        val left = start + offset
                        val right = left + half
                        val re = real[right] * cosines[phase] - imaginary[right] * sines[phase]
                        val im = real[right] * sines[phase] + imaginary[right] * cosines[phase]
                        real[right] = real[left] - re
                        imaginary[right] = imaginary[left] - im
                        real[left] += re
                        imaginary[left] += im
                    }
                }
                size *= 2
            }
        }
    }

    companion object {
        const val WINDOW_SECONDS = 30
        private const val INPUT_RATE = MelodyAnalysis.SAMPLE_RATE
        private const val MODEL_RATE = 44100
        private const val FFT_SIZE = 4096
        private const val HOP = 1024
        private const val BINS = FFT_SIZE / 2 + 1
    }
}
