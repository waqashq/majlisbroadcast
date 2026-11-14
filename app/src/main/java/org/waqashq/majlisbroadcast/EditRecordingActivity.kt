package org.waqashq.majlisbroadcast

import android.content.ContentUris
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Phase 11s: light audio editing for a saved recording, at the user's
 * request ("trim, delete selection, add snippet ... so that we can refine
 * the audio if need to and then share").
 *
 * Everything is frame-splicing via [AdtsAudio] -- no decode, no re-encode,
 * so edits are instant and lossless even on an hour-long file, snapping to
 * the ~23ms AAC frame grid.
 *
 * The original file is never touched: editing builds a NEW recording in the
 * same Music folder, so a bad edit can't cost a majlis. Preview writes the
 * current edit to the app's cache and plays it through the same
 * [PlaybackService] the Recordings list uses.
 */
class EditRecordingActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URI = "org.waqashq.majlisbroadcast.extra.EDIT_URI"
        const val EXTRA_NAME = "org.waqashq.majlisbroadcast.extra.EDIT_NAME"
        private const val PREVIEW_FILE = "edit_preview.aac"
    }

    private var sourceName: String = ""
    private var segments: List<AdtsAudio.Segment> = emptyList()
    private val undoStack = ArrayList<List<AdtsAudio.Segment>>()
    private var msPerFrame = 1024 * 1000.0 / 44100.0

    private lateinit var lengthText: TextView
    private lateinit var selectionText: TextView
    private lateinit var startBar: SeekBar
    private lateinit var endBar: SeekBar
    private lateinit var undoButton: android.widget.Button
    private lateinit var saveButton: android.widget.Button

    private val uiHandler = Handler(Looper.getMainLooper())
    /** While previewing a selection, stop at its end instead of running on. */
    private var previewStopAtMs = -1
    private val previewWatcher = object : Runnable {
        override fun run() {
            if (previewStopAtMs > 0 && PlaybackService.isPlaying &&
                PlaybackService.positionMs() >= previewStopAtMs
            ) {
                PlaybackService.stop(this@EditRecordingActivity)
                previewStopAtMs = -1
            }
            if (previewStopAtMs > 0) uiHandler.postDelayed(this, 150)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        val uri = intent?.getStringExtra(EXTRA_URI)?.let(Uri::parse)
        sourceName = intent?.getStringExtra(EXTRA_NAME).orEmpty().removeSuffix(".aac")
        if (uri == null || !load(uri)) {
            Toast.makeText(this, getString(R.string.editor_load_failed), Toast.LENGTH_LONG).show()
            finish()
            return
        }
        buildUi()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(previewWatcher)
        super.onDestroy()
    }

    private fun load(uri: Uri): Boolean = try {
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
        val clip = bytes?.let { AdtsAudio.parse(it) }
        if (clip == null) {
            false
        } else {
            msPerFrame = clip.msPerFrame
            segments = listOf(AdtsAudio.Segment(clip, 0, clip.frameCount))
            true
        }
    } catch (t: Throwable) {
        DebugLog.log("Editor could not open recording: ${t.javaClass.simpleName}: ${t.message}")
        false
    }

    // ================= UI =================

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiTheme.STUDIO_BG)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 8, 40, 48)
        }

        val card = studioCard(28)
        card.addView(
            TextView(this).apply {
                text = sourceName
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(UiTheme.STUDIO_TEXT_PRIMARY)
            }
        )
        lengthText = studioCardBody().apply { textSize = 12f }
        card.addView(lengthText, topMarginParams(6))

        // Two bars rather than a custom two-thumb widget: each is draggable
        // with a clear label, and they read correctly to a screen reader.
        card.addView(
            studioCardBody().apply {
                text = getString(R.string.editor_selection_start)
                textSize = 12f
            },
            topMarginParams(18)
        )
        startBar = timelineBar()
        card.addView(startBar, topMarginParams(2))
        card.addView(
            studioCardBody().apply {
                text = getString(R.string.editor_selection_end)
                textSize = 12f
            },
            topMarginParams(10)
        )
        endBar = timelineBar()
        card.addView(endBar, topMarginParams(2))

        selectionText = studioCardBody().apply { textSize = 12f }
        card.addView(selectionText, topMarginParams(10))

        val playRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        playRow.addView(
            studioPillButton(getString(R.string.editor_play_selection), 13f).apply {
                setOnClickListener { previewSelection() }
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 12 }
        )
        playRow.addView(
            studioPillButton(getString(R.string.editor_play_all), 13f).apply {
                setOnClickListener { previewWhole() }
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        card.addView(playRow, topMarginParams(18))

        val editRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        editRow1.addView(
            studioPillButton(getString(R.string.editor_trim), 13f).apply {
                setOnClickListener { applyTrim() }
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 12 }
        )
        editRow1.addView(
            studioPillButton(getString(R.string.editor_delete_selection), 13f).apply {
                setTextColor(UiTheme.STUDIO_STOP_RED)
                background = UiTheme.outlinePillBackground(UiTheme.STUDIO_STOP_RED)
                setOnClickListener { applyDeleteSelection() }
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        card.addView(editRow1, topMarginParams(12))

        val editRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        editRow2.addView(
            studioPillButton(getString(R.string.editor_insert), 13f).apply {
                setOnClickListener { chooseSnippet() }
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = 12 }
        )
        undoButton = studioPillButton(getString(R.string.editor_undo), 13f).apply {
            setOnClickListener { undo() }
        }
        editRow2.addView(undoButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(editRow2, topMarginParams(12))

        saveButton = studioPillButton(getString(R.string.editor_save), 14f).apply {
            setTextColor(UiTheme.STUDIO_BG)
            background = UiTheme.pillButtonBackground(UiTheme.STUDIO_ON_AIR_GREEN)
            setOnClickListener { saveAsNew() }
        }
        card.addView(saveButton, topMarginParams(20))

        card.addView(
            studioCardBody().apply {
                text = getString(R.string.editor_hint)
                textSize = 11f
            },
            topMarginParams(14)
        )

        content.addView(
            card,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        root.addView(
            studioHeader(getString(R.string.editor_title)) { finish() },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        root.addView(
            ScrollView(this).apply { addView(content) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        setContentView(root)
        refresh(resetSelection = true)
    }

    private fun timelineBar(): SeekBar = SeekBar(this).apply {
        progressTintList = ColorStateList.valueOf(UiTheme.STUDIO_BORDER_TEAL)
        thumbTintList = ColorStateList.valueOf(UiTheme.STUDIO_BORDER_TEAL)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) refresh(resetSelection = false)
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
    }

    private fun refresh(resetSelection: Boolean) {
        val durationMs = AdtsAudio.durationMs(segments)
        startBar.max = durationMs
        endBar.max = durationMs
        if (resetSelection) {
            startBar.progress = 0
            endBar.progress = durationMs
        } else {
            // Keep start <= end without fighting the finger that's dragging.
            if (startBar.progress > endBar.progress) {
                if (startBar.isPressed) endBar.progress = startBar.progress
                else startBar.progress = endBar.progress
            }
        }
        lengthText.text = getString(
            R.string.editor_length,
            formatDuration(durationMs.toLong()),
            formatMegabytes(AdtsAudio.byteSize(segments))
        )
        selectionText.text = getString(
            R.string.editor_selection,
            formatDuration(startBar.progress.toLong()),
            formatDuration(endBar.progress.toLong()),
            formatDuration((endBar.progress - startBar.progress).toLong())
        )
        undoButton.isEnabled = undoStack.isNotEmpty()
        undoButton.alpha = if (undoStack.isNotEmpty()) 1f else 0.5f
        saveButton.isEnabled = segments.isNotEmpty()
    }

    private fun frameOf(ms: Int): Int = (ms / msPerFrame).toInt()

    // ================= Operations =================

    private fun push() {
        undoStack.add(segments)
        // One long majlis of undo history is plenty; segments are tiny, but
        // the cap keeps a long editing session from growing without bound.
        if (undoStack.size > 20) undoStack.removeAt(0)
    }

    private fun applyTrim() {
        val from = frameOf(startBar.progress)
        val to = frameOf(endBar.progress)
        if (to - from <= 0) {
            Toast.makeText(this, getString(R.string.editor_empty_selection), Toast.LENGTH_SHORT).show()
            return
        }
        push()
        segments = AdtsAudio.trim(segments, from, to)
        stopPreview()
        refresh(resetSelection = true)
        Toast.makeText(this, getString(R.string.editor_trimmed), Toast.LENGTH_SHORT).show()
    }

    private fun applyDeleteSelection() {
        val from = frameOf(startBar.progress)
        val to = frameOf(endBar.progress)
        if (to - from <= 0) {
            Toast.makeText(this, getString(R.string.editor_empty_selection), Toast.LENGTH_SHORT).show()
            return
        }
        if (to - from >= AdtsAudio.totalFrames(segments)) {
            Toast.makeText(this, getString(R.string.editor_delete_all_blocked), Toast.LENGTH_LONG).show()
            return
        }
        push()
        segments = AdtsAudio.delete(segments, from, to)
        stopPreview()
        refresh(resetSelection = true)
        Toast.makeText(this, getString(R.string.editor_deleted), Toast.LENGTH_SHORT).show()
    }

    private fun undo() {
        if (undoStack.isEmpty()) return
        segments = undoStack.removeAt(undoStack.size - 1)
        stopPreview()
        refresh(resetSelection = true)
    }

    /** Pick another recording and splice all of it in at the selection start. */
    private fun chooseSnippet() {
        val others = listOtherRecordings()
        if (others.isEmpty()) {
            Toast.makeText(this, getString(R.string.editor_no_snippets), Toast.LENGTH_SHORT).show()
            return
        }
        val names = others.map { it.second }.toTypedArray()
        AlertDialog.Builder(this, androidx.appcompat.R.style.Theme_AppCompat_Dialog)
            .setTitle(getString(R.string.editor_insert_title, formatDuration(startBar.progress.toLong())))
            .setItems(names) { _, which -> insertSnippet(others[which].first, names[which]) }
            .setNegativeButton(getString(R.string.btn_cancel), null)
            .show()
    }

    private fun insertSnippet(uri: Uri, name: String) {
        val clip = try {
            contentResolver.openInputStream(uri)?.use { it.readBytes() }?.let { AdtsAudio.parse(it) }
        } catch (t: Throwable) {
            DebugLog.log("Editor could not open snippet: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        if (clip == null) {
            Toast.makeText(this, getString(R.string.editor_load_failed), Toast.LENGTH_SHORT).show()
            return
        }
        val current = segments.firstOrNull()?.clip
        if (current != null && !current.compatibleWith(clip)) {
            // Different sample rate or channel count can't be spliced without
            // re-encoding, which this editor deliberately never does.
            Toast.makeText(this, getString(R.string.editor_incompatible), Toast.LENGTH_LONG).show()
            return
        }
        push()
        segments = AdtsAudio.insert(segments, frameOf(startBar.progress), clip)
        stopPreview()
        refresh(resetSelection = true)
        Toast.makeText(this, getString(R.string.editor_inserted, name), Toast.LENGTH_SHORT).show()
    }

    private fun listOtherRecordings(): List<Pair<Uri, String>> {
        val out = ArrayList<Pair<Uri, String>>()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return out
        val projection = arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME)
        try {
            contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?",
                arrayOf("%${RecordingStorage.SUBFOLDER}%"),
                "${MediaStore.Audio.Media.DATE_ADDED} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    val uri = ContentUris.withAppendedId(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cursor.getLong(idCol)
                    )
                    out.add(uri to (cursor.getString(nameCol) ?: "recording.aac"))
                }
            }
        } catch (t: Throwable) {
            DebugLog.log("Editor snippet list failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        return out
    }

    // ================= Preview =================

    private fun previewSelection() = preview(startBar.progress, endBar.progress)

    private fun previewWhole() = preview(0, AdtsAudio.durationMs(segments))

    /**
     * Writes the CURRENT edit to a cache file and plays that, so what you
     * hear is what Save would produce -- including cuts you've already made.
     */
    private fun preview(fromMs: Int, toMs: Int) {
        if (PlaybackService.captureInProgress()) {
            Toast.makeText(this, getString(R.string.playback_blocked_capture), Toast.LENGTH_LONG).show()
            return
        }
        val file = File(cacheDir, PREVIEW_FILE)
        try {
            file.outputStream().use { AdtsAudio.writeTo(segments, it) }
        } catch (t: Throwable) {
            DebugLog.log("Editor preview write failed: ${t.javaClass.simpleName}: ${t.message}")
            Toast.makeText(this, getString(R.string.editor_preview_failed), Toast.LENGTH_SHORT).show()
            return
        }
        previewStopAtMs = if (toMs > fromMs) toMs else -1
        PlaybackService.play(this, Uri.fromFile(file), getString(R.string.editor_preview_name, sourceName), fromMs)
        uiHandler.removeCallbacks(previewWatcher)
        if (previewStopAtMs > 0) uiHandler.postDelayed(previewWatcher, 150)
    }

    private fun stopPreview() {
        previewStopAtMs = -1
        uiHandler.removeCallbacks(previewWatcher)
        if (PlaybackService.currentUri?.scheme == "file") PlaybackService.stop(this)
    }

    // ================= Save =================

    private fun saveAsNew() {
        if (segments.isEmpty()) return
        stopPreview()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "${sourceName}_edit_$stamp"
        val target = RecordingStorage.open(this, name)
        if (target == null) {
            Toast.makeText(this, getString(R.string.editor_save_failed), Toast.LENGTH_LONG).show()
            return
        }
        try {
            target.out.use { AdtsAudio.writeTo(segments, it) }
            RecordingStorage.finalize(this, target.uri)
            DebugLog.log("Edited recording saved: $name.aac (${formatDuration(AdtsAudio.durationMs(segments).toLong())})")
            Toast.makeText(this, getString(R.string.editor_saved, "$name.aac"), Toast.LENGTH_LONG).show()
            finish()
        } catch (t: Throwable) {
            DebugLog.log("Editor save failed: ${t.javaClass.simpleName}: ${t.message}")
            Toast.makeText(this, getString(R.string.editor_save_failed), Toast.LENGTH_LONG).show()
        }
    }
}
