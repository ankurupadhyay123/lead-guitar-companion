package org.guitarcompanion

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.roundToInt

/**
 * SwiftF0 0.3.0 inference and note segmentation, adapted from the upstream MIT implementation.
 * See assets/licenses/swift-f0-MIT.txt.
 */
internal class SwiftVocalTracker(private val model: ByteArray) {
    internal data class Frame(val hz: Double, val confidence: Double, val levelDb: Double)

    fun analyze(stem: ShortArray, checkpoint: (Int) -> Unit, runOptions: OrtSession.RunOptions?): MelodyAnalysis.Result {
        val frames = track(stem, checkpoint, runOptions)
        val notes = segment(frames, checkpoint)
        if (notes.size < 2 || notes.sumOf { it.lengthMs } < 280) return MelodyAnalysis.Result.Unclear
        return MelodyAnalysis.Result.Lead(notes, notes.last().let { it.startMs + it.lengthMs })
    }

    internal fun track(stem: ShortArray, checkpoint: (Int) -> Unit = {},
                       runOptions: OrtSession.RunOptions? = null): List<Frame> {
        val frames = ArrayList<Frame>(stem.size / HOP)
        val environment = OrtEnvironment.getEnvironment()
        val count = stem.size / HOP
        OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(2)
            environment.createSession(model, options).use { session ->
                OnnxTensor.createTensor(environment, FloatBuffer.wrap(floatArrayOf(70f)), longArrayOf()).use { min ->
                    OnnxTensor.createTensor(environment, FloatBuffer.wrap(floatArrayOf(1050f)), longArrayOf()).use { max ->
                        for (start in 0 until count step WINDOW) {
                            checkpoint(50 + start * 36 / count)
                            val end = minOf(start + WINDOW, count)
                            val left = maxOf(0, start - 11)
                            val right = if (end < count) minOf(stem.size, (end + 10) * HOP) else stem.size
                            val audio = FloatArray(right - left * HOP) { stem[left * HOP + it] / 32768f }
                            OnnxTensor.createTensor(environment, FloatBuffer.wrap(audio), longArrayOf(1, audio.size.toLong())).use { tensor ->
                                val inputs = mapOf("audio" to tensor, "fmin" to min, "fmax" to max)
                                val output = if (runOptions == null) session.run(inputs) else session.run(inputs, runOptions)
                                output.use {
                                    val pitch = (it.get("pitch").orElseThrow() as OnnxTensor).doubleBuffer
                                    val confidence = (it.get("confidence").orElseThrow() as OnnxTensor).floatBuffer
                                    for (frame in start until end) {
                                        val offset = frame - left
                                        val from = offset * HOP
                                        var peak = 0f
                                        var power = 0.0
                                        for (i in from until from + HOP) {
                                            peak = maxOf(peak, abs(audio[i]))
                                            power += audio[i].toDouble() * audio[i]
                                        }
                                        for (i in maxOf(0, from - HOP) until from) power += audio[i].toDouble() * audio[i]
                                        val db = 10 * log10(maxOf(power / (2 * HOP), 1e-14))
                                        frames += Frame(pitch[offset], if (peak < .001f) 0.0 else confidence[offset].toDouble(), db)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return frames
    }

    internal fun segment(frames: List<Frame>, checkpoint: (Int) -> Unit = {}): List<Note> {
        if (frames.isEmpty()) return emptyList()
        val pitch = frames.map { if (it.hz > 0 && it.hz.isFinite()) 69 + 12 * log2(it.hz / 440) else 0.0 }
        val targets = pitch.filter { it != 0.0 }.map { (it * 100).roundToInt() / 100.0 }.distinct().sorted()
        if (targets.isEmpty()) return emptyList()
        val costs = DoubleArray(targets.size) { Double.POSITIVE_INFINITY }
        val starts = IntArray(targets.size)
        val back = IntArray(frames.size + 1)
        val chosen = IntArray(back.size) { -1 }
        val penalty = 100.0 / FRAME_MS
        var best = 0.0
        for (i in frames.indices) {
            if (i % 64 == 0) checkpoint(86 + i * 9 / frames.size)
            val weight = if (pitch[i] == 0.0) 0.0 else frames[i].confidence
            val probability = weight.coerceIn(.01, .99)
            val left = (maxOf(0, i - 4)..i).maxOf { frames[it].levelDb }
            val right = (i..minOf(frames.lastIndex, i + 4)).maxOf { frames[it].levelDb }
            val voicing = -ln(probability / (1 - probability)) +
                maxOf(0.0, minOf(left, right) - frames[i].levelDb - 10 * log10(2.0))
            val newNote = best + penalty
            var winner = 0
            for (target in targets.indices) {
                if (newNote < costs[target]) {
                    costs[target] = newNote
                    starts[target] = i
                }
                costs[target] += weight * abs(targets[target] - pitch[i]).coerceAtMost(2.0) + voicing
                if (costs[target] < costs[winner]) winner = target
            }
            back[i + 1] = i
            if (costs[winner] < best) {
                best = costs[winner]
                back[i + 1] = starts[winner]
                chosen[i + 1] = winner
            }
        }
        val notes = mutableListOf<Note>()
        var end = frames.size
        while (end > 0) {
            val start = back[end]
            if (chosen[end] >= 0) {
                val confidence = (start until end).sumOf { frames[it].confidence } / (end - start)
                notes += Note(targets[chosen[end]].roundToInt(), start * FRAME_MS, (end - start) * FRAME_MS,
                    uncertain = confidence < .65)
            }
            end = start
        }
        checkpoint(96)
        return notes.asReversed()
    }

    companion object {
        const val FRAME_MS = 16
        private const val HOP = 256
        private const val WINDOW = 1875
    }
}
