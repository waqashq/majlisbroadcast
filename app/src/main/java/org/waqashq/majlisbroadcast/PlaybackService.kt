package org.waqashq.majlisbroadcast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat

/**
 * Phase 11s: playback of saved recordings, moved out of RecordingsActivity
 * into a foreground service so it keeps going when the screen locks or the
 * app is backgrounded, with a media notification (and lock-screen controls)
 * driving the same transport the Recordings screen shows.
 *
 * Deliberately hand-rolled on the platform's own MediaSession +
 * Notification.MediaStyle rather than pulling in media3/ExoPlayer: this
 * plays one local AAC file at a time, which MediaPlayer already does, and
 * the rest of this app is written the same no-extra-dependencies way.
 *
 * The Recordings screen reads [currentUri]/[isPlaying]/[positionMs] etc.
 * straight off the companion (same pattern BroadcastService uses) and sends
 * commands back as Intents, so there's no binding/lifecycle dance.
 *
 * Capture always wins: if a broadcast or recording session is running, the
 * speaker would feed straight back into the mic, so playback refuses to
 * start (see [captureInProgress]).
 */
class PlaybackService : Service() {

    companion object {
        private const val CHANNEL_ID = "majlis_playback"
        private const val NOTIFICATION_ID = 2

        const val ACTION_PLAY = "org.waqashq.majlisbroadcast.playback.PLAY"
        const val ACTION_TOGGLE = "org.waqashq.majlisbroadcast.playback.TOGGLE"
        const val ACTION_PAUSE = "org.waqashq.majlisbroadcast.playback.PAUSE"
        const val ACTION_STOP = "org.waqashq.majlisbroadcast.playback.STOP"
        const val ACTION_SEEK_TO = "org.waqashq.majlisbroadcast.playback.SEEK_TO"
        const val ACTION_SEEK_BY = "org.waqashq.majlisbroadcast.playback.SEEK_BY"
        const val ACTION_SET_SPEED = "org.waqashq.majlisbroadcast.playback.SET_SPEED"
        /** The notification's own ±10s buttons (no extras to carry). */
        const val ACTION_SEEK_BACK_10 = "org.waqashq.majlisbroadcast.playback.SEEK_BACK_10"
        const val ACTION_SEEK_FORWARD_10 = "org.waqashq.majlisbroadcast.playback.SEEK_FORWARD_10"
        /** One tap of rewind/forward, here and in the Recordings screen. */
        const val SEEK_STEP_MS = 10_000

        private const val EXTRA_URI = "uri"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_POSITION = "position"
        private const val EXTRA_DELTA = "delta"
        private const val EXTRA_SPEED = "speed"

        /** The speeds the Recordings screen cycles through. */
        val SPEEDS = floatArrayOf(0.5f, 1f, 1.25f, 1.5f, 2f)

        /** Recording currently loaded (playing OR paused), or null when stopped. */
        @Volatile
        var currentUri: Uri? = null
            private set
        @Volatile
        var currentName: String? = null
            private set
        @Volatile
        var isPlaying: Boolean = false
            private set
        @Volatile
        var durationMs: Int = 0
            private set
        @Volatile
        var speed: Float = 1f
            private set

        /** Last position reported, kept so the UI survives the player being released. */
        @Volatile
        private var lastPositionMs: Int = 0
        @Volatile
        private var instance: PlaybackService? = null

        /** Live position while playing, last known position otherwise. */
        fun positionMs(): Int {
            val p = instance?.player
            if (p != null) {
                try {
                    if (instance?.prepared == true) lastPositionMs = p.currentPosition
                } catch (_: Throwable) {
                    // Player in a bad state -- fall through to the cached value.
                }
            }
            return lastPositionMs
        }

        /** True while the mic is in use (broadcast or record-only session). */
        fun captureInProgress(): Boolean = when (BroadcastService.state) {
            BroadcastEngine.State.LIVE,
            BroadcastEngine.State.CONNECTING,
            BroadcastEngine.State.RECONNECTING,
            BroadcastEngine.State.RECORDING -> true
            else -> false
        }

        fun play(context: Context, uri: Uri, displayName: String, startMs: Int) {
            val intent = Intent(context, PlaybackService::class.java).apply {
                action = ACTION_PLAY
                putExtra(EXTRA_URI, uri.toString())
                putExtra(EXTRA_NAME, displayName)
                putExtra(EXTRA_POSITION, startMs)
            }
            context.startForegroundService(intent)
        }

        fun togglePlayPause(context: Context) = send(context, ACTION_TOGGLE)
        fun pause(context: Context) = send(context, ACTION_PAUSE)
        fun stop(context: Context) = send(context, ACTION_STOP)

        fun seekTo(context: Context, positionMs: Int) {
            send(context, ACTION_SEEK_TO) { it.putExtra(EXTRA_POSITION, positionMs) }
        }

        /** Negative rewinds. Clamped to the file's bounds by the service. */
        fun seekBy(context: Context, deltaMs: Int) {
            send(context, ACTION_SEEK_BY) { it.putExtra(EXTRA_DELTA, deltaMs) }
        }

        fun setSpeed(context: Context, newSpeed: Float) {
            // Remembered here as well as sent, so choosing a speed with
            // nothing playing sticks (and applies to the next Play) instead
            // of snapping back to 1x -- [send] is a no-op with no service.
            speed = newSpeed
            send(context, ACTION_SET_SPEED) { it.putExtra(EXTRA_SPEED, newSpeed) }
        }

        private fun send(context: Context, action: String, fill: (Intent) -> Unit = {}) {
            // Only ever reaches an already-running service: every one of these
            // follows a play(), which is what starts it.
            if (instance == null) return
            val intent = Intent(context, PlaybackService::class.java).apply {
                this.action = action
                fill(this)
            }
            context.startService(intent)
        }
    }

    private var player: MediaPlayer? = null
    private var prepared = false
    private var session: MediaSession? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private var pausedByFocusLoss = false

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannel()
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        session = MediaSession(this, "MajlisPlayback").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = resumePlayback()
                override fun onPause() = pausePlayback()
                override fun onStop() = stopPlayback()
                override fun onSeekTo(pos: Long) = seekTo(pos.toInt())
                override fun onRewind() = seekBy(-10_000)
                override fun onFastForward() = seekBy(10_000)
                override fun onSkipToPrevious() = seekBy(-10_000)
                override fun onSkipToNext() = seekBy(10_000)
            })
            isActive = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY -> {
                val uri = intent.getStringExtra(EXTRA_URI)?.let(Uri::parse)
                val name = intent.getStringExtra(EXTRA_NAME).orEmpty()
                val startMs = intent.getIntExtra(EXTRA_POSITION, 0)
                if (uri != null) startPlayback(uri, name, startMs) else stopSelfSafely()
            }
            ACTION_TOGGLE -> if (isPlaying) pausePlayback() else resumePlayback()
            ACTION_PAUSE -> pausePlayback()
            ACTION_STOP -> stopPlayback()
            ACTION_SEEK_TO -> seekTo(intent.getIntExtra(EXTRA_POSITION, 0))
            ACTION_SEEK_BY -> seekBy(intent.getIntExtra(EXTRA_DELTA, 0))
            ACTION_SEEK_BACK_10 -> seekBy(-SEEK_STEP_MS)
            ACTION_SEEK_FORWARD_10 -> seekBy(SEEK_STEP_MS)
            ACTION_SET_SPEED -> applySpeed(intent.getFloatExtra(EXTRA_SPEED, 1f))
            else -> stopSelfSafely()
        }
        return START_NOT_STICKY
    }

    // ================= Playback =================

    private fun startPlayback(uri: Uri, name: String, startMs: Int) {
        if (captureInProgress()) {
            // The mic is live -- playing through the speaker would be picked
            // straight back up. The Recordings screen says so; just refuse.
            stopSelfSafely()
            return
        }
        releasePlayer()
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(this, uri)
            mp.setOnCompletionListener { onCompleted() }
            mp.prepare()
            prepared = true
            player = mp
            currentUri = uri
            currentName = name
            durationMs = if (mp.duration > 0) mp.duration else 0
            lastPositionMs = startMs.coerceIn(0, maxOf(durationMs - 250, 0))
            if (lastPositionMs > 0) mp.seekTo(lastPositionMs)
            if (!requestFocus()) {
                releasePlayer()
                stopSelfSafely()
                return
            }
            applySpeedToPlayer(mp, speed, playing = true)
            mp.start()
            isPlaying = true
            // Promote to foreground only once something is actually playing,
            // so a failed open never leaves a stuck notification behind.
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, buildNotification(),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                } else {
                    0
                }
            )
            updateSessionState()
            DebugLog.log("Playback started: $name")
        } catch (t: Throwable) {
            DebugLog.log("Playback failed: ${t.javaClass.simpleName}: ${t.message}")
            try { mp.release() } catch (_: Throwable) {}
            player = null
            prepared = false
            clearCurrent()
            stopSelfSafely()
        }
    }

    private fun resumePlayback() {
        val mp = player ?: return
        if (captureInProgress()) return
        if (!requestFocus()) return
        try {
            applySpeedToPlayer(mp, speed, playing = true)
            mp.start()
            isPlaying = true
            updateNotification()
            updateSessionState()
        } catch (_: Throwable) {
        }
    }

    private fun pausePlayback() {
        val mp = player ?: return
        try {
            if (mp.isPlaying) mp.pause()
            lastPositionMs = mp.currentPosition
        } catch (_: Throwable) {
        }
        isPlaying = false
        abandonFocus()
        updateNotification()
        updateSessionState()
    }

    /** Stop = back to the start and unload, per the user's "stop resets the seeker". */
    private fun stopPlayback() {
        releasePlayer()
        lastPositionMs = 0
        clearCurrent()
        stopSelfSafely()
    }

    private fun onCompleted() {
        // Finished: rewind so the next Play starts from the top.
        releasePlayer()
        lastPositionMs = 0
        clearCurrent()
        stopSelfSafely()
    }

    private fun seekTo(positionMs: Int) {
        val mp = player ?: return
        val target = positionMs.coerceIn(0, maxOf(durationMs, 0))
        try {
            mp.seekTo(target)
            lastPositionMs = target
            updateSessionState()
        } catch (_: Throwable) {
        }
    }

    private fun seekBy(deltaMs: Int) = seekTo(positionMs() + deltaMs)

    private fun applySpeed(newSpeed: Float) {
        speed = newSpeed
        val mp = player ?: return
        applySpeedToPlayer(mp, newSpeed, playing = isPlaying)
        updateNotification()
        updateSessionState()
    }

    /**
     * setPlaybackParams has a sharp edge: on a paused player it *starts*
     * playback as a side effect, so a speed change while paused has to be
     * put back to paused immediately.
     */
    private fun applySpeedToPlayer(mp: MediaPlayer, newSpeed: Float, playing: Boolean) {
        try {
            mp.playbackParams = PlaybackParams().setSpeed(newSpeed)
            if (!playing && mp.isPlaying) mp.pause()
        } catch (t: Throwable) {
            DebugLog.log("Playback speed ${newSpeed}x rejected: ${t.javaClass.simpleName}")
        }
    }

    private fun releasePlayer() {
        val mp = player
        player = null
        prepared = false
        isPlaying = false
        abandonFocus()
        try { mp?.stop() } catch (_: Throwable) {}
        try { mp?.release() } catch (_: Throwable) {}
    }

    private fun clearCurrent() {
        currentUri = null
        currentName = null
        durationMs = 0
    }

    private fun stopSelfSafely() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ================= Audio focus =================

    private fun requestFocus(): Boolean {
        val am = audioManager ?: return true
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener { change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> stopPlayback()
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                        if (isPlaying) {
                            pausedByFocusLoss = true
                            pausePlayback()
                        }
                    }
                    AudioManager.AUDIOFOCUS_GAIN -> {
                        if (pausedByFocusLoss) {
                            pausedByFocusLoss = false
                            resumePlayback()
                        }
                    }
                }
            }
            .build()
        focusRequest = request
        return am.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonFocus() {
        val am = audioManager ?: return
        val request = focusRequest ?: return
        try { am.abandonAudioFocusRequest(request) } catch (_: Throwable) {}
        focusRequest = null
    }

    // ================= Notification + session =================

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID, getString(R.string.notification_playback_channel), NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun actionIntent(action: String): PendingIntent {
        val intent = Intent(this, PlaybackService::class.java).apply { this.action = action }
        return PendingIntent.getService(
            this, action.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, RecordingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val playPauseIcon = if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        val playPauseLabel = getString(if (isPlaying) R.string.btn_pause else R.string.btn_play)
        val speedLabel = formatSpeed(speed)
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(currentName ?: getString(R.string.app_name))
            .setContentText(getString(R.string.playback_notification_text, speedLabel))
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openApp)
            .setOngoing(isPlaying)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(
                Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_rewind),
                    getString(R.string.btn_rewind), actionIntent(ACTION_SEEK_BACK_10)
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, playPauseIcon),
                    playPauseLabel, actionIntent(ACTION_TOGGLE)
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_forward),
                    getString(R.string.btn_forward), actionIntent(ACTION_SEEK_FORWARD_10)
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_stop),
                    getString(R.string.btn_stop_playback), actionIntent(ACTION_STOP)
                ).build()
            )
        session?.let { s ->
            builder.style = Notification.MediaStyle()
                .setMediaSession(s.sessionToken)
                // Collapsed shade shows rewind / play-pause / forward.
                .setShowActionsInCompactView(0, 1, 2)
        }
        return builder.build()
    }

    private fun updateNotification() {
        if (currentUri == null) return
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
    }

    private fun updateSessionState() {
        val s = session ?: return
        val state = if (isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        s.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or
                        PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_REWIND or
                        PlaybackState.ACTION_FAST_FORWARD
                )
                .setState(state, positionMs().toLong(), if (isPlaying) speed else 0f)
                .build()
        )
        s.setMetadata(
            android.media.MediaMetadata.Builder()
                .putString(android.media.MediaMetadata.METADATA_KEY_TITLE, currentName ?: "")
                .putString(android.media.MediaMetadata.METADATA_KEY_ARTIST, getString(R.string.app_name))
                .putLong(android.media.MediaMetadata.METADATA_KEY_DURATION, durationMs.toLong())
                .build()
        )
    }

    override fun onDestroy() {
        releasePlayer()
        clearCurrent()
        session?.isActive = false
        session?.release()
        session = null
        instance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

/** "1x", "1.25x", "0.5x" -- no trailing ".0". */
fun formatSpeed(speed: Float): String =
    if (speed == speed.toInt().toFloat()) "${speed.toInt()}x" else "${speed}x"
