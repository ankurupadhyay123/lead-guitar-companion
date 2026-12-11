package org.guitarcompanion

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.provider.OpenableColumns
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.InputType
import android.view.accessibility.AccessibilityManager
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Switch
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var content: LinearLayout
    private lateinit var status: TextView
    private var back: (() -> Unit)? = null
    private var platformBack: OnBackInvokedCallback? = null
    private var tts: TextToSpeech? = null
    private var offlineVoice = false
    private var speechId = 0
    private var speechDone: (() -> Unit)? = null
    private var clipPlayer: android.media.MediaPlayer? = null
    private var voiceCapture: java.util.concurrent.atomic.AtomicBoolean? = null
    private val voiceClips by lazy { VoiceClips(File(filesDir, "voice-clips")) }
    private var playback: PracticePlayback? = null
    private var bound = false
    private var refreshPlayback: (() -> Unit)? = null
    private var onPlaybackReady: (() -> Unit)? = null
    private var playbackRequest = 0
    private var barPlay: (() -> Unit)? = null
    private var barNext: (() -> Unit)? = null
    private var barRepeat: (() -> Unit)? = null
    private var repeatExercise: (() -> Unit)? = null
    private var activeCue: String? = null
    private val quietLiveRegions = mutableMapOf<View, Int>()
    private var quietPlayback = false
    private var barSlower: (() -> Unit)? = null
    private var microphone: MicrophoneRecording? = null
    private var microphoneBound = false
    private var analyzer: RecordingAnalysis? = null
    private var analysisBound = false
    private var awaitingAnalysis = false
    private var activityVisible = false
    private var refreshRecording: (() -> Unit)? = null
    private var pendingRecord: (() -> Unit)? = null
    private var pendingWaveExport: ((OutputStream) -> Unit)? = null
    private var pendingStemTitle: String? = null
    private var pendingVoiceSearch: ((String) -> Unit)? = null
    private var pendingListening: (() -> Unit)? = null
    private var baseNoteFrom: (RecordingLibrary.Recording) -> Unit = {}
    private var liveMicrophone: LiveMicrophone? = null
    private var chime: FeedbackChime? = null
    private var pitchTracker: F0Tracker? = null

    private val recordings by lazy { RecordingLibrary(contentResolver) }
    private val transcription by lazy {
        GuitarTranscription(assets.open("basic-pitch/nmp.onnx").use { it.readBytes() })
    }
    private val guitarBank by lazy {
        GuitarAudio.SampleBank(checkNotNull(assets.list("guitar")).associate { name ->
            val buffer = assets.open("guitar/$name").use { it.readBytes() }
            val samples = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            name.removeSuffix(".pcm").toInt() to ShortArray(samples.remaining()).also { samples.get(it) }
        })
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val preferences by lazy { getSharedPreferences("guitar_practice", MODE_PRIVATE) }

    private val playerConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            playback = (binder as PracticePlayback.Connection).playback.apply {
                onStateChanged = {
                    updatePlaybackSpeech()
                    refreshPlayback?.invoke()
                }
                onError = { setStatus("Playback could not start. Check your audio output and try again.") }
                onMetronomeError = { setStatus("The metronome could not play. Turn it off and on to retry.") }
            }
            refreshPlayback?.invoke()
            val ready = onPlaybackReady
            onPlaybackReady = null
            ready?.invoke()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            playback = null
            refreshPlayback?.invoke()
        }
    }

    private val microphoneConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            microphone = (binder as MicrophoneRecording.Connection).service.apply {
                onStateChanged = { if (activityVisible) refreshRecording?.invoke() }
            }
            if (activityVisible) refreshRecording?.invoke()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            microphone = null
            if (activityVisible) refreshRecording?.invoke()
        }
    }

    private val analysisConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            analyzer = (binder as RecordingAnalysis.Connection).service.apply {
                onStateChanged = { if (activityVisible && awaitingAnalysis) updateAnalysis() }
            }
            if (activityVisible && awaitingAnalysis) updateAnalysis()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            analyzer = null
            if (awaitingAnalysis) setStatus("Analysis stopped. Open the recording to try again.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyPracticeBrightness()
        bound = bindService(Intent(this, PracticePlayback::class.java), playerConnection, BIND_AUTO_CREATE)
        microphoneBound = bindService(Intent(this, MicrophoneRecording::class.java), microphoneConnection, BIND_AUTO_CREATE)
        analysisBound = bindService(Intent(this, RecordingAnalysis::class.java), analysisConnection, BIND_AUTO_CREATE)
        tts = TextToSpeech(this) { result ->
            if (result == TextToSpeech.SUCCESS && !isDestroyed) configureVoice()
        }
        when {
            savedInstanceState?.getBoolean(AWAIT_ANALYSIS) == true || intent.action == RecordingAnalysis.OPEN -> analysisScreen()
            savedInstanceState?.getBoolean(RECORD_SCREEN) == true || intent.action == MicrophoneRecording.ACTION_OPEN -> recordScreen()
            else -> home()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(AWAIT_ANALYSIS, awaitingAnalysis)
        outState.putBoolean(RECORD_SCREEN, refreshRecording != null)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        when (intent.action) {
            MicrophoneRecording.ACTION_OPEN -> if (refreshRecording == null) recordScreen()
            RecordingAnalysis.OPEN -> {
                analysisScreen()
                updateAnalysis()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        activityVisible = true
        refreshRecording?.invoke()
        if (awaitingAnalysis) updateAnalysis()
    }

    override fun onStop() {
        activityVisible = false
        voiceCapture?.set(true)
        stopListening()
        super.onStop()
    }

    override fun onDestroy() {
        microphone?.onStateChanged = null
        if (microphoneBound) unbindService(microphoneConnection)
        analyzer?.onStateChanged = null
        if (analysisBound) unbindService(analysisConnection)
        updateBackAction(null)
        playbackRequest++
        speechId++
        speechDone = null
        clipPlayer?.release()
        clipPlayer = null
        voiceCapture?.set(true)
        stopListening()
        (pitchTracker as? SwiftGuitarPitch)?.let { runCatching { it.close() } }
        pitchTracker = null
        tts?.stop()
        tts?.shutdown()
        playback?.speechEnded()
        playback?.onStateChanged = null
        playback?.onError = null
        playback?.onMetronomeError = null
        if (bound) unbindService(playerConnection)
        worker.shutdownNow()
        super.onDestroy()
    }

    @Deprecated("Back actions on this platform")
    override fun onBackPressed() {
        val previous = back
        if (previous == null) super.onBackPressed() else previous()
    }

    private fun configureVoice() {
        val engine = tts ?: return
        val voices = engine.voices.orEmpty().filter { !it.isNetworkConnectionRequired && it.locale.language == "en" }
        val voice = voices.firstOrNull { it.name == preferences.getString("systemVoice", null) }
            ?: voices.firstOrNull { it.locale == Locale.getDefault() }
            ?: voices.firstOrNull { it.locale == Locale.US }
            ?: voices.firstOrNull()
        offlineVoice = voice != null && engine.setVoice(voice) == TextToSpeech.SUCCESS
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String) = Unit
            override fun onDone(utteranceId: String) = finishSpeech(utteranceId, false)
            @Deprecated("Legacy engine callback")
            override fun onError(utteranceId: String) = finishSpeech(utteranceId, true)
            override fun onError(utteranceId: String, errorCode: Int) = finishSpeech(utteranceId, true)
        })
    }

    private fun finishSpeech(id: String, failed: Boolean) {
        runOnUiThread {
            if (id.startsWith("drill-")) {
                if (activeCue == id) {
                    activeCue = null
                    playback?.endCue()
                }
                return@runOnUiThread
            }
            if (id == speechId.toString() && !isDestroyed) {
                val done = speechDone
                speechDone = null
                if (!failed && done != null) { done(); return@runOnUiThread }
                playback?.speechEnded()
                if (failed) setStatus("Speech could not start. The instructions are available to TalkBack.")
            }
        }
    }

    private fun stopSpeaking() {
        speechId++
        speechDone = null
        clipPlayer?.release()
        clipPlayer = null
        activeCue = null
        tts?.stop()
        playback?.endCue()
        playback?.speechEnded()
    }

    private fun speak(text: String, done: (() -> Unit)? = null) {
        if (!playbackGuidance() && playback?.playing == true) {
            done?.invoke()
            return
        }
        val engine = tts
        if (engine == null || !offlineVoice) {
            setStatus("Install an offline English text-to-speech voice to use Speak. The instructions are available to TalkBack.")
            done?.invoke()
            return
        }
        speechDone = done
        val id = (++speechId).toString()
        playback?.pauseForSpeech(duck = preferences.getBoolean("duckForSpeech", false))
        engine.setSpeechRate(preferences.getInt("speechRate", 100) / 100f)
        val limit = TextToSpeech.getMaxSpeechInputLength()
        val chunks = text.split(". ").fold(mutableListOf<StringBuilder>()) { result, sentence ->
            if (result.isEmpty() || result.last().length + sentence.length + 2 > limit) result.add(StringBuilder())
            if (result.last().isNotEmpty()) result.last().append(". ")
            result.last().append(sentence)
            result
        }
        chunks.forEachIndexed { index, chunk ->
            val utteranceId = if (index == chunks.lastIndex) id else "$id-$index"
            if (engine.speak(chunk.toString(), if (index == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD,
                    null, utteranceId) == TextToSpeech.ERROR) {
                engine.stop()
                finishSpeech(id, true)
                return
            }
        }
    }

    private fun updateBackAction(previous: (() -> Unit)?) {
        back = previous
        if (Build.VERSION.SDK_INT >= 33) {
            platformBack?.let(onBackInvokedDispatcher::unregisterOnBackInvokedCallback)
            platformBack = previous?.let { action ->
                OnBackInvokedCallback { action() }.also { callback ->
                    onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
                }
            }
        }
    }

    private fun openScreen(title: String, previous: (() -> Unit)? = null) {
        quietLiveRegions.forEach { (view, mode) -> view.accessibilityLiveRegion = mode }
        quietLiveRegions.clear()
        quietPlayback = false
        updateBackAction(previous)
        barPlay = null
        barNext = null
        barRepeat = null
        repeatExercise = null
        barSlower = null
        awaitingAnalysis = false
        refreshPlayback = null
        onPlaybackReady = null
        refreshRecording = null
        pendingRecord = null
        pendingVoiceSearch = null
        stopListening()
        playbackRequest++
        speechId++
        speechDone = null
        clipPlayer?.release()
        clipPlayer = null
        voiceCapture?.set(true)
        activeCue = null
        tts?.stop()
        playback?.endCue()
        playback?.speechEnded()
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(PAPER)
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(32))
            isFocusableInTouchMode = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(PAPER)
            addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun control(name: String, action: () -> Unit) {
            addButton(bar, name, action = action).layoutParams = LinearLayout.LayoutParams(0, dp(56), 1f)
        }
        control("Play/Pause") {
            val player = playback
            when {
                player?.playing == true || player?.starting == true -> player.pause()
                player?.active == true -> player.resume()
                barPlay != null -> barPlay?.invoke()
                else -> setStatus("Choose an exercise to play.")
            }
        }
        control("Slower") {
            val slow = barSlower
            if (slow != null) slow() else if (playback?.active == true) playback?.slowPractice()
            else setStatus("Choose an exercise to slow down.")
        }
        control("Repeat") {
            val repeat = barRepeat ?: repeatExercise
            if (repeat != null) repeat() else if (playback?.active == true) playback?.restart()
            else barPlay?.invoke() ?: setStatus("Choose an exercise to repeat.")
        }
        control("Next") { barNext?.invoke() ?: setStatus("There is no next step here.") }
        root.addView(bar, LinearLayout.LayoutParams(-1, -2))
        if (Build.VERSION.SDK_INT >= 35 && applicationInfo.targetSdkVersion >= 35) {
            root.setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        scroll.addView(body)
        setContentView(root)
        body.requestFocus()
        content = body
        if (previous != null) button("Back", action = previous)
        label(title, 32, heading = true, color = INK)
        status = textView("", 16, GREEN).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        body.addView(status, layout(bottom = 4))
        if (title != "Lead Guitar Companion") playbackSpeechSwitch()
        updatePlaybackSpeech()
    }

    private fun openSharedMidi(request: Intent): Boolean {
        @Suppress("DEPRECATION")
        val uri = when (request.action) {
            Intent.ACTION_VIEW -> request.data
            Intent.ACTION_SEND -> (request.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)
                ?: request.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            else -> null
        } ?: return false
        if (uri.scheme != "content") return false
        if (request.type !in MIDI_TYPES && !hasMidiExtension(uri)) return false
        readMidi(uri)
        return true
    }

    private fun hasMidiExtension(uri: Uri): Boolean {
        val name = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment.orEmpty()
        return name.endsWith(".mid", true) || name.endsWith(".midi", true)
    }

    private fun home() {
        playback?.stop()
        openScreen("Lead Guitar Companion")
        button("Learn a melody", primary = true, action = ::learnMelody).minHeight = dp(68)
        button("Find the base note", primary = true) { findBaseNote() }.minHeight = dp(68)
        lastListeningPiece()?.let { last ->
            button("Continue ${last.title}", primary = true) { listeningPractice(last, ::home) }.minHeight = dp(68)
        }
        button("Today's practice", primary = true) { openDailyPractice() }.minHeight = dp(68)
        button("Chords, rhythm and scales", primary = true, action = ::chordsAndRhythm).minHeight = dp(68)
        button("Ear training", primary = true, action = ::earTraining).minHeight = dp(68)
        button("More", action = ::moreScreen).minHeight = dp(60)
        practiceProgress()
    }

    private fun chordsAndRhythm() {
        exerciseScreen("Chords, rhythm and scales", ::home)
        button("Chords", primary = true) { chordTrainer(::chordsAndRhythm) }.minHeight = dp(64)
        button("Rhythms", primary = true) { rhythmTrainer(::chordsAndRhythm) }.minHeight = dp(64)
        button("Scales and lead practice", primary = true) { leadTrainer(::chordsAndRhythm) }.minHeight = dp(64)
    }

    private fun moreScreen() {
        exerciseScreen("More", ::home)
        button("Progress for your teacher", primary = true, action = ::teacherSummary).minHeight = dp(64)
        button("My songs and chord progressions", action = ::manualSongLibrary)
        button("Voice settings", action = ::settings)
        button("Experimental recordings", action = ::experimentalRecordings)
    }

    private fun rememberListeningPiece(piece: Piece) {
        val notes = JSONArray()
        piece.notes.forEach { notes.put(JSONArray().put(it.pitch).put(it.startMs).put(it.lengthMs)) }
        preferences.edit().putString("lastListening", JSONObject().put("title", piece.title)
            .put("credit", piece.credit).put("section", piece.section).put("length", piece.lengthMs)
            .put("notes", notes).toString()).apply()
    }

    private fun lastListeningPiece(): Piece? = runCatching {
        val item = JSONObject(preferences.getString("lastListening", null) ?: return null)
        val array = item.getJSONArray("notes")
        val notes = List(array.length()) { index ->
            array.getJSONArray(index).let { Note(it.getInt(0), it.getInt(1), it.getInt(2)) }
        }
        if (notes.isEmpty()) null
        else Piece(item.getString("title"), item.optString("credit"), item.optString("section"), item.getInt("length"), notes)
    }.getOrNull()

    private fun listeningStats(): JSONObject =
        runCatching { JSONObject(preferences.getString("listeningStats", "{}").orEmpty()) }.getOrElse { JSONObject() }

    private fun teacherReport(): String {
        val stats = listeningStats()
        val titles = stats.keys().asSequence().toList()
            .sortedByDescending { stats.getJSONObject(it).optLong("finishedAt") }
        if (titles.isEmpty()) return "No listening practice finished yet."
        val dates = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM)
        return buildString {
            appendLine("Lead Guitar Companion progress")
            for (title in titles) {
                val item = stats.getJSONObject(title)
                appendLine()
                appendLine(title)
                appendLine("Finished ${item.optInt("sessions")} time(s), last on ${dates.format(java.util.Date(item.optLong("finishedAt")))}.")
                appendLine("Last time: ${item.optInt("firstTry")} of ${item.optInt("notes")} notes right the first time.")
                val trouble = item.optJSONArray("trouble")
                if (trouble != null && trouble.length() > 0) {
                    appendLine("Notes to check: " + List(trouble.length()) { trouble.getString(it) }.joinToString("; ") + ".")
                }
            }
        }.trim()
    }

    private fun teacherSummary() {
        exerciseScreen("Progress for your teacher", ::moreScreen)
        val report = teacherReport()
        button("Share with my teacher", primary = true) {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, report)
            try {
                startActivity(Intent.createChooser(send, "Share progress"))
            } catch (_: ActivityNotFoundException) {
                setStatus("No app on this phone can share text.")
            }
        }.minHeight = dp(64)
        button("Hear the summary") { speak(report.replace("\n", ". ")) }
        for (line in report.lines()) if (line.isNotBlank()) label(line)
    }

    private fun guitarPitch(): F0Tracker = pitchTracker ?: runCatching<F0Tracker> {
        SwiftGuitarPitch(assets.open("swift-f0/model.onnx").use { it.readBytes() })
    }.getOrElse { YinTracker() }.also { pitchTracker = it }

    private fun stopListening() {
        liveMicrophone?.stop()
        liveMicrophone = null
        chime?.release()
        chime = null
        playback?.mediaButtons = null
    }

    private fun findBaseNote() {
        exerciseScreen("Find the base note", ::home)
        val screen = status
        label("The base note is the home note of a song, also called Sa. Play the song near the phone, or hum it, " +
            "for about 25 seconds. A part with singing and chords works best.")
        val listenButton = button("Start listening", primary = true) {}
        val saved = button("Use a saved recording") {}

        fun ready() {
            listenButton.text = "Start listening"
            listenButton.isEnabled = true
            saved.isEnabled = true
            content.keepScreenOn = false
        }

        fun analyze(samples: () -> ShortArray) {
            listenButton.isEnabled = false
            saved.isEnabled = false
            worker.execute {
                val outcome = runCatching {
                    val audio = samples()
                    when {
                        audio.size < MelodyAnalysis.SAMPLE_RATE * 5 -> null to "That was too short. Listen for about 25 seconds."
                        audio.none { kotlin.math.abs(it.toInt()) >= 300 } ->
                            null to "I could hear very little. Turn the song up or move the phone closer, then try again."
                        else -> {
                            runOnUiThread { if (!isDestroyed && status === screen) setStatus("Finding the base note.") }
                            val started = SystemClock.elapsedRealtime()
                            val found = KeyFinder.find(transcription.features(audio))
                            android.util.Log.i("BaseNote", "${found?.key?.name} ${found?.confidence} next ${found?.other?.name} " +
                                "change ${found?.change?.name} in ${SystemClock.elapsedRealtime() - started} ms for ${audio.size / 16} ms")
                            found to "I couldn't hear a clear tune or chords. Turn the song up or try another part."
                        }
                    }
                }
                runOnUiThread {
                    if (isDestroyed || status !== screen) return@runOnUiThread
                    ready()
                    val (found, problem) = outcome.getOrElse { null to "The base note could not be found. Try again." }
                    if (found == null) setStatus(problem) else baseNote(found)
                }
            }
        }

        fun listen() {
            if (status !== screen || isDestroyed) return
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                pendingListening = ::listen
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), LISTEN_MIC)
                return
            }
            if (voiceCapture?.get() == false || microphone?.state == MicrophoneRecording.State.Recording) {
                setStatus("The microphone is busy. Finish the other recording and try again.")
                return
            }
            haltExercise()
            val stop = java.util.concurrent.atomic.AtomicBoolean()
            voiceCapture = stop
            saved.isEnabled = false
            content.keepScreenOn = true
            listenButton.text = "Stop listening"
            setStatus("Listening.")
            worker.execute {
                val heard = runCatching { captureMicrophone(MelodyAnalysis.SAMPLE_RATE * 30, stop::get) }
                runOnUiThread {
                    if (voiceCapture === stop) voiceCapture = null
                    if (isDestroyed || status !== screen) return@runOnUiThread
                    ready()
                    val samples = heard.getOrNull()
                    if (samples == null) setStatus("The microphone could not start. Try again.")
                    else if (!activityVisible) setStatus("Listening stopped because you left the app.")
                    else analyze {
                        // TalkBack may have been talking at the start.
                        val skip = MelodyAnalysis.SAMPLE_RATE * 3 / 2
                        if (samples.size > skip * 6) samples.copyOfRange(skip, samples.size) else samples
                    }
                }
            }
        }

        listenButton.setOnClickListener {
            val running = voiceCapture
            if (running != null && listenButton.text.toString() == "Stop listening") running.set(true) else listen()
        }
        barPlay = { listenButton.performClick() }
        saved.setOnClickListener {
            exerciseScreen("Choose a recording", ::findBaseNote)
            runCatching { recordings.recordings() }.onSuccess { items ->
                if (items.isEmpty()) label("There are no saved recordings yet.")
                for (recording in items) button(recording.name) {
                    findBaseNote()
                    baseNoteFrom(recording)
                }
            }.onFailure { setStatus("The recordings folder could not be opened.") }
        }
        baseNoteFrom = { recording -> analyze { recordings.read(recording) } }
    }

    private fun chordWord(symbol: String) = ChordLibrary.parse(symbol).name.removeSuffix(" major")

    private fun baseNoteName(key: KeyFinder.Key): String {
        val places = (1..6).map { string -> Position(string, Math.floorMod(key.tonic - Position(string, 0).pitch(), 12)) }
            .sortedBy { it.fret }.take(2).joinToString(", or ") { it.instructions().lowercase(Locale.ROOT).replace(",", "") }
        return "Base note ${noteName(key.tonic)}. The song sounds ${if (key.major) "major" else "minor"}. " +
            "On guitar: $places. Chords that usually fit: ${key.chords.joinToString(", ", transform = ::chordWord)}."
    }

    private fun baseNote(result: KeyFinder.Result, chosen: KeyFinder.Key? = null) {
        val key = chosen ?: result.key.takeIf { result.certain }
        exerciseScreen(if (key == null) "Two possible base notes" else "Base note ${noteName(key.tonic)}", ::findBaseNote)
        val choices = listOf(result.key, result.other)
        val message = buildString {
            if (key != null) append(baseNoteName(key)) else {
                append("It's either ${result.key.name} or ${result.other.name}. ")
                if (result.other == result.key.relative) append("Both use the same notes. ")
                append("Play each base note over the song and choose the one that feels like home.")
            }
            result.change?.let { append(" The song seems to move to ${it.name} later.") }
        }
        label(message, 20, color = INK)

        fun playNote(target: KeyFinder.Key) = exercisePlayback("Base note ${noteName(target.tonic)}", announceProgress = false) {
            val notes = listOf(Note(target.lowPitch, 0, 2900), Note(target.highPitch, 700, 2200),
                Note(target.lowPitch, 3000, 2900), Note(target.highPitch, 3700, 2200))
            GuitarAudio.renderMidiMix(it, Piece("Base note", "", "", 6000, notes), guitarBank)
        }
        if (key == null) {
            for (choice in choices) button("Play ${noteName(choice.tonic)}, for ${choice.name}", primary = true) { playNote(choice) }
            for (choice in choices) button("Choose ${choice.name}") { baseNote(result, choice) }
        } else {
            val play = button("Play base note", primary = true) { playNote(key) }
            barPlay = { play.performClick() }
            button("Play the chords that fit") {
                exercisePlayback("Chords in ${key.name}", announceProgress = false) {
                    val changes = key.chords.mapIndexed { index, name -> Change(ChordLibrary.chord(name), index * 2000) }
                    GuitarAudio.render(it, Piece("Chords", "", "", changes.size * 2000, chords = changes), Part.CHORDS, guitarBank)
                }
            }
            button("Practise the scale on this note") {
                leadTrainer({ baseNote(result, key) }, ChordLibrary.ROOTS[key.tonic], if (key.major) 2 else 3)
            }
            val other = choices.first { it != key }
            button("Not right? Try ${other.name}") { baseNote(result, other) }
        }
        button("Try again", action = ::findBaseNote)
        val manager = getSystemService(AccessibilityManager::class.java)
        if (manager.isTouchExplorationEnabled) setStatus(message) else speak(message)
    }

    private fun learnMelody() {
        exerciseScreen("Learn a melody", ::home)
        label("Choose a melody. I play each note, listen while you play it, and tell you how to fix a wrong note. " +
            "Then you play whole phrases back.")
        label("Your melodies", heading = true)
        button("Saved practice, including sung tunes", action = ::savedScreen)
        button("Imported MIDI songs", action = ::midiLibrary)
        button("Record a melody to learn") { recordScreen(::learnMelody) }
        button("Scales from Lead practice") { leadTrainer(::learnMelody) }
        label("Built-in melodies", heading = true)
        val songs = EarSongCatalog.songs.map { it.piece } + Catalog.songs.filter { it.notes.isNotEmpty() }
        for (piece in songs.distinctBy { it.title }.sortedBy { it.title }) {
            val stats = runCatching { JSONObject(preferences.getString("listeningStats", "{}").orEmpty()).optJSONObject(piece.title) }.getOrNull()
            val suffix = stats?.let { ". Last time ${it.optInt("firstTry")} of ${it.optInt("notes")} first try" }.orEmpty()
            button("${piece.title}$suffix") { listeningPractice(piece, ::learnMelody) }
        }
    }

    private fun saveListeningStats(title: String, session: ListeningSession) {
        val all = runCatching { JSONObject(preferences.getString("listeningStats", "{}").orEmpty()) }.getOrElse { JSONObject() }
        val previous = all.optJSONObject(title)
        val firstTry = session.mistakes.count { it == 0 }
        val trouble = JSONArray()
        session.mistakes.indices.filter { session.mistakes[it] > 0 }.sortedByDescending { session.mistakes[it] }.take(3)
            .sorted().forEach { index ->
                val count = session.mistakes[index]
                trouble.put("note ${index + 1}, ${noteName(session.notes[index].pitch)}, " +
                    "${session.positions[index].instructions().lowercase(Locale.ROOT)} ($count " +
                    (if (count == 1) "mistake" else "mistakes") + ")")
            }
        all.put(title, JSONObject()
            .put("sessions", (previous?.optInt("sessions") ?: 0) + 1)
            .put("notes", session.notes.size)
            .put("firstTry", firstTry)
            .put("mistakes", JSONArray(session.mistakes.toList()))
            .put("trouble", trouble)
            .put("finishedAt", System.currentTimeMillis()))
        preferences.edit().putString("listeningStats", all.toString()).apply()
    }

    private fun listeningPractice(piece: Piece, previous: () -> Unit) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingListening = { listeningPractice(piece, previous) }
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), LISTEN_MIC)
            return
        }
        exerciseScreen("Listen and play", previous)
        val screen = status
        // Spoken feedback comes from the app's own voice; a live region would make TalkBack talk over the microphone.
        screen.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
        val fingering = piece.fingering()
        if (fingering.notes.isEmpty()) {
            label("${piece.title} has no melody notes to practise.")
            return
        }
        label(piece.title, 22, heading = true, color = INK)
        label("Place the phone 30 to 60 centimetres from the guitar. Headphones are fine. " +
            "Headset button: press once to repeat, twice to skip, three times to pause.")
        if (fingering.octaveShift != 0) label("The melody was moved by ${fingering.octaveShift / 12} octave(s) for guitar.")
        val now = label("", 20, color = INK)
        rememberListeningPiece(piece)
        val session = ListeningSession(fingering.notes, fingering.positions, preferences.getBoolean("sayYes", false))
        val sounds = FeedbackChime().also { chime = it }
        var turn = 0
        var listening: ListeningSession.Listen? = null
        val plucks = mutableListOf<ListeningSession.Pluck>()
        var firstPluckAt = 0L
        var heardUnclear = false
        lateinit var go: (ListeningSession.Step) -> Unit
        lateinit var buttons: (Int) -> Unit
        fun live() = status === screen && !isDestroyed && activityVisible

        fun finishListening(myTurn: Int) {
            if (myTurn != turn || listening == null || !live()) return
            liveMicrophone?.armed = false
            listening = null
            go(if (plucks.isEmpty()) session.silence(heardUnclear) else session.heard(plucks.toList()))
        }

        val microphone = LiveMicrophone(this, guitarPitch(), onPluck = { pluck, hearing ->
            val heard = hearing.heard
            runOnUiThread {
                val spec = listening ?: return@runOnUiThread
                if (!live()) return@runOnUiThread
                val myTurn = turn
                // Room noise, bumps and voices don't sound like a string: keep listening instead of judging them.
                if (hearing.rejected != null || heard == null || !pluck.clipped && !session.believable(heard, hearing.interrupted)) {
                    heardUnclear = true
                    return@runOnUiThread
                }
                if (session.stage == ListeningSession.Stage.NOTE) {
                    liveMicrophone?.armed = false
                    listening = null
                    val problem = when {
                        pluck.clipped -> "That was too loud for me to hear clearly. Move the phone a little farther from the guitar."
                        else -> null
                    }
                    go(session.heard(listOf(ListeningSession.Pluck(heard, 0)), problem))
                    return@runOnUiThread
                }
                val time = SystemClock.elapsedRealtime()
                if (plucks.isEmpty()) firstPluckAt = time
                plucks += ListeningSession.Pluck(heard, (time - firstPluckAt).toInt())
                if (plucks.size >= spec.notes + 2) finishListening(myTurn)
                else {
                    val count = plucks.size
                    // Wait briefly for more notes; a shorter wait once the phrase is complete.
                    screen.postDelayed({ if (plucks.size == count) finishListening(myTurn) },
                        if (count >= spec.notes) 900L else 2200L)
                }
            }
        }, onFailure = {
            runOnUiThread {
                if (live()) {
                    listening = null
                    setStatus("The microphone stopped. Close other apps that use it, then choose Repeat.")
                    speak("The microphone stopped. Close other apps that use it, then choose Repeat.")
                }
            }
        })
        liveMicrophone = microphone

        fun arm(spec: ListeningSession.Listen?, myTurn: Int) {
            if (myTurn != turn || !live()) return
            if (spec == null) return
            screen.postDelayed({
                if (myTurn != turn || !live()) return@postDelayed
                plucks.clear()
                heardUnclear = false
                listening = spec
                microphone.single = session.stage == ListeningSession.Stage.NOTE
                microphone.start()
                microphone.armed = true
                screen.postDelayed({ if (plucks.isEmpty()) finishListening(myTurn) }, spec.timeoutMs.toLong())
            }, GUARD_MS)
        }

        fun perform(step: ListeningSession.Step, index: Int, myTurn: Int) {
            if (myTurn != turn || !live()) return
            if (index == step.sounds.size) {
                arm(step.listen, myTurn)
                return
            }
            val next = { perform(step, index + 1, myTurn) }
            when (val sound = step.sounds[index]) {
                is ListeningSession.Sound.Say -> {
                    if (offlineVoice) speak(sound.text) { if (myTurn == turn) next() }
                    else {
                        // Without an offline voice the text is shown; give TalkBack time to read it before listening.
                        setStatus(sound.text)
                        screen.postDelayed({ next() }, 600L + sound.text.length * 55L)
                    }
                }
                is ListeningSession.Sound.Chime -> {
                    val length = runCatching { sounds.play(sound.good) }.getOrDefault(0)
                    screen.postDelayed({ next() }, length + 60L)
                }
                is ListeningSession.Sound.Notes -> {
                    val service = playback
                    if (service == null) { next(); return }
                    val end = sound.notes.maxOf { it.startMs + it.lengthMs } + 250
                    val clip = Piece(piece.title, "Listening practice", "Notes", end, sound.notes)
                    worker.execute {
                        val file = runCatching { renderTemporary { GuitarAudio.render(it, clip, Part.LEAD, guitarBank) } }.getOrNull()
                        runOnUiThread {
                            if (myTurn != turn || !live()) { file?.delete(); return@runOnUiThread }
                            if (file == null) next()
                            else service.play(file, piece.title, 1f, false, preview = true) { if (myTurn == turn) next() }
                        }
                    }
                }
            }
        }

        go = { step ->
            turn++
            listening = null
            microphone.armed = false
            stopSpeaking()
            playback?.stop()
            setStatus(step.status)
            now.text = step.status
            if (playback?.mediaButtons == null) playback?.mediaButtons = buttons
            if (step.finished) {
                saveListeningStats(piece.title, session)
                recordAchievement("listen", "")
            }
            perform(step, 0, turn)
        }

        var presses = 0
        var pressTurn = 0
        buttons = { key ->
            when (key) {
                android.view.KeyEvent.KEYCODE_MEDIA_NEXT -> go(session.skip())
                android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS -> go(session.repeat())
                else -> {
                    presses++
                    val mine = ++pressTurn
                    screen.postDelayed({
                        if (mine != pressTurn || !live()) return@postDelayed
                        when (presses) {
                            1 -> go(session.repeat())
                            2 -> go(session.skip())
                            else -> go(session.pause())
                        }
                        presses = 0
                    }, 450L)
                }
            }
        }
        playback?.mediaButtons = buttons
        button("Repeat", primary = true) { go(session.repeat()) }.minHeight = dp(64)
        button("Skip this note or phrase") { go(session.skip()) }
        button("Pause") { go(session.pause()) }
        button("Hear the whole melody") {
            go(session.pause())
            exercisePlayback(piece.title, announceProgress = false) { GuitarAudio.render(it, piece, Part.LEAD, guitarBank) }
        }
        barRepeat = { go(session.repeat()) }
        barNext = { go(session.skip()) }
        barPlay = {
            if (session.stage == ListeningSession.Stage.PAUSED || session.stage == ListeningSession.Stage.DONE) go(session.repeat())
            else go(session.pause())
        }
        val begin = {
            if (live()) go(session.start())
        }
        if (playback == null) onPlaybackReady = begin else begin()
    }

    private fun earTraining() {
        exerciseScreen("Ear training", ::home)
        button("Stage 1. Recognize by ear", primary = true) { earRecognition(loadEarProgress()) }.minHeight = dp(68)
        button("Stage 2. Play it back", primary = true, action = ::earPlaybackMenu).minHeight = dp(68)
        button("Stage 3. Songs by ear", primary = true) { earSongs() }.minHeight = dp(68)
        button("Same or different chords", action = ::chordListening)
        button("Copy the rhythm", action = ::rhythmListening)
    }

    private fun loadEarProgress(): EarQuiz.Progress {
        val stored = runCatching { JSONObject(preferences.getString("earQuiz", "{}").orEmpty()) }
            .getOrElse { JSONObject() }
        val recent = stored.optJSONArray("recent") ?: JSONArray()
        val missed = stored.optJSONObject("misses") ?: JSONObject()
        val weights = missed.keys().asSequence().associateWith { missed.optInt(it) }.toMutableMap()
        return EarQuiz.Progress(stored.optInt("level", 1), List(recent.length()) { recent.optBoolean(it) }, weights)
    }

    private fun saveEarProgress(progress: EarQuiz.Progress) {
        val saved = JSONObject().put("level", progress.level).put("recent", JSONArray(progress.recent))
            .put("misses", JSONObject(progress.misses))
        preferences.edit().putString("earQuiz", saved.toString()).apply()
    }

    private fun earRecognition(progress: EarQuiz.Progress, previousSkill: String? = null) {
        exerciseScreen("Recognize by ear", ::earTraining)
        label("Difficulty ${progress.level}")
        val question = EarQuiz.question(progress, previousSkill ?: preferences.getString("lastEarSkill", null))
        preferences.edit().putString("lastEarSkill", question.skill).apply()
        label(question.topic.prompt, heading = true)
        var answered = false
        var heard = false
        var comparison: Piece? = null
        fun playExample(piece: Piece, onComplete: (() -> Unit)? = null) {
            exercisePlayback(piece.title, announceProgress = false, onComplete = onComplete) {
                GuitarAudio.render(it, piece, Part.BOTH, guitarBank)
            }
        }
        fun replay() = playExample(question.answer.clip) { heard = true }
        fun next() = earRecognition(progress, question.skill)

        button("Hear it again", primary = true, action = ::replay).minHeight = dp(68)
        for (option in question.options) button(option.label) {
            if (!heard) {
                setStatus("Hear the example before answering.")
                return@button
            }
            if (answered) {
                setStatus("Choose New question to continue.")
                return@button
            }
            haltExercise()
            answered = true
            val correct = option == question.answer
            val advanced = progress.record(question, correct)
            saveEarProgress(progress)
            val level = if (advanced) " You reached difficulty ${progress.level}." else ""
            if (correct) {
                setStatus(recordAchievement("answer", "You recognized ${question.answer.label}. Well heard!$level"))
            } else {
                val message = "The answer was ${question.answer.label}. Listen to your choice, then the correct answer.$level"
                val clips = question.comparison(option)
                comparison = clips
                val screen = status
                val request = playbackRequest
                if (offlineVoice) {
                    speak(message) {
                        if (status === screen && playbackRequest == request && activityVisible) playExample(clips)
                    }
                } else {
                    setStatus(message)
                    screen.postDelayed({
                        if (status === screen && playbackRequest == request && activityVisible) playExample(clips)
                    }, 3200)
                }
            }
        }.minHeight = dp(64)
        button("Replay answer comparison") {
            comparison?.let { playExample(it) } ?: setStatus("A comparison is available after an incorrect answer.")
        }
        button("New question", action = ::next).minHeight = dp(64)
        barPlay = ::replay
        barRepeat = ::replay
        barNext = ::next
    }

    private fun earPlaybackMenu() {
        exerciseScreen("Play it back", ::earTraining)
        button("Match a note", primary = true) { earPlayback(matchChord = false) }
        button("Match a chord", primary = true) { earPlayback(matchChord = true) }
    }

    private fun earPlayback(matchChord: Boolean) {
        val title = if (matchChord) "Match a chord" else "Match a note"
        exerciseScreen(title, ::earPlaybackMenu)
        label("Listen, then choose Start test. Wait for the full ready cue. Play once and let it ring.")
        val chord = if (matchChord) practiceChords("C G D A Am Em E Dm")
            .filter { it.name != preferences.getString("lastEarChord", null) }.random() else null
        val position = if (matchChord) null else (2..4).flatMap { string -> (0..4).map { Position(string, it) } }
            .distinctBy(Position::pitch).filter { it.pitch() != preferences.getInt("lastEarNote", -1) }.random()
        preferences.edit().apply {
            if (chord != null) putString("lastEarChord", chord.name)
            if (position != null) putInt("lastEarNote", position.pitch())
        }.apply()
        val clip = if (chord != null) EarQuiz.chordClip(listOf(chord)) else EarQuiz.notes(checkNotNull(position).pitch())
        fun replay() {
            if (voiceCapture != null) return
            exercisePlayback("Listen to the target", announceProgress = false) {
                GuitarAudio.render(it, clip, Part.BOTH, guitarBank)
            }
        }
        button("Hear target", primary = true, action = ::replay)
        val record = button("Start test", primary = true) {}
        record.setOnClickListener {
            checkInstrument(record, if (matchChord) "Strum once" else "Pluck one note") { samples ->
                val result = ChordCheck(transcription).check(samples, chord, position)
                when (result.verdict) {
                    ChordCheck.Verdict.MATCH -> recordAchievement("match",
                        if (chord != null) "That matched ${chord.name}. Well played!"
                        else "That matched ${noteName(checkNotNull(position).pitch())}. Well played!")
                    ChordCheck.Verdict.DIFFERENT -> if (chord != null) "Let's take it one string at a time. ${result.message}"
                        else "Listen once more, then try matching the note. Take your time."
                    ChordCheck.Verdict.UNCLEAR -> "I couldn't confirm that take. ${result.message}"
                }
            }
        }
        button("Reveal target and fingering") {
            if (voiceCapture != null) return@button
            haltExercise()
            val instruction = if (chord != null) "${chord.name}. ${chord.instructions()}"
                else checkNotNull(position).let { "${noteName(it.pitch())}. ${it.instructions()}." }
            setStatus(instruction)
        }
        fun next() = earPlayback(matchChord)
        button(if (matchChord) "New chord" else "New note", action = ::next).minHeight = dp(64)
        barPlay = ::replay
        barRepeat = ::replay
        barNext = ::next
    }

    private fun earSongs(initialQuery: String = "", initialPage: Int = 0) {
        exerciseScreen("Songs by ear", ::earTraining)
        button("New practice phrase", action = ::newEarPhrase)
        val query = editField("Song title or composer").apply { setText(initialQuery) }
        val results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        data class Entry(val title: String, val searchText: String, val open: (() -> Unit) -> Unit)
        val entries = buildList {
            for (song in EarSongCatalog.songs + Catalog.songs.map { EarSongCatalog.Song(it, 109) }) {
                val piece = song.piece
                add(Entry(piece.title, "${piece.title} ${piece.credit} ${song.aliases}") { back ->
                    earMelodyRound(piece, song.bpm, previous = back)
                })
            }
            val songs = JSONArray(preferences.getString("manualSongs", "[]") ?: "[]")
            for (index in 0 until songs.length()) {
                val song = songs.getJSONObject(index)
                val title = song.getString("title")
                add(Entry(title, "$title saved chord progression") { back -> earProgression(song, back) })
            }
        }.sortedBy { it.title.lowercase(Locale.ROOT) }

        var submittedQuery = initialQuery
        var page = initialPage
        var matches = entries.filter { EarSongCatalog.matches(submittedQuery, it.searchText) }
        val pageSize = 8
        lateinit var previousPage: Button
        lateinit var nextPage: Button

        fun showResults() {
            val start = page * pageSize
            val visible = matches.drop(start).take(pageSize)
            results.removeAllViews()
            for (entry in visible) addButton(results, entry.title) {
                val returnQuery = submittedQuery
                val returnPage = page
                entry.open { earSongs(returnQuery, returnPage) }
            }.minHeight = dp(60)
            previousPage.isEnabled = page > 0
            nextPage.isEnabled = start + visible.size < matches.size
            setStatus(when (matches.size) {
                0 -> "No songs found."
                1 -> "One song found."
                else -> "Showing songs ${start + 1} to ${start + visible.size} of ${matches.size}."
            })
        }

        fun search() {
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(query.windowToken, 0)
            submittedQuery = query.text.toString().trim()
            matches = entries.filter { EarSongCatalog.matches(submittedQuery, it.searchText) }
            page = 0
            showResults()
        }

        button("Search songs", primary = true, action = ::search)
        voiceSearchButton(query, ::search)
        query.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_SEARCH) false else {
                search()
                true
            }
        }
        button("Show all songs") {
            query.text.clear()
            search()
        }
        label("Song results", heading = true)
        previousPage = button("Previous song results") {
            page--
            showResults()
        }
        nextPage = button("More song results") {
            page++
            showResults()
        }
        content.addView(results, layout())
        showResults()
    }

    private fun earProgression(song: JSONObject, previous: () -> Unit) {
        val chords = practiceChords(song.getString("chords"), song.optInt("capo", 0))
        val first = chords.first()
        val choices = ((chords.drop(1) + practiceChords("C G Am D Em"))
            .filter { it != first }.distinct().take(2).map { it.name } + first.name).shuffled()
        val bpm = song.getInt("bpm")
        val pattern = PracticeExercises.pattern(song.getString("pattern"))
        val progression = chords.joinToString(", ") { it.name }
        earSongRound(song.getString("title"), "Which chord opens the progression?", first.name, choices,
            "Progression: $progression. First chord: ${first.instructions()}", bpm, previous = previous) {
            GuitarAudio.renderExercise(it, chords, pattern, List(chords.size) { bpm }, guitar = guitarBank)
        }
    }

    private fun newEarPhrase() {
        val piece = EarQuiz.practicePhrase(preferences.getInt("lastEarPhraseRoot", -1))
        preferences.edit().putInt("lastEarPhraseRoot", piece.notes.first().pitch).apply()
        earMelodyRound(piece, 109, previous = { earSongs() }, fresh = ::newEarPhrase)
    }

    private fun earMelodyRound(piece: Piece, bpm: Int, previous: () -> Unit, fresh: (() -> Unit)? = null) {
        val fingering = piece.fingering()
        val answer = noteName(fingering.notes.first().pitch)
        val choices = (listOf(answer) + (0..11).map(::noteName).filter { it != answer }.shuffled().take(2)).shuffled()
        val phrase = fingering.notes.zip(fingering.positions).take(4).joinToString(". ") { (note, position) ->
            "${noteName(note.pitch)}. ${position.instructions()}"
        }
        val notes = {
            practice(piece, { earMelodyRound(piece, bpm, previous, fresh) }, practiceBpm = bpm)
        }
        earSongRound(piece.title, "Which note starts this ${piece.section.lowercase(Locale.ROOT)}?", answer, choices,
            "$phrase.", bpm, previous, fresh, notes) {
            GuitarAudio.render(it, piece, Part.LEAD, guitarBank)
        }
    }

    private fun earSongRound(title: String, prompt: String, answer: String, choices: List<String>,
                             instructions: String, bpm: Int, previous: () -> Unit, fresh: (() -> Unit)? = null,
                             notePractice: (() -> Unit)? = null, render: (OutputStream) -> Unit) {
        exerciseScreen(title, previous)
        label("Listen to the loop, guess how it starts, then play along.")
        var speed = 1f
        fun play() {
            exercisePlayback(title, loop = true, announceProgress = false, speed = speed, write = render)
        }
        button("Play and loop", primary = true, action = ::play)
        button("Stop loop", action = ::stopExercise)
        val tempo = tempoButtons("Tempo", (bpm * .7).toInt(), range = maxOf(30, (bpm + 1) / 2)..bpm) {
            speed = it / bpm.toFloat()
            playback?.setTempo(speed)
        }
        speed = tempo() / bpm.toFloat()
        label(prompt, heading = true)
        var recognized = false
        for (choice in choices) button(choice) {
            haltExercise()
            if (choice == answer) {
                val message = if (recognized) "You recognized the opening: $answer. Well heard!"
                    else recordAchievement("answer", "You recognized the opening: $answer. Well heard!")
                recognized = true
                setStatus(message)
            } else setStatus("Listen once more and compare. The opening is $answer.")
        }.minHeight = dp(64)
        button("Reveal and hear how to play it") {
            haltExercise()
            setStatus("$answer. $instructions")
        }
        if (notePractice != null) button("Practise notes one at a time", action = notePractice)
        if (fresh != null) button("New practice phrase", action = fresh)
        barPlay = ::play
        barRepeat = ::play
    }

    private fun chordListening() {
        exerciseScreen("Same or different chords", ::earTraining)
        label("Listen to two guitar chords. Decide if they sound the same or different. Then hear their names.")
        val choices = practiceChords("C G D A Am Em")
        fun newPair(): Pair<Chord, Chord> {
            val first = choices.random()
            val second = if (kotlin.random.Random.nextBoolean()) first else choices.filter { it != first }.random()
            return first to second
        }

        var pair = newPair()
        var heardPair = false
        var recognized = false
        fun playPair() {
            val (first, second) = pair
            val example = Piece("Chord comparison", "", "", 3400,
                chords = listOf(Change(first, 450), Change(second, 1900)))
            exercisePlayback(example.title, announceProgress = false, onComplete = { heardPair = true }) {
                GuitarAudio.render(it, example, Part.CHORDS, guitarBank)
            }
        }
        fun answer(same: Boolean) {
            if (!heardPair) {
                setStatus("Play both chords before answering.")
                return
            }
            haltExercise()
            val (first, second) = pair
            val matches = first == second
            val feedback = if (same == matches) {
                val message = if (recognized) "You recognized that pair. Well heard!"
                    else recordAchievement("answer", "You recognized that pair. Well heard!")
                recognized = true
                message
            } else "Listen to the pair again and take your time."
            val result = if (matches) "Both chords were ${first.name}."
                else "The chords were different. First, ${first.name}. Second, ${second.name}."
            setStatus("$feedback $result")
        }
        fun nextPair() {
            haltExercise()
            pair = newPair()
            heardPair = false
            recognized = false
            setStatus("New pair ready. Choose Play both chords.")
        }

        button("Play both chords", primary = true, action = ::playPair)
        button("Same") { answer(true) }
        button("Different") { answer(false) }
        button("Next pair", action = ::nextPair)
        barPlay = ::playPair
        barRepeat = ::playPair
        barNext = ::nextPair
    }

    private fun rhythmListening() {
        exerciseScreen("Copy the rhythm", ::earTraining)
        label("Listen to one bar of guitar. After four count-in clicks, copy the rhythm for one bar over the metronome.")
        val patterns = PracticeExercises.patterns.filterNot { it.arpeggio }
        val chord = practiceChords("C")
        var pattern = patterns.random()
        val tempo = tempoButtons("Listening tempo", 60)
        fun playRhythm(copy: Boolean) {
            val example = pattern
            val bpm = tempo()
            val tempos = List(if (copy) 3 else 1) { bpm }
            exercisePlayback("Copy the rhythm", announceProgress = false) {
                GuitarAudio.renderExercise(it, chord, example, tempos, guitar = guitarBank, strumBars = 1)
            }
        }
        fun nextRhythm() {
            haltExercise()
            pattern = patterns.filter { it != pattern }.random()
            setStatus("New rhythm ready. Choose Play example, then copy.")
        }

        button("Play example, then copy", primary = true) { playRhythm(copy = true) }
        button("Replay example only") { playRhythm(copy = false) }
        button("Hear the strumming pattern") {
            haltExercise()
            setStatus(pattern.counts)
        }
        button("Next rhythm", action = ::nextRhythm)
        button("Stop rhythm", action = ::stopExercise)
        barPlay = { playRhythm(copy = true) }
        barRepeat = { playRhythm(copy = true) }
        barNext = ::nextRhythm
    }

    private fun experimentalRecordings() {
        exerciseScreen("Experimental recordings", ::home)
        label("Find the sung tune is experimental. It estimates guitar notes from a recording.")
        button("Record a melody", primary = true) { recordScreen() }
        button("Open saved recordings", action = ::recordingsScreen)
        button("Melody analysis status") {
            analysisScreen()
            updateAnalysis()
        }
    }

    private fun openDailyPractice(fresh: Boolean = false) {
        val day = java.time.LocalDate.now().toString()
        val previousDay = preferences.getString("dailyPracticeDate", null)
        val previous = preferences.getLong("dailyPracticeNumber", -1)
        val number = if (fresh || day != previousDay) previous + 1 else previous
        preferences.edit().putString("dailyPracticeDate", day).putLong("dailyPracticeNumber", number).apply()
        todayPractice(DailyPractice.routine(number))
    }

    private fun todayPractice(routine: DailyPractice.Routine, step: Int = 0) {
        val titles = listOf("Warm-up", "Chord changes", "Rhythm", "Arpeggio", "Lead practice")
        val newRoutine = { openDailyPractice(fresh = true) }
        if (step == titles.size) {
            exerciseScreen("Practice finished", ::home)
            button("Start a new routine", primary = true, action = newRoutine)
            button("Return home", action = ::home)
            return
        }
        val title = titles[step]
        exerciseScreen(title, ::home)
        val chords = when (step) {
            0 -> listOf(routine.warmup)
            1 -> routine.changes
            2 -> listOf(routine.rhythmChord)
            3 -> listOf(routine.arpeggio)
            else -> emptyList()
        }
        val pattern = when (step) {
            2 -> routine.rhythm
            3 -> PracticeExercises.patterns.last()
            else -> PracticeExercises.patterns.first()
        }
        val instructions = when (step) {
            0 -> "Three minutes. Strum ${routine.warmup.name} gently on each beat."
            1 -> "Three minutes. Change between ${routine.changes.joinToString(" and ") { it.name }} on beat one. Listen for the next chord."
            2 -> "Three minutes. Play ${routine.rhythmChord.name}. ${pattern.counts} Follow the spoken strumming cues."
            3 -> {
                val strings = routine.arpeggio.positions().take(4).joinToString(", ") { it.string.toString() }
                "Three minutes. On ${routine.arpeggio.name}, pick strings $strings. One string per beat."
            }
            else -> "Three minutes. Play ${routine.scaleTitle} over drums and bass. Listen for the scale in the first bar."
        }
        label("Step ${step + 1} of ${titles.size}", heading = true)
        label(instructions)
        var bpm = routine.bpm
        var played = false
        fun start() {
            val scale = if (step == 4) routine.scale else emptyList()
            val bar = PracticeExercises.beatMs(bpm, 4.0)
            val bars = 180_000 / bar
            val tempos = List(bars + if (step == 1) 1 else 0) { bpm }
            val cues = when (step) {
                1 -> chordCues(chords, bpm, bars, countIn = true)
                2 -> PracticeExercises.strumCues(pattern, tempos)
                else -> emptyList()
            }
            played = true
            exercisePlayback(title, cues = cues) {
                GuitarAudio.renderExercise(it, chords, pattern.takeUnless { step == 4 }, tempos,
                    bassRoot = scale.firstOrNull()?.pitch?.minus(12), scale = scale, countIn = step == 1, guitar = guitarBank)
            }
        }
        val next = { todayPractice(routine, step + 1) }
        barPlay = ::start
        barRepeat = ::start
        barNext = next
        barSlower = {
            bpm = (bpm - 10).coerceAtLeast(PracticeExercises.MIN_BPM)
            if (played) start()
            setStatus("$bpm beats per minute.")
        }
        button("Hear instructions") { speak(instructions) }
        button("Start $title", primary = true, action = ::start)
        if (step == 4) button("Hear scale notes and positions") {
            practice(Piece(routine.scaleTitle, "Scale practice", "One octave", 3000, routine.scale),
                { todayPractice(routine, step) })
        }
        button("Repeat step", action = ::start)
        button("I completed this step") {
            haltExercise()
            next()
            setStatus(recordAchievement("practice", "You completed the $title step. Well done."))
        }
        button("Skip step", action = next)
        button("Start a new routine", action = newRoutine)
        button("Finish practice") { todayPractice(routine, titles.size) }
        speak(instructions)
    }

    private fun chordTrainer(previous: () -> Unit = ::home) {
        val symbol = runCatching { ChordLibrary.parse(preferences.getString("practiceChord", "C").orEmpty()) }
            .getOrElse { ChordLibrary.parse("C") }
        chordLesson(symbol, previous, preferences.getInt("practiceChordCapo", 0), practiceHome = true)
    }

    private fun tempoButtons(name: String, initial: Int, tapTempo: Boolean = false,
                             range: IntRange = PracticeExercises.MIN_BPM..PracticeExercises.MAX_BPM,
                             changed: (Int) -> Unit = {}): () -> Int {
        var bpm = initial.coerceIn(range)
        val value = label("$name, $bpm beats per minute", heading = true)
        value.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun update(next: Int) {
            bpm = next.coerceIn(range)
            value.text = "$name, $bpm beats per minute"
            changed(bpm)
        }
        fun step(delta: Int) {
            val next = (bpm + delta).coerceIn(range)
            if (next == bpm) {
                setStatus("$name is already ${if (delta < 0) "at the minimum" else "at the maximum"}. $bpm beats per minute.")
            } else update(next)
        }
        for ((symbol, delta) in listOf("−" to -10, "+" to 10)) {
            addButton(controls, symbol) { step(delta) }.apply {
                contentDescription = "${if (delta < 0) "Decrease" else "Increase"} ${name.lowercase(Locale.ROOT)} by 10 beats per minute"
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
        }
        content.addView(controls, layout(bottom = 10))
        if (tapTempo) {
            var previousTap: Long? = null
            val intervals = ArrayDeque<Long>()
            button("Tap metronome tempo") {
                val now = SystemClock.elapsedRealtime()
                val last = previousTap
                previousTap = now
                if (last == null || now - last !in 250L..2000L) {
                    intervals.clear()
                    setStatus("Tap again in time with the beat.")
                } else {
                    intervals.addLast(now - last)
                    if (intervals.size > 4) intervals.removeFirst()
                    update(kotlin.math.round(60_000 / intervals.average()).toInt())
                }
            }
        }
        return { bpm }
    }

    private fun exerciseScreen(title: String, previous: () -> Unit) {
        stopSpeaking()
        playback?.stop()
        openScreen(title) {
            stopSpeaking()
            playback?.stop()
            previous()
        }
    }

    private fun chordCues(chords: List<Chord>, bpm: Int, bars: Int, countIn: Boolean): List<Pair<Int, String>> {
        val bar = PracticeExercises.beatMs(bpm, 4.0)
        val lead = (bar * 3 / 4).coerceAtMost(1800)
        return List(bars) { index ->
            val time = (index + 1) * bar - lead
            time to chords[(index + if (countIn) 0 else 1) % chords.size].name
        }
    }

    private fun exercisePlayback(title: String, loop: Boolean = false, cues: List<Pair<Int, String>> = emptyList(),
                                 announceProgress: Boolean = true, onComplete: (() -> Unit)? = null,
                                 speed: Float = 1f, write: (OutputStream) -> Unit) {
        val player = playback ?: run { setStatus("Audio is starting. Try again."); return }
        repeatExercise = { exercisePlayback(title, loop, cues, announceProgress, onComplete, speed, write) }
        stopSpeaking()
        player.stop()
        val request = ++playbackRequest
        setStatus(if (announceProgress) "Preparing practice audio." else "")
        worker.execute {
            val file = runCatching { renderTemporary(write) }.getOrNull()
            runOnUiThread {
                if (isDestroyed || request != playbackRequest) file?.delete()
                else if (file == null) setStatus("Could not prepare the practice audio.")
                else {
                    if (announceProgress) setStatus("Practice ready.")
                    var finished = false
                    player.play(file, title, speed, loop, completed = {
                        finished = true
                        if (announceProgress) setStatus("Practice complete.")
                        onComplete?.invoke()
                    })
                    var next = 0
                    var lastPosition = 0
                    val view = status
                    fun cue() {
                        if (isDestroyed || request != playbackRequest || !player.active || finished) return
                        val position = player.positionMs
                        if (loop && position + 100 < lastPosition) next = 0
                        lastPosition = position
                        if (player.playing && next < cues.size && position >= cues[next].first) {
                            val phrase = cues[next++].second
                            if (!playbackGuidance()) {
                                // Advance the cue index silently so enabling guidance resumes at the current beat.
                            } else if (offlineVoice) {
                                tts?.setSpeechRate(preferences.getInt("speechRate", 100) / 100f)
                                val id = "drill-$request-$next"
                                activeCue = id
                                player.duckForCue()
                                if (tts?.speak(phrase, TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS) {
                                    activeCue = null
                                    player.endCue()
                                    setStatus(phrase)
                                }
                            } else setStatus(phrase)
                        }
                        if (loop || next < cues.size) view.postDelayed(::cue, if (player.playing || player.starting) 25 else 100)
                    }
                    if (cues.isNotEmpty()) cue()
                }
            }
        }
    }

    private fun haltExercise() {
        playbackRequest++
        stopSpeaking()
        playback?.stop()
    }

    private fun stopExercise() {
        haltExercise()
        setStatus("Practice stopped.")
    }

    private fun chordDrill(initial: String, previous: () -> Unit, arpeggio: Boolean = false) {
        val title = if (arpeggio) "Arpeggio drill" else "Chord change drill"
        exerciseScreen(title, previous)
        val progression = editField("Chords, for example C G Am F").apply { setText(initial) }
        val tempo = tempoButtons("Tempo", 60)
        val capo = capoButtons()
        val pattern = PracticeExercises.patterns[if (arpeggio) 3 else 0]
        button("Hear chord fingerings") {
            val shapes = runCatching { practiceChords(progression.text.toString(), capo()) }.getOrElse {
                setStatus(it.message.orEmpty())
                return@button
            }
            speak(shapes.distinct().joinToString(" ") { "${it.name}. ${it.instructions()}" })
        }
        if (arpeggio) button("Hear picking order for each chord") {
            val shapes = runCatching { practiceChords(progression.text.toString(), capo()) }.getOrElse {
                setStatus(it.message.orEmpty())
                return@button
            }
            speak(shapes.distinct().joinToString(" ") { chord ->
                val positions = chord.positions()
                val order = (0..3).joinToString(", ") { beat -> "beat ${beat + 1}, string ${positions[beat % positions.size].string}" }
                "${chord.name}. $order."
            })
        }
        button("Hear drill instructions") {
            speak("There is a four beat count-in. Change chords on beat one. ${pattern.counts}")
        }
        val startDrill = button("Start drill", primary = true) {
            val bpm = tempo()
            val chords = runCatching { practiceChords(progression.text.toString(), capo()) }.getOrElse {
                setStatus(it.message.orEmpty())
                return@button
            }
            val bars = minOf(16, maxOf(4, chords.size * 2))
            val cues = chordCues(chords, bpm, bars, countIn = true)
            exercisePlayback(title, cues = cues) { output ->
                GuitarAudio.renderExercise(output, chords, pattern, List(bars + 1) { bpm }, countIn = true, guitar = guitarBank)
            }
        }
        barPlay = { startDrill.performClick() }
        button("Stop drill", action = ::stopExercise)
    }

    private fun rhythmTrainer(previous: () -> Unit = ::home) {
        exerciseScreen("Rhythms", previous)
        for (pattern in PracticeExercises.patterns) button(pattern.title) { rhythmExercise(pattern, previous) }
    }

    private fun rhythmExercise(pattern: PracticeExercises.Pattern, previous: () -> Unit,
                               backTo: () -> Unit = { rhythmTrainer(previous) }) {
        exerciseScreen(pattern.title, backTo)
        label(pattern.counts)
        button("Speak strumming counts") { speak(pattern.counts) }
        val start = tempoButtons("Starting tempo", 60, tapTempo = true)
        val goal = tempoButtons("Target tempo", 80)
        label("The metronome increases by 5 beats per minute every two bars and plays two bars at the target.")
        button("Start steady practice") {
            val bpm = start()
            val tempos = listOf(bpm)
            exercisePlayback(pattern.title, loop = true, cues = PracticeExercises.strumCues(pattern, tempos)) { output ->
                GuitarAudio.renderExercise(output, practiceChords("C"), pattern, tempos, guitar = guitarBank)
            }
        }
        val ramp = button("Start speed ramp", primary = true) {
            val first = start()
            val last = goal()
            if (last < first) {
                setStatus("Choose a target tempo at or above the starting tempo.")
                return@button
            }
            val tempos = ((first until last step 5).toList() + last).flatMap { listOf(it, it) }
            exercisePlayback(pattern.title, cues = PracticeExercises.strumCues(pattern, tempos)) { output ->
                GuitarAudio.renderExercise(output, practiceChords("C"), pattern, tempos, guitar = guitarBank)
            }
        }
        barPlay = { ramp.performClick() }
        button("Stop metronome", action = ::stopExercise)
    }

    private fun leadTrainer(previous: () -> Unit = ::home, initialKey: String = "A", initialMode: Int = 1) {
        exerciseScreen("Lead practice", previous)
        val key = editField("Key, for example A, F sharp as F#, or B flat as Bb").apply { setText(initialKey) }
        val names = listOf("Major pentatonic", "Minor pentatonic", "Major scale", "Natural minor scale")
        var mode = initialMode
        val selector = button(names[mode]) {}
        selector.setOnClickListener {
            mode = (mode + 1) % names.size
            selector.text = names[mode]
            setStatus(names[mode])
        }
        val tempo = tempoButtons("Backing tempo", 75)
        fun openScale(backing: Boolean) {
            val bpm = tempo()
            val notes = runCatching { PracticeExercises.scale(key.text.toString(), mode) }.getOrElse {
                setStatus(it.message.orEmpty())
                return
            }
            val tonic = noteName(notes.first().pitch)
            val quality = names[mode].lowercase(Locale.ROOT)
            if (backing) {
                leadBacking(notes, "$tonic $quality", bpm) { leadTrainer(previous, key.text.toString(), mode) }
            } else {
                val piece = Piece("$tonic $quality", "Scale practice", "One octave",
                    notes.size * 500, notes)
                practice(piece, { leadTrainer(previous, key.text.toString(), mode) })
            }
        }
        button("Play scale with drums and bass", primary = true) { openScale(true) }
        button("Hear scale notes and finger positions") { openScale(false) }
        button("Stop backing", action = ::stopExercise)
    }

    private fun leadBacking(notes: List<Note>, title: String, bpm: Int, previous: () -> Unit) {
        exerciseScreen(title, previous)
        val positions = finger(notes).positions
        var current = 0
        fun instruction() = "${noteName(notes[current].pitch)}. ${positions[current].instructions()}."
        val selected = label(instruction())
        fun preview() {
            val position = positions[current]
            val description = instruction()
            audition(description, completed = { speakPosition(position, description) }) {
                Piece(title, "Scale practice", "Selected note", 500, listOf(Note(position.pitch(), 0, 450)))
            }
        }
        val playBacking = button("Play scale, drums and bass", primary = true) {
            exercisePlayback(title, loop = true) {
                GuitarAudio.renderExercise(it, emptyList(), null, List(8) { bpm }, notes.first().pitch - 12, notes)
            }
        }
        button("Stop backing", action = ::stopExercise)
        button("Play note and speak position") { preview() }
        barPlay = { playBacking.performClick() }
        val nextNote = button("Next scale note") {
            current = (current + 1) % notes.size
            selected.text = instruction()
            preview()
        }
        barNext = { nextNote.performClick() }
        button("Previous scale note") {
            current = Math.floorMod(current - 1, notes.size)
            selected.text = instruction()
            preview()
        }
    }

    private fun manualSongLibrary() {
        exerciseScreen("My songs", ::home)
        button("Dooron Dooron — teacher practice", primary = true, action = ::teacherSong).minHeight = dp(68)
        button("Add a chord progression", primary = true, action = ::manualSongEditor)
        label("Practice songs", heading = true)
        for (piece in Catalog.songs) button(piece.title) { practice(piece, ::manualSongLibrary) }
        val songs = JSONArray(preferences.getString("manualSongs", "[]") ?: "[]")
        if (songs.length() > 0) label("Your chord progressions", heading = true)
        for (index in 0 until songs.length()) {
            val song = songs.getJSONObject(index)
            val title = song.getString("title")
            button("Open $title") { manualSong(song) }
            button("Delete $title") {
                android.app.AlertDialog.Builder(this).setTitle("Delete $title?")
                    .setNegativeButton("Cancel", null).setPositiveButton("Delete") { _, _ ->
                        songs.remove(index)
                        preferences.edit().putString("manualSongs", songs.toString()).apply()
                        manualSongLibrary()
                        setStatus("Deleted $title.")
                    }.show()
            }
        }
    }

    private fun teacherSong() {
        exerciseScreen("Dooron Dooron — teacher practice", ::manualSongLibrary)
        label("Capo on fret four. Start with one chord or one picking cycle.")
        label("Practice timing starts at 60 beats per minute. The sheet gives no tempo or note durations. These are practice timings.")
        label("Chord shapes are candidates matched to the named chords and picking strings. G5maj7 uses the provisional major-seventh shape with its third omitted.")
        button("Start with one intro picking cycle", primary = true) {
            teacherSection(TeacherSong.Section("One intro picking cycle", listOf(TeacherSong.sections.first().steps.first())))
        }
        button("Practise the song's chords") { teacherChords() }
        for (section in TeacherSong.sections) button(section.title) { teacherSection(section) }
        button("Play the complete sheet") {
            teacherSection(TeacherSong.Section("Complete Dooron Dooron sheet", TeacherSong.sections.flatMap { it.steps }))
        }
    }

    private fun teacherChords() {
        exerciseScreen("Dooron Dooron chords", ::teacherSong)
        for (symbol in TeacherSong.symbols) button(symbol) {
            val chord = TeacherSong.chord(symbol)
            chordLesson(checkNotNull(chord.symbol), ::teacherChords, TeacherSong.CAPO, shapeOverride = chord)
        }
    }

    private fun teacherSection(section: TeacherSong.Section) {
        exerciseScreen(section.title, ::teacherSong)
        label("Capo four. Pick six notes as six equal subdivisions over three beats. A sweep goes down across the sounding strings.")
        var bpm = 60
        var loop = false
        var activeStep = 0
        var renderedBpm = bpm
        var playingTeacherAudio = false
        var playingSection = false
        val stepInfo = label("", heading = true)
        stepInfo.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        fun updateStep() {
            val step = section.steps[activeStep]
            stepInfo.text = "Step ${activeStep + 1} of ${section.steps.size}. ${step.symbol}. ${step.pattern.spoken}."
        }
        fun play(target: TeacherSong.Section, repeat: Boolean) {
            val renderBpm = bpm
            renderedBpm = renderBpm
            playingTeacherAudio = true
            playingSection = target === section
            val prepared = TeacherSong.prepare(target, renderBpm)
            exercisePlayback(target.title, loop = repeat, cues = prepared.cues,
                onComplete = { playingTeacherAudio = false; playingSection = false }) {
                GuitarAudio.renderPickedPractice(it, prepared.piece, renderBpm, guitarBank)
            }
        }
        button("Play this picking cycle", primary = true) {
            play(TeacherSong.Section(section.title, listOf(section.steps[activeStep])), repeat = false)
        }
        button("Hear fingering and picking instructions") {
            haltExercise()
            val step = section.steps[activeStep]
            speak("${step.symbol}. ${TeacherSong.chord(step.symbol).instructions()} ${step.pattern.spoken}.")
        }
        button("Play this chord's bass note") {
            playingTeacherAudio = false
            playingSection = false
            val chord = TeacherSong.chord(section.steps[activeStep].symbol)
            val bass = chord.positions().first()
            val relative = bass.copy(fret = bass.fret - TeacherSong.CAPO)
            audition("Bass note", completed = { speakPosition(relative,
                "${noteName(bass.pitch())}. ${relative.instructions()}. Relative to capo four.") }) {
                Piece("Bass", "", "", 750, listOf(Note(bass.pitch(), 0, 650)))
            }
        }
        tempoButtons("Practice tempo", bpm) {
            bpm = it
            if (playingTeacherAudio && playback?.active == true) playback?.setTempo(bpm / renderedBpm.toFloat())
        }
        button("Play this section") { play(section, loop) }
        content.addView(CheckBox(this).apply {
            text = "Loop this section"
            textSize = 17f
            minHeight = dp(54)
            setOnCheckedChangeListener { _, checked ->
                loop = checked
                if (playingSection && playback?.active == true) playback?.setLoop(checked)
            }
        }, layout())
        fun next() {
            playingTeacherAudio = false
            playingSection = false
            haltExercise()
            if (activeStep < section.steps.lastIndex) activeStep++
            else setStatus("You reached the last step. Repeat it whenever you like.")
            updateStep()
        }
        button("I completed this picking cycle") {
            haltExercise()
            val message = recordAchievement("practice", "You completed a picking cycle. That is a step forward.")
            next()
            setStatus(message)
        }
        button("Next picking cycle", action = ::next)
        button("Previous picking cycle") {
            haltExercise()
            activeStep = (activeStep - 1).coerceAtLeast(0)
            updateStep()
        }
        button("Stop practice", action = ::stopExercise)
        barPlay = { play(section, loop) }
        barRepeat = { play(TeacherSong.Section(section.title, listOf(section.steps[activeStep])), false) }
        barNext = ::next
        updateStep()
    }

    @Synchronized
    private fun recordAchievement(kind: String, encouragement: String): String {
        val day = java.time.LocalDate.now().toString()
        val key = "achievement.$day.$kind"
        val count = preferences.getInt(key, 0) + 1
        preferences.edit().putInt(key, count).apply()
        val noun = when (kind) {
             "match" -> if (count == 1) "confirmed guitar match" else "confirmed guitar matches"
            "answer" -> if (count == 1) "correct listening answer" else "correct listening answers"
            else -> if (count == 1) "practice step completed" else "practice steps completed"
        }
        return "$encouragement Today you have $count $noun."
    }

    private fun practiceProgress() {
        val day = java.time.LocalDate.now().toString()
        val practice = preferences.getInt("achievement.$day.practice", 0)
        val matches = preferences.getInt("achievement.$day.match", 0)
        val answers = preferences.getInt("achievement.$day.answer", 0)
        val summary = if (practice + matches + answers == 0) "Start with one small step. You can repeat it at your own pace."
            else "Today: $practice practice steps completed, $matches confirmed guitar matches, and $answers correct listening answers."
        button("Hear my progress") { speak(summary) }
    }

    private fun manualSongEditor() {
        exerciseScreen("Add a chord progression", ::manualSongLibrary)
        val title = editField("Song title")
        val chords = editField("Chords, one per bar. For example C G Am F")
        val tempo = tempoButtons("Tempo", 75)
        val capo = capoButtons()
        val pattern = editField("Strumming pattern").apply { setText("D-D-D-D-") }
        label("Type eight positions for one bar. D means down, U means up, and a dash means rest. For fingerpicking, type arp.")
        button("Save song", primary = true) {
            val name = title.text.toString().trim().take(80)
            if (name.isBlank()) {
                setStatus("Enter a song title.")
                return@button
            }
            val bpm = tempo()
            val symbols = chords.text.toString().trim()
            val strokes = runCatching {
                practiceChords(symbols, capo())
                PracticeExercises.pattern(pattern.text.toString()).strokes
            }.getOrElse {
                setStatus(it.message.orEmpty())
                return@button
            }
            val song = JSONObject().put("title", name).put("chords", symbols).put("bpm", bpm).put("pattern", strokes).put("capo", capo())
            val songs = JSONArray(preferences.getString("manualSongs", "[]") ?: "[]").put(song)
            preferences.edit().putString("manualSongs", songs.toString()).apply()
            manualSong(song)
            setStatus("Saved $name.")
        }
    }

    private fun manualSong(song: JSONObject) {
        val title = song.getString("title")
        exerciseScreen(title, ::manualSongLibrary)
        val chords = practiceChords(song.getString("chords"), song.optInt("capo", 0))
        val pattern = PracticeExercises.pattern(song.getString("pattern"))
        val tempo = tempoButtons("Practice tempo", song.getInt("bpm"))
        label(chords.joinToString(". ") { it.name })
        val capo = song.optInt("capo", 0)
        label(if (capo == 0) "No capo" else "Capo at fret $capo. Chord names describe the shapes before transposition.")
        label(pattern.counts)
        val playSong = button("Play and loop progression", primary = true) {
            val bpm = tempo()
            exercisePlayback(title, loop = true, cues = chordCues(chords, bpm, chords.size, countIn = false)) {
                GuitarAudio.renderExercise(it, chords, pattern, List(chords.size) { bpm }, guitar = guitarBank)
            }
        }
        barPlay = { playSong.performClick() }
        button("Stop progression", action = ::stopExercise)
        for (chord in chords.distinct()) button("Speak ${chord.name} fingering") {
            speak("${chord.name}. ${chord.instructions()}")
        }
        for (chord in chords.distinct()) button("Practise ${chord.name} and bass") {
            chordLesson(checkNotNull(chord.symbol), { manualSong(song) }, chord.capo)
        }
    }

    private fun addSong() {
        openScreen("Add a song", ::home)
        button("Say a song title", primary = true) {
            try {
                startActivityForResult(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_PROMPT, "Say the song title"), VOICE_SEARCH)
            } catch (_: ActivityNotFoundException) {
                setStatus("Voice search is unavailable. Choose Type a song title.")
            }
        }
        button("Type a song title") { searchSongTitle("") }
        button("Browse built-in lessons") { songs() }
        button("Import a MIDI file") { pickMidi() }
    }

    private fun searchSongTitle(initial: String) = songs(initial)

    private fun songs(initial: String = "") {
        openScreen("Find a song lesson", ::addSong)
        val query = editField("Song title or artist").apply { setText(initial) }
        lateinit var results: LinearLayout

        fun update() {
            val input = query.text.toString().trim()
            val saved = readSaved()
            val lessons = Catalog.songs.map { it to null } + (0 until saved.length()).map { index ->
                val entry = saved.getJSONObject(index)
                val source = entry.optString("midiSource").takeIf { it.isNotEmpty() }?.let(Uri::parse)
                deserialize(entry) to source
            }
            val matches = lessons.filter { (piece, _) ->
                EarSongCatalog.matches(input, piece.title, piece.credit, piece.section)
            }
            results.removeAllViews()
            for ((piece, source) in matches) {
                addButton(results, "Practice ${piece.title}. ${piece.section}") {
                    practice(piece, { songs(input) }, midiSource = source)
                }
            }
            if (input.isNotEmpty()) {
                if (matches.isEmpty()) {
                    addLabel(results, "No playable lesson for this title in your library or the built-in catalog.",
                        16, false, INK)
                    addLabel(results, "Record yourself humming or playing one short phrase to try a guitar estimate.",
                        16, false, MUTED)
                    addButton(results, "Record a phrase") { recordScreen({ songs(input) }) }
                }
                addButton(results, "Open YouTube reference for $input") { searchYouTube(input) }
                setStatus(when (matches.size) {
                    0 -> "No lesson found."
                    1 -> "One lesson found."
                    else -> "${matches.size} lessons found."
                })
            } else {
                setStatus("")
            }
        }

        fun search() {
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(query.windowToken, 0)
            update()
        }

        button("Search lessons", primary = true) { search() }
        voiceSearchButton(query, ::search)
        query.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_SEARCH) false else {
                search()
                true
            }
        }
        results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(results, layout())
        update()
    }

    private fun searchYouTube(query: String) {
        val uri = Uri.parse("https://www.youtube.com/results").buildUpon().appendQueryParameter("search_query", query).build()
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: ActivityNotFoundException) {
            setStatus("There is no browser or YouTube app available to open this search.")
        }
    }

    private fun lessons() {
        openScreen("Chords and techniques", ::home)
        label("Guitar techniques", 22, heading = true, color = INK)
        for (piece in Catalog.techniques) button(piece.title) { practice(piece, ::lessons) }
        button("Find a chord", primary = true) { chords() }
    }

    private fun capoButtons(initial: Int = 0): () -> Int {
        var capo = initial.coerceIn(0, 7)
        val value = label(if (capo == 0) "No capo" else "Capo at fret $capo")
        value.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        fun update(change: Int) {
            capo = (capo + change).coerceIn(0, 7)
            value.text = if (capo == 0) "No capo" else "Capo at fret $capo"
        }
        button("Capo minus one fret") { update(-1) }
        button("Capo plus one fret") { update(1) }
        return { capo }
    }

    private fun practiceChords(input: String, capo: Int = 0): List<Chord> =
        PracticeExercises.chords(input, capo).map { chord ->
            val symbol = checkNotNull(chord.symbol)
            val shapes = ChordLibrary.shapes(symbol)
            val index = preferences.getInt("openChordShape.${symbol.text}", 0).coerceIn(shapes.indices)
            shapes[index].copy(capo = capo)
        }

    private fun chords(previous: () -> Unit = ::lessons) {
        chordGroups(previous) { symbol -> chordLesson(symbol, previous) }
    }

    private fun chordGroups(previous: () -> Unit, choose: (ChordLibrary.Symbol) -> Unit) {
        exerciseScreen("Choose a chord group", previous)
        label("Open-string and low-position shapes without a barre are offered first.")
        val roots = listOf("C", "C sharp or D flat", "D", "D sharp or E flat", "E", "F",
            "F sharp or G flat", "G", "G sharp or A flat", "A", "A sharp or B flat", "B")
        for ((root, name) in roots.withIndex()) button("$name chords", primary = true) {
            chordGroup(root, name, { chordGroups(previous, choose) }, choose)
        }.minHeight = dp(64)
        button("Search all chords") {
            chordSearch({ chordGroups(previous, choose) }, choose)
        }
    }

    private fun chordGroup(root: Int, name: String, previous: () -> Unit, choose: (ChordLibrary.Symbol) -> Unit) {
        exerciseScreen("$name chords", previous)
        for (symbol in ChordLibrary.symbols.filter { it.root == root }) {
            button("${symbol.text}. ${symbol.family.title}") { choose(symbol) }.minHeight = dp(64)
        }
    }

    private fun chordSearch(previous: () -> Unit, choose: (ChordLibrary.Symbol) -> Unit) {
        exerciseScreen("Search chords and arpeggios", previous)
        val query = editField("Say or type a search, for example search G major chords or G major arpeggios")
        val results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun show() {
            val matches = ChordLibrary.search(query.text.toString())
            results.removeAllViews()
            for (symbol in matches) addButton(results, "${symbol.text}. ${symbol.name}") {
                choose(symbol)
            }.minHeight = dp(64)
            setStatus(when (matches.size) {
                0 -> "No chords found. Try Cdim7, C minor ninth, or D/F sharp."
                1 -> "One chord found."
                else -> "${matches.size} related chords and arpeggios found."
            })
        }
        fun search() {
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(query.windowToken, 0)
            show()
        }
        button("Search chords and arpeggios", primary = true, action = ::search)
        voiceSearchButton(query, ::search)
        query.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_SEARCH) false else {
                search()
                true
            }
        }
        content.addView(results, layout())
    }

    private fun chordLesson(symbol: ChordLibrary.Symbol, previous: () -> Unit, capo: Int = 0,
                            practiceHome: Boolean = false, shapeOverride: Chord? = null) {
        exerciseScreen(if (practiceHome) "Chord practice" else symbol.name, previous)
        if (practiceHome) button("Choose a chord", primary = true) {
            chordGroups(::chordTrainer) { selected ->
                preferences.edit().putString("practiceChord", selected.text).apply()
                chordTrainer()
            }
        }
        val screen = status
        setStatus("Loading chord shapes.")
        worker.execute {
            val result = runCatching { shapeOverride?.let { listOf(it.copy(capo = 0)) } ?: ChordLibrary.shapes(symbol) }
            runOnUiThread {
                if (isDestroyed || status !== screen) return@runOnUiThread
                val shapes = result.getOrElse { setStatus(it.message ?: "No playable shape found."); return@runOnUiThread }
                var index = preferences.getInt("openChordShape.${symbol.text}", 0).coerceIn(shapes.indices)
                val shapeInfo = label("", heading = true)
                shapeInfo.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                fun current() = shapes[index].copy(capo = capo)
                fun summary(): String {
                    val chord = current()
                    val bass = chord.positions().minBy { it.pitch() }
                    return "Shape ${index + 1} of ${shapes.size}. ${ChordLibrary.shapeDescription(chord)}. Written shape ${symbol.name}. " +
                        (if (capo > 0) "Capo $capo. Sounding root ${noteName(symbol.root + capo)}. " else "") +
                        "Sounding bass ${noteName(bass.pitch())}. " +
                        (if (capo > 0) "All fret instructions are relative to the capo. " else "") +
                        (if (symbol.provisional) "Provisional G5maj7 interpretation. " else "") +
                        (if (chord.omitted.isNotEmpty()) "Omitted tones ${chord.omitted.joinToString(", ", transform = ::noteName)}." else "")
                }
                var arpeggioPlaying = false
                fun playChord() {
                    arpeggioPlaying = false
                    barRepeat = ::playChord
                    val chord = current()
                    exercisePlayback(chord.name, announceProgress = false) {
                        GuitarAudio.render(it, Piece(chord.name, "", "", 2200,
                            chords = listOf(Change(chord, 200))), Part.CHORDS, guitarBank)
                    }
                }
                button("Play chord", primary = true, action = ::playChord)
                var arpeggioLoop = false
                var arpeggioBpm = 60
                var renderedArpeggioBpm = 60
                fun playArpeggio() {
                    barRepeat = ::playArpeggio
                    renderedArpeggioBpm = arpeggioBpm
                    val chord = current()
                    val piece = PracticeExercises.arpeggio(chord, arpeggioBpm)
                    arpeggioPlaying = true
                    exercisePlayback(piece.title, loop = arpeggioLoop, announceProgress = false,
                        onComplete = { arpeggioPlaying = false }) {
                        GuitarAudio.render(it, piece, Part.LEAD, guitarBank)
                    }
                }
                button("Play arpeggio", action = ::playArpeggio)
                content.addView(CheckBox(this).apply {
                    text = "Loop arpeggio"
                    textSize = 17f
                    minHeight = dp(54)
                    setOnCheckedChangeListener { _, checked ->
                        arpeggioLoop = checked
                        if (arpeggioPlaying && playback?.active == true) playback?.setLoop(checked)
                    }
                }, layout())
                tempoButtons("Arpeggio tempo", arpeggioBpm) { bpm ->
                    arpeggioBpm = bpm
                    if (arpeggioPlaying && playback?.active == true)
                        playback?.setTempo(bpm / renderedArpeggioBpm.toFloat())
                }
                button("Hear arpeggio picking order") {
                    haltExercise()
                    arpeggioPlaying = false
                    val positions = current().positions()
                    val order = positions + positions.drop(1).dropLast(1).asReversed()
                    val instructions = order.joinToString(". ") { position ->
                        position.copy(fret = position.fret - capo).instructions()
                    }
                    val message = "Pick one string per beat. $instructions." +
                        if (capo > 0) " Fret numbers are relative to capo $capo." else ""
                    if (useClips()) speakPhrases(order.flatMap { voiceClips.position(it.copy(fret = it.fret - capo)) })
                    else speak(message)
                }
                button("Stop arpeggio") {
                    arpeggioPlaying = false
                    stopExercise()
                }
                button("Hear fingering") {
                    haltExercise()
                    val instruction = "${summary()} ${current().instructions()}"
                    if (useClips()) speakPhrases(instruction.split(". ")) else speak(instruction)
                }
                button("Play bass note") {
                    arpeggioPlaying = false
                    val chord = current()
                    val bass = chord.positions().minBy { it.pitch() }
                    val relative = bass.copy(fret = bass.fret - capo)
                    val message = "${noteName(bass.pitch())}. ${relative.instructions()}." +
                        if (capo > 0) " Relative to capo $capo." else ""
                    audition("Bass note", completed = {
                        if (useClips()) speakPhrases(listOf(noteName(bass.pitch())) + voiceClips.position(relative))
                        else speakPosition(relative, message)
                    }) {
                        Piece("Bass note", "", "", 750, listOf(Note(bass.pitch(), 0, 650)))
                    }
                }
                fun nextShape() {
                    arpeggioPlaying = false
                    haltExercise()
                    index = (index + 1) % shapes.size
                    preferences.edit().putInt("openChordShape.${symbol.text}", index).apply()
                    shapeInfo.text = summary()
                }
                button("Next shape", action = ::nextShape).isEnabled = shapes.size > 1
                if (shapeOverride == null) button("Change capo") { chordLessonCapo(symbol, previous, capo, practiceHome) }
                button("Test this chord") {
                    chordTest(current(), { chordLesson(symbol, previous, capo, practiceHome, shapeOverride) })
                }
                button("I completed this chord practice") {
                    haltExercise()
                    setStatus(recordAchievement("practice", "You made time to practise this chord. Well done."))
                }
                button("I completed this arpeggio practice") {
                    arpeggioPlaying = false
                    haltExercise()
                    setStatus(recordAchievement("practice", "You completed an arpeggio practice step. Keep that small win."))
                }
                button("Stop chord and speech", action = ::stopExercise)
                if (practiceHome) {
                    button("Chord change drill") { chordDrill("C G Am F", ::chordTrainer) }
                    button("Arpeggio drill") { chordDrill("C Am", ::chordTrainer, arpeggio = true) }
                }
                barPlay = ::playChord
                barRepeat = ::playChord
                barNext = ::nextShape
                setStatus("")
                shapeInfo.text = summary()
            }
        }
    }

    private fun chordLessonCapo(symbol: ChordLibrary.Symbol, previous: () -> Unit, capo: Int,
                                practiceHome: Boolean) {
        exerciseScreen("Choose capo", { chordLesson(symbol, previous, capo, practiceHome) })
        val selected = capoButtons(capo)
        button("Use this capo", primary = true) {
            if (practiceHome) preferences.edit().putInt("practiceChordCapo", selected()).apply()
            chordLesson(symbol, previous, selected(), practiceHome)
        }
    }

    private fun practice(piece: Piece, previous: () -> Unit, recording: RecordingLibrary.Recording? = null,
                         midiSource: Uri? = null, sungSource: RecordingAnalysis.Request? = null,
                         practiceBpm: Int? = null) {
        playback?.stop()
        openScreen(piece.title) {
            playback?.stop()
            previous()
        }
        val fingered = piece.fingering()
        val notes = fingered.notes
        val midi = piece.credit == MIDI_CREDIT
        val audioPiece = if (midi) MidiImport.forPlayback(piece) else piece
        label("${piece.credit} · ${piece.section}", 16)
        if (piece.detail.isNotBlank()) label(piece.detail)
        if (piece.credit == MIC_CREDIT || piece.credit == STEM_CREDIT) {
            if (sungSource != null) label("Estimated sung tune. Compare it with the original section.")
            else label("Estimated melody with the audio’s note timing.")
            if (sungSource == null && notes.any { it.uncertain }) label("Some notes have low confidence. Check the melody by ear.")
        }
        if (notes.isNotEmpty() && piece.technique == null) {
            button("Practise with listening", primary = true) {
                listeningPractice(piece) { practice(piece, previous, recording, midiSource, sungSource, practiceBpm) }
            }.minHeight = dp(64)
        }
        if (fingered.octaveShift != 0) label("The melody was moved by ${fingered.octaveShift / 12} octave(s) for guitar.")
        if (notes.size < piece.notes.size) label("Some notes were outside the guitar range and were omitted.")

        val parts = when {
            notes.isEmpty() -> listOf(Part.CHORDS)
            piece.chords.isEmpty() -> listOf(Part.LEAD)
            else -> listOf(Part.BOTH, Part.LEAD, Part.CHORDS)
        }
        if (notes.isEmpty() && piece.chords.size == 1) {
            val chord = piece.chords.first().chord
            button("Speak ${chord.name} fingering", primary = true) { speak("${chord.name}. ${chord.instructions()}") }
            button("Test my chord") { chordTest(chord, { practice(piece, previous) }) }
            label(chord.instructions())
        }
        var part = parts.first()
        var tempo = 1f
        var looping = false
        var metronomeBpm: Int? = null
        var preparing = false
        var comparing = false
        var heardGuitar = false
        var savePreview: Button? = null
        fun playLabel() = if (sungSource != null) "Play guitar phrase" else "Play ${part.label.lowercase()}"
        fun renderAndPlay(targetPiece: Piece, renderPart: Part, preview: Boolean = false, completed: (() -> Unit)? = null) {
            val service = playback
            if (service == null) {
                setStatus("Audio is starting. Try Play again in a moment.")
                return
            }
            preparing = !preview
            val request = ++playbackRequest
            comparing = false
            service.stop()
            worker.execute {
                val file = runCatching {
                    renderTemporary { GuitarAudio.render(it, targetPiece, renderPart, guitarBank) }
                }.getOrNull()
                runOnUiThread {
                    if (request != playbackRequest || isDestroyed) {
                        file?.delete()
                    } else {
                        preparing = false
                        if (file != null) {
                            service.play(file, targetPiece.title, tempo, looping && !preview, preview, completed)
                            if (!preview) service.setMetronome(metronomeBpm)
                        } else {
                            setStatus("The practice audio could not be generated. Try again.")
                        }
                        refreshPlayback?.invoke()
                    }
                }
            }
        }
        val play = button(playLabel(), primary = true) {
            val service = playback
            when {
                service == null || service.previewing || !service.active -> renderAndPlay(audioPiece, part)
                service.playing || service.starting -> service.pause()
                else -> service.resume()
            }
        }
        barPlay = { play.performClick() }
        refreshPlayback = {
            play.isEnabled = !preparing
            val guitarPlaying = playback?.let { !it.previewing && it.playing } == true
            if (guitarPlaying) heardGuitar = true
            savePreview?.isEnabled = sungSource == null || heardGuitar
            val next = when {
                preparing -> "Preparing guitar audio"
                playback?.let { !it.previewing && (it.playing || it.starting) } == true -> "Pause"
                else -> playLabel()
            }
            if (play.text.toString() != next) play.text = next
        }

        if (sungSource != null) button("Play original section") {
            if (comparing && playback?.let { it.previewing && (it.playing || it.starting) } == true) {
                playback?.stop()
            } else {
                preparing = false
                comparing = true
                playOriginalSection(sungSource)
            }
        }

        if (parts.size > 1) {
            val partButton = button("Playback mode: Both") {}
            partButton.setOnClickListener {
                part = parts[(parts.indexOf(part) + 1) % parts.size]
                playbackRequest++
                preparing = false
                playback?.stop()
                partButton.text = "Playback mode: ${part.label}"
                refreshPlayback?.invoke()
                setStatus("Playback mode ${part.label}.")
            }
        }
        if (recording == null && piece.credit != MIC_CREDIT && piece.credit != STEM_CREDIT && !midi) {
            // Catalog exercises use 550 ms beats. Scale demonstrations use 500 ms beats.
            val baseBpm = practiceBpm ?: if (piece.credit == "Scale practice") 120 else 109
            tempoButtons("Tempo", baseBpm) { bpm ->
                tempo = bpm / baseBpm.toFloat()
                if (!comparing && playback?.previewing != true) playback?.setTempo(tempo)
            }
        } else {
            val tempoStatus = label("Tempo 100 percent")
            tempoStatus.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            fun updateTempo(change: Int) {
                tempo = (tempo + change / 100f).coerceIn(.5f, 1.2f)
                tempoStatus.text = "Tempo ${kotlin.math.round(tempo * 100).toInt()} percent"
                if (!comparing) playback?.setTempo(tempo)
            }
            button("Slower, 10 percent") { updateTempo(-10) }
            button("Faster, 10 percent") { updateTempo(10) }
        }
        content.addView(CheckBox(this).apply {
            text = "Loop this section"
            textSize = 17f
            minHeight = dp(48)
            setOnCheckedChangeListener { _, checked ->
                looping = checked
                playback?.setLoop(checked)
            }
        }, layout(bottom = 12))

        val metronome = Switch(this).apply {
            text = "Metronome"
            minHeight = dp(48)
        }
        content.addView(metronome, layout(bottom = 8))
        fun updateMetronome(bpm: Int) {
            metronomeBpm = bpm.takeIf { metronome.isChecked }
            if (!comparing && !preparing) playback?.setMetronome(metronomeBpm)
        }
        val metronomeTempo = tempoButtons("Metronome tempo", 90, tapTempo = true, changed = ::updateMetronome)
        metronome.setOnCheckedChangeListener { _, _ -> updateMetronome(metronomeTempo()) }

        if (piece.detail.isNotBlank()) button("Speak technique instructions") {
            val technique = piece.technique
            if (technique == null || !useClips()) speak(piece.detail)
            else speakPhrases(listOf(technique.label, piece.detail))
        }

        if (notes.isNotEmpty() && piece.technique == null) {
            label("Lead notes", 22, heading = true, color = INK)
            var noteIndex = 0
            fun leadInstruction(index: Int): String {
                val note = notes[index]
                val confidence = if (note.uncertain) " Low confidence." else ""
                val name = if (midi) midiPitch(note.pitch) else noteName(note.pitch)
                return "Note ${index + 1} of ${notes.size}. $name. ${fingered.positions[index].instructions()}.$confidence"
            }
            val instruction = label(leadInstruction(noteIndex), 18, color = INK)
            instruction.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
            fun playSelectedNote() {
                stopSpeaking()
                val note = notes[noteIndex].copy(startMs = 0, lengthMs = 550)
                val preview = Piece("Note ${noteIndex + 1}. ${noteName(note.pitch)}", piece.credit,
                    piece.section, note.lengthMs, listOf(note), maxFret = piece.maxFret)
                val index = noteIndex
                renderAndPlay(preview, Part.LEAD, preview = true) {
                    speakPosition(fingered.positions[index], leadInstruction(index))
                }
            }
            button("Previous lead note") {
                if (noteIndex > 0) {
                    noteIndex--
                    instruction.text = leadInstruction(noteIndex)
                    playSelectedNote()
                } else setStatus("You are at the first note.")
            }
            val nextNote = button("Next lead note") {
                if (noteIndex < notes.lastIndex) {
                    noteIndex++
                    instruction.text = leadInstruction(noteIndex)
                    playSelectedNote()
                } else setStatus("End of lead notes.")
            }
            barNext = { nextNote.performClick() }
            button("Play selected note") { playSelectedNote() }
            button("Speak lead notes") {
                if (!preparing) playbackRequest++
                if (playback?.previewing == true) playback?.stop()
                if (useClips()) speakPhrases(fingered.positions.flatMap(voiceClips::position))
                else speak(notes.indices.joinToString(" ") { leadInstruction(it) })
            }
            button("Stop speaking lead notes") {
                stopSpeaking()
                setStatus("Stopped speaking.")
            }
        }
        if (piece.chords.isNotEmpty() && (notes.isNotEmpty() || piece.chords.size > 1)) {
            label("Chord changes", 22, heading = true, color = INK)
            for (change in piece.chords) {
                val seconds = String.format(Locale.US, "%.1f", change.startMs / 1000.0)
                label("${change.chord.name}, at $seconds seconds. ${change.chord.instructions()}")
                button("Speak ${change.chord.name} fingering") { speak("${change.chord.name}. ${change.chord.instructions()}") }
            }
        }
        if (piece.detail.isBlank() && piece.credit != MIDI_CREDIT) {
            if (sungSource != null) label("Play the guitar phrase to enable Save for practice.", 16)
            savePreview = button("Save for practice") {
                save(piece)
                setStatus("Saved for practice.")
            }
            savePreview.isEnabled = sungSource == null || heardGuitar
        }
        button("Export generated guitar audio") {
            val selectedPart = part
            exportWave("${piece.title} - ${selectedPart.label.lowercase()}") { destination ->
                GuitarAudio.render(destination, audioPiece, selectedPart, guitarBank)
            }
        }
        if (midiSource != null) button("Export all MIDI tracks as one WAV") {
            exportAllMidi(piece.title) {
                checkNotNull(contentResolver.openInputStream(midiSource)).use(MidiImport::read)
            }
        }
        if (recording != null) {
            button("Open original recording") { recordingDetail(recording) }
            button("Export microphone recording") { exportRecording(recording) }
        }
        refreshPlayback?.invoke()
    }

    private fun recordScreen(previous: () -> Unit = ::experimentalRecordings) {
        playback?.stop()
        openScreen("Record a melody", previous)
        label("Recording continues if you switch apps or turn off the screen. Stop here or from the notification.")
        label("Recording limit", heading = true)
        var limit = MicrophoneRecording.validLimit(preferences.getInt("recordingLimit", MicrophoneRecording.DEFAULT_LIMIT))
        val durations = RadioGroup(this)
        for (seconds in MicrophoneRecording.limits) {
            durations.addView(RadioButton(this).apply {
                id = seconds
                text = "$seconds seconds"
                minHeight = dp(48)
            })
        }
        durations.check(limit)
        durations.setOnCheckedChangeListener { _, selected ->
            limit = MicrophoneRecording.validLimit(selected)
            preferences.edit().putInt("recordingLimit", limit).apply()
        }
        content.addView(durations, layout(bottom = 12))
        val songMode = CheckBox(this).apply {
            text = "Recording has accompaniment"
            textSize = 17f
            minHeight = dp(48)
            isChecked = true
        }
        content.addView(songMode, layout(bottom = 10))
        label("Turn this off when the voice or instrument plays the tune by itself.", 16)
        val title = editField("Practice title, optional")
        val record = button("Start recording", primary = true) {}
        val thisScreen = status
        content.removeView(thisScreen)
        content.addView(thisScreen, layout(top = 6, bottom = 8))
        var starting = false

        fun controls(label: String, canPress: Boolean, canEdit: Boolean) {
            if (record.text.toString() != label) record.text = label
            record.isEnabled = canPress
            songMode.isEnabled = canEdit
            for (index in 0 until durations.childCount) durations.getChildAt(index).isEnabled = canEdit
            title.isEnabled = canEdit
        }

        refreshRecording = update@{
            val service = microphone
            when (val current = service?.state) {
                null -> controls("Start recording", false, true)
                MicrophoneRecording.State.Idle -> {
                    if (!starting) controls("Start recording", true, true)
                }
                MicrophoneRecording.State.Recording -> {
                    starting = false
                    controls("Stop recording", true, false)
                    setStatus("Recording. You can stop here or from the notification.")
                }
                MicrophoneRecording.State.Saving -> {
                    starting = false
                    controls("Saving recording", false, false)
                    setStatus("Saving the recording.")
                }
                is MicrophoneRecording.State.Failed -> {
                    starting = false
                    service.clearResult()
                    controls("Start recording", true, true)
                    setStatus(current.message)
                }
                is MicrophoneRecording.State.Saved -> {
                    starting = false
                    service.clearResult()
                    val saved = current.recording
                    if (current.fullSong) {
                        recordingDetail(saved)
                        setStatus("Recording saved. Choose Find the sung tune to turn singing into guitar notes.")
                    } else startAnalysis(RecordingAnalysis.Request(saved, mixed = false))
                }
            }
        }

        fun begin() {
            if (starting || microphone?.state != MicrophoneRecording.State.Idle) return
            val name = title.text.toString().trim().ifBlank { "Recorded melody" }
            playback?.stop()
            starting = true
            controls("Starting recording", false, false)
            try {
                MicrophoneRecording.start(this, name, songMode.isChecked, limit)
            } catch (_: RuntimeException) {
                starting = false
                controls("Start recording", true, true)
                setStatus("The microphone could not start. Keep the app open when starting a recording.")
            }
        }

        pendingRecord = ::begin
        record.setOnClickListener {
            if (microphone?.state == MicrophoneRecording.State.Recording) {
                microphone?.requestStop()
            } else {
                val missing = buildList {
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        add(Manifest.permission.RECORD_AUDIO)
                    }
                    if (Build.VERSION.SDK_INT >= 33 &&
                        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                        !preferences.getBoolean("recordingNotificationRequested", false)) {
                        preferences.edit().putBoolean("recordingNotificationRequested", true).apply()
                        add(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
                if (missing.isEmpty()) begin() else requestPermissions(missing.toTypedArray(), MIC_PERMISSION)
            }
        }
        refreshRecording?.invoke()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == CHORD_TEST_MIC) {
            setStatus(if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                "Microphone ready. Tap Start test again." else "Microphone permission is needed to check what you play.")
            return
        }
        if (requestCode == LISTEN_MIC) {
            val resume = pendingListening
            pendingListening = null
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) resume?.invoke()
            else setStatus("Microphone permission is needed so I can hear what you play.")
            return
        }
        if (requestCode == VOICE_MIC) {
            setStatus(if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                "Microphone ready. Tap Record." else "Microphone permission is needed to record your voice.")
            return
        }
        if (requestCode == MIC_PERMISSION && pendingRecord != null) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                pendingRecord?.invoke()
            } else setStatus("Microphone permission is needed to record. You can still use song lessons.")
        }
    }

    private fun startAnalysis(request: RecordingAnalysis.Request) {
        playback?.stop()
        val running = analyzer?.state as? RecordingAnalysis.State.Running
        analysisScreen(running?.request?.recording ?: request.recording)
        if (running != null) {
            updateAnalysis()
            return
        }
        analyzer?.consume()
        setStatus("Recording saved. Starting melody analysis.")
        runCatching { RecordingAnalysis.start(this, request) }.onFailure {
            setStatus("Analysis could not start. The recording is saved.")
        }
    }

    private fun analysisScreen(recording: RecordingLibrary.Recording? = null) {
        val current = recording ?: when (val state = analyzer?.state) {
            is RecordingAnalysis.State.Running -> state.request.recording
            is RecordingAnalysis.State.Finished -> state.request.recording
            is RecordingAnalysis.State.Failed -> state.request.recording
            else -> null
        }
        openScreen("Melody analysis") {
            if (current == null) experimentalRecordings() else recordingDetail(current)
        }
        awaitingAnalysis = true
        button("Cancel analysis") {
            if (analyzer?.state is RecordingAnalysis.State.Running) {
                analyzer?.cancel()
                setStatus("Canceling analysis.")
            } else setStatus("There is no analysis to cancel.")
        }
        if (current != null) button("Open saved recording") { recordingDetail(current) }
    }

    private fun updateAnalysis() {
        when (val current = analyzer?.state) {
            is RecordingAnalysis.State.Running -> {
                val message = when {
                    current.request.sung && current.progress < 50 -> "Separating the singing on this phone."
                    current.request.sung && current.progress < 96 -> "Finding notes in the singing."
                    current.progress == 0 -> "Analyzing the saved recording."
                    current.progress <= 50 -> "Detecting pitches. ${current.progress} percent."
                    current.progress == 76 -> "Selecting the melody."
                    else -> "Preparing the practice notes."
                }
                setStatus(message)
            }
            is RecordingAnalysis.State.Finished -> {
                analyzer?.consume()
                val recording = current.request.recording
                recordingDetail(recording)
                showAnalysis(current.result, current.request) { recordingDetail(recording) }
            }
            is RecordingAnalysis.State.Failed -> {
                analyzer?.consume()
                recordingDetail(current.request.recording)
                setStatus(current.message)
            }
            RecordingAnalysis.State.Idle -> setStatus("There is no analysis running.")
            null -> Unit
        }
    }

    private fun showAnalysis(result: MelodyAnalysis.Result, request: RecordingAnalysis.Request,
                             previous: () -> Unit) {
        val recording = request.recording
        val fullSong = request.mixed
        when (result) {
            MelodyAnalysis.Result.TooShort -> setStatus("Recording saved. The excerpt was too short for a lead.")
            MelodyAnalysis.Result.NoAudio -> setStatus("Recording saved. The microphone picked up very little sound.")
            MelodyAnalysis.Result.Unclear -> {
                val message = if (request.sung) {
                    "No usable sung tune was found. Try a section where the singing is clear."
                } else if (fullSong) {
                    "Song analysis finished. No reliable lead found in the mix. You can play or export the recording."
                } else {
                    "Solo analysis finished. No reliable melody found. Try a short phrase with a clear lead."
                }
                setStatus(message)
                if (request.sung) {
                    button("Choose another section") { recordingRange(recording) }
                    button("Play original section") { playOriginalSection(request) }
                }
            }
            is MelodyAnalysis.Result.Lead -> {
                val playableNotes = finger(result.notes).notes
                val playableNoteCount = playableNotes.size
                if (playableNoteCount < 2) {
                    setStatus("Recording saved. Too few notes fit on the guitar.")
                } else {
                    val section = if (request.startMs != 0 || request.endMs != null) {
                        val from = request.startMs / 1000.0
                        val to = request.endMs?.let { "${it / 1000.0} seconds" } ?: "the end"
                        "From $from seconds to $to"
                    } else if (request.sung) "Sung tune estimate" else if (fullSong) "Song melody estimate"
                    else "Recorded excerpt"
                    // Keep source timing in analysis and cache. Start the guitar preview at its first note.
                    val origin = if (request.sung) result.notes.first().startMs else 0
                    val notes = result.notes.map { it.copy(startMs = it.startMs - origin) }
                    practice(Piece(recording.name, MIC_CREDIT, section, result.durationMs - origin, notes),
                        previous, recording, sungSource = request.takeIf { it.sung })
                    val uncertain = playableNotes.count { it.uncertain }
                    val confidence = when {
                        request.sung -> if (uncertain == 1) "One uncertain note." else "$uncertain uncertain notes."
                        fullSong || uncertain * 2 >= playableNoteCount -> "Low confidence."
                        else -> "Check the estimate by ear."
                    }
                    setStatus("Estimated melody. $playableNoteCount guitar notes. $confidence")
                }
            }
        }
    }

    private fun recordingsScreen() {
        playback?.stop()
        openScreen("Recordings", ::experimentalRecordings)
        label("Files are saved in Music, Lead Guitar Companion, Recordings.")
        runCatching { recordings.recordings() }.onSuccess { items ->
            if (items.isEmpty()) label("Recordings you make appear here.")
            for (recording in items) button(recording.name) { recordingDetail(recording) }
        }.onFailure {
            setStatus("The recordings folder could not be opened.")
        }
    }

    private fun recordingDetail(recording: RecordingLibrary.Recording) {
        playback?.stop()
        openScreen(recording.name, ::recordingsScreen)
        val play = button("Play recording", primary = true) {
            val service = playback
            when {
                service == null -> setStatus("Audio is starting. Try Play recording again.")
                service.playing || service.starting -> service.pause()
                service.active -> service.resume()
                else -> service.playRecording(recording.uri, recording.name)
            }
        }
        refreshPlayback = {
            val next = if (playback?.let { it.playing || it.starting } == true) "Pause recording" else "Play recording"
            if (play.text.toString() != next) play.text = next
        }
        button("Find the sung tune", primary = true) {
            startAnalysis(RecordingAnalysis.Request(recording, mixed = true, sung = true))
        }
        label("Experimental. Follows the sung melody and its rhythm. Runs on this phone.", 16)
        button("Analyze a section") { recordingRange(recording) }
        button("Other analysis options") {
            playback?.stop()
            openScreen("Other analysis options") { recordingDetail(recording) }
            button("Analyze humming or solo notes") { startAnalysis(RecordingAnalysis.Request(recording, false)) }
            label("Use for an acoustic lead cover, unaccompanied singing, or humming.", 16)
            button("Estimate from the mix") { startAnalysis(RecordingAnalysis.Request(recording, true)) }
            label("Use to include instruments in the analysis.", 16)
        }
        button("Export microphone recording") { exportRecording(recording) }
        button("Delete recording") {
            android.app.AlertDialog.Builder(this)
                .setTitle("Delete recording?")
                .setMessage(recording.name)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete") { _, _ ->
                    playback?.stop()
                    if (runCatching { recordings.delete(recording) }.getOrDefault(false)) {
                        recordingsScreen()
                        setStatus("Recording deleted.")
                    } else setStatus("The recording could not be deleted.")
                }
                .show()
        }
    }

    private fun recordingRange(recording: RecordingLibrary.Recording) {
        playback?.stop()
        openScreen("Analyze a section") { recordingDetail(recording) }
        val start = editField("Start time in seconds").apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText("0")
        }
        val end = editField("End time in seconds, or leave blank for the end of the recording").apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        fun analyzeSection(mixed: Boolean, sung: Boolean) {
            fun milliseconds(value: String): Int? = value.trim().replace(',', '.').toDoubleOrNull()
                ?.takeIf { it.isFinite() && it in 0.0..MelodyAnalysis.MAX_SECONDS.toDouble() }
                ?.let { kotlin.math.round(it * 1000).toInt() }
            val first = milliseconds(start.text.toString())
            val last = milliseconds(end.text.toString())
            if (first == null || (end.text.isNotBlank() && last == null) ||
                (last != null && last - first < 500)) {
                setStatus("Enter a valid start and end time at least half a second apart.")
            } else {
                getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(start.windowToken, 0)
                startAnalysis(RecordingAnalysis.Request(recording, mixed, first, last, sung))
            }
        }
        button("Find the sung tune in this section", primary = true) { analyzeSection(mixed = true, sung = true) }
        val other = button("Show other analysis options") {}
        val mixed = button("Estimate from the mix in this section") { analyzeSection(mixed = true, sung = false) }
        val solo = button("Analyze solo notes in this section") { analyzeSection(mixed = false, sung = false) }
        mixed.visibility = View.GONE
        solo.visibility = View.GONE
        other.setOnClickListener {
            val expanded = mixed.visibility != View.VISIBLE
            mixed.visibility = if (expanded) View.VISIBLE else View.GONE
            solo.visibility = mixed.visibility
            other.text = if (expanded) "Hide other analysis options" else "Show other analysis options"
        }
    }

    private fun playOriginalSection(source: RecordingAnalysis.Request) {
        val service = playback ?: run {
            setStatus("Audio is starting. Try Play original section again.")
            return
        }
        stopSpeaking()
        val request = ++playbackRequest
        service.stop()
        setStatus("Preparing the original section.")
        worker.execute {
            val file = runCatching {
                val excerpt = source.excerpt(recordings.read(source.recording))
                renderTemporary { WaveAudio.write(it, excerpt, excerpt.size, MelodyAnalysis.SAMPLE_RATE) }
            }.getOrNull()
            runOnUiThread {
                if (isDestroyed || request != playbackRequest) file?.delete()
                else if (file == null) setStatus("The original section could not be played.")
                else {
                    setStatus("")
                    service.play(file, "Original recording section", 1f, false, preview = true)
                }
            }
        }
    }

    private fun exportRecording(recording: RecordingLibrary.Recording) {
        exportWave("${recording.name} - copy") { destination -> recordings.export(recording, destination) }
    }

    private fun preparedStemScreen() {
        playback?.stop()
        openScreen("Open a prepared stem", ::home)
        label("Choose the excerpt WAV created by the desktop tool for an isolated guitar or vocal part.")
        val title = editField("Practice title, optional")
        button("Choose excerpt WAV", primary = true) {
            val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "audio/*"
            }
            try {
                pendingStemTitle = title.text.toString().trim().take(80)
                startActivityForResult(picker, OPEN_STEM)
            } catch (_: ActivityNotFoundException) {
                pendingStemTitle = null
                setStatus("No file picker is available to open the excerpt.")
            }
        }
    }

    private fun analyzePreparedStem(uri: Uri, title: String) {
        openScreen("Analyze prepared stem", ::preparedStemScreen)
        setStatus("Estimating notes from the excerpt.")
        val thisScreen = status
        worker.execute {
            val samples = runCatching {
                checkNotNull(contentResolver.openInputStream(uri)).use(WaveAudio::readExcerpt)
            }.getOrNull()
            val result = samples?.let { runCatching { transcription.analyze(it, fullSong = false) } }
            runOnUiThread {
                if (isDestroyed || status !== thisScreen) return@runOnUiThread
                val lead = result?.getOrNull() as? MelodyAnalysis.Result.Lead
                val count = lead?.let { finger(it.notes).notes.size } ?: 0
                if (lead != null && count >= 2) {
                    val notes = lead.notes.map { it.copy(uncertain = true) }
                    practice(Piece(title, STEM_CREDIT, "Selected excerpt", lead.durationMs, notes),
                        ::preparedStemScreen)
                    setStatus("$count estimated notes to review.")
                } else {
                    setStatus(when {
                        samples == null -> "Choose a mono, 16 kilohertz, 16-bit WAV of up to 60 seconds from the desktop tool."
                        result?.isFailure == true -> "The excerpt could not be analyzed."
                        else -> "No playable lead was found in this excerpt."
                    })
                    button("Choose another excerpt") { preparedStemScreen() }
                }
            }
        }
    }

    private fun exportWave(title: String, write: (OutputStream) -> Unit) {
        pendingWaveExport = write
        val filename = title.replace('/', '-').replace('\\', '-').take(100)
        val picker = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/wav"
            putExtra(Intent.EXTRA_TITLE, "$filename.wav")
        }
        try {
            startActivityForResult(picker, EXPORT_WAVE)
        } catch (_: ActivityNotFoundException) {
            pendingWaveExport = null
            setStatus("No file picker is available to save the WAV file.")
        }
    }

    @Deprecated("Legacy Activity result on this platform")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == CHORD_VOICE_SEARCH) {
            val submit = pendingVoiceSearch
            pendingVoiceSearch = null
            val recognized = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            if (resultCode == RESULT_OK && recognized != null) submit?.invoke(recognized)
            else if (submit != null) setStatus("Voice search canceled. Your search text is unchanged.")
            return
        }
        if (requestCode == VOICE_SEARCH) {
            if (resultCode == RESULT_OK) {
                data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
                    ?.trim()?.takeIf { it.isNotEmpty() }?.let(::searchSongTitle)
            }
            return
        }
        if (requestCode == OPEN_MIDI) {
            if (resultCode == RESULT_OK) data?.data?.let(::readMidi)
            return
        }
        if (requestCode == OPEN_STEM) {
            val title = pendingStemTitle.orEmpty().ifBlank { "Prepared lead" }
            pendingStemTitle = null
            if (resultCode == RESULT_OK) data?.data?.let { analyzePreparedStem(it, title) }
            return
        }
        if (requestCode != EXPORT_WAVE) return
        val write = pendingWaveExport
        pendingWaveExport = null
        val destination = data?.data
        if (resultCode != RESULT_OK || write == null || destination == null) return
        setStatus("Saving WAV file.")
        worker.execute {
            val saved = runCatching {
                val stream = checkNotNull(contentResolver.openOutputStream(destination))
                stream.use(write)
            }.isSuccess
            runOnUiThread {
                setStatus(if (saved) "WAV file saved. You can attach it from Files." else "The WAV file could not be saved.")
            }
        }
    }

    private fun useClips() = preferences.getBoolean("recordedVoice", false)

    private fun speakPosition(position: Position, instruction: String) {
        if (!playbackGuidance()) return
        if (useClips()) speakPhrases(voiceClips.position(position))
        else if (offlineVoice) speak(instruction)
        else status.announceForAccessibility(instruction)
    }

    private fun speakPhrases(phrases: List<String>) {
        if (!playbackGuidance() && playback?.playing == true) return
        stopSpeaking()
        playback?.pauseForSpeech(duck = preferences.getBoolean("duckForSpeech", false))
        val iterator = phrases.iterator()
        fun next() {
            if (!iterator.hasNext()) {
                playback?.speechEnded()
                return
            }
            val phrase = iterator.next()
            val clip = voiceClips.file(phrase)
            if (phrase in voiceClips.phrases && clip.isFile) {
                playVoiceClip(clip, ::next) { speak(phrase, ::next) }
            } else if (offlineVoice) speak(phrase, ::next)
            else {
                status.announceForAccessibility(phrase)
                val id = speechId
                status.postDelayed({ if (speechId == id) next() }, 650)
            }
        }
        next()
    }

    private fun playVoiceClip(file: File, done: () -> Unit = {}, failed: () -> Unit = {}) {
        clipPlayer?.release()
        val media = android.media.MediaPlayer()
        clipPlayer = media
        fun finish(callback: () -> Unit) {
            if (clipPlayer !== media) return
            clipPlayer = null
            media.release()
            val id = speechId
            status.postDelayed({ if (speechId == id && !isDestroyed) callback() }, 130)
        }
        try {
            media.setAudioAttributes(android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
            media.setDataSource(file.absolutePath)
            media.setOnPreparedListener { if (clipPlayer === media) it.start() }
            media.setOnCompletionListener { finish(done) }
            media.setOnErrorListener { _, _, _ -> finish(failed); true }
            media.prepareAsync()
        } catch (_: Exception) { finish(failed) }
    }

    private fun chordTest(chord: Chord, previous: () -> Unit, stringIndex: Int? = null) {
        exerciseScreen("Test ${chord.name}", previous)
        val positions = chord.positions()
        val position = stringIndex?.let(positions::get)
        val prompt = if (position == null) "After the ready cue, strum ${chord.name} once and let it ring."
            else "After the ready cue, pluck only string ${position.string}. " +
                position.copy(fret = position.fret - chord.capo).instructions() +
                (if (chord.capo > 0) ". Relative to capo ${chord.capo}." else ".") + " Let it ring."
        label(prompt)
        val cue = if (position == null) "Strum once" else "Pluck string ${position.string}"
        val record = button("Start test", primary = true) {}
        record.setOnClickListener {
            checkInstrument(record, cue) { samples ->
                val result = ChordCheck(transcription).check(samples, chord, position)
                if (result.verdict == ChordCheck.Verdict.MATCH)
                    recordAchievement("match", "That matched. Well played! ${result.message}")
                else "Take your time. ${result.message}"
            }
        }
        if (position == null) {
            button("Check string by string") { chordTest(chord, { chordTest(chord, previous) }, 0) }
        } else {
            if (stringIndex < positions.lastIndex) {
                button("Next string, ${positions[stringIndex + 1].string}") { chordTest(chord, previous, stringIndex + 1) }
            }
            if (stringIndex > 0) {
                button("Previous string, ${positions[stringIndex - 1].string}") { chordTest(chord, previous, stringIndex - 1) }
            }
        }
    }

    private fun checkInstrument(record: Button, action: String, analyze: (ShortArray) -> String) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), CHORD_TEST_MIC)
            return
        }
        if (voiceCapture != null || microphone?.state == MicrophoneRecording.State.Recording) {
            setStatus("The microphone is busy. Finish the other recording and try again.")
            return
        }
        haltExercise()
        val screen = status
        val stop = java.util.concurrent.atomic.AtomicBoolean()
        voiceCapture = stop
        record.isEnabled = false
        var started = false

        fun capture() {
            if (started || voiceCapture !== stop) return
            started = true
            if (stop.get() || !activityVisible || status !== screen || isDestroyed) {
                if (voiceCapture === stop) voiceCapture = null
                if (status === screen && !isDestroyed) record.isEnabled = true
                return
            }
            worker.execute {
                val result = runCatching {
                    val samples = captureMicrophone(MelodyAnalysis.SAMPLE_RATE * 3, stop::get)
                    if (stop.get()) null else analyze(samples)
                }
                runOnUiThread {
                    if (voiceCapture === stop) voiceCapture = null
                    if (isDestroyed || status !== screen) return@runOnUiThread
                    record.isEnabled = true
                    val message = if (stop.get()) "Test canceled." else result.getOrNull()
                        ?: "The microphone check failed. Try again."
                    setStatus(message)
                }
            }
        }

        if (offlineVoice) {
            setStatus("")
            speak("Ready. $action.", ::capture)
            screen.postDelayed({
                if (!started && voiceCapture === stop) {
                    voiceCapture = null
                    stopSpeaking()
                    record.isEnabled = true
                    if (!stop.get()) setStatus("The ready cue could not play. Try again.")
                }
            }, 8000)
        } else {
            setStatus("Wait for Ready, then ${action.replaceFirstChar { it.lowercaseChar() }}.")
            screen.postDelayed({
                if (status === screen && !stop.get()) setStatus("Ready.")
                screen.postDelayed(::capture, 350)
            }, 1900)
        }
    }

    private fun recordVoice(index: Int = 0) {
        playback?.stop()
        openScreen("Record my voice", ::settings)
        val phrase = voiceClips.phrases[index]
        val screen = status
        val prompt = "Please say: $phrase"
        label("Phrase ${index + 1} of ${voiceClips.phrases.size}", heading = true)
        label(prompt)
        button("Hear the phrase") { stopSpeaking(); speak(prompt) }
        var take: VoiceClips.Take? = null
        var recording = false
        lateinit var keep: Button
        lateinit var next: Button
        lateinit var listen: Button
        val record = button("Record", primary = true) {}
        record.setOnClickListener {
            if (recording) {
                voiceCapture?.set(true)
                return@setOnClickListener
            }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), VOICE_MIC)
                return@setOnClickListener
            }
            if (voiceCapture != null) {
                setStatus("The microphone is finishing the previous clip. Try Record again.")
                return@setOnClickListener
            }
            stopSpeaking()
            take = null
            val flag = java.util.concurrent.atomic.AtomicBoolean()
            voiceCapture = flag
            recording = true
            record.text = "Stop recording"
            keep.isEnabled = false
            next.isEnabled = false
            listen.isEnabled = false
            worker.execute {
                val result = runCatching { voiceClips.capture { flag.get() } }
                runOnUiThread {
                    if (voiceCapture === flag) voiceCapture = null
                    if (isDestroyed || status !== screen) return@runOnUiThread
                    recording = false
                    record.text = "Record again"
                    next.isEnabled = true
                    result.onSuccess {
                        take = it
                        keep.isEnabled = true
                        listen.isEnabled = true
                        setStatus(it.warning.ifBlank { "Listen, then choose Keep or Record again." })
                        val preview = File(cacheDir, "voice-preview.wav")
                        if (runCatching { voiceClips.write(preview, it) }.isSuccess) playVoiceClip(preview)
                    }.onFailure { setStatus(it.message ?: "Recording failed. Try again.") }
                }
            }
        }
        listen = button("Listen to this clip") {
            stopSpeaking()
            val file = if (take != null) File(cacheDir, "voice-preview.wav") else voiceClips.file(phrase)
            playVoiceClip(file, failed = { setStatus("The clip could not be played.") })
        }.apply { isEnabled = voiceClips.file(phrase).isFile }
        keep = button("Keep") {
            val clip = take ?: return@button
            if (runCatching { voiceClips.write(voiceClips.file(phrase), clip) }.isSuccess) {
                setStatus("Clip kept. Choose Next when ready.")
                keep.isEnabled = false
            } else setStatus("The clip could not be saved.")
        }.apply { isEnabled = false }
        next = button(if (index == voiceClips.phrases.lastIndex) "Finish" else "Next phrase") {
            if (index == voiceClips.phrases.lastIndex) settings() else recordVoice(index + 1)
        }
        if (index > 0) button("Previous phrase") { recordVoice(index - 1) }
        speak(prompt)
    }

    private fun applyPracticeBrightness() {
        val attributes = window.attributes
        attributes.screenBrightness = if (preferences.getBoolean("dimPractice", false)) .05f else -1f
        window.attributes = attributes
    }

    private fun settings() {
        openScreen("Speech settings", ::home)
        label("Spoken guidance controls chord callouts, strumming directions and automatic announcements during music. TalkBack reads controls you touch.")
        button("Record my voice") { recordVoice() }
        content.addView(Switch(this).apply {
            text = "Dim the app display"
            minHeight = dp(48)
            isChecked = preferences.getBoolean("dimPractice", false)
            setOnCheckedChangeListener { _, checked ->
                preferences.edit().putBoolean("dimPractice", checked).apply()
                applyPracticeBrightness()
            }
        }, layout(bottom = 8))
        content.addView(Switch(this).apply {
            text = "Lower backing volume during spoken instructions"
            minHeight = dp(48)
            isChecked = preferences.getBoolean("duckForSpeech", false)
            setOnCheckedChangeListener { _, checked ->
                preferences.edit().putBoolean("duckForSpeech", checked).apply()
            }
        }, layout(bottom = 8))
        content.addView(Switch(this).apply {
            text = "Say yes after each correct note in listening practice"
            minHeight = dp(48)
            isChecked = preferences.getBoolean("sayYes", false)
            setOnCheckedChangeListener { _, checked -> preferences.edit().putBoolean("sayYes", checked).apply() }
        }, layout(bottom = 8))
        label(if (useClips()) "Practice voice: recorded clips with system voice for missing phrases."
            else "Practice voice: system voice.")
        button("Use recorded clips") {
            preferences.edit().putBoolean("recordedVoice", true).apply()
            settings()
        }
        button("Use system voice") {
            preferences.edit().putBoolean("recordedVoice", false).apply()
            settings()
        }
        button("Choose system voice") {
            val voices = tts?.voices.orEmpty().filter { !it.isNetworkConnectionRequired && it.locale.language == "en" }
                .sortedWith(compareBy({ it.locale.displayName }, { -it.quality }, { it.name }))
            if (voices.isEmpty()) setStatus("Install an offline English voice in Android text-to-speech settings.")
            else {
                openScreen("Choose system voice", ::settings)
                voices.forEachIndexed { index, voice ->
                    button("${voice.locale.displayName}, voice ${index + 1}") {
                        preferences.edit().putString("systemVoice", voice.name).apply()
                        configureVoice()
                        speak("String two, fret five.")
                        setStatus("Voice ${index + 1} selected.")
                    }
                }
            }
        }
        var rate = preferences.getInt("speechRate", 100)
        val indicator = label("Speech rate $rate percent")
        indicator.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        fun change(delta: Int) {
            rate = (rate + delta).coerceIn(60, 160)
            indicator.text = "Speech rate $rate percent"
            preferences.edit().putInt("speechRate", rate).apply()
        }
        button("Slower speech") { change(-10) }
        button("Faster speech") { change(10) }
        button("Hear a sample") { speak("String 2, fret 5. Play one note.") }
    }

    private fun savedScreen() {
        openScreen("Saved practice", ::home)
        val saved = readSaved()
        val indices = (0 until saved.length()).filter { saved.getJSONObject(it).optString("credit") != MIDI_CREDIT }
        if (indices.isEmpty()) label("Saved song lessons and recordings appear here.")
        for (index in indices) {
            val item = saved.getJSONObject(index)
            val piece = deserialize(item)
            button("${piece.title}. ${piece.section}") { practice(piece, ::savedScreen) }
            button("Remove ${piece.title} from saved practice") {
                saved.remove(index)
                preferences.edit().putString("saved", saved.toString()).apply()
                savedScreen()
                setStatus("Removed ${piece.title}.")
            }
        }
    }

    private fun midiLibrary() {
        playback?.stop()
        openScreen("My songs", ::home)
        button("Add a song", primary = true) { addSong() }
        val saved = readSaved()
        for (index in 0 until saved.length()) {
            val item = saved.getJSONObject(index)
            if (item.optString("credit") != MIDI_CREDIT) continue
            val title = item.getString("title")
            button("Open $title. ${item.getString("section")}") {
                val source = item.optString("midiSource").takeIf { it.isNotEmpty() }?.let(Uri::parse)
                practice(deserialize(item), ::midiLibrary, midiSource = source)
            }
            button("Delete $title") {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Delete $title?")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Delete") { _, _ ->
                        saved.remove(index)
                        item.optString("midiSource").takeIf { it.isNotEmpty() }?.let { removePrivateMidi(Uri.parse(it)) }
                        preferences.edit().putString("saved", saved.toString()).apply()
                        midiLibrary()
                        setStatus("Deleted $title.")
                    }
                    .show()
            }
        }
    }

    private fun pickMidi() {
            val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                // File providers can label .mid files as binary data.
                type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES,
                    arrayOf("audio/midi", "audio/x-midi", "application/x-midi", "application/octet-stream"))
            }
            try {
                startActivityForResult(picker, OPEN_MIDI)
            } catch (_: ActivityNotFoundException) {
                setStatus("No file picker is available to open a MIDI file.")
            }
    }

    private fun readMidi(uri: Uri) {
        playback?.stop()
        openScreen("Import MIDI file", ::midiLibrary)
        setStatus("Reading MIDI tracks.")
        val thisScreen = status
        worker.execute {
            val result = runCatching {
                val name = runCatching {
                    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    }
                }.getOrNull()
                val title = name.orEmpty().replace(Regex("\\.(mid|midi)$", RegexOption.IGNORE_CASE), "")
                    .trim().take(80).ifBlank { "Imported MIDI song" }
                val song = checkNotNull(contentResolver.openInputStream(uri)).use(MidiImport::read)
                title to song
            }
            runOnUiThread {
                if (isDestroyed || status !== thisScreen) return@runOnUiThread
                result.onSuccess { (title, song) ->
                    midiTracks(title, song, uri)
                }.onFailure { error ->
                    setStatus(if (error is IllegalArgumentException || error is IllegalStateException) {
                        error.message ?: "The MIDI file could not be read."
                    } else "The MIDI file could not be read. Choose a complete .mid file.")
                }
            }
        }
    }

    private fun midiTracks(title: String, song: MidiImport.Song, source: Uri) {
        openScreen("Choose a part", ::midiLibrary)
        val parts = song.playableParts
        if (parts.isEmpty()) {
            setStatus("This MIDI has no pitched parts to practice.")
            return
        }
        var index = parts.indexOfFirst { it.index == song.suggestedTrack }.coerceAtLeast(0)
        val partLabel = label("", 22, heading = true, color = INK)
        partLabel.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        fun updatePart() {
            val part = parts[index]
            val suggestion = if (part.index == song.suggestedTrack) "Suggested part. " else ""
            partLabel.text = "$suggestion${part.label}. ${index + 1} of ${parts.size} available parts."
        }
        fun playPart() {
            val part = parts[index]
            audition(part.label) {
                val piece = MidiImport.forPlayback(song.prepare(part, title))
                val length = minOf(5000, piece.lengthMs)
                piece.copy(lengthMs = length, notes = piece.notes.filter { it.startMs < length }
                    .map { it.copy(lengthMs = minOf(it.lengthMs, length - it.startMs)) })
            }
        }
        button("Play this part for five seconds", primary = true) { playPart() }
        val titleField = editField("Song title").apply { setText(title) }
        fun chosenTitle() = titleField.text.toString().trim().take(80).ifBlank { title }
        button("Use this part") {
            playback?.stop()
            val name = chosenTitle()
            saveMidi(name, song, parts[index], source) { midiTracks(name, song, source) }
        }
        if (parts.size > 1) {
            button("Next part") {
                index = (index + 1) % parts.size
                updatePart()
                playPart()
            }
        }
        button("Play whole song") { audition(title, mix = true) { song.prepareAll(title) } }
        button("Stop playback") { onPlaybackReady = null; playbackRequest++; playback?.stop(); setStatus("Playback stopped.") }
        button("Export all MIDI tracks as one WAV") { exportAllMidi(chosenTitle()) { song } }
        updatePart()
        val chooser = status
        val listenFirst = {
            if (!isDestroyed && status === chooser) audition(title, mix = true) { song.prepareAll(title) }
        }
        if (playback == null) onPlaybackReady = listenFirst else listenFirst()
    }

    private fun audition(title: String, mix: Boolean = false, completed: (() -> Unit)? = null, prepare: () -> Piece) {
        val service = playback ?: run {
            setStatus("Audio is starting. Try Play again.")
            return
        }
        val request = ++playbackRequest
        stopSpeaking()
        service.stop()
        setStatus("Preparing audio.")
        worker.execute {
            val file = runCatching {
                val piece = prepare()
                renderTemporary { output ->
                    if (mix) GuitarAudio.renderMidiMix(output, piece, guitarBank)
                    else GuitarAudio.render(output, piece, Part.LEAD, guitarBank)
                }
            }.getOrNull()
            runOnUiThread {
                if (isDestroyed || request != playbackRequest) file?.delete()
                else if (file == null) setStatus("The audio could not be prepared.")
                else {
                    setStatus("")
                    service.play(file, title, 1f, false, preview = true, completed = {
                        if (playbackGuidance()) completed?.invoke()
                    })
                }
            }
        }
    }

    private fun renderTemporary(write: (OutputStream) -> Unit): File {
        val target = File.createTempFile("guitar-", ".wav", cacheDir)
        try {
            target.outputStream().use(write)
            return target
        } catch (error: Exception) {
            target.delete()
            throw error
        }
    }

    private fun exportAllMidi(title: String, readSong: () -> MidiImport.Song) {
        exportWave("$title - all tracks") { destination ->
            val mix = readSong().prepareAll(title)
            GuitarAudio.renderMidiMix(destination, mix, guitarBank)
        }
    }

    private fun saveMidi(title: String, song: MidiImport.Song, track: MidiImport.Track, source: Uri,
                         previous: () -> Unit) {
        openScreen("Save MIDI song", previous)
        setStatus("Preparing ${track.label}.")
        val thisScreen = status
        val started = SystemClock.elapsedRealtime()
        worker.execute {
            val result = runCatching {
                val piece = song.prepare(track, title)
                piece to retainMidiSource(source)
            }
            runOnUiThread {
                if (isDestroyed || status !== thisScreen) {
                    result.getOrNull()?.second?.let { removePrivateMidi(it) }
                    return@runOnUiThread
                }
                result.onSuccess { (piece, retained) ->
                    save(piece, retained)
                    practice(piece, ::midiLibrary, midiSource = source)
                    val elapsed = SystemClock.elapsedRealtime() - started
                    setStatus("Saved $title in $elapsed milliseconds. ${piece.notes.size} guitar notes.")
                }.onFailure { setStatus(it.message ?: "The MIDI track could not be saved.") }
            }
        }
    }

    private fun retainMidiSource(source: Uri): Uri? {
        if (runCatching {
                contentResolver.takePersistableUriPermission(source, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }.isSuccess) return source
        return runCatching {
            val folder = File(filesDir, "midi-sources").apply { mkdirs() }
            val file = File.createTempFile("song-", ".mid", folder)
            try {
                checkNotNull(contentResolver.openInputStream(source)).use { input ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(8192)
                        var total = 0
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            check(total <= 16 * 1024 * 1024)
                            output.write(buffer, 0, count)
                        }
                    }
                }
                Uri.fromFile(file)
            } catch (error: Exception) {
                file.delete()
                throw error
            }
        }.getOrNull()
    }

    private fun removePrivateMidi(source: Uri) {
        if (source.scheme != "file") return
        val path = source.path ?: return
        val file = File(path)
        if (file.parentFile == File(filesDir, "midi-sources")) file.delete()
    }

    private fun midiPitch(pitch: Int): String = "${noteName(pitch)} ${pitch / 12 - 1}"

    private fun save(piece: Piece, midiSource: Uri? = null) {
        val saved = readSaved()
        val item = JSONObject().put("title", piece.title).put("credit", piece.credit)
            .put("section", piece.section).put("length", piece.lengthMs)
            .put("notes", JSONArray().apply {
                piece.notes.forEach { note ->
                    put(JSONArray().put(note.pitch).put(note.startMs).put(note.lengthMs).put(note.uncertain))
                }
            })
            .put("chords", JSONArray().apply {
                piece.chords.forEach { change ->
                    put(JSONArray().put(change.chord.name).put(change.startMs).put(JSONArray(change.chord.frets))
                        .put(change.chord.capo).put(change.chord.symbol?.text ?: "")
                        .put(JSONArray(change.chord.fingers ?: emptyList<Int>())))
                }
            })
        if (piece.maxFret != 22) item.put("maxFret", piece.maxFret)
        val existing = (0 until saved.length()).firstOrNull { index ->
            val stored = JSONObject(saved.getJSONObject(index).toString())
            stored.remove("midiSource")
            stored.toString() == item.toString()
        }
        if (midiSource != null) item.put("midiSource", midiSource.toString())
        if (existing == null) saved.put(item)
        else if (midiSource != null) {
            val old = saved.getJSONObject(existing).optString("midiSource")
            if (old.isNotEmpty() && old != midiSource.toString()) removePrivateMidi(Uri.parse(old))
            saved.put(existing, item)
        }
        preferences.edit().putString("saved", saved.toString()).apply()
    }

    private fun readSaved() = JSONArray(preferences.getString("saved", "[]") ?: "[]")

    private fun deserialize(item: JSONObject): Piece {
        val notes = item.getJSONArray("notes")
        val chords = item.getJSONArray("chords")
        return Piece(item.getString("title"), item.getString("credit"), item.getString("section"), item.getInt("length"),
            List(notes.length()) { index ->
                val note = notes.getJSONArray(index)
                Note(note.getInt(0), note.getInt(1), note.getInt(2), note.getBoolean(3))
            },
            List(chords.length()) { index ->
                val change = chords.getJSONArray(index)
                val frets = change.getJSONArray(2)
                val fingers = change.optJSONArray(5)
                Change(Chord(change.getString(0), List(frets.length()) { frets.getInt(it) },
                    symbol = runCatching { ChordLibrary.parse(change.optString(4)) }.getOrNull(),
                    fingers = fingers?.takeIf { it.length() == 6 }?.let { List(6) { index -> it.getInt(index) } },
                    capo = change.optInt(3, 0)), change.getInt(1))
            }, maxFret = item.optInt("maxFret", 22))
    }

    private fun playbackGuidance() = preferences.getBoolean("playbackGuidance", true)

    private fun playbackSpeechSwitch() {
        content.addView(Switch(this).apply {
            text = "Spoken guidance during playback"
            textSize = 17f
            minHeight = dp(54)
            isChecked = playbackGuidance()
            setOnCheckedChangeListener { _, checked ->
                preferences.edit().putBoolean("playbackGuidance", checked).apply()
                if (!checked && playback?.active == true) stopSpeaking()
                updatePlaybackSpeech()
            }
        }, layout(bottom = 8))
    }

    private fun updatePlaybackSpeech() {
        if (!::content.isInitialized || !::status.isInitialized) return
        val quiet = !playbackGuidance() && playback?.let { it.playing || it.starting } == true
        if (quiet) {
            fun suppress(view: View) {
                if (view.accessibilityLiveRegion != View.ACCESSIBILITY_LIVE_REGION_NONE) {
                    quietLiveRegions.putIfAbsent(view, view.accessibilityLiveRegion)
                    view.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
                }
                if (view is ViewGroup) for (index in 0 until view.childCount) suppress(view.getChildAt(index))
            }
            suppress(content)
            if (!quietPlayback) {
                val manager = getSystemService(AccessibilityManager::class.java)
                if (manager?.isEnabled == true) runCatching { manager.interrupt() }
            }
        } else {
            quietLiveRegions.forEach { (view, mode) -> view.accessibilityLiveRegion = mode }
            quietLiveRegions.clear()
        }
        quietPlayback = quiet
    }

    private fun setStatus(message: String) {
        updatePlaybackSpeech()
        if (!isDestroyed && status.text.toString() != message) status.text = message
    }

    private fun label(text: String, size: Int = 17, heading: Boolean = false, color: Int = MUTED) =
        addLabel(content, text, size, heading, color)

    private fun addLabel(parent: LinearLayout, text: String, size: Int, heading: Boolean, color: Int): TextView =
        textView(text, size, color).apply {
            if (heading) {
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                isAccessibilityHeading = true
            }
            parent.addView(this, layout(top = if (heading && size < 30) 12 else 0, bottom = 10))
        }

    private fun textView(value: String, size: Int, color: Int) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        setLineSpacing(dp(2).toFloat(), 1f)
    }

    private fun button(title: String, primary: Boolean = false, action: () -> Unit) =
        addButton(content, title, primary, action)

    private fun addButton(parent: LinearLayout, title: String, primary: Boolean = false, action: () -> Unit): Button =
        Button(this).apply {
            text = title
            isAllCaps = false
            textSize = 17f
            minHeight = dp(54)
            setTextColor(if (primary) 0xffffffff.toInt() else INK)
            backgroundTintList = if (primary) ColorStateList.valueOf(GREEN) else ColorStateList.valueOf(SURFACE)
            setOnClickListener { action() }
            parent.addView(this, layout(bottom = 4))
        }

    private fun voiceSearchButton(query: EditText, search: () -> Unit) {
        button("Search by voice") {
            haltExercise()
            val screen = status
            pendingVoiceSearch = { text ->
                if (!isDestroyed && status === screen && query.isAttachedToWindow) {
                    query.setText(text)
                    search()
                }
            }
            try {
                startActivityForResult(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_PROMPT, "Say what you want to search for"), CHORD_VOICE_SEARCH)
            } catch (_: ActivityNotFoundException) {
                pendingVoiceSearch = null
                setStatus("Voice search is unavailable on this phone.")
            } catch (_: SecurityException) {
                pendingVoiceSearch = null
                setStatus("The phone could not open voice search.")
            }
        }
    }

    private fun editField(field: String): EditText {
        val edit = EditText(this).apply {
            id = View.generateViewId()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            textSize = 17f
            minHeight = dp(52)
            setSingleLine(true)
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(0xffffffff.toInt())
                setStroke(dp(1), GREEN)
            }
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        label(field, 16, color = INK).labelFor = edit.id
        content.addView(edit, layout(bottom = 12))
        return edit
    }

    private fun normalized(text: String) = text.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
    private fun words(text: String) = normalized(text).split(" ").filter { it.isNotEmpty() }
    private fun layout(top: Int = 0, bottom: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply {
        topMargin = dp(top)
        bottomMargin = dp(bottom)
    }
    private fun dp(value: Int) = (resources.displayMetrics.density * value + 0.5f).toInt()

    companion object {
        private val PAPER = 0xfff6f4ec.toInt()
        private val INK = 0xff172c25.toInt()
        private val MUTED = 0xff3b4b43.toInt()
        private val GREEN = 0xff21584b.toInt()
        private val SURFACE = 0xffe2ebe2.toInt()
        private const val MIC_PERMISSION = 4
        private const val EXPORT_WAVE = 5
        private const val OPEN_STEM = 6
        private val MIDI_TYPES = setOf("audio/midi", "audio/x-midi", "application/x-midi", "audio/mid", "application/midi")
        private const val OPEN_MIDI = 7
        private const val VOICE_SEARCH = 8
        private const val VOICE_MIC = 9
        private const val CHORD_TEST_MIC = 10
        private const val CHORD_VOICE_SEARCH = 11
        private const val LISTEN_MIC = 12
        private const val GUARD_MS = 200L
        private const val MIDI_CREDIT = "MIDI import"
        private const val STEM_TITLE = "stemTitle"
        private const val AWAIT_ANALYSIS = "awaitAnalysis"
        private const val RECORD_SCREEN = "recordScreen"
        private const val MIC_CREDIT = "Microphone recording"
        private const val STEM_CREDIT = "Prepared guitar or vocal stem"
    }
}
