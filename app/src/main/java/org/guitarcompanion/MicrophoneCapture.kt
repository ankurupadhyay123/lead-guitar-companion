package org.guitarcompanion

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder

internal fun captureMicrophone(sampleCount: Int, stopped: () -> Boolean): ShortArray {
    val rate = MelodyAnalysis.SAMPLE_RATE
    val format = AudioFormat.CHANNEL_IN_MONO
    val encoding = AudioFormat.ENCODING_PCM_16BIT
    val size = AudioRecord.getMinBufferSize(rate, format, encoding)
    check(size > 0)
    val recorder = AudioRecord(MediaRecorder.AudioSource.MIC, rate, format, encoding, size)
    val pcm = ShortArray(sampleCount)
    var count = 0
    try {
        recorder.startRecording()
        check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        while (!stopped() && count < pcm.size) {
            val read = recorder.read(pcm, count, minOf(512, pcm.size - count))
            check(read > 0)
            count += read
        }
    } finally {
        try { if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop() }
        finally { recorder.release() }
    }
    return pcm.copyOf(count)
}
