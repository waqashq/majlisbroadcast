package org.waqashq.majlisbroadcast

import android.content.ContentUris
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.MotionEvent

import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Phase 9: in-app browser for local recordings, so you never have to leave
 * the app or dig through the Music folder to find/play/share one. Queries
 * MediaStore directly for anything saved under RecordingStorage.SUBFOLDER
 * (Android 10+, matching where RecordingStorage actually writes) --
 * content:// Uris from MediaStore are already shareable to other apps
 * without needing a FileProvider.
 *
 * Phase 11s turned each row into a proper little player, at the user's
 * request: icon transport (rewind / play-pause / forward / stop / speed /
 * edit / share / delete) instead of wide text buttons, a scrub bar, and
 * playback that now lives in [PlaybackService] so it survives the screen
 * locking and gets a media notification. This screen owns no MediaPlayer at
 * all any more -- it sends intents and mirrors the service's state on a
 * 250ms tick, which also keeps every row correct when playback is driven
 * from the notification instead of from here.
 */
class RecordingsActivity : AppCompatActivity() {

    private data class Recording(
        val uri: Uri,
        val displayName: String,
        val dateAddedSec: Long,
        val durationMs: Long,
        val sizeBytes: Long
    )

    /** The per-row views the playback tick has to keep in sync. */
    private class RowViews(
        val recording: Recording,
        val seekBar: SeekBar,
        val positionText: TextView,
        val playPauseIcon: ImageView,
        val speedLabel: TextView
    )

    private val rows = ArrayList<RowViews>()
    private val uiHandler = Handler(Looper.getMainLooper())

    /** Where each recording resumes from, for rows that aren't the one loaded in the service. */
    private val startPositions = HashMap<Uri, Int>()
    private var scrubbingUri: Uri? = null
    /** Last file the service had loaded, so releasing it can rewind that row. */
    private var lastServiceUri: Uri? = null

    private val playbackTicker = object : Runnable {
        override fun run() {
            syncRows()
            uiHandler.postDelayed(this, 250)
        }
    }

    /**
     * Phase 11p: lets the list include recordings this app made before a
     * reinstall (MediaStore only hands back rows the CURRENT install owns).
     * Asked for once, on first open; declining just means the list shows the
     * recordings made since, and everything else here still works.
     */
    private val requestAudioRead = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { buildUi() }

    private var askedForAudioRead = false

    /**
     * Phase 11q: deleting a recording this install doesn't own (anything
     * made before a reinstall, or before app data was cleared) is refused by
     * MediaStore with a SecurityException -- which is exactly what "couldn't
     * delete this recording" was. Android's own answer is a system consent
     * dialog: this launches it and deletes on approval.
     */
    private var pendingDeleteName: String? = null
    private val deleteConsent = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val name = pendingDeleteName
        pendingDeleteName = null
        if (result.resultCode == RESULT_OK) {
            Toast.makeText(this, getString(R.string.recordings_deleted_toast), Toast.LENGTH_SHORT).show()
        } else if (name != null) {
            // Declined at the system dialog -- not an error worth alarming about.
            DebugLog.log("Recording delete declined at system prompt: $name")
        }
        buildUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
    }

    override fun onResume() {
        super.onResume()
        // Rebuild (not just refresh) on every resume, not only on first
        // create -- launchMode="singleTask" means returning to this tab via
        // the bottom nav reuses this same instance rather than recreating
        // it, so this is the only reliable place to pick up recordings
        // added/removed while this screen was in the background.
        buildUi()
        maybeAskForAudioRead()
        // Phase 11t: sweep compressed-for-sharing copies left from hours ago.
        AudioCompressor.clearOldCache(this)
        uiHandler.removeCallbacks(playbackTicker)
        uiHandler.post(playbackTicker)
    }

    override fun onPause() {
        super.onPause()
        // Phase 11s: playback deliberately KEEPS GOING here (that's the whole
        // point of the service) -- only the UI tick stops.
        uiHandler.removeCallbacks(playbackTicker)
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(playbackTicker)
        super.onDestroy()
    }

    private fun audioReadPermission(): String? = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> android.Manifest.permission.READ_MEDIA_AUDIO
        else -> android.Manifest.permission.READ_EXTERNAL_STORAGE
    }

    private fun maybeAskForAudioRead() {
        if (askedForAudioRead) return
        askedForAudioRead = true
        val permission = audioReadPermission() ?: return
        if (checkSelfPermission(permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestAudioRead.launch(permission)
        }
    }

    private fun buildUi() {
        rows.clear()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiTheme.STUDIO_BG)
        }

        val header = studioHeader(getString(R.string.recordings_title)) { finish() }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 8, 40, 48)
        }

        val recordings = queryRecordings()
        if (recordings.isEmpty()) {
            val empty = studioCard(28)
            empty.addView(studioCardBody().apply {
                text = getString(R.string.recordings_empty)
                gravity = Gravity.CENTER
            })
            content.addView(
                empty,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            )
        } else {
            val dateFormat = SimpleDateFormat("MMM d, yyyy -- h:mm a", Locale.getDefault())
            recordings.forEachIndexed { index, rec ->
                content.addView(
                    buildRow(rec, dateFormat),
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        // Phase 11s: 20 -> 44, part of making the cards read as
                        // separate items (the lighter fill is the other half).
                        topMargin = if (index == 0) 0 else 44
                    }
                )
            }
        }

        val scrollView = ScrollView(this).apply { addView(content) }
        val nav = buildBottomNav(NavTab.RECORDINGS)

        root.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(scrollView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(nav, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        setContentView(root)
        syncRows()
    }

    private fun buildRow(rec: Recording, dateFormat: SimpleDateFormat): LinearLayout {
        val row = studioCard(28).apply { background = UiTheme.recordingCard() }
        row.addView(
            TextView(this).apply {
                text = rec.displayName
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(UiTheme.STUDIO_TEXT_PRIMARY)
            }
        )
        row.addView(
            studioCardBody().apply {
                text = getString(
                    R.string.recordings_row_detail,
                    dateFormat.format(Date(rec.dateAddedSec * 1000)),
                    formatDuration(rec.durationMs),
                    formatMegabytes(rec.sizeBytes)
                )
                textSize = 12f
            },
            topMarginParams(6)
        )

        val positionText = TextView(this).apply {
            textSize = 11f
            setTextColor(UiTheme.STUDIO_TEXT_MUTED)
            text = positionLabel(startPositions[rec.uri]?.toLong() ?: 0L, rec.durationMs)
        }
        val seekBar = SeekBar(this).apply {
            max = if (rec.durationMs > 0) rec.durationMs.toInt() else 1
            progress = startPositions[rec.uri] ?: 0
            progressTintList = ColorStateList.valueOf(UiTheme.STUDIO_BORDER_TEAL)
            thumbTintList = ColorStateList.valueOf(UiTheme.STUDIO_BORDER_TEAL)
        }
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                startPositions[rec.uri] = progress
                positionText.text = positionLabel(progress.toLong(), (bar?.max ?: 0).toLong())
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {
                // Hold off the ticker while a finger is on this bar, or it
                // would fight the drag by writing the player's position back.
                scrubbingUri = rec.uri
            }
            override fun onStopTrackingTouch(bar: SeekBar?) {
                scrubbingUri = null
                if (PlaybackService.currentUri == rec.uri) {
                    PlaybackService.seekTo(this@RecordingsActivity, bar?.progress ?: 0)
                }
            }
        })
        row.addView(seekBar, topMarginParams(12))
        row.addView(positionText, topMarginParams(2))

        // ---- icon transport, replacing the old wide text buttons ----
        val playPauseIcon = iconButton(R.drawable.ic_play, R.string.btn_play, UiTheme.STUDIO_ON_AIR_GREEN) {
            onPlayPauseClicked(rec)
        }
        val speedLabel = TextView(this).apply {
            text = formatSpeed(PlaybackService.speed)
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(UiTheme.STUDIO_TEXT_SECONDARY)
            gravity = Gravity.CENTER
            background = UiTheme.outlinePillBackground(UiTheme.STUDIO_DIVIDER, strokeWidthPx = 2)
            setPadding(12, 10, 12, 10)
            contentDescription = getString(R.string.btn_speed)
            isClickable = true
            isFocusable = true
            setOnClickListener { cycleSpeed() }
        }

        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val cell = { LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f) }
        buttonRow.addView(
            repeatingIconButton(R.drawable.ic_rewind, R.string.btn_rewind, rec, forward = false), cell()
        )
        buttonRow.addView(playPauseIcon, cell())
        buttonRow.addView(
            repeatingIconButton(R.drawable.ic_forward, R.string.btn_forward, rec, forward = true), cell()
        )
        buttonRow.addView(
            iconButton(R.drawable.ic_stop, R.string.btn_stop_playback, UiTheme.STUDIO_TEXT_SECONDARY) {
                onStopClicked(rec)
            },
            cell()
        )
        buttonRow.addView(speedLabel, cell())
        buttonRow.addView(
            iconButton(R.drawable.ic_edit, R.string.btn_edit, UiTheme.STUDIO_TEXT_SECONDARY) {
                startActivity(
                    Intent(this, EditRecordingActivity::class.java)
                        .putExtra(EditRecordingActivity.EXTRA_URI, rec.uri.toString())
                        .putExtra(EditRecordingActivity.EXTRA_NAME, rec.displayName)
                )
            },
            cell()
        )
        buttonRow.addView(
            iconButton(R.drawable.ic_share, R.string.btn_share, UiTheme.STUDIO_TEXT_SECONDARY) {
                shareRecording(rec)
            },
            cell()
        )
        buttonRow.addView(
            iconButton(R.drawable.ic_delete, R.string.btn_delete, UiTheme.STUDIO_STOP_RED) {
                confirmDeleteRecording(rec)
            },
            cell()
        )
        row.addView(buttonRow, topMarginParams(14))

        rows.add(RowViews(rec, seekBar, positionText, playPauseIcon, speedLabel))
        return row
    }

    /**
     * Plain ImageView except that it overrides performClick(). The
     * rewind/forward buttons need a touch listener for press-and-hold, and
     * a view that takes raw touches has to keep a real click path for
     * TalkBack -- this is what routes it there (and what satisfies lint's
     * ClickableViewAccessibility check).
     */
    private class TransportImageView(context: android.content.Context) :
        androidx.appcompat.widget.AppCompatImageView(context) {
        override fun performClick(): Boolean = super.performClick()
    }

    private fun iconButton(iconRes: Int, labelRes: Int, tint: Int, onClick: () -> Unit): TransportImageView =
        TransportImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(tint)
            contentDescription = getString(labelRes)
            background = UiTheme.roundOutline(UiTheme.STUDIO_DIVIDER, strokeWidthPx = 2)
            setPadding(16, 16, 16, 16)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    /**
     * Rewind/forward: one tap jumps 10s; holding repeats, and the jump grows
     * the longer it's held (10s -> 30s -> 60s), which is how scrubbing
     * through an hour-long majlis stays practical.
     */
    private fun repeatingIconButton(iconRes: Int, labelRes: Int, rec: Recording, forward: Boolean): ImageView {
        val step = if (forward) PlaybackService.SEEK_STEP_MS else -PlaybackService.SEEK_STEP_MS
        // The click listener is the single seek path: a tap triggers it
        // directly, and a hold calls performClick()'s sibling below. Keeping
        // it a real OnClickListener is also what makes the button work for
        // TalkBack, which never sends raw touch events.
        val button: TransportImageView = iconButton(iconRes, labelRes, UiTheme.STUDIO_TEXT_SECONDARY) { seekRelative(rec, step) }
        var heldSince = 0L
        var repeated = false
        val repeater = object : Runnable {
            override fun run() {
                repeated = true
                val heldMs = android.os.SystemClock.elapsedRealtime() - heldSince
                // Hold longer, jump further: 10s -> 30s -> 60s a tick, which
                // is what makes scrubbing an hour-long majlis practical.
                val grownStep = when {
                    heldMs > 4_000 -> 60_000
                    heldMs > 2_000 -> 30_000
                    else -> PlaybackService.SEEK_STEP_MS
                }
                seekRelative(rec, if (forward) grownStep else -grownStep)
                uiHandler.postDelayed(this, 350)
            }
        }
        button.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    heldSince = android.os.SystemClock.elapsedRealtime()
                    repeated = false
                    v.isPressed = true
                    // First repeat only after the long-press threshold, so a
                    // normal tap stays a single 10s jump.
                    uiHandler.postDelayed(repeater, 600)
                }
                MotionEvent.ACTION_UP -> {
                    uiHandler.removeCallbacks(repeater)
                    v.isPressed = false
                    if (!repeated) v.performClick()
                }
                MotionEvent.ACTION_CANCEL -> {
                    uiHandler.removeCallbacks(repeater)
                    v.isPressed = false
                }
            }
            true
        }
        return button
    }

    /** Seeks the service when this row is the one loaded, else just moves its own bar. */
    private fun seekRelative(rec: Recording, deltaMs: Int) {
        if (PlaybackService.currentUri == rec.uri) {
            PlaybackService.seekBy(this, deltaMs)
            return
        }
        val max = if (rec.durationMs > 0) rec.durationMs.toInt() else 0
        val next = ((startPositions[rec.uri] ?: 0) + deltaMs).coerceIn(0, max)
        startPositions[rec.uri] = next
        syncRows()
    }

    private fun onPlayPauseClicked(rec: Recording) {
        if (PlaybackService.currentUri == rec.uri) {
            PlaybackService.togglePlayPause(this)
            return
        }
        if (PlaybackService.captureInProgress()) {
            Toast.makeText(this, getString(R.string.playback_blocked_capture), Toast.LENGTH_LONG).show()
            return
        }
        val start = (startPositions[rec.uri] ?: 0)
        PlaybackService.play(this, rec.uri, rec.displayName, start)
    }

    /** Stop also rewinds, per the user's "stop button will then reset the seeker". */
    private fun onStopClicked(rec: Recording) {
        startPositions.remove(rec.uri)
        if (PlaybackService.currentUri == rec.uri) PlaybackService.stop(this)
        syncRows()
    }

    private fun cycleSpeed() {
        val speeds = PlaybackService.SPEEDS
        val index = speeds.indexOfFirst { it == PlaybackService.speed }
        val next = speeds[(if (index < 0) 1 else index + 1) % speeds.size]
        PlaybackService.setSpeed(this, next)
        // The service only knows about it once it has a player; mirror it
        // here immediately so the label responds to every tap.
        rows.forEach { it.speedLabel.text = formatSpeed(next) }
    }

    /** Mirrors the service's state onto every row; the single place the UI updates. */
    private fun syncRows() {
        val playingUri = PlaybackService.currentUri
        val servicePosition = PlaybackService.positionMs()
        if (playingUri == null) {
            // The service only lets go of a file when it was stopped or it
            // finished, and both of those rewind -- so drop the remembered
            // position rather than leaving the bar parked where it ended.
            // (Pausing keeps the file loaded, so the position survives that.)
            lastServiceUri?.let { startPositions.remove(it) }
            lastServiceUri = null
        } else {
            lastServiceUri = playingUri
            if (scrubbingUri != playingUri) startPositions[playingUri] = servicePosition
        }
        for (row in rows) {
            val isCurrent = row.recording.uri == playingUri
            val position = if (isCurrent) servicePosition else (startPositions[row.recording.uri] ?: 0)
            if (isCurrent && PlaybackService.durationMs > 0 && row.seekBar.max != PlaybackService.durationMs) {
                // MediaStore's duration can be stale; the decoder's is right.
                row.seekBar.max = PlaybackService.durationMs
            }
            if (scrubbingUri != row.recording.uri) {
                row.seekBar.progress = position.coerceIn(0, row.seekBar.max)
                row.positionText.text = positionLabel(position.toLong(), row.seekBar.max.toLong())
            }
            row.playPauseIcon.setImageResource(
                if (isCurrent && PlaybackService.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
            )
            row.playPauseIcon.contentDescription =
                getString(if (isCurrent && PlaybackService.isPlaying) R.string.btn_pause else R.string.btn_play)
            row.playPauseIcon.setColorFilter(
                if (isCurrent) UiTheme.STUDIO_ON_AIR_GREEN else UiTheme.STUDIO_TEXT_SECONDARY
            )
            row.speedLabel.text = formatSpeed(PlaybackService.speed)
        }
    }

    private fun queryRecordings(): List<Recording> {
        val out = ArrayList<Recording>()
        // RecordingStorage only inserts via MediaStore on Android 10+ (Q) --
        // RELATIVE_PATH itself doesn't exist as a column before that.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return out
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE
        )
        val selection = "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?"
        val selectionArgs = arrayOf("%${RecordingStorage.SUBFOLDER}%")
        val sortOrder = "${MediaStore.Audio.Media.DATE_ADDED} DESC"
        try {
            contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, projection, selection, selectionArgs, sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
                val durCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                    out.add(
                        Recording(
                            uri = uri,
                            displayName = cursor.getString(nameCol) ?: "recording.aac",
                            dateAddedSec = cursor.getLong(dateCol),
                            durationMs = cursor.getLong(durCol),
                            sizeBytes = cursor.getLong(sizeCol)
                        )
                    )
                }
            }
        } catch (t: Throwable) {
            DebugLog.log("Recordings list query failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        return out
    }

    /** "1:05 / 8:30" for the row under the scrub bar. */
    private fun positionLabel(positionMs: Long, durationMs: Long): String =
        getString(R.string.recordings_position_format, formatDuration(positionMs), formatDuration(durationMs))

    /**
     * Phase 11t: offers to shrink the file first. A two-hour majlis is
     * ~60MB at the broadcast bitrate, which messaging apps baulk at; the
     * compressed copy lives in the cache and is never added to this list,
     * per the request ("just compress and send").
     */
    private fun shareRecording(rec: Recording) {
        // Phase 11u: a built sheet rather than AlertDialog.setItems, which
        // gave a bare list of strings. Each choice is a card showing what
        // you actually need to decide between -- resulting size and how
        // long the wait is -- and the speed/detail switch sits with them
        // because it changes both numbers above it.
        val dialog = androidx.appcompat.app.AlertDialog.Builder(
            this, androidx.appcompat.R.style.Theme_AppCompat_Dialog
        ).create()

        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 44, 44, 28)
            setBackgroundColor(UiTheme.STUDIO_CARD_BG)
        }
        sheet.addView(
            TextView(this).apply {
                text = getString(R.string.share_title)
                textSize = 17f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(UiTheme.STUDIO_TEXT_PRIMARY)
            }
        )
        sheet.addView(
            TextView(this).apply {
                text = getString(
                    R.string.share_subtitle,
                    formatDuration(rec.durationMs),
                    formatMegabytes(rec.sizeBytes)
                )
                textSize = 12f
                setTextColor(UiTheme.STUDIO_TEXT_MUTED)
            },
            topMarginParams(4)
        )

        fun detailFor(quality: AudioCompressor.Quality): String = getString(
            R.string.share_option_detail,
            formatMegabytes(AudioCompressor.estimateBytes(rec.durationMs, quality)),
            formatCompressTime(AudioCompressor.estimateSeconds(rec.durationMs))
        )

        sheet.addView(
            shareOptionCard(
                title = getString(R.string.share_original_title),
                detail = getString(R.string.share_original_detail, formatMegabytes(rec.sizeBytes)),
                accent = UiTheme.STUDIO_TEXT_SECONDARY
            ) {
                dialog.dismiss()
                sendShareIntent(rec.uri, "audio/aac")
            },
            topMarginParams(26)
        )

        for (quality in AudioCompressor.Quality.entries) {
            sheet.addView(
                shareOptionCard(
                    title = getString(quality.titleRes),
                    detail = detailFor(quality),
                    accent = UiTheme.STUDIO_ON_AIR_GREEN
                ) {
                    dialog.dismiss()
                    compressThenShare(rec, quality)
                },
                topMarginParams(14)
            )
        }

        sheet.addView(
            studioPillButton(getString(R.string.btn_cancel), 13f).apply {
                setTextColor(UiTheme.STUDIO_TEXT_SECONDARY)
                background = UiTheme.outlinePillBackground(UiTheme.STUDIO_DIVIDER, strokeWidthPx = 2)
                setOnClickListener { dialog.dismiss() }
            },
            topMarginParams(22)
        )

        dialog.setView(ScrollView(this).apply { addView(sheet) })
        dialog.show()
    }

    /** One tappable choice in the share sheet. */
    private fun shareOptionCard(
        title: String,
        detail: String,
        accent: Int,
        onClick: () -> Unit
    ): LinearLayout {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                TextView(this@RecordingsActivity).apply {
                    text = title
                    textSize = 15f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(accent)
                }
            )
            addView(
                TextView(this@RecordingsActivity).apply {
                    text = detail
                    textSize = 12f
                    setTextColor(UiTheme.STUDIO_TEXT_MUTED)
                }
            )
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiTheme.recordingCard()
            setPadding(30, 26, 30, 26)
            isClickable = true
            isFocusable = true
            addView(column, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(
                ImageView(this@RecordingsActivity).apply {
                    setImageResource(R.drawable.ic_share)
                    setColorFilter(accent)
                },
                LinearLayout.LayoutParams(52, 52)
            )
            setOnClickListener { onClick() }
        }
    }

    /** "about 40 seconds" / "about 4 minutes", for the share options. */
    private fun formatCompressTime(seconds: Int): String = when {
        seconds < 60 -> {
            val rounded = ((seconds + 4) / 5) * 5
            resources.getQuantityString(R.plurals.share_time_seconds, rounded, rounded)
        }
        else -> getString(R.string.share_time_minutes, (seconds + 59) / 60)
    }

    private fun sendShareIntent(uri: Uri, mimeType: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.recordings_share_chooser_title)))
    }

    /**
     * Re-encoding is real work (a two-hour recording takes a couple of
     * minutes), so it runs on a background thread behind a progress dialog
     * that can be cancelled; nothing is shared unless it finishes.
     */
    private fun compressThenShare(rec: Recording, quality: AudioCompressor.Quality) {
        val progressBar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = false
            progressTintList = ColorStateList.valueOf(UiTheme.STUDIO_BORDER_TEAL)
        }
        val statusText = TextView(this).apply {
            textSize = 13f
            setTextColor(UiTheme.STUDIO_TEXT_SECONDARY)
            text = getString(R.string.share_compressing_progress, 0)
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 36, 48, 12)
            addView(statusText)
            addView(progressBar, topMarginParams(16))
        }
        var cancelled = false
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this, androidx.appcompat.R.style.Theme_AppCompat_Dialog)
            .setTitle(getString(R.string.share_compressing_title))
            .setView(body)
            .setCancelable(false)
            .setNegativeButton(getString(R.string.btn_cancel)) { _, _ -> cancelled = true }
            .show()

        Thread({
            try {
                val file = AudioCompressor.compress(
                    context = this,
                    source = rec.uri,
                    baseName = rec.displayName.removeSuffix(".aac"),
                    quality = quality,
                    durationMsHint = rec.durationMs,
                    isCancelled = { cancelled }
                ) { percent ->
                    uiHandler.post {
                        progressBar.progress = percent
                        statusText.text = getString(R.string.share_compressing_progress, percent)
                    }
                }
                uiHandler.post {
                    dialog.dismiss()
                    if (cancelled) return@post
                    val shareUri = androidx.core.content.FileProvider.getUriForFile(
                        this, "$packageName.fileprovider", file
                    )
                    DebugLog.log(
                        "Shared compressed copy: ${file.name} " +
                            "(${formatMegabytes(rec.sizeBytes)}MB -> ${formatMegabytes(file.length())}MB)"
                    )
                    sendShareIntent(shareUri, "audio/mp4")
                }
            } catch (_: AudioCompressor.Cancelled) {
                uiHandler.post { dialog.dismiss() }
            } catch (t: Throwable) {
                DebugLog.log("Compression failed: ${t.javaClass.simpleName}: ${t.message}")
                uiHandler.post {
                    dialog.dismiss()
                    Toast.makeText(this, getString(R.string.share_compress_failed), Toast.LENGTH_LONG).show()
                }
            }
        }, "CompressForShare").start()
    }

    private fun confirmDeleteRecording(rec: Recording) {
        androidx.appcompat.app.AlertDialog.Builder(this, androidx.appcompat.R.style.Theme_AppCompat_Dialog)
            .setTitle(getString(R.string.recordings_delete_confirm_title))
            .setMessage(getString(R.string.recordings_delete_confirm_message, rec.displayName))
            .setPositiveButton(getString(R.string.btn_delete)) { _, _ -> deleteRecording(rec) }
            .setNegativeButton(getString(R.string.btn_cancel), null)
            .show()
    }

    private fun deleteRecording(rec: Recording) {
        if (PlaybackService.currentUri == rec.uri) PlaybackService.stop(this)
        try {
            val rows = contentResolver.delete(rec.uri, null, null)
            if (rows > 0) {
                Toast.makeText(this, getString(R.string.recordings_deleted_toast), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, getString(R.string.recordings_delete_failed), Toast.LENGTH_SHORT).show()
            }
        } catch (t: Throwable) {
            // Not ours to delete outright (see deleteConsent): ask the system
            // to confirm with the user, which is the only way Android allows
            // it. Everything else still fails safely with the old message.
            DebugLog.log("Recording delete needs consent: ${t.javaClass.simpleName}: ${t.message}")
            if (t is SecurityException && requestDeleteConsent(rec, t)) return
            Toast.makeText(this, getString(R.string.recordings_delete_failed), Toast.LENGTH_SHORT).show()
        }
        buildUi()
    }

    /**
     * True if a system delete-confirmation was launched for [rec]. Android 11+
     * has a purpose-built request for this; Android 10 instead attaches the
     * dialog to the exception it threw ([cause]).
     */
    private fun requestDeleteConsent(rec: Recording, cause: SecurityException): Boolean {
        val sender = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                MediaStore.createDeleteRequest(contentResolver, listOf(rec.uri)).intentSender
            // API 29 only: RecoverableSecurityException doesn't exist below it,
            // and below 29 RecordingStorage writes plain files anyway, which
            // delete without any of this.
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                cause is android.app.RecoverableSecurityException ->
                cause.userAction.actionIntent.intentSender
            else -> null
        } ?: return false
        return try {
            pendingDeleteName = rec.displayName
            deleteConsent.launch(androidx.activity.result.IntentSenderRequest.Builder(sender).build())
            true
        } catch (t: Throwable) {
            DebugLog.log("Recording delete consent could not be shown: ${t.javaClass.simpleName}: ${t.message}")
            pendingDeleteName = null
            false
        }
    }

    // header/card/cardBody/pillButton/topMarginParams/formatDuration/
    // formatMegabytes moved to StudioUiKit.kt (shared with SettingsActivity/
    // HistoryActivity, which had their own near-identical copies) --
    // refactor only, no behavior change.

}
