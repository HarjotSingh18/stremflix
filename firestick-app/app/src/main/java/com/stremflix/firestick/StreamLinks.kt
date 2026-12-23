package com.stremflix.firestick

import android.util.Log
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * Resolves debrid redirects AND prefetches the MKV header (512 KB) + full Cues seek index (<= 2.5 MB)
 * via bounded HTTP Range requests on a single warm keep-alive socket. Ahead of time it also fetches the
 * first seconds of video from where Play would start, so pressing Play needs no network at all.
 *
 * Passive prewarms cancel any previous passive request so browsing never floods TorBox/Wi-Fi.
 * Priority prepares (on Play / Detail / backup failover) run fast with a 6s ceiling so dead streams fail over fast.
 */
object StreamLinks {
    // Longer than most videos, so seeking late in one, or starting the next episode, skips the slow redirect.
    // A link that has expired sooner fails once and the player looks it up again (see forget)
    private const val KEEP_MS = 3 * 60 * 60_000L
    private const val MAX_WAIT_SEC = 6L      // never block ExoPlayer >6s on a dead debrid redirect
    private const val MAX_ENTRIES = 4
    private const val HEAD_PREFETCH_BYTES = 524_288   // 512 KB covers MKV header + Tracks + initial keyframes
    private const val CUES_MAX_BYTES = 2_621_440L     // 2.5 MB covers full Cues + trailing tags even on 3-hour 4K movies
    private const val START_BYTES = 4 * 1024 * 1024   // 1-3s of 4K: enough to be playing before the network is needed
    private const val MAX_SNAP_MS = 12_000L           // never resume further back than this (x264/x265 keyframes are ~10s apart)

    class PreparedStream(
        val resolvedUrl: String,
        val totalLength: Long,
        val headBytes: ByteArray,
        val tailOffset: Long,
        val tailBytes: ByteArray?,
        val startOffset: Long = -1L,
        val startBytes: ByteArray? = null
    )

    private class Link(
        val headTask: FutureTask<PreparedStream?>,
        val cuesTask: FutureTask<PreparedStream?>,
        val at: Long = System.currentTimeMillis()
    )

    private val links = ConcurrentHashMap<String, Link>()
    // Its own threads: behind slow addon requests, or shut down with the player, a link would never arrive
    private val executor = Executors.newCachedThreadPool()
    private val CONTENT_RANGE_RX = Regex("""bytes\s+\d+-\d+/(\d+)""", RegexOption.IGNORE_CASE)

    // All three are guarded by this object's lock
    private var activePassiveCall: Call? = null
    private var activePassiveUrl: String? = null
    private var fetchingStart = false // activePassiveCall is for the first seconds of video, which Play can do without

    /** Cancels any in-flight passive prewarm so it never competes with active playback. */
    @Synchronized
    fun cancelPassive() {
        val url = activePassiveUrl
        try { activePassiveCall?.cancel() } catch (_: Exception) {}
        activePassiveCall = null
        activePassiveUrl = null
        if (url != null) {
            val l = links[url]
            if (l != null && !l.headTask.isDone) links.remove(url)
        }
    }

    /** Passive prewarm (e.g. Detail Page open): cancels any previous passive prewarm so only 1 runs at a time. */
    @Synchronized
    fun preparePassive(url: String, client: OkHttpClient, startMs: Long = 0L) {
        dropExpired()
        if (links.containsKey(url)) return
        cancelPassive()
        activePassiveUrl = url
        prepareInternal(url, client, startMs)
    }

    /** High-priority prepare (Play clicked or backup stream pre-warm during failover): cancels passive calls for other streams first. */
    @Synchronized
    fun prepare(url: String, client: OkHttpClient) {
        if (activePassiveUrl == url) {
            // Already on its way: let it finish, and out of reach of the next passive prewarm
            if (fetchingStart) activePassiveCall?.cancel() // the player reads on from what has arrived
            activePassiveCall = null
            activePassiveUrl = null
        } else cancelPassive()
        dropExpired()
        prepareInternal(url, client, 0L)
    }

    private fun dropExpired() {
        val now = System.currentTimeMillis()
        links.values.removeAll { now - it.at > KEEP_MS }
    }

    /** Notes the call so it can be cancelled. False once this stream is no longer a passive prewarm. */
    @Synchronized
    private fun trackPassive(url: String, call: Call, isStart: Boolean = false): Boolean {
        if (activePassiveUrl != url) return false
        activePassiveCall = call
        fetchingStart = isStart
        return true
    }

    @Synchronized
    private fun untrack(call: Call) {
        if (activePassiveCall === call) activePassiveCall = null
    }

    private fun prepareInternal(url: String, client: OkHttpClient, startMs: Long) {
        if (links.containsKey(url)) return
        while (links.size >= MAX_ENTRIES) {
            val oldest = links.entries.minByOrNull { it.value.at }?.key ?: break
            links.remove(oldest)
        }
        val tStart = System.currentTimeMillis()
        val headTask = FutureTask<PreparedStream?> {
            var resolvedUrl: String? = null
            var totalLength = -1L
            var headBytes = ByteArray(0)
            val call = client.newCall(Request.Builder().url(url).header("Range", "bytes=0-${HEAD_PREFETCH_BYTES - 1}").build())
            trackPassive(url, call)
            try {
                call.execute().use { resp ->
                    if (resp.code !in 200..299) return@use
                    resolvedUrl = resp.request.url.toString()
                    if (resp.code == 206) {
                        totalLength = parseTotalLength(resp.header("Content-Range"))
                        headBytes = readBounded(resp.body?.byteStream(), HEAD_PREFETCH_BYTES)
                    }
                }
            } catch (_: Exception) {
                return@FutureTask null
            } finally {
                untrack(call)
            }
            val finalUrl = resolvedUrl ?: return@FutureTask null
            val cuesOff = MkvChapters.findCuesOffset(headBytes) ?: -1L
            PreparedStream(finalUrl, totalLength, headBytes, cuesOff, null)
        }

        val cuesTask = FutureTask<PreparedStream?> {
            val head = headTask.get() ?: return@FutureTask null
            val tHead = System.currentTimeMillis() - tStart
            val headSize = head.headBytes.size.toLong()
            val tailBytes = if (head.tailOffset in headSize until head.totalLength) fetchRange(url, head, head.tailOffset, CUES_MAX_BYTES, client) else null
            val withCues = PreparedStream(head.resolvedUrl, head.totalLength, head.headBytes, head.tailOffset, tailBytes)

            val startOffset = if (startMs <= 0L) headSize else findCue(withCues, startMs)?.offset?.coerceAtLeast(headSize) ?: -1L
            val startBytes = if (startOffset in 1L until head.totalLength) fetchRange(url, head, startOffset, START_BYTES.toLong(), client, isStart = true) else null
            Log.i("StremFlixPerf", "prepareFast head=${headSize / 1024}KB (${tHead}ms) cues=${(tailBytes?.size ?: 0) / 1024}KB start=${(startBytes?.size ?: 0) / 1024}KB total=${System.currentTimeMillis() - tStart}ms")
            PreparedStream(head.resolvedUrl, head.totalLength, head.headBytes, head.tailOffset, tailBytes, startOffset, startBytes)
        }

        val link = Link(headTask, cuesTask, tStart)
        links[url] = link
        executor.execute {
            headTask.run()
            cuesTask.run()
            if (headTask.get() == null) links.remove(url, link) // failed: the next try starts over
        }
    }

    private fun fetchRange(url: String, head: PreparedStream, from: Long, max: Long, client: OkHttpClient, isStart: Boolean = false): ByteArray? {
        val to = minOf(head.totalLength, from + max) - 1L
        val call = client.newCall(Request.Builder().url(head.resolvedUrl).header("Range", "bytes=$from-$to").build())
        if (!trackPassive(url, call, isStart) && isStart) return null // Play was pressed: the player reads this part itself
        return try {
            call.execute().use { resp -> if (resp.code == 206) readBounded(resp.body?.byteStream(), (to - from + 1L).toInt()).takeIf { it.isNotEmpty() } else null }
        } catch (_: Exception) {
            null
        } finally {
            untrack(call)
        }
    }

    private fun findCue(p: PreparedStream, targetMs: Long): MkvChapters.Cue? {
        if (p.tailBytes != null) return MkvChapters.findCue(p.headBytes, p.tailBytes, 0, targetMs)
        if (p.tailOffset !in 0L until p.headBytes.size) return null
        return MkvChapters.findCue(p.headBytes, p.headBytes, p.tailOffset.toInt(), targetMs)
    }

    /**
     * The keyframe to resume [targetMs] from: just before it, or [targetMs] itself when the file has none close by.
     * Null if the seek index has not arrived within [waitMs].
     */
    fun keyframeBefore(url: String, targetMs: Long, waitMs: Long): Long? {
        val link = links[url] ?: return targetMs
        val prepared = try {
            link.cuesTask.get(waitMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            return null
        } ?: return targetMs
        return findCue(prepared, targetMs)?.timeMs?.takeIf { targetMs - it <= MAX_SNAP_MS } ?: targetMs
    }

    /**
     * Returns prepared stream data. If requesting pos==0 (MKV header), returns as soon as headTask finishes
     * so ExoPlayer parses Tracks while Cues is still downloading in parallel!
     */
    fun resolvePrepared(url: String, position: Long = -1L): PreparedStream? {
        val link = links[url]?.takeIf { System.currentTimeMillis() - it.at <= KEEP_MS } ?: return null
        val t0 = System.currentTimeMillis()
        return try {
            val task = if (position == 0L && !link.cuesTask.isDone) link.headTask else link.cuesTask
            val out = task.get(MAX_WAIT_SEC, TimeUnit.SECONDS)
            val wait = System.currentTimeMillis() - t0
            if (wait > 5L) Log.i("StremFlixPerf", "resolve pos=$position waitMs=$wait hit=${out != null}")
            out
        } catch (_: InterruptedException) {
            throw InterruptedIOException() // the player was closed meanwhile
        } catch (_: Exception) {
            null
        }
    }

    /** The video's own address, waiting for it if it is on its way. Without one, the address as given. Not for the main thread. */
    fun resolve(url: String): String = resolvePrepared(url, 0L)?.resolvedUrl ?: url

    /** True if there was one, so trying the same stream again makes sense. */
    fun forget(url: String) = links.remove(url) != null

    private fun parseTotalLength(header: String?): Long {
        if (header.isNullOrBlank()) return -1L
        return CONTENT_RANGE_RX.find(header)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: -1L
    }

    /** Up to [maxBytes]. If the connection breaks or is cancelled, what had arrived by then. */
    private fun readBounded(stream: java.io.InputStream?, maxBytes: Int): ByteArray {
        if (stream == null || maxBytes <= 0) return ByteArray(0)
        val buf = ByteArray(maxBytes)
        var total = 0
        while (total < maxBytes) {
            val n = try { stream.read(buf, total, maxBytes - total) } catch (_: IOException) { -1 }
            if (n <= 0) break
            total += n
        }
        return if (total == maxBytes) buf else buf.copyOf(total)
    }
}
