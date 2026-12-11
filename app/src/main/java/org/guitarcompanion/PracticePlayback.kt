package org.guitarcompanion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.view.KeyEvent
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Binder
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import java.io.File

class PracticePlayback : Service() {
    inner class Connection : Binder() {
        val playback: PracticePlayback get() = this@PracticePlayback
    }

    private val connection = Connection()
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private val focusRequest by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(audioAttributes)
            .setOnAudioFocusChangeListener { change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> pause()
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                        focusDucked = true
                        updateVolume()
                    }
                    AudioManager.AUDIOFOCUS_GAIN -> {
                        focusDucked = false
                        updateVolume()
                    }
                }
            }.build()
    }
    private lateinit var session: MediaSession
    private var player: MediaPlayer? = null
    private var wave: File? = null
    private var title = ""
    private var ready = false
    private var playWhenReady = false
    private var resumeAfterSpeech = false
    private var foreground = false
    private var loop = false
    var previewing = false
        private set
    private var speed = 1f
    private val clickHandler = Handler(Looper.getMainLooper())
    private var downbeat: AudioTrack? = null
    private var beatClick: AudioTrack? = null
    private var clickBpm: Int? = null
    private var lastBeat = -1
    private var lastPosition = -1
    private val clickTick = object : Runnable {
        override fun run() {
            val bpm = clickBpm ?: return
            val media = player ?: return
            if (!playing || previewing) return
            val position = media.currentPosition
            val beat = position * bpm.toLong() / 60_000
            if (position < lastPosition) lastBeat = -1
            if (beat.toInt() != lastBeat) {
                lastBeat = beat.toInt()
                try {
                    playClick(if (lastBeat % 4 == 0) downbeat else beatClick)
                } catch (_: RuntimeException) {
                    clickBpm = null
                    onMetronomeError?.invoke()
                    return
                }
            }
            lastPosition = position
            val untilBeat = ((beat + 1) * 60_000.0 / bpm - position) / speed
            clickHandler.postDelayed(this, untilBeat.toLong().coerceIn(10, 40))
        }
    }

    /** While set, headset and media buttons go to this handler (key code) instead of play/pause. */
    var mediaButtons: ((Int) -> Unit)? = null
        set(value) {
            field = value
            session.isActive = value != null || player != null
            publish()
        }

    var onStateChanged: (() -> Unit)? = null
    var onError: (() -> Unit)? = null
    var onMetronomeError: (() -> Unit)? = null

    val playing: Boolean get() = ready && player?.isPlaying == true
    val positionMs: Int get() = if (ready) player?.currentPosition ?: 0 else 0
    val active: Boolean get() = player != null
    val starting: Boolean get() = !ready && playWhenReady

    override fun onCreate() {
        super.onCreate()
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "Guitar practice", NotificationManager.IMPORTANCE_LOW))
        session = MediaSession(this, "Guitar practice").apply {
            setSessionActivity(openApp())
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { resume() }
                override fun onPause() { pause() }
                override fun onStop() { stop() }
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val handler = mediaButtons ?: return super.onMediaButtonEvent(mediaButtonIntent)
                    val event = if (android.os.Build.VERSION.SDK_INT >= 33)
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    else @Suppress("DEPRECATION") mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    if (event == null) return super.onMediaButtonEvent(mediaButtonIntent)
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) handler(event.keyCode)
                    return true
                }
            })
        }
    }

    override fun onBind(intent: Intent): IBinder = connection

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            TOGGLE -> if (playing || starting) pause() else resume()
            STOP -> stop()
        }
        return START_NOT_STICKY
    }

    fun play(file: File, name: String, tempo: Float, repeat: Boolean, preview: Boolean = false, completed: (() -> Unit)? = null) {
        playTrack(name, tempo, repeat, file, preview, completed) { it.setDataSource(file.absolutePath) }
    }

    fun playRecording(uri: Uri, name: String) {
        playTrack(name, 1f, false, null) { it.setDataSource(this, uri) }
    }

    private fun playTrack(name: String, tempo: Float, repeat: Boolean, temporaryFile: File?, preview: Boolean = false, completed: (() -> Unit)? = null,
                          setSource: (MediaPlayer) -> Unit) {
        stop()
        previewing = preview
        wave = temporaryFile
        title = name
        speed = tempo
        loop = repeat
        val media = MediaPlayer()
        player = media
        playWhenReady = true
        try {
            media.setAudioAttributes(audioAttributes)
            setSource(media)
            media.setOnPreparedListener {
                ready = true
                it.isLooping = loop
                if (playWhenReady) resume() else publish()
            }
            media.setOnCompletionListener {
                if (player === media) {
                    if (previewing) stop() else pause()
                    completed?.invoke()
                }
            }
            media.setOnErrorListener { _, _, _ ->
                stop()
                onError?.invoke()
                true
            }
            session.setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, name).build())
            session.isActive = true
            startService(Intent(this, PracticePlayback::class.java))
            foreground = true
            startForeground(NOTIFICATION, notification())
            media.prepareAsync()
            publish()
        } catch (_: Exception) {
            stop()
            onError?.invoke()
        }
    }

    fun setMetronome(bpm: Int?) {
        if (previewing || clickBpm == bpm) return
        stopClick()
        lastBeat = -1
        lastPosition = -1
        if (bpm != null && (downbeat == null || beatClick == null)) {
            try {
                if (downbeat == null) downbeat = createClick(accent = true)
                if (beatClick == null) beatClick = createClick(accent = false)
            } catch (_: RuntimeException) {
                clickBpm = null
                onMetronomeError?.invoke()
                return
            }
        }
        clickBpm = bpm
        if (playing) clickTick.run()
    }

    private fun createClick(accent: Boolean): AudioTrack {
        val pcm = GuitarAudio.metronomeClick(accent)
        val track = AudioTrack.Builder()
            .setAudioAttributes(audioAttributes)
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(GuitarAudio.SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm.size * Short.SIZE_BYTES)
            .build()
        if (track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING) != pcm.size) {
            track.release()
            error("Unable to load the metronome click")
        }
        return track
    }

    private fun playClick(track: AudioTrack?) {
        track ?: return
        if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.stop()
        check(track.reloadStaticData() == AudioTrack.SUCCESS)
        track.play()
    }

    private fun stopClick() {
        clickHandler.removeCallbacks(clickTick)
        for (track in listOfNotNull(downbeat, beatClick)) {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.stop()
        }
    }

    fun setTempo(tempo: Float) {
        speed = tempo
        if (playing) player?.playbackParams = PlaybackParams().allowDefaults().setSpeed(speed).setPitch(1f)
        publish()
    }

    fun setLoop(repeat: Boolean) {
        if (previewing) return
        loop = repeat
        if (ready) player?.isLooping = repeat
    }

    fun resume() {
        resumeAfterSpeech = false
        val media = player ?: return
        if (!ready) {
            playWhenReady = true
            publish()
            return
        }
        if (audio.requestAudioFocus(focusRequest) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            playWhenReady = false
            publish()
            onError?.invoke()
            return
        }
        focusDucked = false
        updateVolume()
        if (media.currentPosition >= media.duration - 50) media.seekTo(0)
        media.playbackParams = PlaybackParams().allowDefaults().setSpeed(speed).setPitch(1f)
        media.start()
        clickHandler.removeCallbacks(clickTick)
        clickTick.run()
        publish()
    }

    fun pause() {
        resumeAfterSpeech = false
        pausePlayback()
    }

    private var speechDucked = false
    private var cueDucked = false
    private var focusDucked = false

    fun pauseForSpeech(duck: Boolean = false) {
        if (playing || starting) {
            if (duck && playing) {
                speechDucked = true
                duckForCue()
            } else {
                resumeAfterSpeech = true
                pausePlayback()
            }
        }
    }

    private fun updateVolume() {
        val volume = if (speechDucked || cueDucked || focusDucked) .25f else 1f
        player?.setVolume(volume, volume)
    }

    fun duckForCue() {
        cueDucked = true
        updateVolume()
    }

    fun endCue() {
        cueDucked = false
        updateVolume()
    }

    fun speechEnded() {
        speechDucked = false
        endCue()
        if (resumeAfterSpeech) resume()
    }

    fun slowPractice() = setTempo((speed - .1f).coerceAtLeast(.5f))

    fun restart() {
        if (!ready) return
        player?.seekTo(0)
        lastBeat = -1
        lastPosition = -1
        resume()
    }

    private fun pausePlayback() {
        stopClick()
        playWhenReady = false
        if (playing) player?.pause()
        audio.abandonAudioFocusRequest(focusRequest)
        publish()
    }

    fun stop() {
        stopClick()
        clickBpm = null
        lastBeat = -1
        lastPosition = -1
        previewing = false
        playWhenReady = false
        ready = false
        resumeAfterSpeech = false
        speechDucked = false
        cueDucked = false
        focusDucked = false
        player?.release()
        player = null
        wave?.delete()
        wave = null
        audio.abandonAudioFocusRequest(focusRequest)
        session.isActive = mediaButtons != null
        if (foreground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
            stopSelf()
        }
        publish()
    }

    private fun publish() {
        val state = when {
            playing -> PlaybackState.STATE_PLAYING
            starting -> PlaybackState.STATE_BUFFERING
            active || mediaButtons != null -> PlaybackState.STATE_PAUSED
            else -> PlaybackState.STATE_STOPPED
        }
        session.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_STOP)
            .setState(state, if (ready) player?.currentPosition?.toLong() ?: 0 else 0, if (playing) speed else 0f).build())
        if (foreground) getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification())
        onStateChanged?.invoke()
    }

    private fun openApp() = PendingIntent.getActivity(this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)

    private fun command(action: String, request: Int) = PendingIntent.getService(this, request,
        Intent(this, PracticePlayback::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE)

    private fun notification(): Notification {
        val isActive = playing || starting
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title).setContentText("Guitar practice")
            .setContentIntent(openApp()).setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(
                if (isActive) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (isActive) "Pause" else "Play", command(TOGGLE, 1)).build())
            .addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "Stop", command(STOP, 2)).build())
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0))
            .build()
    }

    override fun onDestroy() {
        stop()
        downbeat?.release()
        beatClick?.release()
        session.release()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "guitar_practice"
        private const val NOTIFICATION = 110
        private const val TOGGLE = "org.guitarcompanion.TOGGLE"
        private const val STOP = "org.guitarcompanion.STOP"
    }
}
