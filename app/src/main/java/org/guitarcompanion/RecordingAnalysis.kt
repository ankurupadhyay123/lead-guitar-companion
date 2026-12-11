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
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.AtomicFile
import ai.onnxruntime.OrtSession
import org.json.JSONArray
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class RecordingAnalysis : Service() {
    data class Request(val recording: RecordingLibrary.Recording, val mixed: Boolean,
                       val startMs: Int = 0, val endMs: Int? = null, val sung: Boolean = false) {
        fun excerpt(samples: ShortArray): ShortArray {
            val end = endMs ?: samples.size / 16
            if (startMs < 0 || end > samples.size / 16 || end - startMs < 500) throw InvalidRange()
            return samples.copyOfRange(startMs * 16, if (endMs == null) samples.size else end * 16)
        }
    }

    sealed interface State {
        data object Idle : State
        data class Running(val request: Request, val progress: Int) : State
        data class Finished(val request: Request, val result: MelodyAnalysis.Result) : State
        data class Failed(val request: Request, val message: String) : State
    }

    inner class Connection : Binder() {
        val service: RecordingAnalysis get() = this@RecordingAnalysis
    }

    private val connection = Connection()
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val model by lazy { GuitarTranscription(assets.open("basic-pitch/nmp.onnx").use { it.readBytes() }) }
    private var activeVocalRun: OrtSession.RunOptions? = null
    private var cancellation: AtomicBoolean? = null
    var state: State = State.Idle
        private set
    var onStateChanged: (() -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "Melody analysis",
            NotificationManager.IMPORTANCE_LOW))
    }

    override fun onBind(intent: Intent): Binder = connection

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            CANCEL -> if (cancellation != null) cancel() else stopSelf(startId)
            START -> if (cancellation == null) {
                val uri = intent.data
                val title = intent.getStringExtra("title")
                if (uri == null || title == null) stopSelf(startId) else {
                    begin(Request(RecordingLibrary.Recording(uri, title), intent.getBooleanExtra("mixed", true),
                        intent.getIntExtra("start", 0), intent.getIntExtra("end", -1).takeUnless { it == -1 },
                        intent.getBooleanExtra("sung", false)))
                }
            }
            else -> if (cancellation == null) stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    fun cancel() {
        cancellation?.set(true)
        synchronized(this) { activeVocalRun?.setTerminate(true) }
    }

    fun consume() {
        if (state !is State.Running) state = State.Idle
    }

    private fun begin(request: Request) {
        val stop = AtomicBoolean()
        try {
            val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            startForeground(NOTIFICATION, notification(request, 0), type)
        } catch (_: RuntimeException) {
            publish(State.Failed(request, "Analysis could not start. The recording is saved."))
            stopSelf()
            return
        }
        cancellation = stop
        publish(State.Running(request, 0))
        worker.execute {
            val result = try {
                val power = getSystemService(PowerManager::class.java)
                val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:analysis")
                lock.acquire(300_000L)
                try {
                    State.Finished(request, analyze(request, stop) { progress ->
                        if (stop.get()) throw CancellationException()
                        val stage = when {
                            progress >= 96 -> 96
                            progress >= 76 -> 76
                            progress >= 50 -> 50
                            progress >= 25 -> 25
                            else -> 0
                        }
                        if (stage != 0) main.post {
                            val previous = state as? State.Running
                            if (cancellation === stop && !stop.get() && previous != null && stage > previous.progress) {
                                notifications.notify(NOTIFICATION, notification(request, stage))
                                publish(State.Running(request, stage))
                            }
                        }
                    })
                } finally {
                    if (lock.isHeld) lock.release()
                }
            } catch (_: InvalidRange) {
                State.Failed(request, "Choose at least half a second within the saved recording.")
            } catch (_: Exception) {
                State.Failed(request, "The saved recording could not be analyzed.")
            }
            main.post {
                if (cancellation === stop) {
                    cancellation = null
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    publish(if (stop.get()) State.Failed(request, "Analysis canceled. The recording is saved.") else result)
                    stopSelf()
                }
            }
        }
    }

    private fun analyze(request: Request, stop: AtomicBoolean, checkpoint: (Int) -> Unit): MelodyAnalysis.Result {
        val samples = RecordingLibrary(contentResolver).read(request.recording)
        val end = request.endMs ?: samples.size / 16
        val excerpt = request.excerpt(samples)
        val cache = File(cacheDir, "melody-estimates").apply { mkdirs() }
        val digest = MessageDigest.getInstance("SHA-256")
        for (sample in excerpt) {
            digest.update(sample.toByte())
            digest.update((sample.toInt() shr 8).toByte())
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val engine = if (request.sung) VOCAL_ENGINE_VERSION else ENGINE_VERSION
        val file = AtomicFile(File(cache, "${engine}_${request.mixed}_${request.startMs}_${end}_$hash.json"))
        val cached = runCatching { readCache(file) }.getOrNull()
        if (cached != null) return cached
        val result = if (request.sung) {
            OrtSession.RunOptions().use { options ->
                synchronized(this) {
                    if (stop.get()) throw CancellationException()
                    activeVocalRun = options
                }
                try {
                    val separator = VocalSeparator(assets.open("open-unmix/vocals.onnx").use { it.readBytes() })
                    val tracker = SwiftVocalTracker(assets.open("swift-f0/model.onnx").use { it.readBytes() })
                    SungTune(separator, tracker).analyze(excerpt, checkpoint, options)
                } finally {
                    synchronized(this) { activeVocalRun = null }
                }
            }
        } else {
            val inferred = model.analyze(excerpt, request.mixed, keepSourceTiming = true, checkpoint = checkpoint)
            if (!request.mixed && inferred == MelodyAnalysis.Result.Unclear) {
                MelodyAnalysis.analyze(excerpt, excerpt.size, keepSourceTiming = true) { checkpoint(76) }
            } else inferred
        }
        checkpoint(96)
        if (result is MelodyAnalysis.Result.Lead) runCatching { writeCache(file, result.notes) }
        return result
    }

    private fun readCache(file: AtomicFile): MelodyAnalysis.Result.Lead {
        val items = JSONArray(file.readFully().decodeToString())
        val notes = List(items.length()) { index ->
            val item = items.getJSONArray(index)
            Note(item.getInt(0), item.getInt(1), item.getInt(2), item.getBoolean(3))
        }
        return MelodyAnalysis.Result.Lead(notes, notes.last().let { it.startMs + it.lengthMs })
    }

    private fun writeCache(file: AtomicFile, notes: List<Note>) {
        val json = JSONArray()
        for (note in notes) json.put(JSONArray().put(note.pitch).put(note.startMs).put(note.lengthMs).put(note.uncertain))
        val stream = file.startWrite()
        try {
            stream.write(json.toString().encodeToByteArray())
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    private fun publish(value: State) {
        state = value
        onStateChanged?.invoke()
    }

    private fun notification(request: Request, progress: Int): Notification {
        val open = PendingIntent.getActivity(this, 51, Intent(this, MainActivity::class.java)
            .setAction(OPEN).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getService(this, 52, Intent(this, RecordingAnalysis::class.java)
            .setAction(CANCEL), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Analyzing melody")
            .setContentText(request.recording.name)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, progress, progress == 0)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                "Cancel analysis", cancel).build())
            .build()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onDestroy() {
        cancel()
        worker.shutdownNow()
        super.onDestroy()
    }

    private class InvalidRange : Exception()

    companion object {
        const val OPEN = "org.guitarcompanion.OPEN_ANALYSIS"
        private const val START = "org.guitarcompanion.START_ANALYSIS"
        private const val CANCEL = "org.guitarcompanion.CANCEL_ANALYSIS"
        private const val CHANNEL = "melody-analysis"
        private const val NOTIFICATION = 303
        private const val VOCAL_ENGINE_VERSION = "umx-swiftf0-1"
        private const val ENGINE_VERSION = "basic-pitch-040"

        fun start(context: Context, request: Request) {
            val intent = Intent(context, RecordingAnalysis::class.java).setAction(START).setData(request.recording.uri)
                .putExtra("title", request.recording.name).putExtra("mixed", request.mixed)
                .putExtra("sung", request.sung).putExtra("start", request.startMs).putExtra("end", request.endMs ?: -1)
            context.startForegroundService(intent)
        }
    }
}
