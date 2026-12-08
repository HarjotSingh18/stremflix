package com.stremflix.firestick

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * An addon's stream address only redirects to the video, and the debrid service can take seconds to answer it.
 * This follows the redirect before Play is pressed, so the player can go straight to the video.
 */
object StreamLinks {
    private const val KEEP_MS = 20 * 60_000L // the real address expires; an older one is looked up again
    private const val MAX_WAIT_SEC = 20L

    private class Link(val task: FutureTask<String?>, val at: Long = System.currentTimeMillis())

    private val links = ConcurrentHashMap<String, Link>()

    @Synchronized
    fun prepare(url: String, client: OkHttpClient, executor: Executor) {
        links.values.removeAll { System.currentTimeMillis() - it.at > KEEP_MS }
        if (links.containsKey(url)) return
        val task = FutureTask<String?> {
            // Two bytes, read to the end, leave the connection open for the player
            client.newCall(Request.Builder().url(url).header("Range", "bytes=0-1").build()).execute().use {
                if (it.code != 206) return@use null
                it.body?.bytes()
                it.request.url.toString()
            }
        }
        links[url] = Link(task)
        executor.execute(task)
    }

    /** The video's own address, waiting for it if it is on its way. Without one, the address as given. Not for the main thread. */
    fun resolve(url: String): String {
        val link = links[url]?.takeIf { System.currentTimeMillis() - it.at <= KEEP_MS } ?: return url
        return try {
            link.task.get(MAX_WAIT_SEC, TimeUnit.SECONDS) ?: url
        } catch (_: InterruptedException) {
            throw InterruptedIOException() // the player was closed meanwhile
        } catch (_: Exception) {
            url
        }
    }

    /** True if there was one, so trying the same stream again makes sense. */
    fun forget(url: String) = links.remove(url) != null
}
