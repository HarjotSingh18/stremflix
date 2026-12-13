package com.stremflix.firestick

import android.util.Log
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * Resolves debrid redirects AND prefetches the MKV header (512 KB) + full Cues seek index (<= 2.5 MB)
 * via bounded HTTP Range requests on a single warm keep-alive socket.
 *
 * Passive prewarms cancel any previous passive request so browsing never floods TorBox/Wi-Fi.
 * Priority prepares (on Play / Detail / backup failover) run fast with a 6s ceiling so dead streams fail over fast.
 */
object StreamLinks {
    private const val KEEP_MS = 20 * 60_000L // debrid CDN links expire; older ones are re-resolved
    private const val MAX_WAIT_SEC = 6L      // never block ExoPlayer >6s on a dead debrid redirect
    private const val MAX_ENTRIES = 4
    private const val HEAD_PREFETCH_BYTES = 524_288   // 512 KB covers MKV header + Tracks + initial keyframes
    private const val CUES_MAX_BYTES = 2_621_440L     // 2.5 MB covers full Cues + trailing tags even on 3-hour 4K movies

    class PreparedStream(
        val resolvedUrl: String,
        val totalLength: Long,
        val headBytes: ByteArray,
        val tailOffset: Long,
        val tailBytes: ByteArray?
    )

    private class Link(
        val headTask: FutureTask<PreparedStream?>,
        val cuesTask: FutureTask<PreparedStream?>,
        val at: Long = System.currentTimeMillis()
    )

    private val links = ConcurrentHashMap<String, Link>()
    private val CONTENT_RANGE_RX = Regex("""bytes\s+\d+-\d+/(\d+)""", RegexOption.IGNORE_CASE)

    @Volatile
    private var activePassiveCall: Call? = null
    @Volatile
    private var activePassiveUrl: String? = null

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
    fun preparePassive(url: String, client: OkHttpClient, executor: Executor) {
        if (links.containsKey(url)) return
        cancelPassive()
        activePassiveUrl = url
        prepareInternal(url, client, executor, isPassive = true)
    }

    /** High-priority prepare (Play clicked or backup stream pre-warm during failover): cancels passive calls first. */
    @Synchronized
    fun prepare(url: String, client: OkHttpClient, executor: Executor) {
        if (activePassiveUrl != url) cancelPassive()
        prepareInternal(url, client, executor, isPassive = false)
    }

    private fun prepareInternal(url: String, client: OkHttpClient, executor: Executor, isPassive: Boolean) {
        val now = System.currentTimeMillis()
        links.values.removeAll { now - it.at > KEEP_MS }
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
            if (isPassive) activePassiveCall = call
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
                if (isPassive && activePassiveCall === call) activePassiveCall = null
            }
            val finalUrl = resolvedUrl ?: return@FutureTask null
            val cuesOff = MkvChapters.findCuesOffset(headBytes) ?: -1L
            PreparedStream(finalUrl, totalLength, headBytes, cuesOff, null)
        }

        val cuesTask = FutureTask<PreparedStream?> {
            val head = try { headTask.get(MAX_WAIT_SEC, TimeUnit.SECONDS) } catch (_: Exception) { null } ?: return@FutureTask null
            val tHead = System.currentTimeMillis() - tStart
            val cuesOff = head.tailOffset
            if (cuesOff < head.headBytes.size || head.totalLength <= 0L || cuesOff >= head.totalLength) {
                Log.i("StremFlixPerf", "prepareFast head=${head.headBytes.size / 1024}KB (${tHead}ms) cues=0KB total=${tHead}ms")
                return@FutureTask head
            }
            val tailEnd = minOf(head.totalLength - 1L, cuesOff + CUES_MAX_BYTES - 1L)
            val expectLen = (tailEnd - cuesOff + 1L).toInt()
            var tailBytes: ByteArray? = null
            val call = client.newCall(Request.Builder().url(head.resolvedUrl).header("Range", "bytes=$cuesOff-$tailEnd").build())
            if (isPassive) activePassiveCall = call
            try {
                call.execute().use { resp ->
                    if (resp.code == 206) {
                        val bytes = readBounded(resp.body?.byteStream(), expectLen)
                        if (bytes.isNotEmpty()) tailBytes = bytes
                    }
                }
            } catch (_: Exception) {
            } finally {
                if (isPassive && activePassiveCall === call) activePassiveCall = null
            }
            val tTotal = System.currentTimeMillis() - tStart
            Log.i("StremFlixPerf", "prepareFast head=${head.headBytes.size / 1024}KB (${tHead}ms) cues=${(tailBytes?.size ?: 0) / 1024}KB total=${tTotal}ms")
            PreparedStream(head.resolvedUrl, head.totalLength, head.headBytes, cuesOff, tailBytes)
        }

        links[url] = Link(headTask, cuesTask, now)
        executor.execute {
            headTask.run()
            cuesTask.run()
        }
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

    private fun readBounded(stream: java.io.InputStream?, maxBytes: Int): ByteArray {
        if (stream == null || maxBytes <= 0) return ByteArray(0)
        val buf = ByteArray(maxBytes)
        var total = 0
        while (total < maxBytes) {
            val n = stream.read(buf, total, maxBytes - total)
            if (n <= 0) break
            total += n
        }
        return if (total == maxBytes) buf else buf.copyOf(total)
    }
}
