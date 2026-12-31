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
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Typed `microphone` foreground service: owns the BroadcastEngine, the
 * persistent notification (with Stop), the wake/wifi locks, and (Phase 4)
 * the OS-level interruption listeners -- ConnectivityManager for network
 * handover and AudioManager focus for phone calls. See majlisbroadcast.md
 * sections 5, 6, and 7.
 *
 * Deliberately NOT bound/IBinder-based -- MainActivity talks to it only via
 * the static start()/stop() helpers and polls the companion state, same
 * lightweight pattern used since Phase 2. Phase 5 can formalize this if the
 * real UI needs push updates instead of polling.
 */
class BroadcastService : Service(), BroadcastEngine.Listener {

    companion object {
        private const val CHANNEL_ID = "majlis_broadcast"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "org.waqashq.majlisbroadcast.action.STOP"
        private const val ACTION_START_RECORDING = "org.waqashq.majlisbroadcast.action.START_RECORDING"
        private const val ACTION_STOP_RECORDING = "org.waqashq.majlisbroadcast.action.STOP_RECORDING"
        private const val ACTION_MUTE_MIC = "org.waqashq.majlisbroadcast.action.MUTE_MIC"
        private const val ACTION_UNMUTE_MIC = "org.waqashq.majlisbroadcast.action.UNMUTE_MIC"
        private const val ACTION_SET_BASS_LEVEL = "org.waqashq.majlisbroadcast.action.SET_BASS_LEVEL"
        private const val ACTION_SET_ECHO_LEVEL = "org.waqashq.majlisbroadcast.action.SET_ECHO_LEVEL"
        private const val ACTION_SET_NOISE_REDUCTION = "org.waqashq.majlisbroadcast.action.SET_NOISE_REDUCTION"
        private const val EXTRA_LEVEL = "level"
        private const val EXTRA_ENABLED = "enabled"

        // Phase 7: how often to poll AzuraCast's now-playing API while
        // live. This is a cosmetic nicety, not part of the streaming
        // pipeline -- 30s is plenty fresh for a listener count display and
        // keeps it from being a meaningful battery/data cost.
        private const val LISTENER_POLL_INTERVAL_MS = 30_000L

        /** Phase 9: cadence for the lighter-weight bytes-uploaded mirror while live. */
        private const val STATS_TICK_MS = 2_000L

        @Volatile var state: BroadcastEngine.State = BroadcastEngine.State.IDLE
            private set
        @Volatile var lastError: String? = null
            private set
        @Volatile var dropCount: Long = 0
            private set
        @Volatile var reconnectCount: Int = 0
            private set
        @Volatile var scoRefusalCount: Int = 0
            private set
        @Volatile var focusLost: Boolean = false
            private set
        /** True while the user has manually muted the mic (Phase 7+, distinct from a call). */
        @Volatile var manuallyMuted: Boolean = false
            private set
        @Volatile var queueDepth: Int = 0
            private set
        @Volatile var burstDropEvents: Int = 0
            private set
        @Volatile var micLevel: Int = 0
            private set
        @Volatile var micClipping: Boolean = false
            private set
        /** Phase 11e: per-band mic levels (0-100) for the Broadcast screen's frequency visualizer. */
        @Volatile var micSpectrum: IntArray = IntArray(SpectrumView.BAND_COUNT)
            private set
        /** SystemClock.elapsedRealtime() when Go Live was tapped, or 0 if never started this session. */
        @Volatile var sessionStartRealtime: Long = 0
            private set
        /** System.currentTimeMillis() companion to sessionStartRealtime, for a real date in the history log. */
        @Volatile private var sessionStartWallClock: Long = 0
        /** Current listener count from AzuraCast's now-playing API, or null if unknown/unavailable (Phase 7). */
        @Volatile var listenerCount: Int? = null
            private set
        /** Public listen-page URL from AzuraCast's now-playing API, or null if unknown/unavailable (Phase 7+). */
        @Volatile var publicPlayerUrl: String? = null
            private set
        /** Whether a local recording is currently being written (Phase 7+). */
        @Volatile var isRecording: Boolean = false
            private set
        /** File name of the most recent local recording (started or completed), or null if none this app run. */
        @Volatile var lastRecordingFileName: String? = null
            private set
        /**
         * Human-readable description of where the last recording was saved (e.g. "Music/Malfoozat e Akhtar"),
         * shown to the user so they know where to look for it -- Phase 8c fix for recordings being written to
         * app-private storage that's invisible in normal file browsing.
         */
        @Volatile var lastRecordingLocation: String? = null
            private set
        /** Highest listener count seen this session, for the session-history log (Phase 9). */
        @Volatile var peakListenerCount: Int = 0
            private set
        /** Cumulative bytes uploaded this session, mirrored from the engine every poll tick (Phase 9). */
        @Volatile var bytesUploadedTotal: Long = 0
            private set
        fun start(context: Context) {
            // Phase 11o: mark CONNECTING right here, before the service is
            // even dispatched. Until this existed, `state` still held the
            // PREVIOUS session's STOPPED (or IDLE on a fresh launch) for the
            // tens of milliseconds it takes the service to start, and
            // MainActivity's 300ms poller could read that first and conclude
            // the broadcast had already ended -- dropping back to idle, so
            // no "Broadcast Started" dialog, REC greyed out, and the mic
            // preview restarting right on top of the engine's own capture.
            // A pure race, hence "only sometimes".
            state = BroadcastEngine.State.CONNECTING
            val intent = Intent(context, BroadcastService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, BroadcastService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }

        /**
         * Phase 11p: works whether or not anything is live. With nothing
         * running this starts the service itself for a record-only session,
         * which is why it uses startForegroundService (and marks the state
         * up front, for the same reason as [start]).
         */
        fun startRecording(context: Context) {
            if (state != BroadcastEngine.State.LIVE &&
                state != BroadcastEngine.State.CONNECTING &&
                state != BroadcastEngine.State.RECONNECTING
            ) {
                state = BroadcastEngine.State.RECORDING
            }
            val intent = Intent(context, BroadcastService::class.java).apply { action = ACTION_START_RECORDING }
            context.startForegroundService(intent)
        }

        fun stopRecording(context: Context) {
            val intent = Intent(context, BroadcastService::class.java).apply { action = ACTION_STOP_RECORDING }
            context.startService(intent)
        }

        fun setMicMuted(context: Context, muted: Boolean) {
            val intent = Intent(context, BroadcastService::class.java).apply {
                action = if (muted) ACTION_MUTE_MIC else ACTION_UNMUTE_MIC
            }
            context.startService(intent)
        }

        fun setNoiseReduction(context: Context, enabled: Boolean) {
            val intent = Intent(context, BroadcastService::class.java).apply {
                action = ACTION_SET_NOISE_REDUCTION
                putExtra(EXTRA_ENABLED, enabled)
            }
            context.startService(intent)
        }

        fun setBassLevel(context: Context, level: Int) {
            val intent = Intent(context, BroadcastService::class.java).apply {
                action = ACTION_SET_BASS_LEVEL
                putExtra(EXTRA_LEVEL, level)
            }
            context.startService(intent)
        }

        fun setEchoLevel(context: Context, level: Int) {
            val intent = Intent(context, BroadcastService::class.java).apply {
                action = ACTION_SET_ECHO_LEVEL
                putExtra(EXTRA_LEVEL, level)
            }
            context.startService(intent)
        }
    }

    // Phase 9: now also read from the listenerPoll background thread (for
    // the bytes-uploaded mirror), in addition to the main-thread-only
    // callers this already had -- @Volatile makes that cross-thread read
    // well-defined instead of relying on incidental JVM/ART behavior.
    @Volatile private var engine: BroadcastEngine? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var listenerPollThread: Thread? = null
    @Volatile private var listenerPolling = false

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private var audioManager: AudioManager? = null
    private var micDeviceCallback: android.media.AudioDeviceCallback? = null
    private var focusRequest: AudioFocusRequest? = null
    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> engine?.setFocusLost(true)
            AudioManager.AUDIOFOCUS_GAIN -> engine?.setFocusLost(false)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopBroadcast()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_START_RECORDING) {
            // Phase 11p: recording no longer needs a broadcast. With nothing
            // running, this starts a record-only session (mic + encoder, no
            // socket); with one already running it just opens the file.
            ensureSession(broadcast = false)
            beginLocalRecording()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_STOP_RECORDING) {
            endLocalRecording()
            // A record-only session exists purely for the recording, so
            // stopping the recording ends it (and the mic + notification).
            // While broadcasting, the session carries on as before.
            if (engine?.isBroadcasting == false) stopBroadcast()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_MUTE_MIC) {
            engine?.setManuallyMuted(true)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_UNMUTE_MIC) {
            engine?.setManuallyMuted(false)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_SET_NOISE_REDUCTION) {
            val enabled = intent.getBooleanExtra(EXTRA_ENABLED, true)
            engine?.setNoiseReduction(enabled)
            AppSettings.saveNoiseReduction(this, enabled)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_SET_BASS_LEVEL) {
            val level = intent.getIntExtra(EXTRA_LEVEL, 0)
            engine?.setBassLevel(level)
            AppSettings.saveBassLevel(this, level)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_SET_ECHO_LEVEL) {
            val level = intent.getIntExtra(EXTRA_LEVEL, 0)
            engine?.setEchoLevel(level)
            AppSettings.saveEchoLevel(this, level)
            return START_NOT_STICKY
        }

        ensureSession(broadcast = true)
        return START_NOT_STICKY
    }

    /**
     * Phase 11p: starts the capture session if it isn't running yet, either
     * broadcasting or record-only; if a record-only session IS running and
     * [broadcast] is true, takes it on air without disturbing the recording.
     */
    private fun ensureSession(broadcast: Boolean) {
        val existing = engine
        if (existing != null) {
            if (broadcast && !existing.isBroadcasting) {
                existing.enableBroadcast()
                updateNotification(BroadcastEngine.State.CONNECTING)
                registerNetworkCallback()
                startListenerPolling()
            }
            return
        }
        run {
            // Must be called within seconds of startForegroundService() --
            // do it first, before anything that could be slow.
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID,
                buildNotification(if (broadcast) BroadcastEngine.State.CONNECTING else BroadcastEngine.State.RECORDING),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
            acquireLocks()
            sessionStartRealtime = SystemClock.elapsedRealtime()

            val am = getSystemService(AUDIO_SERVICE) as AudioManager
            audioManager = am

            peakListenerCount = 0
            bytesUploadedTotal = 0
            sessionStartWallClock = System.currentTimeMillis()

            // Phase 11k: record the noise-reduction state in the debug log so
            // it can be confirmed after a session (Settings > View Debug Log).
            DebugLog.log(
                (if (broadcast) "Going live" else "Starting recording session") +
                    " with noise reduction " + if (AppSettings.noiseReduction(this)) "ON" else "OFF"
            )
            engine = BroadcastEngine(
                AppSettings.host(this),
                AppSettings.port(this),
                AppSettings.username(this),
                AppSettings.password(this),
                AppSettings.mount(this),
                AudioRouting.resolveSampleRate(am, AppSettings.sampleRate(this)),
                AppSettings.bitRateBps(this),
                AppSettings.bassLevel(this),
                AppSettings.echoLevel(this),
                AppSettings.noiseReduction(this),
                broadcast,
                am,
                this
            ).also { it.start() }

            requestAudioFocus(am)
            // Phase 11y: watched here rather than in the Activity, so a mic
            // plugged in during a long majlis is picked up even with the
            // screen off or the app in the background.
            registerMicDeviceCallback(am)
            // Only a broadcasting session needs the network callback and the
            // listener-count polling; a record-only one touches no network.
            if (broadcast) {
                registerNetworkCallback()
                startListenerPolling()
            }
        }
    }

    private fun stopBroadcast() {
        // Teardown order matters (section 5): detach the foreground
        // notification BEFORE releasing the mic. Releasing the mic while
        // still an active `microphone` FGS can trip the Android 14+
        // watchdog.
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // Finalize any in-progress local recording BEFORE tearing down the
        // engine -- previously, stopping the broadcast without first
        // tapping "Stop Recording" left the recording stuck: engine.stop()
        // below closes the file's OutputStream (bytes are all there), but
        // never clears the MediaStore row's IS_PENDING flag, so the file
        // was invisible in the Recordings screen, Files app, and every
        // other app -- it looked like it was never saved at all.
        // endLocalRecording() is the same finalize path "Stop Recording"
        // already uses, so calling it here covers the case the user forgot.
        if (isRecording) endLocalRecording()
        // Phase 11p: a record-only session was never on air, so it doesn't
        // belong in the broadcast history (which counts listeners and MB).
        val wasBroadcasting = engine?.isBroadcasting != false
        engine?.stop() // also flushes/closes any open local recording
        engine = null
        unregisterMicDeviceCallback()

        unregisterNetworkCallback()
        abandonAudioFocus()
        releaseLocks()
        stopListenerPolling()
        if (wasBroadcasting) recordSessionHistoryIfMeaningful()
        manuallyMuted = false
        state = BroadcastEngine.State.STOPPED
        sessionStartRealtime = 0
        stopSelf()
    }

    /**
     * Phase 9: logs this session to SessionHistory once it's actually
     * ending, using the wall-clock start time paired with
     * sessionStartRealtime for an accurate elapsed duration. Skips
     * sessions under 3s -- almost certainly an accidental tap, not a real
     * majlis, and not worth cluttering the history screen with.
     */
    private fun recordSessionHistoryIfMeaningful() {
        if (sessionStartRealtime == 0L) return
        val durationMs = SystemClock.elapsedRealtime() - sessionStartRealtime
        if (durationMs < 3_000L) return
        SessionHistory.record(
            this,
            SessionHistory.Entry(
                startedAtMs = sessionStartWallClock,
                durationMs = durationMs,
                peakListeners = peakListenerCount,
                bytesUploaded = bytesUploadedTotal
            )
        )
    }

    /** MediaStore Uri of the recording currently in progress (Android 10+ only), for finalizing on stop. */
    private var recordingUri: Uri? = null

    /**
     * Starts a local recording of the current session. No-op if not live or already recording.
     *
     * Phase 8c fix: recordings used to be written to app-specific external storage
     * (getExternalFilesDir), which Android 11+ hides from the Files app and every other
     * file browser -- that's why finished recordings were "nowhere to be found". Recordings
     * are now saved to the public Music/Malfoozat e Akhtar folder via RecordingStorage
     * (MediaStore on Android 10+, a direct public-directory file on very old Android), so
     * they show up in Files, in Music apps, and are pickable from any file picker.
     */
    private fun beginLocalRecording() {
        val e = engine ?: return
        if (isRecording) return
        val name = "majlis_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val target = RecordingStorage.open(this, name)
        if (target != null && e.startLocalRecording(target.out)) {
            isRecording = true
            lastRecordingFileName = "$name.aac"
            lastRecordingLocation = "Music/${RecordingStorage.SUBFOLDER}"
            recordingUri = target.uri
        } else {
            recordingUri = null
            DebugLog.log("Local recording could not be started (storage unavailable)")
        }
    }

    private fun endLocalRecording() {
        if (!isRecording) return
        engine?.stopLocalRecording()
        isRecording = false
        RecordingStorage.finalize(this, recordingUri)
        recordingUri = null
    }

    override fun onDestroy() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // Same finalize-before-teardown safety net as stopBroadcast() --
        // covers the service being torn down some other way (e.g. the OS
        // killing it) while a recording was still in progress.
        if (isRecording) endLocalRecording()
        val wasBroadcasting = engine?.isBroadcasting != false
        engine?.stop()
        engine = null
        unregisterMicDeviceCallback()

        unregisterNetworkCallback()
        abandonAudioFocus()
        releaseLocks()
        stopListenerPolling()
        if (wasBroadcasting) recordSessionHistoryIfMeaningful()
        manuallyMuted = false
        sessionStartRealtime = 0
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ================= BroadcastEngine.Listener =================

    override fun onStateChanged(newState: BroadcastEngine.State, error: String?) {
        state = newState
        lastError = error
        if (newState == BroadcastEngine.State.STOPPED || newState == BroadcastEngine.State.IDLE) {
            // Don't resurrect the notification here. Teardown order (section
            // 5) requires stopForeground() to run BEFORE engine.stop()
            // releases the mic -- but engine.stop() itself sets the
            // engine's state to STOPPED as its last step, which reaches
            // this callback right after the notification was already
            // removed. Without this guard, that re-posts it via notify()
            // a moment after stopForeground() just took it away.
            return
        }
        updateNotification(newState)
    }

    override fun onTelemetry(
        drops: Long, reconnects: Int, scoRefusals: Int, muted: Boolean,
        depth: Int, bursts: Int, manualMute: Boolean
    ) {
        dropCount = drops
        reconnectCount = reconnects
        scoRefusalCount = scoRefusals
        queueDepth = depth
        burstDropEvents = bursts
        val changed = focusLost != muted || manuallyMuted != manualMute
        focusLost = muted
        manuallyMuted = manualMute
        if (changed) updateNotification(state)
    }

    override fun onLevelUpdate(level: Int, clipping: Boolean, bands: IntArray) {
        micLevel = level
        micClipping = clipping
        // Copy: the engine reuses its own array between reports.
        micSpectrum = bands.copyOf()
    }

    // ================= Network handover (section 7) =================

    private fun registerNetworkCallback() {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        connectivityManager = cm

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                engine?.notifyNetworkLost()
            }
            override fun onAvailable(network: Network) {
                engine?.notifyNetworkAvailable()
            }
        }
        networkCallback = callback
        try {
            cm.registerNetworkCallback(request, callback)
        } catch (_: Throwable) {
            // Best-effort -- the writer thread's own write-timeout still
            // catches a dead connection even if this registration fails.
        }
    }

    private fun unregisterNetworkCallback() {
        val cm = connectivityManager ?: return
        val callback = networkCallback ?: return
        try { cm.unregisterNetworkCallback(callback) } catch (_: Throwable) {}
        connectivityManager = null
        networkCallback = null
    }

    // ================= Audio focus / silence generator (section 6) =================

    private fun requestAudioFocus(am: AudioManager) {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener(focusChangeListener)
            .build()
        focusRequest = request
        try { am.requestAudioFocus(request) } catch (_: Throwable) {}
    }

    /** Phase 11y: pokes the engine whenever the available mics change. */
    private fun registerMicDeviceCallback(am: AudioManager) {
        if (micDeviceCallback != null) return
        val callback = object : android.media.AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out android.media.AudioDeviceInfo>?) {
                engine?.onMicDevicesChanged()
            }

            override fun onAudioDevicesRemoved(removed: Array<out android.media.AudioDeviceInfo>?) {
                engine?.onMicDevicesChanged()
            }
        }
        am.registerAudioDeviceCallback(callback, null)
        micDeviceCallback = callback
    }

    private fun unregisterMicDeviceCallback() {
        val callback = micDeviceCallback ?: return
        try { audioManager?.unregisterAudioDeviceCallback(callback) } catch (_: Throwable) {}
        micDeviceCallback = null
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        val request = focusRequest ?: return
        try { am.abandonAudioFocusRequest(request) } catch (_: Throwable) {}
        focusRequest = null
        audioManager = null
    }

    // ================= Notification =================

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID, getString(R.string.notification_channel_name), NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(state: BroadcastEngine.State): Notification {
        val stopIntent = Intent(this, BroadcastService::class.java).apply { action = ACTION_STOP }
        val stopPendingIntent = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(statusTextFor(state))
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .addAction(0, getString(R.string.btn_stop_live), stopPendingIntent)
            .build()
    }

    private fun updateNotification(state: BroadcastEngine.State) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(state))
    }

    private fun statusTextFor(state: BroadcastEngine.State): String {
        val base = when (state) {
            BroadcastEngine.State.CONNECTING -> getString(
                R.string.status_live_connecting, AppSettings.host(this), AppSettings.port(this)
            )
            BroadcastEngine.State.LIVE -> getString(R.string.status_live_on_air)
            BroadcastEngine.State.RECORDING -> getString(R.string.status_live_recording)
            BroadcastEngine.State.RECONNECTING -> getString(R.string.status_live_reconnecting)
            BroadcastEngine.State.ERROR -> getString(R.string.status_live_error, lastError ?: "unknown")
            BroadcastEngine.State.STOPPED, BroadcastEngine.State.IDLE -> getString(R.string.status_live_stopped)
        }
        return if (state != BroadcastEngine.State.LIVE) {
            base
        } else if (focusLost) {
            base + getString(R.string.status_muted_suffix)
        } else if (manuallyMuted) {
            base + getString(R.string.status_muted_suffix_manual)
        } else {
            base
        }
    }

    // ================= Listener count (Phase 7) =================

    /**
     * Polls AzuraCast's now-playing API every LISTENER_POLL_INTERVAL_MS
     * while live, and (Phase 9) also mirrors the engine's cumulative
     * bytes-uploaded counter and tracks the session's peak listener count
     * on a much shorter STATS_TICK_MS cadence so the Broadcast screen's
     * data-used readout stays reasonably live. Runs on its own plain
     * thread rather than the writer/capture threads -- this must never
     * share a thread with, block, or otherwise affect the actual streaming
     * pipeline (section 0: "touches nothing in the streaming pipeline").
     * Any fetch failure just leaves listenerCount as whatever it last was
     * (or null); never surfaced as an error to the broadcaster.
     */
    private fun startListenerPolling() {
        listenerPolling = true
        listenerPollThread = Thread({
            var msSincePoll = LISTENER_POLL_INTERVAL_MS // fetch immediately on the first tick
            while (listenerPolling) {
                if (state == BroadcastEngine.State.LIVE) {
                    bytesUploadedTotal = engine?.bytesUploaded() ?: bytesUploadedTotal
                    if (msSincePoll >= LISTENER_POLL_INTERVAL_MS) {
                        msSincePoll = 0
                        val info = ListenerCountFetcher.fetch(
                            AppSettings.apiBaseUrl(this@BroadcastService),
                            BuildConfig.AZURACAST_STATION_SHORTCODE.takeIf { it.isNotBlank() }
                        )
                        listenerCount = info?.listenerCount
                        if (info?.publicPlayerUrl != null) publicPlayerUrl = info.publicPlayerUrl
                        val count = info?.listenerCount
                        if (count != null && count > peakListenerCount) peakListenerCount = count
                    }
                }
                try {
                    Thread.sleep(STATS_TICK_MS)
                    msSincePoll += STATS_TICK_MS
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "BroadcastService-listenerPoll").apply { start() }
    }

    private fun stopListenerPolling() {
        listenerPolling = false
        listenerPollThread?.interrupt()
        listenerPollThread = null
        listenerCount = null
    }

    // ================= Wake / WiFi locks =================

    private fun acquireLocks() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MajlisBroadcast:capture").apply { acquire() }

        val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "MajlisBroadcast:wifi").apply { acquire() }
    }

    private fun releaseLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Throwable) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Throwable) {}
        wakeLock = null
        wifiLock = null
    }
}
