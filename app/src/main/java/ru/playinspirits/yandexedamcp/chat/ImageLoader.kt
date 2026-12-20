package ru.playinspirits.yandexedamcp.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

object ImageLoader {
    private val cache = object : LruCache<String, Bitmap>(16 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }
    private val executor = Executors.newFixedThreadPool(3)
    private val mainHandler = Handler(Looper.getMainLooper())

    fun load(imageView: ImageView, url: String?) {
        imageView.tag = url
        if (url.isNullOrBlank() || !url.startsWith("https://")) {
            imageView.setImageDrawable(null)
            return
        }
        cache.get(url)?.let {
            imageView.setImageBitmap(it)
            return
        }
        imageView.setImageDrawable(null)
        executor.execute {
            val bmp = fetchBitmap(url) ?: return@execute
            cache.put(url, bmp)
            mainHandler.post {
                if (imageView.tag == url) {
                    imageView.setImageBitmap(bmp)
                }
            }
        }
    }

    private fun fetchBitmap(url: String): Bitmap? {
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 7000
                instanceFollowRedirects = true
            }
            try {
                if (conn.responseCode != 200) return null
                conn.inputStream.use { BitmapFactory.decodeStream(it) }
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }
}
