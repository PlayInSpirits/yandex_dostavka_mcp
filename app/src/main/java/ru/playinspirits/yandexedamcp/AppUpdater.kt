package ru.playinspirits.yandexedamcp

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executor

object AppUpdater {
    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/PlayInSpirits/yandex_dostavka_mcp/releases/latest"

    interface Callback {
        fun onProgress(statusText: String, percent: Int, indeterminate: Boolean)
        fun onReadyToInstall(version: String, apkFile: File)
        fun onError(message: String)
        fun onUpToDate()
    }

    fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean {
        val remote = parseSemver(remoteTag) ?: return false
        val current = parseSemver(currentVersion) ?: return false
        for (i in 0 until 3) {
            if (remote[i] != current[i]) return remote[i] > current[i]
        }
        return false
    }

    private fun parseSemver(raw: String): IntArray? {
        val clean = raw.trim().removePrefix("v").removePrefix("V").substringBefore("-")
        val parts = clean.split(".")
        if (parts.isEmpty() || parts.size > 4) return null
        val nums = IntArray(3)
        for (i in 0 until minOf(3, parts.size)) {
            nums[i] = parts[i].toIntOrNull() ?: return null
        }
        return nums
    }

    fun checkAndAutoUpdate(
        context: Context,
        currentVersion: String,
        executor: Executor,
        mainHandler: Handler,
        callback: Callback
    ) {
        executor.execute {
            try {
                val release = fetchJson(LATEST_RELEASE_API) ?: run {
                    mainHandler.post { callback.onUpToDate() }
                    return@execute
                }
                val tag = release.optString("tag_name", "").trim()
                if (!isNewerVersion(tag, currentVersion)) {
                    mainHandler.post { callback.onUpToDate() }
                    return@execute
                }
                val assets = release.optJSONArray("assets") ?: run {
                    mainHandler.post { callback.onUpToDate() }
                    return@execute
                }
                var apkUrl: String? = null
                var shaUrl: String? = null
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    val dl = asset.optString("browser_download_url", "")
                    if (!dl.startsWith("https://")) continue
                    if (name.endsWith(".apk", ignoreCase = true) && apkUrl == null) {
                        apkUrl = dl
                    } else if (name.endsWith(".apk.sha256", ignoreCase = true) && shaUrl == null) {
                        shaUrl = dl
                    }
                }
                if (apkUrl == null) {
                    mainHandler.post { callback.onUpToDate() }
                    return@execute
                }

                mainHandler.post {
                    callback.onProgress("Найдено обновление $tag — скачиваю...", 0, true)
                }

                val expectedSha = shaUrl?.let { fetchText(it)?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.lowercase() }
                val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
                val targetFile = File(updatesDir, "groceryai-update.apk")
                val tmpFile = File(updatesDir, "groceryai-update.apk.part")

                downloadWithProgress(apkUrl, tmpFile) { downloaded, total ->
                    val mbDown = downloaded / (1024 * 1024)
                    if (total > 0) {
                        val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                        val mbTotal = total / (1024 * 1024)
                        mainHandler.post {
                            callback.onProgress("Обновление $tag: $pct% ($mbDown / $mbTotal МБ)", pct, false)
                        }
                    } else {
                        mainHandler.post {
                            callback.onProgress("Обновление $tag: скачано $mbDown МБ...", 0, true)
                        }
                    }
                }

                if (!expectedSha.isNullOrBlank() && expectedSha.length == 64) {
                    mainHandler.post {
                        callback.onProgress("Обновление $tag: проверка целостности...", 100, true)
                    }
                    val actualSha = sha256Hex(tmpFile)
                    if (actualSha != expectedSha) {
                        tmpFile.delete()
                        mainHandler.post { callback.onError("Ошибка проверки обновления $tag (SHA-256).") }
                        return@execute
                    }
                }

                if (targetFile.exists()) targetFile.delete()
                if (!tmpFile.renameTo(targetFile)) {
                    tmpFile.copyTo(targetFile, overwrite = true)
                    tmpFile.delete()
                }
                mainHandler.post { callback.onReadyToInstall(tag, targetFile) }
            } catch (_: Exception) {
                mainHandler.post { callback.onUpToDate() }
            }
        }
    }

    fun launchInstall(context: Context, apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(permIntent)
            return
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    private fun fetchJson(url: String): JSONObject? {
        val text = fetchText(url) ?: return null
        return runCatching { JSONObject(text) }.getOrNull()
    }

    private fun fetchText(url: String): String? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 10000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "GroceryAI-Android")
        }
        return try {
            if (conn.responseCode != 200) null
            else conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadWithProgress(
        url: String,
        dest: File,
        onChunk: (Long, Long) -> Unit
    ) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 12000
            readTimeout = 30000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "GroceryAI-Android")
        }
        try {
            if (conn.responseCode != 200) {
                throw IllegalStateException("HTTP ${conn.responseCode}")
            }
            val total = conn.contentLengthLong
            var downloaded = 0L
            var lastEmit = 0L
            conn.inputStream.use { input ->
                FileOutputStream(dest).use { output ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 250L || (total > 0 && downloaded >= total)) {
                            lastEmit = now
                            onChunk(downloaded, total)
                        }
                    }
                    output.flush()
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
