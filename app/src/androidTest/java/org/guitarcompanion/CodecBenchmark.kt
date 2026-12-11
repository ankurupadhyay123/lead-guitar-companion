package org.guitarcompanion

import android.app.Activity
import android.app.Instrumentation
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Runs with adb shell am instrument. Files live in the target debug app's private directory. */
class CodecBenchmark : Instrumentation() {
    private lateinit var arguments: Bundle

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        this.arguments = arguments
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            val directory = File(targetContext.filesDir, "codec-benchmark")
            val start = arguments.getString("startMs")?.toLong() ?: 250
            val end = arguments.getString("endMs")?.toLong() ?: 2250
            require(start >= 0 && end > start && end - start in 500..MelodyAnalysis.MAX_SECONDS * 1000L)
            val sung = arguments.getString("sung") == "true"
            val engine = if (sung) null else GuitarTranscription(
                targetContext.assets.open("basic-pitch/nmp.onnx").use { it.readBytes() })
            val vocalEngine = if (sung) SungTune(
                VocalSeparator(targetContext.assets.open("open-unmix/vocals.onnx").use { it.readBytes() }),
                SwiftVocalTracker(targetContext.assets.open("swift-f0/model.onnx").use { it.readBytes() }),
            ) else null
            val exactWav = arguments.getString("exactWav") == "true"
            val wavOnly = exactWav || arguments.getString("wavOnly") == "true"
            val names = if (wavOnly) listOf("reference.wav") else listOf("reference.wav", "reference.mp3", "reference.m4a")
            for (name in names) {
                val tick = SystemClock.elapsedRealtime()
                val source = File(directory, name)
                val samples = if (exactWav) source.inputStream().use(WaveAudio::readExcerpt)
                    else decode(source, start, end)
                val duration = SystemClock.elapsedRealtime() - tick
                if (!exactWav) check(samples.size.toLong() == (end - start) * 16)
                val peak = AtomicInteger()
                val monitor = Thread {
                    try {
                        while (!Thread.currentThread().isInterrupted) {
                            val memory = Debug.MemoryInfo()
                            Debug.getMemoryInfo(memory)
                            peak.updateAndGet { maxOf(it, memory.totalPss) }
                            Thread.sleep(50)
                        }
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
                val analysisStart = SystemClock.elapsedRealtime()
                monitor.start()
                val notes = try {
                    vocalEngine?.analyze(samples) ?: checkNotNull(engine).analyze(
                        samples, fullSong = arguments.getString("mixed") == "true", keepSourceTiming = true)
                } finally {
                    monitor.interrupt()
                    monitor.join()
                }
                val analysisMs = SystemClock.elapsedRealtime() - analysisStart
                File(directory, "$name.pcm.wav").outputStream().use {
                    WaveAudio.write(it, samples, samples.size, MelodyAnalysis.SAMPLE_RATE)
                }
                File(directory, "$name.notes.csv").printWriter().use { writer ->
                    writer.println("pitch,onset_ms,duration_ms")
                    if (notes is MelodyAnalysis.Result.Lead) {
                        notes.notes.forEach { writer.println("${it.pitch},${it.startMs},${it.lengthMs}") }
                    }
                }
                if (sung) result.putString("engine", "Open-Unmix + SwiftF0 0.3.0")
                result.putString(name, "${samples.size} samples, ${duration} ms decode, " +
                    "$analysisMs ms analysis, ${peak.get()} KiB peak sampled PSS")
            }
            finish(Activity.RESULT_OK, result)
        } catch (error: Exception) {
            result.putString("error", error.stackTraceToString())
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun decode(file: File, startMs: Long, endMs: Long): ShortArray {
        if (file.extension == "wav") {
            val pcm = file.inputStream().use(WaveAudio::readExcerpt)
            require(endMs <= pcm.size / 16L)
            return pcm.copyOfRange((startMs * 16).toInt(), (endMs * 16).toInt())
        }
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val track = (0 until extractor.trackCount).first { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            }
            val format = extractor.getTrackFormat(track)
            val mime = checkNotNull(format.getString(MediaFormat.KEY_MIME))
            extractor.selectTrack(track)
            val originUs = extractor.sampleTime.coerceAtLeast(0)
            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                return readRange(extractor, codec, originUs + startMs * 1000, originUs + endMs * 1000)
            } finally {
                codec.release()
            }
        } finally {
            extractor.release()
        }
    }

    private fun readRange(extractor: MediaExtractor, codec: MediaCodec, startUs: Long, endUs: Long): ShortArray {
        val bufferInfo = MediaCodec.BufferInfo()
        var channels = 0
        var rate = 0
        var source = ShortArray(0)
        var populated = 0
        var inputEnded = false
        val deadline = SystemClock.elapsedRealtime() + 15000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (!inputEnded) {
                val index = codec.dequeueInputBuffer(1000)
                if (index >= 0) {
                    val buffer = checkNotNull(codec.getInputBuffer(index)).apply { clear() }
                    val time = extractor.sampleTime
                    val size = extractor.readSampleData(buffer, 0)
                    inputEnded = size < 0
                    codec.queueInputBuffer(index, 0, size.coerceAtLeast(0), time.coerceAtLeast(0),
                        if (inputEnded) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    if (!inputEnded) extractor.advance()
                }
            }
            val index = codec.dequeueOutputBuffer(bufferInfo, 1000)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = codec.outputFormat
                channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                require(channels in 1..2 && rate > 0 &&
                    format.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT) ==
                    AudioFormat.ENCODING_PCM_16BIT)
                source = ShortArray(((endUs - startUs) * rate / 1_000_000.0).roundToInt())
            }
            if (index < 0) continue
            val eos = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            if (bufferInfo.size > 0) {
                val buffer = checkNotNull(codec.getOutputBuffer(index)).duplicate().order(ByteOrder.nativeOrder())
                buffer.position(bufferInfo.offset)
                val count = bufferInfo.size / (channels * 2)
                val first = ((bufferInfo.presentationTimeUs - startUs) * rate / 1_000_000.0).roundToLong()
                for (frame in 0 until count) {
                    var sum = 0
                    repeat(channels) { sum += buffer.short }
                    val position = first + frame
                    if (position in 0 until source.size.toLong()) {
                        source[position.toInt()] = (sum / channels).toShort()
                        populated = maxOf(populated, position.toInt() + 1)
                    }
                }
            }
            codec.releaseOutputBuffer(index, false)
            if (eos || (source.isNotEmpty() && populated >= source.size)) {
                check(source.isNotEmpty() && populated >= source.size - rate / 1000)
                return resample(source, rate, ((endUs - startUs) * 16000 / 1_000_000).toInt())
            }
        }
        error("Audio decoder did not finish")
    }

    private fun resample(input: ShortArray, rate: Int, size: Int): ShortArray {
        return ShortArray(size) { index ->
            val first = index * rate.toDouble() / 16000
            val last = (index + 1) * rate.toDouble() / 16000
            var weighted = 0.0
            for (sample in first.toInt()..last.toInt().coerceAtMost(input.lastIndex)) {
                val overlap = minOf(last, sample + 1.0) - maxOf(first, sample.toDouble())
                weighted += overlap * input[sample]
            }
            (weighted / (last - first)).roundToInt().toShort()
        }
    }
}
