package ru.playinspirits.yandexedamcp

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build

object IntentDiagnostics {
    const val YANDEX_EDA_PACKAGE = "ru.foodfox.client"
    const val YANDEX_GO_PACKAGE = "ru.yandex.taxi"

    private val probeUris = listOf(
        "https://eda.yandex.ru/",
        "https://eda.yandex.ru/cart",
        ProductCatalog.STORE_URL,
        ProductCatalog.items.first().url,
        "yandexeda://",
        "foodfox://",
        "yandextaxi://"
    )

    fun buildReport(context: Context): String {
        val pm = context.packageManager
        val sb = StringBuilder()
        sb.appendLine("=== ДИАГНОСТИКА INTENT / APP LINKS ===")
        sb.appendLine(describePackage(pm, YANDEX_EDA_PACKAGE, "Яндекс Еда"))
        sb.appendLine(describePackage(pm, YANDEX_GO_PACKAGE, "Яндекс Go"))
        sb.appendLine("--- Проверка URI ---")

        for (rawUri in probeUris) {
            val uri = Uri.parse(rawUri)
            val openIntent = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
            val defaultResolve = resolveDefault(pm, openIntent)
            val allHandlers = queryAll(pm, openIntent)

            val edaIntent = Intent(Intent.ACTION_VIEW, uri).setPackage(YANDEX_EDA_PACKAGE)
            val edaHandlers = queryAll(pm, edaIntent)

            val shortUri = if (rawUri.length > 52) rawUri.take(49) + "..." else rawUri
            sb.appendLine("URI: $shortUri")
            sb.appendLine("  default: ${defaultResolve ?: "нет"}")
            sb.appendLine("  ru.foodfox.client: ${if (edaHandlers.isNotEmpty()) edaHandlers.joinToString() else "не принимает"}")
            if (allHandlers.isNotEmpty()) {
                sb.appendLine("  всего обработчиков: ${allHandlers.size}")
            }
        }
        return sb.toString().trimEnd()
    }

    fun openOfficialYandexEda(context: Context, targetUrl: String = ProductCatalog.CART_URL): Pair<Boolean, String> {
        val pm = context.packageManager
        val installed = isInstalled(pm, YANDEX_EDA_PACKAGE)
        if (!installed) {
            return false to "Официальное приложение $YANDEX_EDA_PACKAGE не установлено."
        }

        val cartIntent = Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)).apply {
            setPackage(YANDEX_EDA_PACKAGE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val resolved = resolveDefault(pm, cartIntent)
        if (resolved != null) {
            return try {
                context.startActivity(cartIntent)
                true to "Intent ACTION_VIEW ($targetUrl) принят: $resolved"
            } catch (e: Exception) {
                false to "Ошибка запуска ACTION_VIEW: ${e.message}"
            }
        }

        val launchIntent = pm.getLaunchIntentForPackage(YANDEX_EDA_PACKAGE)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (launchIntent != null) {
            return try {
                context.startActivity(launchIntent)
                true to "App Link /cart не принят напрямую; выполнен fallback-запуск $YANDEX_EDA_PACKAGE"
            } catch (e: Exception) {
                false to "Ошибка fallback-запуска: ${e.message}"
            }
        }
        return false to "Не удалось найти точку входа для $YANDEX_EDA_PACKAGE"
    }

    @Suppress("DEPRECATION")
    private fun isInstalled(pm: PackageManager, pkg: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
            } else {
                pm.getPackageInfo(pkg, 0)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun describePackage(pm: PackageManager, pkg: String, label: String): String {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
            } else {
                pm.getPackageInfo(pkg, 0)
            }
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()
            "$label ($pkg): установлен, v${info.versionName} ($code)"
        } catch (_: Exception) {
            "$label ($pkg): не установлен"
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveDefault(pm: PackageManager, intent: Intent): String? {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
        } else {
            pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        } ?: return null
        val act = info.activityInfo ?: return null
        return "${act.packageName}/${act.name.substringAfterLast('.')}"
    }

    @Suppress("DEPRECATION")
    private fun queryAll(pm: PackageManager, intent: Intent): List<String> {
        val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()))
        } else {
            pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        }
        return list.mapNotNull { ri ->
            ri.activityInfo?.let { "${it.packageName}/${it.name.substringAfterLast('.')}" }
        }
    }
}
