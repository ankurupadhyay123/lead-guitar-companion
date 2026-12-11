package org.guitarcompanion

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.Closeable
import java.nio.FloatBuffer
import kotlin.math.abs

/**
 * Keeps one SwiftF0 session open for short guitar plucks, so each pluck costs one small inference.
 * Uses the same bundled model as Find the sung tune, with a guitar range of 70 to 1,400 Hz.
 */
internal class SwiftGuitarPitch(model: ByteArray) : F0Tracker, Closeable {
    private val environment = OrtEnvironment.getEnvironment()
    private val options = OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) }
    private val session = environment.createSession(model, options)
    private val min = OnnxTensor.createTensor(environment, FloatBuffer.wrap(floatArrayOf(70f)), longArrayOf())
    private val max = OnnxTensor.createTensor(environment, FloatBuffer.wrap(floatArrayOf(1400f)), longArrayOf())

    @Synchronized
    override fun frames(samples: ShortArray): List<F0Frame> {
        if (samples.size < 1024) return emptyList()
        val audio = FloatArray(samples.size) { samples[it] / 32768f }
        OnnxTensor.createTensor(environment, FloatBuffer.wrap(audio), longArrayOf(1, audio.size.toLong())).use { tensor ->
            session.run(mapOf("audio" to tensor, "fmin" to min, "fmax" to max)).use { output ->
                val pitch = (output.get("pitch").orElseThrow() as OnnxTensor).doubleBuffer
                val confidence = (output.get("confidence").orElseThrow() as OnnxTensor).floatBuffer
                val count = minOf(pitch.remaining(), confidence.remaining(), samples.size / PluckDetector.HOP)
                return List(count) { frame ->
                    var peak = 0f
                    val from = frame * PluckDetector.HOP
                    for (i in from until minOf(from + PluckDetector.HOP, audio.size)) peak = maxOf(peak, abs(audio[i]))
                    F0Frame(pitch[frame], if (peak < .001f) 0.0 else confidence[frame].toDouble())
                }
            }
        }
    }

    override fun close() {
        min.close()
        max.close()
        session.close()
        options.close()
    }
}
