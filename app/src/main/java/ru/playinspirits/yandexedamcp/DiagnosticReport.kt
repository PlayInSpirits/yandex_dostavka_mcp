package ru.playinspirits.yandexedamcp

import org.json.JSONArray
import org.json.JSONObject

data class NetworkEvent(
    val tsMs: Long,
    val method: String,
    val path: String,
    val status: Int?,
    val observable: Boolean,
    val responseTopKeys: List<String> = emptyList(),
    val error: String? = null
)

data class CartSnapshotReport(
    val state: String,
    val route: String,
    val items: List<CartLineItem>,
    val note: String
)

data class MethodReport(
    val id: String,
    val name: String,
    val status: String,
    val durationMs: Long,
    val cartBefore: CartSnapshotReport?,
    val actions: List<String>,
    val urlsVisited: List<String>,
    val networkEvents: List<NetworkEvent>,
    val domElements: List<String>,
    val jsResults: List<String>,
    val errors: List<String>,
    val cartAfter: CartSnapshotReport?,
    val probableCause: String
)

data class BenchmarkReport(
    val schemaVersion: String = "1.0",
    val generatedAtIso: String,
    val appVersionName: String,
    val appVersionCode: Int,
    val androidSdkInt: Int,
    val androidRelease: String,
    val deviceModel: String,
    val webViewDimensions: String = "unknown",
    val authState: String,
    val addressState: String,
    val storeName: String,
    val placeSlug: String,
    val testedProductId: String,
    val testedProductTitle: String,
    val testedProductUrl: String,
    val manualStepsRecorded: List<String> = emptyList(),
    val methods: List<MethodReport>
)

object DiagnosticReportBuilder {

    private val secretPatterns = listOf(
        Regex("""(?i)\b(bearer)\s+[A-Za-z0-9._\-+/=]+"""),
        Regex("""(?i)(cookie|set-cookie|authorization|x-csrf-token|x-yandex-?[\w-]*)\s*[:=]\s*[^\n;]+"""),
        Regex("""(?i)\b(token|password|passwd|secret|session_id|sessionid|yandexuid|Session_id)\s*[:=]\s*[^\s&;,\n"']+"""),
        Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}"""),
        Regex("""(?<![0-9a-fA-F-])(?:\+7|8)[\s\-()]*\d{3}[\s\-()]*\d{3}[\s\-]*\d{2}[\s\-]*\d{2}(?![0-9a-fA-F-])""")
    )

    fun sanitizeText(raw: String): String {
        var result = raw
        for (pattern in secretPatterns) {
            result = pattern.replace(result, "[REDACTED]")
        }
        return result
    }

    fun sanitizeUrl(rawUrl: String): String {
        if (rawUrl.isBlank()) return ""
        val qIdx = rawUrl.indexOf('?')
        val base = if (qIdx >= 0) rawUrl.substring(0, qIdx) else rawUrl
        return sanitizeText(base)
    }

    fun toCompactSummary(report: BenchmarkReport): String {
        val sb = StringBuilder()
        sb.appendLine("=== СВОДКА ДИАГНОСТИЧЕСКОГО СТЕНДА v${report.appVersionName} ===")
        sb.appendLine("Товар: ${report.testedProductTitle} [${report.testedProductId}]")
        sb.appendLine("Авторизация: ${report.authState} | Адрес: ${sanitizeText(report.addressState)}")
        sb.appendLine("Магазин: ${report.storeName} (${report.placeSlug})")
        sb.appendLine("--- Методы (${report.methods.size}) ---")
        for (m in report.methods) {
            sb.appendLine("• ${m.id}: ${m.status} (${m.durationMs} мс) — ${sanitizeText(m.probableCause)}")
        }
        return sb.toString().trimEnd()
    }

    fun toJsonString(report: BenchmarkReport): String {
        val root = JSONObject()
        root.put("schemaVersion", report.schemaVersion)
        root.put("generatedAtIso", report.generatedAtIso)

        val env = JSONObject()
        env.put("appVersionName", report.appVersionName)
        env.put("appVersionCode", report.appVersionCode)
        env.put("androidSdkInt", report.androidSdkInt)
        env.put("androidRelease", report.androidRelease)
        env.put("deviceModel", report.deviceModel)
        env.put("webViewDimensions", report.webViewDimensions)
        root.put("environment", env)

        root.put("manualStepsRecorded", JSONArray(report.manualStepsRecorded.map { sanitizeText(it) }))

        root.put("authState", sanitizeText(report.authState))
        root.put("addressState", sanitizeText(report.addressState))
        root.put("storeName", report.storeName)
        root.put("placeSlug", report.placeSlug)

        val prod = JSONObject()
        prod.put("id", report.testedProductId)
        prod.put("title", report.testedProductTitle)
        prod.put("url", sanitizeUrl(report.testedProductUrl))
        root.put("testedProduct", prod)

        val methodsArr = JSONArray()
        for (m in report.methods) {
            val mo = JSONObject()
            mo.put("id", m.id)
            mo.put("name", m.name)
            mo.put("status", m.status)
            mo.put("durationMs", m.durationMs)
            mo.put("cartBefore", cartSnapshotToJson(m.cartBefore))
            mo.put("actions", JSONArray(m.actions.map { sanitizeText(it) }))
            mo.put("urlsVisited", JSONArray(m.urlsVisited.map { sanitizeUrl(it) }))

            val netArr = JSONArray()
            for (ne in m.networkEvents) {
                val no = JSONObject()
                no.put("tsMs", ne.tsMs)
                no.put("method", ne.method)
                no.put("path", sanitizeUrl(ne.path))
                no.put("status", ne.status ?: JSONObject.NULL)
                no.put("observable", ne.observable)
                no.put("responseTopKeys", JSONArray(ne.responseTopKeys))
                no.put("error", ne.error?.let { sanitizeText(it) } ?: JSONObject.NULL)
                netArr.put(no)
            }
            mo.put("networkEvents", netArr)
            mo.put("domElements", JSONArray(m.domElements.map { sanitizeText(it) }))
            mo.put("jsResults", JSONArray(m.jsResults.map { sanitizeText(it) }))
            mo.put("errors", JSONArray(m.errors.map { sanitizeText(it) }))
            mo.put("cartAfter", cartSnapshotToJson(m.cartAfter))
            mo.put("probableCause", sanitizeText(m.probableCause))
            methodsArr.put(mo)
        }
        root.put("methods", methodsArr)
        root.put("compactSummary", toCompactSummary(report))
        return root.toString(2)
    }

    private fun cartSnapshotToJson(snap: CartSnapshotReport?): Any {
        if (snap == null) return JSONObject.NULL
        val o = JSONObject()
        o.put("state", snap.state)
        o.put("route", sanitizeUrl(snap.route))
        o.put("note", sanitizeText(snap.note))
        val arr = JSONArray()
        for (line in snap.items) {
            val lo = JSONObject()
            lo.put("name", sanitizeText(line.name))
            lo.put("productId", line.productId ?: JSONObject.NULL)
            lo.put("quantity", line.quantity)
            arr.put(lo)
        }
        o.put("items", arr)
        return o
    }
}
