package ru.playinspirits.yandexedamcp.chat

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class ProviderHealthInfo(
    val available: Boolean = false,
    val configured: Boolean = false,
    val model: String? = null,
    val reason: String? = null
)

data class GatewayBudgetInfo(
    val dailyRequestsUsed: Int = 0,
    val dailyRequestsLimit: Int = 0,
    val dailySpendUsd: Double = 0.0,
    val dailySpendLimitUsd: Double = 0.0
)

data class GatewayHealth(
    val ok: Boolean,
    val service: String = "",
    val dbMode: String = "",
    val products: Int = 0,
    val stores: List<String> = emptyList(),
    val tls: Boolean = false,
    val activeProvider: String = "",
    val geminiProvider: ProviderHealthInfo = ProviderHealthInfo(),
    val localProvider: ProviderHealthInfo = ProviderHealthInfo(),
    val budget: GatewayBudgetInfo? = null,
    val error: String? = null,
    val groupedChoicesVersion: Int? = null
) {
    fun providerInfo(provider: AiProvider): ProviderHealthInfo = when (provider) {
        AiProvider.GEMINI -> geminiProvider
        AiProvider.LOCAL -> localProvider
    }
}

data class GatewayChatResponse(
    val ok: Boolean,
    val dialogId: String = "",
    val status: String = "ok",
    val provider: String = "",
    val model: String = "",
    val reply: String,
    val warnings: List<String> = emptyList(),
    val missingItems: List<String> = emptyList(),
    val baskets: List<StoreBasket> = emptyList(),
    val products: List<ChatProductCard> = emptyList(),
    val draftItems: List<DraftItem> = emptyList(),
    val hasDraftField: Boolean = false,
    val errorCode: String? = null,
    val error: String? = null,
    val choicePlan: ChoicePlan? = null
)

class GroceryGatewayClient internal constructor(
    private val openForTest: ((String, GatewayConfig) -> HttpURLConnection)?
) {
    constructor() : this(null)


    companion object {
        private val PRIVATE_IPV4_RE = Regex(
            "^(127\\.0\\.0\\.1|10\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}|192\\.168\\.\\d{1,3}\\.\\d{1,3}|172\\.(1[6-9]|2\\d|3[0-1])\\.\\d{1,3}\\.\\d{1,3})$"
        )
        private val SHA256_HEX_RE = Regex("^[0-9a-f]{64}$")

        fun normalizePin(rawPin: String): String =
            rawPin.trim().lowercase().replace(":", "").replace(" ", "")

        fun validatePin(rawPin: String): String? {
            val clean = normalizePin(rawPin)
            if (clean.isEmpty()) return null
            return if (SHA256_HEX_RE.matches(clean)) null else "Пин сертификата должен содержать 64 hex-символа (SHA-256)"
        }

        /**
         * Security guard: allows HTTP only for private LAN IPv4 / emulator loopback (10.0.2.2).
         * Any public or future VPS domain MUST use HTTPS.
         */
        fun validateEndpointUrl(rawUrl: String): String? {
            val trimmed = rawUrl.trim().trimEnd('/')
            if (trimmed.isBlank()) return "Укажите адрес сервера"
            val uri = try {
                URI(trimmed)
            } catch (_: Exception) {
                return "Некорректный URL сервера"
            }
            val scheme = uri.scheme?.lowercase() ?: return "Укажите https:// или http://"
            val host = uri.host?.lowercase() ?: return "Отсутствует хост в URL"
            if (scheme == "https") return null
            if (scheme == "http" && (host == "localhost" || PRIVATE_IPV4_RE.matches(host))) {
                return null
            }
            return "Для удалённого сервера (VPS) требуется HTTPS"
        }

        /**
         * Strict hostname verifier helper for pinned LAN self-signed TLS certificates:
         * requires exact match against the target URI host AND a private IPv4 / localhost address.
         */
        fun isAllowedPinnedHostname(expectedHost: String?, actualHostname: String?): Boolean {
            val expected = expectedHost?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
            val actual = actualHostname?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
            if (actual != expected) return false
            return actual == "localhost" || PRIVATE_IPV4_RE.matches(actual)
        }

        fun formatHealthStatusPill(health: GatewayHealth, selectedProvider: AiProvider): String {
            if (!health.ok) {
                return "Нет связи со шлюзом GroceryAI · откройте ⚙ Настройки"
            }
            val tlsTag = if (health.tls) "TLS · " else ""
            val providerInfo = health.providerInfo(selectedProvider)
            val providerTag = when (selectedProvider) {
                AiProvider.GEMINI -> {
                    val modelPart = providerInfo.model?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
                    if (providerInfo.available) {
                        "Gemini API$modelPart"
                    } else {
                        "Gemini не настроен"
                    }
                }
                AiProvider.LOCAL -> {
                    val modelPart = providerInfo.model?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
                    if (providerInfo.available) {
                        "Локальная LLM$modelPart"
                    } else {
                        "Локальная LLM не настроена"
                    }
                }
            }
            val budgetPart = if (selectedProvider == AiProvider.GEMINI) {
                health.budget?.takeIf { it.dailyRequestsLimit > 0 }?.let { b ->
                    val remaining = (b.dailyRequestsLimit - b.dailyRequestsUsed).coerceAtLeast(0)
                    " · лимит $remaining/${b.dailyRequestsLimit}"
                }.orEmpty()
            } else {
                ""
            }
            return "Подключено ($tlsTag$providerTag) · ${health.products} товаров$budgetPart"
        }

        fun formatDialogHealthCheck(
            health: GatewayHealth,
            selectedProvider: AiProvider,
            hasToken: Boolean
        ): String {
            if (!health.ok) {
                return "Нет связи: ${health.error ?: "шлюз GroceryAI недоступен"}"
            }
            val info = health.providerInfo(selectedProvider)
            val providerDesc = when {
                info.available -> {
                    val m = info.model?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""
                    "${selectedProvider.displayLabel} готов$m"
                }
                !info.reason.isNullOrBlank() -> "${selectedProvider.displayLabel}: ${info.reason}"
                else -> "${selectedProvider.displayLabel} не настроен на шлюзе"
            }
            val budgetDesc = if (selectedProvider == AiProvider.GEMINI) {
                health.budget?.takeIf { it.dailyRequestsLimit > 0 }?.let { b ->
                    val remaining = (b.dailyRequestsLimit - b.dailyRequestsUsed).coerceAtLeast(0)
                    " · остаток Gemini: $remaining/${b.dailyRequestsLimit} запр."
                }.orEmpty()
            } else {
                ""
            }
            val tokenHint = if (!hasToken) " · укажите Bearer-токен" else ""
            return "Шлюз OK · $providerDesc · ${health.products} товаров$budgetDesc$tokenHint"
        }

        private fun certSha256Hex(cert: X509Certificate): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
            return digest.joinToString("") { "%02x".format(it) }
        }

        internal fun parseHealthJson(json: JSONObject): GatewayHealth {
            val storesArr = json.optJSONArray("stores") ?: JSONArray()
            val stores = (0 until storesArr.length()).map { storesArr.optString(it) }

            val providersObj = json.optJSONObject("providers")
            val geminiInfo = parseProviderInfo(
                providersObj?.optJSONObject("gemini"),
                fallbackReady = json.optBoolean("gemini_ready", json.optBoolean("ai_ready", false)),
                fallbackModel = json.optCleanString("model")
            )
            val localInfo = parseProviderInfo(
                providersObj?.optJSONObject("local"),
                fallbackReady = false,
                fallbackModel = null
            )

            val budgetObj = json.optJSONObject("budget")
            val budgetInfo = if (budgetObj != null) {
                GatewayBudgetInfo(
                    dailyRequestsUsed = budgetObj.optInt("daily_requests_used", 0),
                    dailyRequestsLimit = budgetObj.optInt("daily_requests_limit", 0),
                    dailySpendUsd = budgetObj.optDouble("daily_spend_usd", 0.0),
                    dailySpendLimitUsd = budgetObj.optDouble("daily_spend_limit_usd", 0.0)
                )
            } else {
                null
            }

            return GatewayHealth(
                ok = json.optBoolean("ok", false),
                service = json.optCleanString("service") ?: "",
                dbMode = json.optCleanString("db_mode") ?: "",
                products = json.optInt("products", 0),
                stores = stores,
                tls = json.optBoolean("tls", false),
                activeProvider = json.optCleanString("active_provider") ?: "",
                geminiProvider = geminiInfo,
                localProvider = localInfo,
                budget = budgetInfo,
                groupedChoicesVersion = json.optJSONObject("capabilities")?.opt("grouped_choices") as? Int
            )
        }

        private fun parseProviderInfo(
            obj: JSONObject?,
            fallbackReady: Boolean,
            fallbackModel: String?
        ): ProviderHealthInfo {
            if (obj == null) {
                return ProviderHealthInfo(
                    available = fallbackReady,
                    configured = fallbackReady,
                    model = fallbackModel,
                    reason = null
                )
            }
            return ProviderHealthInfo(
                available = obj.optBoolean("available", false),
                configured = obj.optBoolean("configured", false),
                model = obj.optCleanString("model"),
                reason = obj.optCleanString("reason")
            )
        }

        internal fun parseChatResponseJson(
            json: JSONObject,
            httpCode: Int,
            requestedProvider: AiProvider
        ): GatewayChatResponse {
            val status = json.optCleanString("status") ?: if (httpCode in 200..299) "ok" else "api_error"
            val errorCode = json.optCleanString("error_code") ?: json.optCleanString("error")
            val serverOk = json.optBoolean("ok", httpCode in 200..299)
            val isErrorStatus = !serverOk ||
                httpCode !in 200..299 ||
                status == "api_error" ||
                status == "provider_unconfigured"

            val warningsArr = json.optJSONArray("warnings") ?: JSONArray()
            val warnings = (0 until warningsArr.length()).mapNotNull { i ->
                warningsArr.optString(i, "").takeIf { it.isNotBlank() }
            }

            val missingArr = json.optJSONArray("missing_items") ?: JSONArray()
            val missingItems = (0 until missingArr.length()).mapNotNull { i ->
                missingArr.optString(i, "").takeIf { it.isNotBlank() }
            }

            val serverReply = json.optCleanString("reply") ?: ""

            if (isErrorStatus) {
                val safeReply = serverReply.ifBlank {
                    buildErrorReply(status, errorCode, requestedProvider, httpCode)
                }
                return GatewayChatResponse(
                    ok = false,
                    dialogId = json.optCleanString("dialog_id") ?: "",
                    status = status,
                    provider = json.optCleanString("provider") ?: requestedProvider.wireValue,
                    model = json.optCleanString("model") ?: "",
                    reply = safeReply,
                    warnings = warnings,
                    missingItems = missingItems,
                    baskets = emptyList(),
                    products = emptyList(),
                    draftItems = emptyList(),
                    hasDraftField = false,
                    errorCode = errorCode ?: status,
                    error = errorCode ?: status
                )
            }

            // Grouped choices are always read-only until the separately authenticated preview.
            if (json.has("groups") && (status == "options" || status == "no_match")) {
                val plan = ChoicePlan.fromJson(json)
                val safe = plan != null && !json.has("draft") && json.optJSONArray("baskets")?.length() == 0
                val safeReply = serverReply.ifBlank { "Выбери по одному варианту для каждого товара." }
                return GatewayChatResponse(
                    ok = safe,
                    dialogId = json.optCleanString("dialog_id") ?: "",
                    status = status,
                    provider = json.optCleanString("provider") ?: requestedProvider.wireValue,
                    reply = if (safe) safeReply else "Не удалось прочитать варианты. Черновик не изменён.",
                    warnings = warnings,
                    missingItems = missingItems,
                    choicePlan = plan?.takeIf { safe }
                )
            }
            val basketsArr = json.optJSONArray("baskets") ?: JSONArray()
            val baskets = mutableListOf<StoreBasket>()
            for (i in 0 until basketsArr.length()) {
                basketsArr.optJSONObject(i)?.let { baskets.add(StoreBasket.fromJson(it)) }
            }

            val prodsArr = json.optJSONArray("products") ?: JSONArray()
            val products = mutableListOf<ChatProductCard>()
            for (i in 0 until prodsArr.length()) {
                prodsArr.optJSONObject(i)?.let { products.add(ChatProductCard.fromJson(it)) }
            }

            val hasDraftField = json.has("draft") && !json.isNull("draft")
            val draftItems = parseDraftField(json)

            return GatewayChatResponse(
                ok = true,
                dialogId = json.optCleanString("dialog_id") ?: "",
                status = status,
                provider = json.optCleanString("provider") ?: requestedProvider.wireValue,
                model = json.optCleanString("model") ?: "",
                reply = serverReply,
                warnings = warnings,
                missingItems = missingItems,
                baskets = baskets,
                products = products,
                draftItems = draftItems,
                hasDraftField = hasDraftField,
                errorCode = errorCode
            )
        }

        private fun parseDraftField(json: JSONObject): List<DraftItem> {
            val draftArr = json.optJSONArray("draft")
                ?: json.optJSONObject("draft")?.optJSONArray("items")
                ?: json.optJSONArray("draft_items")
                ?: return emptyList()
            val result = mutableListOf<DraftItem>()
            for (i in 0 until draftArr.length()) {
                draftArr.optJSONObject(i)?.let { result.add(DraftItem.fromJson(it)) }
            }
            return result
        }

        private fun buildErrorReply(
            status: String,
            errorCode: String?,
            provider: AiProvider,
            httpCode: Int
        ): String {
            if (errorCode == "budget_limit_reached" || httpCode == 429) {
                return "Достигнут лимит запросов или дневного бюджета Gemini API на шлюзе GroceryAI. Попробуйте позже."
            }
            if (status == "provider_unconfigured" || errorCode == "provider_unconfigured") {
                return if (provider == AiProvider.LOCAL) {
                    "Локальная LLM (ПК) пока не настроена на шлюзе GroceryAI. Переключите провайдер на Google Gemini API в настройках."
                } else {
                    "Google Gemini API не настроен на шлюзе GroceryAI. Укажите API-ключ на компьютере со шлюзом."
                }
            }
            if (status == "api_error" || errorCode == "api_error") {
                return "Ошибка обращения к ${provider.displayLabel} через шлюз GroceryAI. Корзина не изменена, попробуйте повторить запрос."
            }
            return "Шлюз GroceryAI вернул ошибку HTTP $httpCode."
        }
    }

    internal fun openConnection(urlStr: String, config: GatewayConfig): HttpURLConnection {
        openForTest?.let { return it(urlStr, config) }
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        val pin = normalizePin(config.tlsPinSha256)
        if (conn is HttpsURLConnection && pin.isNotEmpty()) {
            val expectedHost = try {
                URI(urlStr).host
            } catch (_: Exception) {
                null
            }
            val trustManager = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    val leaf = chain?.firstOrNull()
                        ?: throw CertificateException("Пустая цепочка сертификатов")
                    val actual = certSha256Hex(leaf)
                    if (!actual.equals(pin, ignoreCase = true)) {
                        throw CertificateException("Несовпадение SHA-256 пина сертификата шлюза")
                    }
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sslCtx = SSLContext.getInstance("TLS")
            sslCtx.init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
            conn.sslSocketFactory = sslCtx.socketFactory
            conn.hostnameVerifier = HostnameVerifier { hostname, _ ->
                isAllowedPinnedHostname(expectedHost, hostname)
            }
        }
        return conn
    }

    fun checkHealth(config: GatewayConfig, followsRedirects: Boolean = true): GatewayHealth {
        val urlErr = validateEndpointUrl(config.baseUrl)
        if (urlErr != null) return GatewayHealth(ok = false, error = urlErr)
        val pinErr = validatePin(config.tlsPinSha256)
        if (pinErr != null) return GatewayHealth(ok = false, error = pinErr)

        return try {
            val conn = openConnection("${config.baseUrl.trimEnd('/')}/health", config).apply {
                requestMethod = "GET"
                instanceFollowRedirects = followsRedirects
                connectTimeout = 5000
                readTimeout = 5000
            }
            try {
                val code = conn.responseCode
                val body = readStream(if (code in 200..299) conn.inputStream else conn.errorStream)
                if (code != 200) {
                    return GatewayHealth(ok = false, error = "HTTP $code")
                }
                parseHealthJson(JSONObject(body))
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            GatewayHealth(ok = false, error = e.message ?: "Нет связи со шлюзом GroceryAI")
        }
    }

    private fun supportsGroupedChoices(url: String): Boolean =
        runCatching { URI(url.trim()).scheme.equals("https", ignoreCase = true) }.getOrDefault(false)

    fun sendMessage(
        config: GatewayConfig,
        message: String,
        history: List<HistoryTurn> = emptyList(),
        dialogId: String? = null,
        provider: AiProvider = config.aiProvider,
        draftItems: List<DraftItem> = emptyList(),
        groupedChoices: Boolean = false
    ): GatewayChatResponse {
        if (groupedChoices && !supportsGroupedChoices(config.baseUrl)) {
            return GatewayChatResponse(ok = false, status = "api_error", reply = "Для выбора вариантов нужен HTTPS-шлюз.",
                errorCode = "https_required")
        }
        val urlErr = validateEndpointUrl(config.baseUrl)
        if (urlErr != null) {
            return GatewayChatResponse(ok = false, status = "api_error", reply = urlErr, error = urlErr)
        }
        val pinErr = validatePin(config.tlsPinSha256)
        if (pinErr != null) {
            return GatewayChatResponse(ok = false, status = "api_error", reply = pinErr, error = "invalid_pin")
        }
        if (config.bearerToken.isBlank()) {
            val msg = "Не задан токен доступа. Откройте настройки подключения (шестерёнка сверху)."
            return GatewayChatResponse(ok = false, status = "api_error", reply = msg, error = "missing_token")
        }

        if (groupedChoices) {
            val health = checkHealth(config, followsRedirects = false)
            if (!health.ok || health.groupedChoicesVersion != 1) {
                val detail = if (health.ok) "Эта версия шлюза не поддерживает выбор вариантов. Обнови шлюз или явно выключи режим вариантов. Запрос не отправлен."
                    else "Не удалось подтвердить поддержку выбора вариантов у шлюза. Запрос не отправлен."
                return GatewayChatResponse(ok = false, status = "api_error", reply = detail,
                    errorCode = "grouped_gateway_unsupported")
            }
        }
        // Dedicated path is unknown to old gateways, even if a gateway was replaced after /health.
        val path = if (groupedChoices) "/api/v1/choices/voice" else "/api/v1/chat"
        return try {
            val conn = openConnection("${config.baseUrl.trimEnd('/')}$path", config).apply {
                requestMethod = "POST"
                connectTimeout = 6000
                readTimeout = 85000
                if (groupedChoices) instanceFollowRedirects = false
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Authorization", "Bearer ${config.bearerToken.trim()}")
            }
            try {
                val payload = JSONObject()
                    .put("message", message)
                    .put("provider", provider.wireValue)
                if (groupedChoices) payload.put("grouped_choices", true)
                if (!dialogId.isNullOrBlank()) {
                    payload.put("dialog_id", dialogId.trim())
                }
                if (!groupedChoices && history.isNotEmpty()) {
                    val histArr = JSONArray()
                    history.takeLast(8).forEach { turn ->
                        histArr.put(
                            JSONObject()
                                .put("role", turn.role)
                                .put("text", turn.text.take(400))
                        )
                    }
                    payload.put("history", histArr)
                }
                if (!groupedChoices) {
                    val draftArr = JSONArray()
                    draftItems.forEach { draftArr.put(it.toJson()) }
                    payload.put("draft_items", draftArr)
                }

                val reqBytes = payload.toString().toByteArray(Charsets.UTF_8)
                conn.outputStream.use { it.write(reqBytes) }

                val code = conn.responseCode
                val body = readStream(if (code in 200..299) conn.inputStream else conn.errorStream)
                if (code == 401) {
                    return GatewayChatResponse(
                        ok = false,
                        status = "api_error",
                        provider = provider.wireValue,
                        reply = "Ошибка авторизации (401): проверьте Bearer-токен в настройках подключения.",
                        errorCode = "unauthorized",
                        error = "unauthorized"
                    )
                }

                val parsedJson = try {
                    if (body.isNotBlank()) JSONObject(body) else null
                } catch (_: Exception) {
                    null
                }
                if (parsedJson != null) {
                    return parseChatResponseJson(parsedJson, code, provider)
                }

                GatewayChatResponse(
                    ok = false,
                    status = "api_error",
                    provider = provider.wireValue,
                    reply = "Шлюз GroceryAI вернул ошибку HTTP $code.",
                    errorCode = "http_$code",
                    error = "http_$code"
                )
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            GatewayChatResponse(
                ok = false,
                status = "api_error",
                provider = provider.wireValue,
                reply = "Не удалось связаться со шлюзом GroceryAI (${e.message ?: "проверьте Wi-Fi и запуск шлюза GroceryAI"}).",
                errorCode = e.javaClass.simpleName,
                error = e.javaClass.simpleName
            )
        }
    }

    fun finalizeChoices(config: GatewayConfig, request: ChoiceFinalizeRequest): ChoicePreview {
        val configError = validateEndpointUrl(config.baseUrl) ?: validatePin(config.tlsPinSha256)
        if (configError != null || config.bearerToken.isBlank() || !supportsGroupedChoices(config.baseUrl)) {
            return ChoicePreview("invalid_config", "Проверь HTTPS и настройки подключения к шлюзу.")
        }
        return try {
            val conn = openConnection("${config.baseUrl.trimEnd('/')}/api/v1/choices/finalize", config).apply {
                requestMethod = "POST"
                instanceFollowRedirects = false
                connectTimeout = 6000
                readTimeout = 90000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Authorization", "Bearer ${config.bearerToken.trim()}")
            }
            try {
                conn.outputStream.use { it.write(request.toJson().toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val obj = runCatching { JSONObject(readStream(if (code in 200..299) conn.inputStream else conn.errorStream)) }
                    .getOrNull()
                val status = obj?.optCleanString("status") ?: "http_$code"
                if (code == 200 && obj != null && obj.optBoolean("ok") && status == "preview") {
                    if (obj.optString("dialog_id") != request.dialogId || obj.optString("plan_id") != request.planId ||
                        obj.optInt("plan_revision") != request.revision || obj.has("draft") ||
                        obj.optJSONArray("baskets")?.length() != 0) {
                        return ChoicePreview("invalid_preview", "Шлюз вернул другой набор или непонятный ответ. Перенос не выполнен.")
                    }
                    val rows = obj.optJSONArray("items") ?: JSONArray()
                    val expected = request.selections.toSet()
                    val actual = mutableSetOf<Pair<String, String>>()
                    val cards = mutableListOf<ChatProductCard>()
                    for (i in 0 until rows.length()) {
                        val row = rows.optJSONObject(i) ?: continue
                        actual.add(row.optString("group_id") to row.optString("option_id"))
                        cards.add(ChatProductCard.fromJson(row))
                    }
                    val total = obj.optInt("merchandise_total_kop", -1)
                    if (rows.length() != expected.size || cards.size != expected.size || actual != expected || total < 0 ||
                        cards.any { it.id.isBlank() || it.offerId.isBlank() || it.name.isBlank() || it.unitPriceKop <= 0 }) {
                        return ChoicePreview("invalid_preview", "Шлюз не подтвердил точный состав набора. Перенос не выполнен.")
                    }
                    val warnings = obj.optJSONArray("warnings") ?: JSONArray()
                    val sbArr = obj.optJSONArray("store_baskets") ?: JSONArray()
                    val parsedBaskets = mutableListOf<StoreBasket>()
                    for (i in 0 until sbArr.length()) {
                        val bObj = sbArr.optJSONObject(i) ?: continue
                        parsedBaskets.add(StoreBasket.fromJson(bObj))
                    }
                    return ChoicePreview(status, obj.optCleanString("reply") ?: "Набор проверен.",
                        items = cards, storeBaskets = parsedBaskets, merchandiseKop = total,
                        warnings = (0 until warnings.length()).mapNotNull { warnings.optString(it).ifBlank { null } })
                }
                when (status) {
                    "stale_options", "plan_expired", "revision_conflict" -> ChoicePreview(status,
                        "Цена, наличие или срок вариантов изменились. Попроси показать варианты снова.")
                    "budget_exceeded" -> ChoicePreview(status, "Набор не укладывается в бюджет. Попроси новые варианты.")
                    "in_progress" -> ChoicePreview(status, "Шлюз ещё проверяет этот выбор. Повтори проверку позже.", retryable = true)
                    else -> if (code >= 500) ChoicePreview(status, "Шлюз временно не отвечает.", retryable = true)
                        else ChoicePreview(status, "Шлюз не подтвердил набор (HTTP $code). Перенос не выполнен.")
                }
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            ChoicePreview("retry", "Подтверждение не получено. Повтор безопасно проверит тот же запрос.", retryable = true)
        }
    }

    fun clearChat(config: GatewayConfig, dialogId: String? = null): Boolean {
        if (validateEndpointUrl(config.baseUrl) != null) return false
        if (validatePin(config.tlsPinSha256) != null) return false
        if (config.bearerToken.isBlank()) return false
        return try {
            val conn = openConnection("${config.baseUrl.trimEnd('/')}/api/v1/chat/clear", config).apply {
                requestMethod = "POST"
                connectTimeout = 4000
                readTimeout = 5000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Authorization", "Bearer ${config.bearerToken.trim()}")
            }
            try {
                val payload = JSONObject()
                if (!dialogId.isNullOrBlank()) {
                    payload.put("dialog_id", dialogId.trim())
                }
                conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                conn.responseCode in 200..299
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun readStream(stream: java.io.InputStream?): String {
        if (stream == null) return ""
        return BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
    }
}
