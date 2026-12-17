package ru.playinspirits.yandexedamcp

import java.net.URI

object UrlGuard {

    fun isAllowedAutomationUrl(rawUrl: String): Boolean {
        val uri = parseSafe(rawUrl) ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host?.lowercase() ?: return false
        val path = uri.path?.lowercase().orEmpty()
        if (scheme != "https") return false
        if (host != "eda.yandex.ru" && host != "eda.yandex") return false
        if (path.startsWith("/showcaptcha")) return false
        if (path.contains("/auth") || path.contains("/passport")) return false
        return true
    }

    fun isAuthUrl(rawUrl: String): Boolean {
        val host = parseSafe(rawUrl)?.host?.lowercase().orEmpty()
        return host.contains("passport.yandex") ||
            host.contains("id.yandex") ||
            host.contains("oauth.yandex") ||
            host.contains("login.yandex")
    }

    fun isCaptchaUrl(rawUrl: String): Boolean {
        val path = parseSafe(rawUrl)?.path?.lowercase().orEmpty()
        return path.startsWith("/showcaptcha")
    }

    fun extractPlaceSlug(rawUrl: String): String? {
        val uri = parseSafe(rawUrl) ?: return null
        val query = uri.rawQuery.orEmpty()
        for (pair in query.split("&")) {
            val parts = pair.split("=", limit = 2)
            if (parts.size == 2 && parts[0] == "placeSlug" && parts[1].isNotBlank()) {
                return parts[1]
            }
        }
        val segments = uri.path.orEmpty().split("/").filter { it.isNotBlank() }
        val retailIdx = segments.indexOf("retail")
        if (retailIdx >= 0 && retailIdx + 1 < segments.size) {
            return segments[retailIdx + 1]
        }
        return null
    }

    private fun parseSafe(rawUrl: String): URI? {
        if (rawUrl.isBlank()) return null
        return try {
            URI(rawUrl)
        } catch (_: Exception) {
            null
        }
    }
}
