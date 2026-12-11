package org.guitarcompanion

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Continuous microphone stream for listening practice. Audio is only analyzed while [armed], so the app
 * never judges its own notes or speech. Always records from the phone's built-in microphone: a Bluetooth
 * headset microphone would switch the headphones to low-quality call audio.
 */
internal class LiveMicrophone(
    private val context: Context,
    private val tracker: F0Tracker,
    private val onPluck: (Pluck, GuitarShape.Hearing) -> Unit,
    private val onFailure: () -> Unit,
) {
    @Volatile private var running = false
    @Volatile private var armedFlag = false
    @Volatile private var resetRequested = false
    private var thread: Thread? = null

    /** True when one note is expected, so it must ring alone; false while a phrase is played. */
    @Volatile var single = true

    var armed: Boolean
        get() = armedFlag
        set(value) {
            if (value && !armedFlag) resetRequested = true
            armedFlag = value
        }

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "listening-practice").apply { start() }
    }

    fun stop() {
        running = false
        armedFlag = false
        thread?.interrupt()
        thread = null
    }

    private fun loop() {
        val rate = MelodyAnalysis.SAMPLE_RATE
        val format = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val recorder = try {
            val audio = context.getSystemService(AudioManager::class.java)
            val unprocessed = audio.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
            val source = if (unprocessed) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.VOICE_RECOGNITION
            val size = maxOf(AudioRecord.getMinBufferSize(rate, format, encoding), rate / 4)
            AudioRecord(source, rate, format, encoding, size).also { record ->
                audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                    ?.let(record::setPreferredDevice)
                check(record.state == AudioRecord.STATE_INITIALIZED)
            }
        } catch (_: Exception) {
            running = false
            onFailure()
            return
        }
        val detector = PluckDetector()
        val block = ShortArray(512)
        try {
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            while (running) {
                val read = recorder.read(block, 0, block.size)
                if (read <= 0) {
                    if (read < 0) error("Microphone read failed: $read")
                    continue
                }
                if (!armedFlag) continue
                if (resetRequested) {
                    resetRequested = false
                    detector.reset()
                }
                detector.phrase = !single
                for (pluck in detector.push(block, read)) {
                    if (!armedFlag) break
                    val hearing = runCatching { GuitarShape.hear(pluck, tracker, single) }
                        .getOrElse { GuitarShape.Hearing(null, "error ${it.message}") }
                    Log.d("GuitarListening", "${hearing.rejected ?: if (hearing.interrupted) "interrupted string" else "string"} heard=${hearing.heard} peak=${pluck.peakDb.toInt()} dB")
                    if (armedFlag) onPluck(pluck, hearing)
                }
            }
        } catch (_: Exception) {
            if (running) onFailure()
        } finally {
            running = false
            runCatching { if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop() }
            recorder.release()
        }
    }
}

/** Short feedback sounds: a rising two-note chime for correct, a soft low tone for a mistake. */
internal class FeedbackChime {
    private val rate = 24000
    private val good = tones(listOf(880.0 to 90, 1318.5 to 140), .32)
    private val bad = tones(listOf(196.0 to 200), .28)
    private var track: AudioTrack? = null

    /** Plays the sound and returns its length in milliseconds. */
    fun play(correct: Boolean): Int {
        val pcm = if (correct) good else bad
        release()
        val created = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm.size * 2)
            .build()
        track = created
        created.write(pcm, 0, pcm.size)
        created.play()
        return pcm.size * 1000 / rate
    }

    fun release() {
        track?.let { runCatching { it.stop() }; it.release() }
        track = null
    }

    private fun tones(parts: List<Pair<Double, Int>>, gain: Double): ShortArray {
        val out = mutableListOf<Short>()
        for ((frequency, ms) in parts) {
            val count = rate * ms / 1000
            for (i in 0 until count) {
                val t = i.toDouble() / rate
                val envelope = minOf(1.0, i / (rate * .005)) * exp(-t * 9)
                out += (sin(2 * PI * frequency * t) * envelope * gain * 32767).toInt().toShort()
            }
        }
        return out.toShortArray()
    }
}
