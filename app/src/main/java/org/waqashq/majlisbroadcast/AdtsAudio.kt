package org.waqashq.majlisbroadcast

import java.io.OutputStream

/**
 * Phase 11s: the editing engine behind the Edit screen -- trim, delete a
 * selection, insert another recording.
 *
 * Recordings are raw ADTS AAC: a bare run of self-contained frames, each
 * with its own 7-byte header carrying its own length, and each holding
 * exactly 1024 samples (~23ms at 44.1kHz). Nothing references anything
 * else, so cutting and splicing is just copying whole frames around -- no
 * decoding, no re-encoding, no quality loss, and fast even on an hour-long
 * majlis. The cost is that every edit point snaps to the nearest ~23ms,
 * which is far finer than anyone can place a cut by hand anyway.
 *
 * An edit is held as a list of [Segment]s pointing INTO the loaded files
 * rather than as a rebuilt byte array, so trimming an hour-long recording
 * costs a few objects instead of another copy of the audio, and undo is
 * just the previous list.
 */
object AdtsAudio {

    const val SAMPLES_PER_FRAME = 1024

    /** ADTS sampling-frequency table, indexed by the header's 4-bit field. */
    private val SAMPLE_RATES = intArrayOf(
        96000, 88200, 64000, 48000, 44100, 32000,
        24000, 22050, 16000, 12000, 11025, 8000, 7350
    )

    /** One loaded recording: its bytes plus where each frame starts. */
    class Clip(
        val bytes: ByteArray,
        /** Byte offset of each frame. */
        val offsets: IntArray,
        /** Byte length of each frame, same order. */
        val lengths: IntArray,
        val sampleRate: Int,
        val channels: Int
    ) {
        val frameCount: Int get() = offsets.size
        val msPerFrame: Double get() = SAMPLES_PER_FRAME * 1000.0 / sampleRate
        val durationMs: Int get() = (frameCount * msPerFrame).toInt()

        fun frameAt(ms: Int): Int = (ms / msPerFrame).toInt().coerceIn(0, frameCount)
        fun msAt(frame: Int): Int = (frame * msPerFrame).toInt()

        /** True if [other] can be spliced in without re-encoding. */
        fun compatibleWith(other: Clip): Boolean =
            sampleRate == other.sampleRate && channels == other.channels
    }

    /** A half-open run of frames [fromFrame, toFrame) taken from [clip]. */
    data class Segment(val clip: Clip, val fromFrame: Int, val toFrame: Int) {
        val frameCount: Int get() = (toFrame - fromFrame).coerceAtLeast(0)
    }

    /**
     * Reads [bytes] as ADTS. Returns null if it doesn't look like ADTS at
     * all (no frames found) -- every recording this app writes is ADTS, so
     * that only happens for a file from somewhere else.
     */
    fun parse(bytes: ByteArray): Clip? {
        val offsets = ArrayList<Int>()
        val lengths = ArrayList<Int>()
        var sampleRate = 0
        var channels = 0
        var i = 0
        while (i + 7 <= bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = bytes[i + 1].toInt() and 0xFF
            // Syncword: 12 bits of 1s.
            if (b0 != 0xFF || (b1 and 0xF0) != 0xF0) {
                i++
                continue
            }
            val b2 = bytes[i + 2].toInt() and 0xFF
            val b3 = bytes[i + 3].toInt() and 0xFF
            val b4 = bytes[i + 4].toInt() and 0xFF
            val b5 = bytes[i + 5].toInt() and 0xFF
            val length = ((b3 and 0x3) shl 11) or (b4 shl 3) or ((b5 shr 5) and 0x7)
            if (length < 7 || i + length > bytes.size) break
            if (sampleRate == 0) {
                val rateIndex = (b2 shr 2) and 0xF
                sampleRate = SAMPLE_RATES.getOrElse(rateIndex) { 44100 }
                channels = ((b2 and 0x1) shl 2) or ((b3 shr 6) and 0x3)
            }
            offsets.add(i)
            lengths.add(length)
            i += length
        }
        if (offsets.isEmpty()) return null
        return Clip(bytes, offsets.toIntArray(), lengths.toIntArray(), sampleRate, if (channels == 0) 1 else channels)
    }

    // ================= Edit operations (pure list -> list) =================

    fun totalFrames(segments: List<Segment>): Int = segments.sumOf { it.frameCount }

    fun durationMs(segments: List<Segment>): Int {
        val clip = segments.firstOrNull()?.clip ?: return 0
        return (totalFrames(segments) * clip.msPerFrame).toInt()
    }

    /**
     * Splits [segments] at [frame] (an index into the edited timeline) and
     * returns the two halves. A frame that lands inside a segment splits
     * that segment; one that lands on a boundary splits the list there.
     */
    private fun splitAt(segments: List<Segment>, frame: Int): Pair<List<Segment>, List<Segment>> {
        val before = ArrayList<Segment>()
        val after = ArrayList<Segment>()
        var seen = 0
        for (seg in segments) {
            val segStart = seen
            val segEnd = seen + seg.frameCount
            when {
                segEnd <= frame -> before.add(seg)
                segStart >= frame -> after.add(seg)
                else -> {
                    val cut = seg.fromFrame + (frame - segStart)
                    before.add(seg.copy(toFrame = cut))
                    after.add(seg.copy(fromFrame = cut))
                }
            }
            seen = segEnd
        }
        return before to after
    }

    /** Keeps only the frames inside [fromFrame, toFrame) of the edited timeline. */
    fun trim(segments: List<Segment>, fromFrame: Int, toFrame: Int): List<Segment> {
        val (_, fromStart) = splitAt(segments, fromFrame)
        val (kept, _) = splitAt(fromStart, (toFrame - fromFrame).coerceAtLeast(0))
        return kept.filter { it.frameCount > 0 }
    }

    /** Removes the frames inside [fromFrame, toFrame), joining what's left. */
    fun delete(segments: List<Segment>, fromFrame: Int, toFrame: Int): List<Segment> {
        val (head, rest) = splitAt(segments, fromFrame)
        val (_, tail) = splitAt(rest, (toFrame - fromFrame).coerceAtLeast(0))
        return (head + tail).filter { it.frameCount > 0 }
    }

    /** Inserts all of [clip] at [frame] in the edited timeline. */
    fun insert(segments: List<Segment>, frame: Int, clip: Clip): List<Segment> {
        val (head, tail) = splitAt(segments, frame)
        return (head + Segment(clip, 0, clip.frameCount) + tail).filter { it.frameCount > 0 }
    }

    /** Writes the edited audio out as a plain ADTS stream. */
    fun writeTo(segments: List<Segment>, out: OutputStream) {
        for (seg in segments) {
            val clip = seg.clip
            for (f in seg.fromFrame until seg.toFrame) {
                out.write(clip.bytes, clip.offsets[f], clip.lengths[f])
            }
        }
        out.flush()
    }

    /** Byte size the edit will occupy once written. */
    fun byteSize(segments: List<Segment>): Long {
        var total = 0L
        for (seg in segments) {
            for (f in seg.fromFrame until seg.toFrame) total += seg.clip.lengths[f]
        }
        return total
    }
}
