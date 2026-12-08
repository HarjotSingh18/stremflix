package com.stremflix.firestick

import android.content.Context
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

object AppHttp {
    @Volatile
    private var apiClient: OkHttpClient? = null

    @Volatile
    private var mediaClient: OkHttpClient? = null

    private val sharedPool = ConnectionPool(12, 5, TimeUnit.MINUTES)

    fun api(context: Context): OkHttpClient {
        return apiClient ?: synchronized(this) {
            apiClient ?: OkHttpClient.Builder()
                .cache(Cache(File(context.applicationContext.cacheDir, "stremio_http_cache"), 32L * 1024L * 1024L))
                .connectionPool(sharedPool)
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
                .connectionPool(sharedPool)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build().also { mediaClient = it }
        }
    }
}
