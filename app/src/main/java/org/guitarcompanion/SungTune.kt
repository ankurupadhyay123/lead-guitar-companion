package org.guitarcompanion

import ai.onnxruntime.OrtSession
import kotlin.math.abs

internal class SungTune(private val separator: VocalSeparator, private val tracker: SwiftVocalTracker) {
    fun analyze(samples: ShortArray, checkpoint: (Int) -> Unit = {},
                runOptions: OrtSession.RunOptions? = null): MelodyAnalysis.Result {
        if (samples.size < MelodyAnalysis.SAMPLE_RATE / 2) return MelodyAnalysis.Result.TooShort
        if (samples.none { abs(it.toInt()) >= 400 }) return MelodyAnalysis.Result.NoAudio
        return transcribe(separate(samples, checkpoint, runOptions), checkpoint, runOptions)
    }

    internal fun separate(samples: ShortArray, checkpoint: (Int) -> Unit = {},
                          runOptions: OrtSession.RunOptions? = null): ShortArray {
        val window = VocalSeparator.WINDOW_SECONDS * MelodyAnalysis.SAMPLE_RATE
        if (samples.size <= window) return separator.separate(samples, checkpoint, runOptions)
        val overlap = 2 * MelodyAnalysis.SAMPLE_RATE
        val stride = window - overlap
        val count = 1 + (samples.size - window + stride - 1) / stride
        val merged = ShortArray(samples.size)
        for (index in 0 until count) {
            val start = index * stride
            val end = minOf(start + window, samples.size)
            val stem = separator.separate(samples.copyOfRange(start, end), {
                checkpoint((index * 50 + it) / count)
            }, runOptions)
            val fade = if (index == 0) 0 else overlap
            for (offset in 0 until fade) {
                val position = start + offset
                val mix = offset.toDouble() / (overlap - 1)
                merged[position] = (merged[position] * (1 - mix) + stem[offset] * mix).toInt().toShort()
            }
            stem.copyInto(merged, start + fade, fade)
        }
        checkpoint(50)
        return merged
    }

    internal fun transcribe(stem: ShortArray, checkpoint: (Int) -> Unit = {},
                            runOptions: OrtSession.RunOptions? = null): MelodyAnalysis.Result =
        tracker.analyze(stem, checkpoint, runOptions)
}
