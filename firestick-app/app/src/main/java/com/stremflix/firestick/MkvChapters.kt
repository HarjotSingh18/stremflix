package com.stremflix.firestick

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream

/**
 * Reads embedded Matroska (MKV) Chapters via small HTTP Range requests so the Next Episode
 * prompt can appear on the exact frame the file's Ending / Outro / Credits chapter starts.
 */
object MkvChapters {
    data class Chapter(val timeMs: Long, val title: String)

    private const val ID_EBML = 0x1A45DFA3L
    private const val ID_SEGMENT = 0x18538067L
    private const val ID_SEEK_HEAD = 0x114D9B74L
    private const val ID_SEEK = 0x4DBBL
    private const val ID_SEEK_ID = 0x53ABL
    private const val ID_SEEK_POS = 0x53ACL
    private const val ID_CUES = 0x1C53BB6BL
    private const val ID_CUE_POINT = 0xBBL
    private const val ID_CUE_TIME = 0xB3L
    private const val ID_CUE_TRACK_POSITIONS = 0xB7L
    private const val ID_CUE_TRACK = 0xF7L
    private const val ID_CUE_CLUSTER_POSITION = 0xF1L
    private const val ID_INFO = 0x1549A966L
    private const val ID_TIMECODE_SCALE = 0x2AD7B1L
    private const val ID_CHAPTERS = 0x1043A770L
    private const val ID_EDITION_ENTRY = 0x45B9L
    private const val ID_CHAPTER_ATOM = 0xB6L
    private const val ID_CHAPTER_TIME_START = 0x91L
    private const val ID_CHAPTER_DISPLAY = 0x80L
    private const val ID_CHAP_STRING = 0x85L

    private val INTRO_RX = Regex(
        """^(op\d*|opening(\s+(theme|song|credits|title|sequence))?|intro|intro\s*credits?|title\s*sequence|main\s*titles?)$""",
        RegexOption.IGNORE_CASE
    )
    private val INTRO_CONTAINS_RX = Regex(
        """\b(opening|intro|title\s*sequence|main\s*titles?|\bop\d?\b)\b""",
        RegexOption.IGNORE_CASE
    )
    private val OUTRO_RX = Regex(
        """^(ed\d*|ending(\s+(theme|song|credits|title))?|outro|end\s*credits?|credits?|closing(\s+(theme|credits))?|staff\s*roll)$""",
        RegexOption.IGNORE_CASE
    )
    private val OUTRO_CONTAINS_RX = Regex(
        """\b(ending|outro|end\s*credits?|closing\s*credits?|staff\s*roll|\bed\d?\b)\b""",
        RegexOption.IGNORE_CASE
    )

    /** Picks the opening/intro chapter in the first 45% of the video and pairs it with the next chapter's timestamp. */
    fun findIntroRangeMs(chapters: List<Chapter>, durationMs: Long): Pair<Long, Long>? {
        if (chapters.size < 2 || durationMs < 180_000L) return null
        val sorted = chapters.sortedBy { it.timeMs }
        val maxStartMs = durationMs * 45L / 100L
        val idx = sorted.indexOfFirst { it.timeMs in 0L..maxStartMs && INTRO_RX.matches(it.title.trim()) }
            .takeIf { it >= 0 }
            ?: sorted.indexOfFirst { it.timeMs in 0L..maxStartMs && INTRO_CONTAINS_RX.containsMatchIn(it.title.trim()) }
        if (idx < 0 || idx + 1 >= sorted.size) return null
        val startMs = sorted[idx].timeMs
        val endMs = sorted[idx + 1].timeMs
        val lenMs = endMs - startMs
        // Sanity: intros run between 15s and 3m30s
        if (lenMs !in 15_000L..210_000L) return null
        return startMs to endMs
    }

    /** Picks the earliest outro/ending/credits chapter in the second half (>= 60%) of the video. */
    fun findOutroStartMs(chapters: List<Chapter>, durationMs: Long): Long {
        if (chapters.isEmpty() || durationMs < 180_000L) return -1L
        val minMs = durationMs * 60L / 100L
        val maxMs = durationMs - 8_000L
        val valid = chapters.filter { it.timeMs in minMs..maxMs }.sortedBy { it.timeMs }
        val exact = valid.firstOrNull { OUTRO_RX.matches(it.title.trim()) }
        if (exact != null) return exact.timeMs
        return valid.firstOrNull { OUTRO_CONTAINS_RX.containsMatchIn(it.title.trim()) }?.timeMs ?: -1L
    }

    /** Fetches and parses MKV chapters using at most two small HTTP Range requests (header + SeekHead target). */
    fun fetchFromUrl(url: String, client: OkHttpClient, headers: Map<String, String> = emptyMap()): List<Chapter> {
        val head = fetchRange(url, 0L, 262_143L, client, headers) ?: return emptyList()
        if (head.size < 16 || readUint(head, 0, 4) != ID_EBML) return emptyList()

        val scan = scanSegmentHeader(head)
        if (scan.chapters.isNotEmpty()) return scan.chapters
        val absOffset = scan.chaptersAbsOffset ?: return emptyList()
        if (absOffset < 0L) return emptyList()

        // If Chapters starts inside head but got truncated, or lives later in the file (often right at the end), fetch 64 KB there
        val chunk = fetchRange(url, absOffset, absOffset + 65_535L, client, headers) ?: return emptyList()
        return parseChaptersElement(chunk, 0, chunk.size)
    }

    internal data class HeaderScan(val chapters: List<Chapter>, val chaptersAbsOffset: Long?, val cuesAbsOffset: Long? = null, val segDataOffset: Long = 0L, val timecodeScaleNs: Long = 1_000_000L)

    /** Returns the absolute byte offset of Matroska Cues (seek index) from the MKV header, or null if not an MKV / not in SeekHead. */
    fun findCuesOffset(headBytes: ByteArray): Long? {
        if (headBytes.size < 16 || readUint(headBytes, 0, 4) != ID_EBML) return null
        return scanSegmentHeader(headBytes).cuesAbsOffset
    }

    /** A place playback can start from: when it is in the video, and where that is in the file. */
    data class Cue(val timeMs: Long, val offset: Long)

    /** The last keyframe at or before [targetMs], from the Cues element at [start] in [cues]. Null unless all of it is there. */
    fun findCue(head: ByteArray, cues: ByteArray, start: Int, targetMs: Long): Cue? {
        if (head.size < 16 || readUint(head, 0, 4) != ID_EBML) return null
        val scan = scanSegmentHeader(head)
        val r = Reader(cues, start, cues.size)
        if (r.readId() != ID_CUES) return null
        val size = r.readSize() ?: return null
        if (size < 0L || r.pos + size > cues.size) return null
        var videoTrack: Long? = null // the first entry's: some files index subtitles too
        var best: Cue? = null
        forEachChild(cues, r.pos, (r.pos + size).toInt()) { id, from, to ->
            if (id != ID_CUE_POINT) return@forEachChild
            var time = -1L
            var track = -1L
            var cluster = -1L
            forEachChild(cues, from, to) { cid, cfrom, cto ->
                if (cid == ID_CUE_TIME && cto - cfrom in 1..8) time = readUint(cues, cfrom, cto - cfrom)
                if (cid == ID_CUE_TRACK_POSITIONS && cluster < 0L) forEachChild(cues, cfrom, cto) { tid, tfrom, tto ->
                    if (tid == ID_CUE_TRACK && tto - tfrom in 1..8) track = readUint(cues, tfrom, tto - tfrom)
                    if (tid == ID_CUE_CLUSTER_POSITION && tto - tfrom in 1..8) cluster = readUint(cues, tfrom, tto - tfrom)
                }
            }
            if (time < 0L || cluster < 0L) return@forEachChild
            if (videoTrack == null) videoTrack = track
            // Rounded up: a millisecond early would make the player start from the keyframe before
            val timeMs = (time * scan.timecodeScaleNs + 999_999L) / 1_000_000L
            if (track == videoTrack && timeMs <= targetMs && timeMs >= (best?.timeMs ?: 0L)) best = Cue(timeMs, scan.segDataOffset + cluster)
        }
        return best
    }

    private inline fun forEachChild(bytes: ByteArray, start: Int, end: Int, visit: (id: Long, from: Int, to: Int) -> Unit) {
        val r = Reader(bytes, start, end)
        while (r.remaining() >= 2) {
            val id = r.readId() ?: break
            val size = r.readSize() ?: break
            if (size < 0L || r.pos + size > end) break
            val to = (r.pos + size).toInt()
            visit(id, r.pos, to)
            r.pos = to
        }
    }

    internal fun scanSegmentHeader(bytes: ByteArray): HeaderScan {
        val r = Reader(bytes, 0, bytes.size)
        val ebmlId = r.readId() ?: return HeaderScan(emptyList(), null, null)
        if (ebmlId != ID_EBML) return HeaderScan(emptyList(), null, null)
        val ebmlSize = r.readSize() ?: return HeaderScan(emptyList(), null, null)
        r.skip(ebmlSize)

        val segId = r.readId() ?: return HeaderScan(emptyList(), null, null)
        if (segId != ID_SEGMENT) return HeaderScan(emptyList(), null, null)
        r.readSize() ?: return HeaderScan(emptyList(), null, null)
        val segDataOffset = r.pos.toLong()

        var chaptersRelPos: Long? = null
        var cuesRelPos: Long? = null
        var inlineChapters: List<Chapter> = emptyList()
        var chaptersElemOffset: Long? = null
        var timecodeScaleNs = 1_000_000L
        while (r.remaining() >= 2) {
            val elemStart = r.pos
            val id = r.readId() ?: break
            val size = r.readSize() ?: break
            if (size < 0L) break // unknown size (e.g. Cluster) — stop scanning header
            val payloadEnd = r.pos.toLong() + size

            when (id) {
                ID_CHAPTERS -> {
                    chaptersElemOffset = elemStart.toLong()
                    if (payloadEnd <= bytes.size) {
                        inlineChapters = parseChaptersPayload(bytes, r.pos, payloadEnd.toInt())
                    }
                    if (payloadEnd > bytes.size) break
                    r.pos = payloadEnd.toInt()
                }
                ID_INFO -> {
                    if (payloadEnd > bytes.size) break
                    forEachChild(bytes, r.pos, payloadEnd.toInt()) { cid, from, to ->
                        if (cid == ID_TIMECODE_SCALE && to - from in 1..8) timecodeScaleNs = readUint(bytes, from, to - from)
                    }
                    r.pos = payloadEnd.toInt()
                }
                ID_CUES -> {
                    if (cuesRelPos == null) cuesRelPos = elemStart.toLong() - segDataOffset
                    if (payloadEnd > bytes.size) break
                    r.pos = payloadEnd.toInt()
                }
                ID_SEEK_HEAD -> {
                    if (payloadEnd <= bytes.size) {
                        val seeks = parseSeekHead(bytes, r.pos, payloadEnd.toInt())
                        if (chaptersRelPos == null) chaptersRelPos = seeks[ID_CHAPTERS]
                        if (cuesRelPos == null) cuesRelPos = seeks[ID_CUES]
                    }
                    r.pos = payloadEnd.coerceAtMost(bytes.size.toLong()).toInt()
                }
                else -> {
                    // Stop walking once we hit a Cluster (0x1F43B675) or pass the fetched header buffer
                    if (id == 0x1F43B675L || payloadEnd > bytes.size) break
                    r.pos = payloadEnd.toInt()
                }
            }
        }
        return HeaderScan(
            chapters = inlineChapters,
            chaptersAbsOffset = chaptersElemOffset ?: chaptersRelPos?.let { segDataOffset + it },
            cuesAbsOffset = cuesRelPos?.let { segDataOffset + it },
            segDataOffset = segDataOffset,
            timecodeScaleNs = timecodeScaleNs
        )
    }

    private fun parseSeekHead(bytes: ByteArray, start: Int, end: Int): Map<Long, Long> {
        val out = mutableMapOf<Long, Long>()
        val r = Reader(bytes, start, end)
        while (r.remaining() >= 2) {
            val id = r.readId() ?: break
            val size = r.readSize() ?: break
            if (size < 0 || r.pos + size > end) break
            val elemEnd = (r.pos + size).toInt()
            if (id == ID_SEEK) {
                var targetId: Long? = null
                var targetPos: Long? = null
                val sr = Reader(bytes, r.pos, elemEnd)
                while (sr.remaining() >= 2) {
                    val sid = sr.readId() ?: break
                    val ssize = sr.readSize() ?: break
                    if (ssize < 0 || sr.pos + ssize > elemEnd) break
                    when (sid) {
                        ID_SEEK_ID -> targetId = readUint(bytes, sr.pos, ssize.toInt())
                        ID_SEEK_POS -> targetPos = readUint(bytes, sr.pos, ssize.toInt())
                    }
                    sr.pos += ssize.toInt()
                }
                if (targetId != null && targetPos != null && targetId !in out) out[targetId] = targetPos
            }
            r.pos = elemEnd
        }
        return out
    }

    internal fun parseChaptersElement(bytes: ByteArray, start: Int, end: Int): List<Chapter> {
        val r = Reader(bytes, start, end)
        val id = r.readId() ?: return emptyList()
        if (id != ID_CHAPTERS) return emptyList()
        val size = r.readSize() ?: return emptyList()
        val limit = if (size >= 0) (r.pos + size).coerceAtMost(end.toLong()).toInt() else end
        return parseChaptersPayload(bytes, r.pos, limit)
    }

    private fun parseChaptersPayload(bytes: ByteArray, start: Int, end: Int): List<Chapter> {
        val out = mutableListOf<Chapter>()
        val r = Reader(bytes, start, end)
        while (r.remaining() >= 2) {
            val id = r.readId() ?: break
            val size = r.readSize() ?: break
            val elemEnd = if (size >= 0) (r.pos + size).coerceAtMost(end.toLong()).toInt() else end
            if (id == ID_EDITION_ENTRY) {
                parseEditionEntry(bytes, r.pos, elemEnd, out)
            }
            r.pos = elemEnd
        }
        return out
    }

    private fun parseEditionEntry(bytes: ByteArray, start: Int, end: Int, out: MutableList<Chapter>) {
        val r = Reader(bytes, start, end)
        while (r.remaining() >= 2) {
            val id = r.readId() ?: break
            val size = r.readSize() ?: break
            val elemEnd = if (size >= 0) (r.pos + size).coerceAtMost(end.toLong()).toInt() else end
            if (id == ID_CHAPTER_ATOM) {
                parseChapterAtom(bytes, r.pos, elemEnd, out)
            }
            r.pos = elemEnd
        }
    }

    private fun parseChapterAtom(bytes: ByteArray, start: Int, end: Int, out: MutableList<Chapter>, depth: Int = 0) {
        val r = Reader(bytes, start, end)
        var timeNs = -1L
        var title = ""
        while (r.remaining() >= 2) {
            val id = r.readId() ?: break
            val size = r.readSize() ?: break
            val elemEnd = if (size >= 0) (r.pos + size).coerceAtMost(end.toLong()).toInt() else end
            when (id) {
                ID_CHAPTER_TIME_START -> if (size in 1..8 && elemEnd <= end) timeNs = readUint(bytes, r.pos, size.toInt())
                ID_CHAPTER_DISPLAY -> {
                    val dr = Reader(bytes, r.pos, elemEnd)
                    while (dr.remaining() >= 2) {
                        val did = dr.readId() ?: break
                        val dsize = dr.readSize() ?: break
                        val dend = if (dsize >= 0) (dr.pos + dsize).coerceAtMost(elemEnd.toLong()).toInt() else elemEnd
                        if (did == ID_CHAP_STRING && dsize > 0 && dend <= elemEnd && title.isEmpty()) {
                            title = String(bytes, dr.pos, dend - dr.pos, Charsets.UTF_8).trim()
                        }
                        dr.pos = dend
                    }
                }
                // Nested sub-chapters. A crafted file can nest them thousands deep, which would overflow the stack and crash the app
                ID_CHAPTER_ATOM -> if (depth < 8) parseChapterAtom(bytes, r.pos, elemEnd, out, depth + 1)
            }
            r.pos = elemEnd
        }
        if (timeNs >= 0L && title.isNotEmpty()) {
            out.add(Chapter(timeNs / 1_000_000L, title))
        }
    }

    private fun fetchRange(url: String, start: Long, end: Long, client: OkHttpClient, headers: Map<String, String>): ByteArray? {
        return try {
            val b = Request.Builder().url(url).header("Range", "bytes=$start-$end")
            for ((k, v) in headers) if (k.isNotBlank() && v.isNotBlank()) b.header(k, v)
            client.newCall(b.build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val stream = resp.body?.byteStream() ?: return null
                val maxLen = (end - start + 1).coerceAtMost(262_144L).toInt()
                val buf = ByteArray(maxLen)
                var total = 0
                while (total < maxLen) {
                    val n = stream.read(buf, total, maxLen - total)
                    if (n <= 0) break
                    total += n
                }
                if (total == maxLen) buf else buf.copyOf(total)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readUint(bytes: ByteArray, offset: Int, len: Int): Long {
        var v = 0L
        for (i in 0 until len) v = (v shl 8) or (bytes[offset + i].toInt() and 0xFF).toLong()
        return v
    }

    private class Reader(private val bytes: ByteArray, var pos: Int, private val end: Int) {
        fun remaining() = end - pos
        fun skip(n: Long) {
            pos = if (n < 0) end else (pos.toLong() + n).coerceAtMost(end.toLong()).toInt()
        }

        fun readId(): Long? {
            if (pos >= end) return null
            val first = bytes[pos].toInt() and 0xFF
            if (first == 0) return null
            var len = 1
            var mask = 0x80
            while (len <= 4 && (first and mask) == 0) { mask = mask shr 1; len++ }
            if (len > 4 || pos + len > end) return null
            var v = 0L
            for (i in 0 until len) v = (v shl 8) or (bytes[pos + i].toInt() and 0xFF).toLong()
            pos += len
            return v
        }

        fun readSize(): Long? {
            if (pos >= end) return null
            val first = bytes[pos].toInt() and 0xFF
            if (first == 0) return null
            var len = 1
            var mask = 0x80
            while (len <= 8 && (first and mask) == 0) { mask = mask shr 1; len++ }
            if (len > 8 || pos + len > end) return null
            var v = (first and (mask - 1)).toLong()
            var allOnes = v == (mask - 1).toLong()
            for (i in 1 until len) {
                val b = bytes[pos + i].toInt() and 0xFF
                if (b != 0xFF) allOnes = false
                v = (v shl 8) or b.toLong()
            }
            pos += len
            return if (allOnes) -1L else v
        }
    }
}
