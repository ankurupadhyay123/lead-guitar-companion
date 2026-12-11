package org.guitarcompanion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MicrophoneRecording : Service() {
    sealed interface State {
        data object Idle : State
        data object Recording : State
        data object Saving : State
        data class Saved(val recording: RecordingLibrary.Recording, val fullSong: Boolean) : State
        data class Failed(val message: String) : State
    }

    inner class Connection : Binder() {
        val service: MicrophoneRecording get() = this@MicrophoneRecording
    }

    private val connection = Connection()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private var stopFlag: AtomicBoolean? = null
    private var foreground = false
    private var destroyed = false
    var state: State = State.Idle
        private set
    var onStateChanged: (() -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "Microphone recording",
            NotificationManager.IMPORTANCE_LOW))
    }

    override fun onBind(intent: Intent): Binder = connection

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> if (stopFlag == null) begin(
                intent.getStringExtra(EXTRA_TITLE) ?: "Recorded melody",
                intent.getBooleanExtra(EXTRA_FULL_SONG, true),
                validLimit(intent.getIntExtra(EXTRA_LIMIT, DEFAULT_LIMIT)),
            )
            ACTION_STOP -> if (stopFlag == null) stopSelf(startId) else requestStop()
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    fun requestStop() {
        if (stopFlag?.compareAndSet(false, true) == true) saving()
    }

    fun clearResult() {
        if (state is State.Saved || state is State.Failed) state = State.Idle
    }

    private fun begin(title: String, fullSong: Boolean, limit: Int) {
        val stop = AtomicBoolean(false)
        try {
            val ongoing = notification(saving = false, limit)
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIFICATION, ongoing, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else startForeground(NOTIFICATION, ongoing)
            foreground = true
        } catch (_: RuntimeException) {
            publish(State.Failed("The microphone could not start. Open this screen and check microphone permission."))
            stopSelf()
            return
        }

        stopFlag = stop
        publish(State.Recording)
        worker.execute {
            val result = try {
                val power = getSystemService(PowerManager::class.java)
                val wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:recording")
                wakeLock.acquire(limit * 1000L + 10_000L)
                try {
                    val recording = capture(title, stop, limit)
                    if (recording == null) State.Failed("No microphone audio was captured.")
                    else State.Saved(recording, fullSong)
                } finally {
                    if (wakeLock.isHeld) wakeLock.release()
                }
            } catch (_: Exception) {
                State.Failed("The recording could not be captured or saved. Check microphone access and available storage.")
            }
            main.post {
                if (!destroyed) {
                    stopFlag = null
                    if (foreground) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        foreground = false
                    }
                    stopSelf()
                    publish(result)
                }
            }
        }
    }

    private fun capture(title: String, stop: AtomicBoolean, limit: Int): RecordingLibrary.Recording? {
        val rate = MelodyAnalysis.SAMPLE_RATE
        val bufferSize = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(bufferSize > 0)
        val recorder = AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, bufferSize)
        val samples = ShortArray(rate * limit)
        var count = 0
        try {
            check(recorder.state == AudioRecord.STATE_INITIALIZED)
            if (!stop.get()) {
                recorder.startRecording()
                check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            }
            val deadline = SystemClock.elapsedRealtime() + limit * 1000L
            while (!stop.get() && count < samples.size && SystemClock.elapsedRealtime() < deadline) {
                val read = recorder.read(samples, count, (samples.size - count).coerceAtMost(1024))
                if (read < 0) {
                    check(count > 0)
                    break
                }
                count += read
            }
        } finally {
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            } finally {
                recorder.release()
            }
        }
        main.post { if (!destroyed && stopFlag === stop) saving() }
        return if (count > 0) RecordingLibrary(contentResolver).save(title, samples, count) else null
    }

    private fun saving() {
        if (state != State.Saving) {
            if (foreground) notifications.notify(NOTIFICATION, notification(saving = true))
            publish(State.Saving)
        }
    }

    private fun publish(value: State) {
        state = value
        onStateChanged?.invoke()
    }

    private fun notification(saving: Boolean, limit: Int = DEFAULT_LIMIT): Notification {
        val open = PendingIntent.getActivity(this, NOTIFICATION,
            Intent(this, MainActivity::class.java).setAction(ACTION_OPEN)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        val builder = Notification.Builder(this, CHANNEL)
            .setContentTitle(if (saving) "Saving guitar recording" else "Recording guitar audio")
            .setContentText(if (saving) "Adding the WAV to Recordings" else "Microphone recording · up to $limit seconds")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
        if (!saving) {
            val stop = PendingIntent.getService(this, NOTIFICATION,
                Intent(this, MicrophoneRecording::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_media_pause), "Stop recording", stop
            ).build())
        }
        return builder.build()
    }

    override fun onDestroy() {
        destroyed = true
        stopFlag?.set(true)
        worker.shutdown()
        super.onDestroy()
    }

    companion object {
        const val ACTION_OPEN = "org.guitarcompanion.OPEN_MICROPHONE"
        private const val ACTION_START = "org.guitarcompanion.START_MICROPHONE"
        private const val ACTION_STOP = "org.guitarcompanion.STOP_MICROPHONE"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_FULL_SONG = "fullSong"
        private const val CHANNEL = "guitar_recording"
        private const val NOTIFICATION = 111
        private const val EXTRA_LIMIT = "recordingLimit"
        const val DEFAULT_LIMIT = MelodyAnalysis.MAX_SECONDS
        val limits = listOf(30, 45, DEFAULT_LIMIT)

        fun validLimit(value: Int) = if (value in limits) value else DEFAULT_LIMIT

        fun start(context: Context, title: String, fullSong: Boolean, limit: Int) {
            context.startForegroundService(Intent(context, MicrophoneRecording::class.java)
                .setAction(ACTION_START).putExtra(EXTRA_TITLE, title).putExtra(EXTRA_FULL_SONG, fullSong)
                .putExtra(EXTRA_LIMIT, validLimit(limit)))
        }
    }
}
