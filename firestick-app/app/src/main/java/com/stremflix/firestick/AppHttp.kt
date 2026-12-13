package com.stremflix.firestick

import android.content.Context
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.io.File
import java.util.concurrent.TimeUnit

object AppHttp {
    @Volatile
    private var apiClient: OkHttpClient? = null

    @Volatile
    private var mediaClient: OkHttpClient? = null

    private val apiPool = ConnectionPool(16, 5, TimeUnit.MINUTES)
    // Dedicated pool for video Range requests so WebView API calls never contend with playback
    private val mediaPool = ConnectionPool(8, 3, TimeUnit.MINUTES)

    private fun fastDispatcher() = Dispatcher().apply {
        maxRequests = 64
        maxRequestsPerHost = 16 // OkHttp's default of 5 queues parallel Home shelves, Detail lookups, and addon queries!
    }

    fun api(context: Context): OkHttpClient {
        return apiClient ?: synchronized(this) {
            apiClient ?: OkHttpClient.Builder()
                .dispatcher(fastDispatcher())
                .cache(Cache(File(context.applicationContext.cacheDir, "stremio_http_cache"), 32L * 1024L * 1024L))
                .connectionPool(apiPool)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(14, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build().also { apiClient = it }
        }
    }

    fun media(): OkHttpClient {
        return mediaClient ?: synchronized(this) {
            mediaClient ?: OkHttpClient.Builder()
                .dispatcher(fastDispatcher())
                .connectionPool(mediaPool)
                // HTTP/1.1 avoids OkHttp HTTP/2 flow-control caps and GOAWAY/RST_STREAM stalls on debrid CDNs
                .protocols(listOf(Protocol.HTTP_1_1))
                .retryOnConnectionFailure(true)
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build().also { mediaClient = it }
        }
    }
}
