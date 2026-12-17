package ru.playinspirits.yandexedamcp

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

class MainActivity : AppCompatActivity() {

    private enum class Phase {
        IDLE,
        STARTUP_AUTH_CHECK,
        TRANSFER_ITEM,
        VERIFY_CART_STORE,
        VERIFY_CART_ROUTE,
        SUITE_ACTION_PAGE,
        SUITE_CART_STORE,
        SUITE_CART_ROUTE
    }

    private enum class SuiteStep {
        BASELINE_CART,
        DOM_CARD_CLICK,
        JS_POINTER_DISPATCH,
        STORE_CATALOG_CARD
    }

    private enum class ItemStatus(val label: String) {
        PENDING("ожидание"),
        CLICKED("клик по карточке выполнен (ждёт проверки корзины)"),
        CONFIRMED_IN_CART("подтверждён в корзине"),
        ALREADY_IN_CART("уже в корзине (пропущен)"),
        OUT_OF_STOCK("нет в наличии"),
        NOT_FOUND("не найден по ID в филиале"),
        BUTTON_NOT_FOUND("кнопка добавления в карточке не найдена"),
        STOPPED("остановлено")
    }

    private lateinit var mainPanel: LinearLayout
    private lateinit var txtAuthStatus: TextView
    private lateinit var txtWebOverlayHint: TextView
    private lateinit var btnTransfer: Button
    private lateinit var btnRunSuite: Button
    private lateinit var btnDiagnostics: Button
    private lateinit var btnReauth: Button
    private lateinit var btnCopyLog: Button
    private lateinit var btnExportJson: Button
    private lateinit var btnAuthDone: Button
    private lateinit var txtLog: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var webView: WebView

    private val mainHandler = Handler(Looper.getMainLooper())
    private val logs = mutableListOf<String>()
    private val itemStatuses = linkedMapOf<String, ItemStatus>()
    private val confirmedInCartIds = mutableSetOf<String>()

    private var phase: Phase = Phase.IDLE
    private var isAuthorized = false
    private var isAddressSet = false
    private var lastAddressText = "не определён"
    private var lastPlaceSlug = ProductCatalog.STORE_SLUG
    private var currentIndex = -1
    private var stepToken = 0
    private var activeRunnable: Runnable? = null

    // Состояние диагностического стенда
    private var lastJsonReport: String? = null
    private val suiteMethods = mutableListOf<MethodReport>()
    private var suiteStep: SuiteStep? = null
    private var suiteStepStartMs = 0L
    private var suiteBaselineCart: CartSnapshotReport? = null
    private var suiteLastKnownCart: CartSnapshotReport? = null
    private var suiteTargetAlreadyInCart = false
    private var suiteCurrentActions = mutableListOf<String>()
    private var suiteCurrentUrls = mutableListOf<String>()
    private var suiteCurrentNetEvents = mutableListOf<NetworkEvent>()
    private var suiteCurrentDom = mutableListOf<String>()
    private var suiteCurrentJs = mutableListOf<String>()
    private var suiteCurrentErrors = mutableListOf<String>()
    private var suitePendingProbableCause = ""
    private var suitePendingStatus = "UNKNOWN"
    private var suiteAfterCartCallback: ((CartSnapshotReport) -> Unit)? = null

    private val exportJsonLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val content = lastJsonReport
        if (content.isNullOrBlank()) {
            Toast.makeText(this, "Сначала запустите «Проверить все способы»", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        try {
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
            }
            appendLog("JSON-отчёт экспортирован в файл.")
            Toast.makeText(this, "JSON-отчёт сохранён", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            appendLog("Ошибка экспорта JSON: ${e.message}")
            Toast.makeText(this, "Ошибка сохранения", Toast.LENGTH_SHORT).show()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        mainPanel = findViewById(R.id.mainPanel)
        txtAuthStatus = findViewById(R.id.txtAuthStatus)
        txtWebOverlayHint = findViewById(R.id.txtWebOverlayHint)
        btnTransfer = findViewById(R.id.btnTransfer)
        btnRunSuite = findViewById(R.id.btnRunSuite)
        btnDiagnostics = findViewById(R.id.btnDiagnostics)
        btnReauth = findViewById(R.id.btnReauth)
        btnCopyLog = findViewById(R.id.btnCopyLog)
        btnExportJson = findViewById(R.id.btnExportJson)
        btnAuthDone = findViewById(R.id.btnAuthDone)
        txtLog = findViewById(R.id.txtLog)
        logScroll = findViewById(R.id.logScroll)
        webView = findViewById(R.id.webView)

        ProductCatalog.items.forEach { itemStatuses[it.id] = ItemStatus.PENDING }

        setupWebView()
        setupButtons()

        appendLog("Yandex Еда MCP v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLog("Целевой адрес: ${ProductCatalog.TARGET_ADDRESS}")
        appendLog("Товар стенда: ${ProductCatalog.BENCHMARK_ITEM.title} [${ProductCatalog.BENCHMARK_ITEM.id}]")

        startStartupSessionCheck()
    }

    private fun setupButtons() {
        btnTransfer.setOnClickListener { startTransferFlow() }
        btnRunSuite.setOnClickListener { startBenchmarkSuite() }
        btnDiagnostics.setOnClickListener {
            appendLog(IntentDiagnostics.buildReport(this))
        }
        btnReauth.setOnClickListener {
            cancelPendingWork()
            phase = Phase.IDLE
            setUiBusy(false)
            showWebViewForManualAction("Выполните вход в Яндекс ID и выберите адрес доставки")
            webView.loadUrl(ProductCatalog.STORE_URL)
        }
        btnCopyLog.setOnClickListener {
            val payload = lastJsonReport ?: logs.joinToString("\n")
            copyToClipboard(payload, if (lastJsonReport != null) "JSON-отчёт скопирован" else "Журнал скопирован")
        }
        btnExportJson.setOnClickListener {
            if (lastJsonReport.isNullOrBlank()) {
                Toast.makeText(this, "Сначала запустите «Проверить все способы»", Toast.LENGTH_SHORT).show()
            } else {
                exportJsonLauncher.launch("yandex-eda-mcp-report-v${BuildConfig.VERSION_NAME}.json")
            }
        }
        btnAuthDone.setOnClickListener {
            verifyManualAuthAndHide()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            allowFileAccess = false
            allowContentAccess = false
            setSupportMultipleWindows(false)
        }
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url ?: return false
                return url.scheme?.lowercase() != "https"
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                if (request?.isForMainFrame == true) {
                    val code = errorResponse?.statusCode ?: return
                    if (isSuiteActivePhase()) {
                        suiteCurrentNetEvents.add(
                            NetworkEvent(
                                tsMs = System.currentTimeMillis(),
                                method = request.method ?: "GET",
                                path = DiagnosticReportBuilder.sanitizeUrl(request.url.toString()),
                                status = code,
                                observable = true,
                                error = "HTTP $code (main frame)"
                            )
                        )
                    }
                    if ((code == 403 || code == 429) && isTransferActivePhase()) {
                        abortTransfer("Ограничение доступа HTTP $code на ${request.url}.", showWeb = true)
                    } else if ((code == 403 || code == 429) && isSuiteActivePhase()) {
                        abortSuite("Ограничение доступа HTTP $code", showWeb = true)
                    }
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    val desc = error?.description?.toString() ?: "unknown"
                    if (isTransferActivePhase()) {
                        abortTransfer("Сетевая ошибка WebView: $desc.", showWeb = false)
                    } else if (isSuiteActivePhase()) {
                        suiteCurrentErrors.add("WebView error: $desc")
                        abortSuite("Сетевая ошибка WebView: $desc", showWeb = false)
                    }
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                val currentUrl = url ?: return
                val token = stepToken

                if (UrlGuard.isAllowedAutomationUrl(currentUrl)) {
                    webView.evaluateJavascript(DomScriptBuilder.installPassiveNetworkObserverScript(), null)
                }

                when (phase) {
                    Phase.STARTUP_AUTH_CHECK -> {
                        if (UrlGuard.isAuthUrl(currentUrl)) {
                            handleAuthRequired("Перенаправлено на страницу входа Яндекс ID.")
                            return
                        }
                        if (UrlGuard.isCaptchaUrl(currentUrl)) {
                            handleCaptchaRequired("Обнаружена CAPTCHA при проверке сессии.")
                            return
                        }
                        if (UrlGuard.isAllowedAutomationUrl(currentUrl)) {
                            pollSessionCheck(token, attempt = 0)
                        }
                    }

                    Phase.TRANSFER_ITEM -> {
                        if (UrlGuard.isAuthUrl(currentUrl)) {
                            abortTransfer("Сессия истекла — требуется повторный вход в Яндекс ID.", showWeb = true)
                            return
                        }
                        if (UrlGuard.isCaptchaUrl(currentUrl)) {
                            abortTransfer("Обнаружена CAPTCHA (/showcaptcha). Пройдите вручную.", showWeb = true)
                            return
                        }
                        if (!UrlGuard.isAllowedAutomationUrl(currentUrl)) {
                            abortTransfer("Страница вне eda.yandex.ru: ${Uri.parse(currentUrl).host}", showWeb = true)
                            return
                        }
                        val idx = currentIndex
                        if (idx in ProductCatalog.items.indices) {
                            pollProductPage(ProductCatalog.items[idx], token, attempt = 0)
                        }
                    }

                    Phase.VERIFY_CART_STORE -> {
                        if (UrlGuard.isAuthUrl(currentUrl) || UrlGuard.isCaptchaUrl(currentUrl)) {
                            abortTransfer("Требуется ручное действие при открытии корзины магазина.", showWeb = true)
                            return
                        }
                        if (UrlGuard.isAllowedAutomationUrl(currentUrl)) {
                            schedule(1000L) { openStoreCartAndPoll(token) }
                        }
                    }

                    Phase.VERIFY_CART_ROUTE -> {
                        if (UrlGuard.isAuthUrl(currentUrl) || UrlGuard.isCaptchaUrl(currentUrl)) {
                            abortTransfer("Требуется ручное действие при проверке /cart.", showWeb = true)
                            return
                        }
                        if (UrlGuard.isAllowedAutomationUrl(currentUrl)) {
                            pollCartDom(token, routeLabel = ProductCatalog.CART_URL, allowFallbackRoute = false, attempt = 0)
                        }
                    }

                    Phase.SUITE_ACTION_PAGE -> {
                        suiteCurrentUrls.add(currentUrl)
                        if (UrlGuard.isAuthUrl(currentUrl)) {
                            abortSuite("Сессия истекла во время стенда (редирект на авторизацию).", showWeb = true)
                            return
                        }
                        if (UrlGuard.isCaptchaUrl(currentUrl)) {
                            abortSuite("Обнаружена CAPTCHA (/showcaptcha) — автоматизация остановлена.", showWeb = true)
                            return
                        }
                        if (!UrlGuard.isAllowedAutomationUrl(currentUrl)) {
                            abortSuite("Страница вне eda.yandex.ru: ${Uri.parse(currentUrl).host}", showWeb = true)
                            return
                        }
                        handleSuiteActionPageLoaded(token)
                    }

                    Phase.SUITE_CART_STORE -> {
                        suiteCurrentUrls.add(currentUrl)
                        if (UrlGuard.isAuthUrl(currentUrl) || UrlGuard.isCaptchaUrl(currentUrl)) {
                            abortSuite("Требуется ручное действие при чтении корзины стенда.", showWeb = true)
                            return
                        }
                        if (UrlGuard.isAllowedAutomationUrl(currentUrl)) {
                            schedule(1000L) { openSuiteStoreCartAndPoll(token) }
                        }
                    }

                    Phase.SUITE_CART_ROUTE -> {
                        suiteCurrentUrls.add(currentUrl)
                        if (UrlGuard.isAuthUrl(currentUrl) || UrlGuard.isCaptchaUrl(currentUrl)) {
                            abortSuite("Требуется ручное действие на /cart.", showWeb = true)
                            return
                        }
                        if (UrlGuard.isAllowedAutomationUrl(currentUrl)) {
                            pollSuiteCartDom(token, ProductCatalog.CART_URL, allowFallbackRoute = false, attempt = 0)
                        }
                    }

                    Phase.IDLE -> Unit
                }
            }
        }
    }

    private fun isTransferActivePhase(): Boolean =
        phase == Phase.TRANSFER_ITEM || phase == Phase.VERIFY_CART_STORE || phase == Phase.VERIFY_CART_ROUTE

    private fun isSuiteActivePhase(): Boolean =
        phase == Phase.SUITE_ACTION_PAGE || phase == Phase.SUITE_CART_STORE || phase == Phase.SUITE_CART_ROUTE

    // ==================== 1. СЕССИЯ И АДРЕС ====================

    private fun startStartupSessionCheck() {
        cancelPendingWork()
        phase = Phase.STARTUP_AUTH_CHECK
        stepToken++
        updateStatusHeader("проверка сессии...")
        hideWebView()
        appendLog("Проверка сохранённой сессии WebView и адреса доставки...")
        webView.loadUrl(ProductCatalog.STORE_URL)
    }

    private fun verifyManualAuthAndHide() {
        val currentUrl = webView.url.orEmpty()
        if (UrlGuard.isAuthUrl(currentUrl)) {
            appendLog("Вход ещё не завершён (${Uri.parse(currentUrl).host}).")
            return
        }
        if (UrlGuard.isCaptchaUrl(currentUrl)) {
            appendLog("Сначала завершите CAPTCHA вручную.")
            return
        }
        cancelPendingWork()
        phase = Phase.STARTUP_AUTH_CHECK
        stepToken++
        if (!UrlGuard.isAllowedAutomationUrl(currentUrl)) {
            webView.loadUrl(ProductCatalog.STORE_URL)
        } else {
            pollSessionCheck(stepToken, attempt = 0)
        }
    }

    private fun pollSessionCheck(expectedToken: Int, attempt: Int) {
        if (phase != Phase.STARTUP_AUTH_CHECK || stepToken != expectedToken) return

        evaluateOnAllowedPage(DomScriptBuilder.sessionAndAddressCheckScript()) { json ->
            if (phase != Phase.STARTUP_AUTH_CHECK || stepToken != expectedToken) return@evaluateOnAllowedPage
            val url = json?.optString("url").orEmpty()
            UrlGuard.extractPlaceSlug(url)?.let { lastPlaceSlug = it }

            when (json?.optString("state")) {
                "AUTHORIZED" -> {
                    isAuthorized = true
                    isAddressSet = true
                    lastAddressText = json.optString("addressText", "установлен")
                    phase = Phase.IDLE
                    CookieManager.getInstance().flush()
                    updateStatusHeader("Авторизован | адрес: $lastAddressText")
                    hideWebView()
                    appendLog("Состояние авторизации: OK | Адрес: $lastAddressText | Магазин: ${ProductCatalog.STORE_NAME} ($lastPlaceSlug)")
                }
                "ADDRESS_NOT_SET" -> {
                    isAuthorized = true
                    isAddressSet = false
                    lastAddressText = json.optString("addressText", "Укажите адрес")
                    phase = Phase.IDLE
                    updateStatusHeader("Авторизован, но НЕ указан адрес доставки")
                    showWebViewForManualAction("Выберите адрес: ${ProductCatalog.TARGET_ADDRESS}, затем нажмите «Проверить вход и скрыть»")
                    appendLog("Состояние авторизации: OK | Ошибка адреса: $lastAddressText")
                }
                "NOT_LOGGED_IN" -> handleAuthRequired("Кнопка «Войти» видна на eda.yandex.ru.")
                "CAPTCHA" -> handleCaptchaRequired("Требуется ручное прохождение SmartCaptcha.")
                "RESTRICTED" -> {
                    isAuthorized = false
                    phase = Phase.IDLE
                    updateStatusHeader("Ограничение доступа")
                    showWebViewForManualAction("Ограничение доступа на eda.yandex.ru")
                    appendLog("Причина ошибки: ограничение доступа на странице.")
                }
                "LOADING" -> {
                    if (attempt < 12) schedule(700L) { pollSessionCheck(expectedToken, attempt + 1) }
                    else handleAuthRequired("Страница долго загружается — проверьте вход вручную.")
                }
                else -> {
                    if (attempt < 5) schedule(700L) { pollSessionCheck(expectedToken, attempt + 1) }
                    else handleAuthRequired("Не удалось подтвердить сессию — проверьте вход вручную.")
                }
            }
        }
    }

    private fun handleAuthRequired(reason: String) {
        isAuthorized = false
        isAddressSet = false
        phase = Phase.IDLE
        updateStatusHeader("Требуется авторизация Яндекс ID")
        showWebViewForManualAction("Войдите в Яндекс ID и выберите адрес (${ProductCatalog.TARGET_ADDRESS})")
        appendLog("Состояние авторизации: требуется вход ($reason)")
    }

    private fun handleCaptchaRequired(reason: String) {
        phase = Phase.IDLE
        updateStatusHeader("Требуется ручное действие (CAPTCHA)")
        showWebViewForManualAction("Пройдите CAPTCHA вручную, затем нажмите «Проверить вход и скрыть»")
        appendLog("Причина остановки: CAPTCHA ($reason)")
    }

    // ==================== 2. ПЕРЕНОС 6 ТОВАРОВ ====================

    private fun startTransferFlow() {
        if (phase != Phase.IDLE) return
        if (!ensureReadyForRun()) return

        if (confirmedInCartIds.size == ProductCatalog.items.size) {
            appendLog("Все ${ProductCatalog.items.size} товаров уже подтверждены в этой сессии — повторное добавление заблокировано.")
            setUiBusy(true)
            startActualCartVerification()
            return
        }

        setUiBusy(true)
        hideWebView()
        appendLog("=== СТАРТ ПЕРЕНОСА v${BuildConfig.VERSION_NAME} ===")
        appendLog("Авторизация: OK | Адрес: $lastAddressText | Магазин: ${ProductCatalog.STORE_NAME} ($lastPlaceSlug)")
        currentIndex = -1
        processNextItem()
    }

    private fun processNextItem() {
        cancelPendingWork()
        currentIndex++

        while (currentIndex < ProductCatalog.items.size &&
            confirmedInCartIds.contains(ProductCatalog.items[currentIndex].id)
        ) {
            val skipped = ProductCatalog.items[currentIndex]
            itemStatuses[skipped.id] = ItemStatus.ALREADY_IN_CART
            appendLog("[${skipped.id}] ${skipped.title}: пропущен (уже подтверждён в корзине)")
            currentIndex++
        }

        if (currentIndex >= ProductCatalog.items.size) {
            startActualCartVerification()
            return
        }

        val item = ProductCatalog.items[currentIndex]
        phase = Phase.TRANSFER_ITEM
        stepToken++
        val expectedToken = stepToken
        appendLog("Открытие [${item.id}] ${item.title}")

        schedule(20000L) {
            if (phase == Phase.TRANSFER_ITEM && stepToken == expectedToken) {
                itemStatuses[item.id] = ItemStatus.STOPPED
                appendLog("[${item.id}] Причина ошибки: таймаут загрузки карточки (20с)")
                processNextItem()
            }
        }
        webView.loadUrl(item.url)
    }

    private fun pollProductPage(item: ProductItem, expectedToken: Int, attempt: Int) {
        if (phase != Phase.TRANSFER_ITEM || stepToken != expectedToken) return

        evaluateOnAllowedPage(DomScriptBuilder.productCardActionScript(item.id, usePointerEvents = false)) { json ->
            if (phase != Phase.TRANSFER_ITEM || stepToken != expectedToken) return@evaluateOnAllowedPage
            val url = json?.optString("url").orEmpty()
            UrlGuard.extractPlaceSlug(url)?.let { lastPlaceSlug = it }
            val addr = json?.optString("addressText").orEmpty()
            if (addr.isNotBlank()) lastAddressText = addr

            when (json?.optString("state")) {
                "CAPTCHA" -> abortTransfer("CAPTCHA на товаре [${item.id}].", showWeb = true)
                "AUTH_REQUIRED" -> abortTransfer("Потеряна авторизация на товаре [${item.id}].", showWeb = true)
                "ADDRESS_REQUIRED" -> {
                    isAddressSet = false
                    abortTransfer("Потерян адрес доставки на товаре [${item.id}] («$addr»).", showWeb = true)
                }
                "RESTRICTED" -> abortTransfer("Ограничение доступа на товаре [${item.id}].", showWeb = true)
                "NOT_FOUND" -> {
                    itemStatuses[item.id] = ItemStatus.NOT_FOUND
                    appendLog("[${item.id}] ${item.title}: товар не найден по ID.")
                    processNextItem()
                }
                "OUT_OF_STOCK" -> {
                    itemStatuses[item.id] = ItemStatus.OUT_OF_STOCK
                    appendLog("[${item.id}] ${item.title}: нет в наличии (${json.optString("cardTitle")})")
                    processNextItem()
                }
                "ALREADY_IN_CART" -> {
                    itemStatuses[item.id] = ItemStatus.ALREADY_IN_CART
                    confirmedInCartIds.add(item.id)
                    appendLog("[${item.id}] ${item.title}: уже в корзине (qty=${json.optString("qty")}), пропущен")
                    processNextItem()
                }
                "CLICKED" -> {
                    itemStatuses[item.id] = ItemStatus.CLICKED
                    appendLog("[${item.id}] Карточка: «${json.optString("cardTitle")}» | Элемент: ${json.optString("matchedElement")} | Клик выполнен")
                    schedule(900L) { processNextItem() }
                }
                "WAITING" -> {
                    if (attempt < 13) schedule(650L) { pollProductPage(item, expectedToken, attempt + 1) }
                    else {
                        itemStatuses[item.id] = ItemStatus.BUTTON_NOT_FOUND
                        appendLog("[${item.id}] Причина ошибки: кнопка добавления не найдена. btns=${json.optJSONArray("btns")}")
                        processNextItem()
                    }
                }
                else -> {
                    if (attempt < 5) schedule(650L) { pollProductPage(item, expectedToken, attempt + 1) }
                    else {
                        itemStatuses[item.id] = ItemStatus.STOPPED
                        appendLog("[${item.id}] Причина ошибки: ${json?.optString("detail") ?: "ошибка DOM"}")
                        processNextItem()
                    }
                }
            }
        }
    }

    private fun startActualCartVerification() {
        cancelPendingWork()
        phase = Phase.VERIFY_CART_STORE
        stepToken++
        val expectedToken = stepToken
        appendLog("=== ПРОВЕРКА ФАКТИЧЕСКОЙ КОРЗИНЫ ===")
        schedule(18000L) {
            if (phase == Phase.VERIFY_CART_STORE && stepToken == expectedToken) {
                startFallbackCartRouteVerification()
            }
        }
        webView.loadUrl(ProductCatalog.STORE_URL)
    }

    private fun openStoreCartAndPoll(expectedToken: Int) {
        if (phase != Phase.VERIFY_CART_STORE || stepToken != expectedToken) return
        evaluateOnAllowedPage(DomScriptBuilder.openStoreCartDrawerScript()) { json ->
            if (phase != Phase.VERIFY_CART_STORE || stepToken != expectedToken) return@evaluateOnAllowedPage
            if (json?.optBoolean("opened") == true) {
                val method = json.optString("method")
                schedule(1200L) {
                    pollCartDom(expectedToken, "${ProductCatalog.STORE_URL} -> drawer($method)", true, 0)
                }
            } else {
                startFallbackCartRouteVerification()
            }
        }
    }

    private fun startFallbackCartRouteVerification() {
        cancelPendingWork()
        phase = Phase.VERIFY_CART_ROUTE
        stepToken++
        val expectedToken = stepToken
        schedule(16000L) {
            if (phase == Phase.VERIFY_CART_ROUTE && stepToken == expectedToken) {
                finalizeWithCartState(CartReadState.Unreadable(ProductCatalog.CART_URL, "таймаут /cart"))
            }
        }
        webView.loadUrl(ProductCatalog.CART_URL)
    }

    private fun pollCartDom(expectedToken: Int, routeLabel: String, allowFallbackRoute: Boolean, attempt: Int) {
        if (stepToken != expectedToken) return
        if (phase != Phase.VERIFY_CART_STORE && phase != Phase.VERIFY_CART_ROUTE) return

        evaluateOnAllowedPage(DomScriptBuilder.readCartScript()) { json ->
            if (stepToken != expectedToken) return@evaluateOnAllowedPage
            when (json?.optString("state")) {
                "CAPTCHA" -> abortTransfer("CAPTCHA при чтении корзины ($routeLabel).", showWeb = true)
                "ITEMS_READ" -> {
                    val list = parseCartItems(json.optJSONArray("items"))
                    finalizeWithCartState(CartReadState.ItemsRead(list, routeLabel))
                }
                "EMPTY" -> finalizeWithCartState(CartReadState.Empty(routeLabel, json.optString("reason", "пусто")))
                "UNREADABLE" -> {
                    val reason = json.optString("reason", "нечитаемо")
                    if (allowFallbackRoute) startFallbackCartRouteVerification()
                    else finalizeWithCartState(CartReadState.Unreadable(routeLabel, reason))
                }
                "LOADING" -> {
                    if (attempt < 10) schedule(700L) { pollCartDom(expectedToken, routeLabel, allowFallbackRoute, attempt + 1) }
                    else if (allowFallbackRoute) startFallbackCartRouteVerification()
                    else finalizeWithCartState(CartReadState.Unreadable(routeLabel, "элементы корзины не найдены"))
                }
                else -> finalizeWithCartState(CartReadState.Unreadable(routeLabel, "нет ответа DOM"))
            }
        }
    }

    private fun finalizeWithCartState(cartState: CartReadState) {
        cancelPendingWork()
        phase = Phase.IDLE
        setUiBusy(false)
        CookieManager.getInstance().flush()

        val summary = TransferValidator.evaluateCart(ProductCatalog.items, cartState)
        confirmedInCartIds.clear()
        confirmedInCartIds.addAll(summary.matchedProducts.keys)
        summary.matchedProducts.keys.forEach { itemStatuses[it] = ItemStatus.CONFIRMED_IN_CART }

        appendLog("=== ИТОГ ПРОВЕРКИ КОРЗИНЫ ===")
        appendLog("Решение: ${summary.reason}")
        if (!summary.canOpenOfficialApp) {
            appendLog("Официальное приложение НЕ открывается (перенос не подтверждён).")
            return
        }
        val (launched, launchMsg) = IntentDiagnostics.openOfficialYandexEda(this, ProductCatalog.CART_URL)
        appendLog("Запуск ru.foodfox.client: ${if (launched) "OK" else "FAIL"} — $launchMsg")
    }

    private fun abortTransfer(reason: String, showWeb: Boolean) {
        cancelPendingWork()
        phase = Phase.IDLE
        stepToken++
        setUiBusy(false)
        appendLog("ОСТАНОВЛЕНО: $reason")
        appendLog("Официальное приложение НЕ открывается.")
        if (showWeb) {
            updateStatusHeader("Требуется ручное действие")
            showWebViewForManualAction(reason)
        }
    }

    // ==================== 3. МНОГОВАРИАНТНЫЙ ДИАГНОСТИЧЕСКИЙ СТЕНД ====================

    private fun startBenchmarkSuite() {
        if (phase != Phase.IDLE) return
        if (!ensureReadyForRun()) return

        setUiBusy(true)
        hideWebView()
        suiteMethods.clear()
        suiteBaselineCart = null
        suiteLastKnownCart = null
        suiteTargetAlreadyInCart = false

        appendLog("=== ЗАПУСК ДИАГНОСТИЧЕСКОГО СТЕНДА v${BuildConfig.VERSION_NAME} ===")
        appendLog("Тестируемый товар: ${ProductCatalog.BENCHMARK_ITEM.title} [${ProductCatalog.BENCHMARK_ITEM.id}]")

        // Метод 1: Android Intent / Deep Links / App Links
        val m1Start = System.currentTimeMillis()
        val intentReport = IntentDiagnostics.buildReport(this)
        suiteMethods.add(
            MethodReport(
                id = "android_intent_app_links",
                name = "Android Intent / Deep Links / App Links",
                status = "INFO_ONLY",
                durationMs = System.currentTimeMillis() - m1Start,
                cartBefore = null,
                actions = listOf("Query PackageManager for ru.foodfox.client and ru.yandex.taxi"),
                urlsVisited = listOf(ProductCatalog.BENCHMARK_ITEM.url, ProductCatalog.CART_URL),
                networkEvents = emptyList(),
                domElements = emptyList(),
                jsResults = intentReport.lines().take(12),
                errors = emptyList(),
                cartAfter = null,
                probableCause = "Навигационные ссылки поддерживаются, но публичный Intent для добавления в корзину отсутствует."
            )
        )

        // Метод 2: Базовое состояние корзины и маршрутов
        beginSuiteStep(SuiteStep.BASELINE_CART)
        suiteCurrentActions.add("Проверка исходной корзины (без очистки) через панель магазина и /cart")
        startSuiteCartRead { snap ->
            suiteBaselineCart = snap
            suiteLastKnownCart = snap
            suiteTargetAlreadyInCart = snap.items.any { matchesBenchmarkItem(it) }
            val status = if (snap.state == "UNREADABLE") "FAILED" else "SUCCESS"
            val cause = when {
                snap.state == "UNREADABLE" -> snap.note
                suiteTargetAlreadyInCart -> "Товар уже присутствует в исходной корзине — методы добавления будут пропущены для исключения дубликатов."
                else -> "Исходная корзина прочитана (${snap.items.size} поз.), целевой товар отсутствует."
            }
            finishCurrentSuiteStep(status, cartBefore = snap, cartAfter = snap, probableCause = cause)
            runNextSuiteStepAfterBaseline()
        }
    }

    private fun runNextSuiteStepAfterBaseline() {
        // Метод 3: DOM-клик в карточке товара
        beginSuiteStep(SuiteStep.DOM_CARD_CLICK)
        if (suiteTargetAlreadyInCart) {
            finishCurrentSuiteStep(
                status = "SKIPPED_ALREADY_IN_CART",
                cartBefore = suiteLastKnownCart,
                cartAfter = suiteLastKnownCart,
                probableCause = "Товар уже находился в корзине до теста — пропущено во избежание дублирования."
            )
            runSuiteStep4Pointer()
            return
        }
        suiteCurrentActions.add("Открытие карточки ${ProductCatalog.BENCHMARK_ITEM.url} и клик .click() внутри cardRoot")
        phase = Phase.SUITE_ACTION_PAGE
        stepToken++
        val expectedToken = stepToken
        schedule(20000L) {
            if (phase == Phase.SUITE_ACTION_PAGE && stepToken == expectedToken) {
                suiteCurrentErrors.add("Таймаут загрузки карточки 20с")
                finishCurrentSuiteStep("FAILED", suiteLastKnownCart, suiteLastKnownCart, "Таймаут загрузки карточки")
                runSuiteStep4Pointer()
            }
        }
        webView.loadUrl(ProductCatalog.BENCHMARK_ITEM.url)
    }

    private fun runSuiteStep4Pointer() {
        beginSuiteStep(SuiteStep.JS_POINTER_DISPATCH)
        if (suiteTargetAlreadyInCart) {
            finishCurrentSuiteStep(
                status = "SKIPPED_ALREADY_IN_CART",
                cartBefore = suiteLastKnownCart,
                cartAfter = suiteLastKnownCart,
                probableCause = "Товар уже подтверждён в корзине — повторное добавление запрещено."
            )
            runSuiteStep5StoreCatalog()
            return
        }
        suiteCurrentActions.add("Открытие карточки и отправка PointerEvent/MouseEvent по кнопке добавления")
        phase = Phase.SUITE_ACTION_PAGE
        stepToken++
        val expectedToken = stepToken
        schedule(20000L) {
            if (phase == Phase.SUITE_ACTION_PAGE && stepToken == expectedToken) {
                suiteCurrentErrors.add("Таймаут загрузки карточки 20с")
                finishCurrentSuiteStep("FAILED", suiteLastKnownCart, suiteLastKnownCart, "Таймаут загрузки карточки")
                runSuiteStep5StoreCatalog()
            }
        }
        webView.loadUrl(ProductCatalog.BENCHMARK_ITEM.url)
    }

    private fun runSuiteStep5StoreCatalog() {
        beginSuiteStep(SuiteStep.STORE_CATALOG_CARD)
        if (suiteTargetAlreadyInCart) {
            finishCurrentSuiteStep(
                status = "SKIPPED_ALREADY_IN_CART",
                cartBefore = suiteLastKnownCart,
                cartAfter = suiteLastKnownCart,
                probableCause = "Товар уже подтверждён в корзине — повторное добавление запрещено."
            )
            finishBenchmarkSuite()
            return
        }
        suiteCurrentActions.add("Проверка карточки того же ID на странице магазина ${ProductCatalog.STORE_URL}")
        phase = Phase.SUITE_ACTION_PAGE
        stepToken++
        val expectedToken = stepToken
        schedule(20000L) {
            if (phase == Phase.SUITE_ACTION_PAGE && stepToken == expectedToken) {
                suiteCurrentErrors.add("Таймаут загрузки магазина 20с")
                finishCurrentSuiteStep("FAILED", suiteLastKnownCart, suiteLastKnownCart, "Таймаут загрузки магазина")
                finishBenchmarkSuite()
            }
        }
        webView.loadUrl(ProductCatalog.STORE_URL)
    }

    private fun handleSuiteActionPageLoaded(expectedToken: Int) {
        val step = suiteStep ?: return
        when (step) {
            SuiteStep.DOM_CARD_CLICK -> pollSuiteCardAction(expectedToken, usePointer = false, attempt = 0) {
                runSuiteStep4Pointer()
            }
            SuiteStep.JS_POINTER_DISPATCH -> pollSuiteCardAction(expectedToken, usePointer = true, attempt = 0) {
                runSuiteStep5StoreCatalog()
            }
            SuiteStep.STORE_CATALOG_CARD -> schedule(1400L) {
                if (phase != Phase.SUITE_ACTION_PAGE || stepToken != expectedToken) return@schedule
                evaluateOnAllowedPage(DomScriptBuilder.storeCatalogCardInspectScript(ProductCatalog.BENCHMARK_ITEM.id)) { json ->
                    drainSuiteNetworkEvents {
                        val st = json?.optString("state") ?: "ERROR"
                        suiteCurrentJs.add(json?.toString() ?: "null")
                        val el = json?.optString("matchedElement").orEmpty()
                        if (el.isNotBlank()) suiteCurrentDom.add(el)

                        if (st == "CLICKED_IN_STORE") {
                            schedule(1400L) {
                                val before = suiteLastKnownCart
                                startSuiteCartRead { after ->
                                    suiteLastKnownCart = after
                                    val added = after.items.any { matchesBenchmarkItem(it) }
                                    if (added) suiteTargetAlreadyInCart = true
                                    val cause = if (added) "Товар добавлен из карточки в каталоге магазина." else "Клик в каталоге выполнен, но товар не появился в корзине."
                                    finishCurrentSuiteStep(if (added) "SUCCESS" else "FAILED", before, after, cause)
                                    finishBenchmarkSuite()
                                }
                            }
                        } else {
                            finishCurrentSuiteStep("FAILED", suiteLastKnownCart, suiteLastKnownCart, "В каталоге магазина: $st")
                            finishBenchmarkSuite()
                        }
                    }
                }
            }
            SuiteStep.BASELINE_CART -> Unit
        }
    }

    private fun pollSuiteCardAction(
        expectedToken: Int,
        usePointer: Boolean,
        attempt: Int,
        onStepDone: () -> Unit
    ) {
        if (phase != Phase.SUITE_ACTION_PAGE || stepToken != expectedToken) return

        evaluateOnAllowedPage(
            DomScriptBuilder.productCardActionScript(ProductCatalog.BENCHMARK_ITEM.id, usePointerEvents = usePointer)
        ) { json ->
            if (phase != Phase.SUITE_ACTION_PAGE || stepToken != expectedToken) return@evaluateOnAllowedPage
            val st = json?.optString("state") ?: "ERROR"
            val url = json?.optString("url").orEmpty()
            UrlGuard.extractPlaceSlug(url)?.let { lastPlaceSlug = it }
            val addr = json?.optString("addressText").orEmpty()
            if (addr.isNotBlank()) lastAddressText = addr

            when (st) {
                "CAPTCHA" -> abortSuite("CAPTCHA на карточке товара.", showWeb = true)
                "AUTH_REQUIRED" -> abortSuite("Потеряна авторизация на карточке.", showWeb = true)
                "ADDRESS_REQUIRED" -> {
                    isAddressSet = false
                    abortSuite("Потерян адрес доставки на карточке («$addr»).", showWeb = true)
                }
                "RESTRICTED" -> abortSuite("Ограничение доступа на карточке.", showWeb = true)
                "ALREADY_IN_CART" -> {
                    suiteTargetAlreadyInCart = true
                    suiteCurrentJs.add(json.toString())
                    drainSuiteNetworkEvents {
                        finishCurrentSuiteStep("SKIPPED_ALREADY_IN_CART", suiteLastKnownCart, suiteLastKnownCart, "Карточка показывает, что товар уже в корзине.")
                        onStepDone()
                    }
                }
                "CLICKED" -> {
                    val matchedElem = json?.optString("matchedElement").orEmpty()
                    suiteCurrentJs.add(json.toString())
                    suiteCurrentDom.add(matchedElem)
                    schedule(1500L) {
                        drainSuiteNetworkEvents {
                            val before = suiteLastKnownCart
                            startSuiteCartRead { after ->
                                suiteLastKnownCart = after
                                val added = after.items.any { matchesBenchmarkItem(it) }
                                if (added) suiteTargetAlreadyInCart = true
                                val cause = when {
                                    added -> "Товар фактически подтверждён в корзине после действия."
                                    after.state == "UNREADABLE" -> "Клик выполнен, но корзину не удалось прочитать (${after.note})."
                                    else -> "Клик выполнен ($matchedElem), но товар в корзине не появился."
                                }
                                finishCurrentSuiteStep(if (added) "SUCCESS" else "FAILED", before, after, cause)
                                onStepDone()
                            }
                        }
                    }
                }
                "WAITING" -> {
                    if (attempt < 13) {
                        schedule(650L) { pollSuiteCardAction(expectedToken, usePointer, attempt + 1, onStepDone) }
                    } else {
                        suiteCurrentJs.add(json?.toString() ?: "null")
                        suiteCurrentErrors.add("Кнопка добавления не найдена после 14 попыток")
                        drainSuiteNetworkEvents {
                            finishCurrentSuiteStep("FAILED", suiteLastKnownCart, suiteLastKnownCart, "Кнопка добавления в карточке не найдена.")
                            onStepDone()
                        }
                    }
                }
                else -> {
                    suiteCurrentJs.add(json?.toString() ?: "null")
                    suiteCurrentErrors.add("Состояние карточки: $st")
                    drainSuiteNetworkEvents {
                        finishCurrentSuiteStep("FAILED", suiteLastKnownCart, suiteLastKnownCart, "Карточка вернула состояние $st.")
                        onStepDone()
                    }
                }
            }
        }
    }

    private fun startSuiteCartRead(onReady: (CartSnapshotReport) -> Unit) {
        cancelPendingWork()
        suiteAfterCartCallback = onReady
        phase = Phase.SUITE_CART_STORE
        stepToken++
        val expectedToken = stepToken
        schedule(18000L) {
            if (phase == Phase.SUITE_CART_STORE && stepToken == expectedToken) {
                startSuiteFallbackCartRoute()
            }
        }
        webView.loadUrl(ProductCatalog.STORE_URL)
    }

    private fun openSuiteStoreCartAndPoll(expectedToken: Int) {
        if (phase != Phase.SUITE_CART_STORE || stepToken != expectedToken) return
        evaluateOnAllowedPage(DomScriptBuilder.openStoreCartDrawerScript()) { json ->
            if (phase != Phase.SUITE_CART_STORE || stepToken != expectedToken) return@evaluateOnAllowedPage
            if (json?.optBoolean("opened") == true) {
                val method = json.optString("method")
                schedule(1200L) {
                    pollSuiteCartDom(expectedToken, "${ProductCatalog.STORE_URL} -> drawer($method)", true, 0)
                }
            } else {
                startSuiteFallbackCartRoute()
            }
        }
    }

    private fun startSuiteFallbackCartRoute() {
        cancelPendingWork()
        phase = Phase.SUITE_CART_ROUTE
        stepToken++
        val expectedToken = stepToken
        schedule(16000L) {
            if (phase == Phase.SUITE_CART_ROUTE && stepToken == expectedToken) {
                deliverSuiteCart(CartSnapshotReport("UNREADABLE", ProductCatalog.CART_URL, emptyList(), "таймаут /cart"))
            }
        }
        webView.loadUrl(ProductCatalog.CART_URL)
    }

    private fun pollSuiteCartDom(expectedToken: Int, routeLabel: String, allowFallbackRoute: Boolean, attempt: Int) {
        if (stepToken != expectedToken) return
        if (phase != Phase.SUITE_CART_STORE && phase != Phase.SUITE_CART_ROUTE) return

        evaluateOnAllowedPage(DomScriptBuilder.readCartScript()) { json ->
            if (stepToken != expectedToken) return@evaluateOnAllowedPage
            drainSuiteNetworkEvents {
                when (json?.optString("state")) {
                    "CAPTCHA" -> abortSuite("CAPTCHA при чтении корзины.", showWeb = true)
                    "ITEMS_READ" -> {
                        val list = parseCartItems(json.optJSONArray("items"))
                        deliverSuiteCart(CartSnapshotReport("ITEMS_READ", routeLabel, list, "позиций: ${list.size}"))
                    }
                    "EMPTY" -> deliverSuiteCart(CartSnapshotReport("EMPTY", routeLabel, emptyList(), json.optString("reason", "пусто")))
                    "UNREADABLE" -> {
                        val reason = json.optString("reason", "нечитаемо")
                        if (allowFallbackRoute) startSuiteFallbackCartRoute()
                        else deliverSuiteCart(CartSnapshotReport("UNREADABLE", routeLabel, emptyList(), reason))
                    }
                    "LOADING" -> {
                        if (attempt < 10) schedule(700L) { pollSuiteCartDom(expectedToken, routeLabel, allowFallbackRoute, attempt + 1) }
                        else if (allowFallbackRoute) startSuiteFallbackCartRoute()
                        else deliverSuiteCart(CartSnapshotReport("UNREADABLE", routeLabel, emptyList(), "элементы корзины не найдены"))
                    }
                    else -> deliverSuiteCart(CartSnapshotReport("UNREADABLE", routeLabel, emptyList(), "нет ответа DOM"))
                }
            }
        }
    }

    private fun deliverSuiteCart(snap: CartSnapshotReport) {
        val cb = suiteAfterCartCallback
        suiteAfterCartCallback = null
        cb?.invoke(snap)
    }

    private fun finishBenchmarkSuite() {
        // Добавляем заблокированные методы с явной причиной
        suiteMethods.add(
            MethodReport(
                id = "direct_http_cart_api",
                name = "Прямой HTTP API корзины без браузера",
                status = "BLOCKED",
                durationMs = 0L,
                cartBefore = null,
                actions = listOf("Не выполнялся"),
                urlsVisited = emptyList(),
                networkEvents = emptyList(),
                domElements = emptyList(),
                jsResults = emptyList(),
                errors = emptyList(),
                cartAfter = null,
                probableCause = "Публичный клиентский API отсутствует; прямые запросы защищены SmartCaptcha и противоречат политике безопасности/ToS."
            )
        )
        suiteMethods.add(
            MethodReport(
                id = "shared_cart_link_eda",
                name = "Генерация ссылки «Поделиться корзиной» (как в Лавке)",
                status = "BLOCKED",
                durationMs = 0L,
                cartBefore = null,
                actions = listOf("Не выполнялся"),
                urlsVisited = emptyList(),
                networkEvents = emptyList(),
                domElements = emptyList(),
                jsResults = emptyList(),
                errors = emptyList(),
                cartAfter = null,
                probableCause = "Для магазинов Яндекс Еды функция «Поделиться корзиной» отсутствует на стороне сервиса."
            )
        )

        finalizeSuiteReport()
    }

    private fun abortSuite(reason: String, showWeb: Boolean) {
        if (suiteStep != null) {
            suiteCurrentErrors.add(reason)
            finishCurrentSuiteStep("ABORTED", suiteLastKnownCart, suiteLastKnownCart, reason)
        }
        finalizeSuiteReport()
        if (showWeb) {
            updateStatusHeader("Требуется ручное действие")
            showWebViewForManualAction(reason)
        }
    }

    private fun finalizeSuiteReport() {
        cancelPendingWork()
        phase = Phase.IDLE
        suiteStep = null
        setUiBusy(false)
        CookieManager.getInstance().flush()

        val report = BenchmarkReport(
            generatedAtIso = Instant.now().toString(),
            appVersionName = BuildConfig.VERSION_NAME,
            appVersionCode = BuildConfig.VERSION_CODE,
            androidSdkInt = Build.VERSION.SDK_INT,
            androidRelease = Build.VERSION.RELEASE ?: "unknown",
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
            authState = if (isAuthorized) "AUTHORIZED" else "NOT_AUTHORIZED",
            addressState = if (isAddressSet) lastAddressText else "NOT_SET ($lastAddressText)",
            storeName = ProductCatalog.STORE_NAME,
            placeSlug = lastPlaceSlug,
            testedProductId = ProductCatalog.BENCHMARK_ITEM.id,
            testedProductTitle = ProductCatalog.BENCHMARK_ITEM.title,
            testedProductUrl = ProductCatalog.BENCHMARK_ITEM.url,
            methods = suiteMethods.toList()
        )

        val json = DiagnosticReportBuilder.toJsonString(report)
        val summary = DiagnosticReportBuilder.toCompactSummary(report)
        lastJsonReport = json

        appendLog(summary)
        if (hasWindowFocus()) {
            copyToClipboard(json, "Полный JSON-отчёт автоматически скопирован")
            appendLog("Полный обезличенный JSON-отчёт (${json.length} симв.) автоматически скопирован в буфер обмена.")
        } else {
            appendLog("Отчёт сформирован (${json.length} симв.). Нажмите «Копировать отчёт» или «Экспорт JSON».")
        }
    }

    private fun beginSuiteStep(step: SuiteStep) {
        suiteStep = step
        suiteStepStartMs = System.currentTimeMillis()
        suiteCurrentActions = mutableListOf()
        suiteCurrentUrls = mutableListOf()
        suiteCurrentNetEvents = mutableListOf()
        suiteCurrentDom = mutableListOf()
        suiteCurrentJs = mutableListOf()
        suiteCurrentErrors = mutableListOf()
    }

    private fun finishCurrentSuiteStep(
        status: String,
        cartBefore: CartSnapshotReport?,
        cartAfter: CartSnapshotReport?,
        probableCause: String
    ) {
        val step = suiteStep ?: return
        val name = when (step) {
            SuiteStep.BASELINE_CART -> "Базовое чтение корзины и маршрутов"
            SuiteStep.DOM_CARD_CLICK -> "Клик .click() по кнопке карточки товара"
            SuiteStep.JS_POINTER_DISPATCH -> "Штатный JS dispatch PointerEvent/MouseEvent"
            SuiteStep.STORE_CATALOG_CARD -> "Добавление из карточки в каталоге магазина"
        }
        val id = when (step) {
            SuiteStep.BASELINE_CART -> "store_cart_baseline_and_routes"
            SuiteStep.DOM_CARD_CLICK -> "dom_product_card_click"
            SuiteStep.JS_POINTER_DISPATCH -> "js_pointer_mouse_event_dispatch"
            SuiteStep.STORE_CATALOG_CARD -> "store_catalog_card_add"
        }
        suiteMethods.add(
            MethodReport(
                id = id,
                name = name,
                status = status,
                durationMs = (System.currentTimeMillis() - suiteStepStartMs).coerceAtLeast(0L),
                cartBefore = cartBefore,
                actions = suiteCurrentActions.toList(),
                urlsVisited = suiteCurrentUrls.distinct(),
                networkEvents = suiteCurrentNetEvents.toList(),
                domElements = suiteCurrentDom.distinct(),
                jsResults = suiteCurrentJs.toList(),
                errors = suiteCurrentErrors.toList(),
                cartAfter = cartAfter,
                probableCause = probableCause
            )
        )
        suiteStep = null
    }

    private fun drainSuiteNetworkEvents(onDone: () -> Unit) {
        evaluateOnAllowedPage(DomScriptBuilder.drainPassiveNetworkObserverScript()) { json ->
            val arr = json?.optJSONArray("events")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val keysArr = o.optJSONArray("responseTopKeys")
                    val keys = if (keysArr != null) (0 until keysArr.length()).map { keysArr.getString(it) } else emptyList()
                    suiteCurrentNetEvents.add(
                        NetworkEvent(
                            tsMs = o.optLong("tsMs", 0L),
                            method = o.optString("method", "GET"),
                            path = o.optString("path", ""),
                            status = if (o.isNull("status")) null else o.optInt("status"),
                            observable = o.optBoolean("observable", false),
                            responseTopKeys = keys,
                            error = if (o.isNull("error")) null else o.optString("error")
                        )
                    )
                }
            }
            onDone()
        }
    }

    private fun matchesBenchmarkItem(line: CartLineItem): Boolean {
        val target = ProductCatalog.BENCHMARK_ITEM
        if (!line.productId.isNullOrBlank() && line.productId.equals(target.id, ignoreCase = true)) {
            return true
        }
        val norm = line.name.lowercase().replace('ё', 'е')
        return target.matchKeywords.all { norm.contains(it.lowercase().replace('ё', 'е')) }
    }

    // ==================== ВСПОМОГАТЕЛЬНЫЕ МЕТОДЫ ====================

    private fun ensureReadyForRun(): Boolean {
        if (!isAuthorized) {
            appendLog("СТОП: нет подтверждённой авторизации.")
            showWebViewForManualAction("Войдите в Яндекс ID и нажмите «Проверить вход и скрыть»")
            return false
        }
        if (!isAddressSet) {
            appendLog("СТОП: адрес доставки не задан ($lastAddressText).")
            showWebViewForManualAction("Укажите адрес ${ProductCatalog.TARGET_ADDRESS} и нажмите «Проверить вход и скрыть»")
            return false
        }
        return true
    }

    private fun parseCartItems(arr: JSONArray?): List<CartLineItem> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { idx ->
            val obj = arr.optJSONObject(idx) ?: return@mapNotNull null
            CartLineItem(
                name = obj.optString("name"),
                productId = obj.optString("productId").takeIf { it.isNotBlank() && it != "null" },
                quantity = obj.optInt("quantity", 1)
            )
        }
    }

    private fun copyToClipboard(text: String, toastMessage: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("YandexEdaMcpReport", text))
        Toast.makeText(this, toastMessage, Toast.LENGTH_SHORT).show()
    }

    private fun showWebViewForManualAction(hint: String) {
        txtWebOverlayHint.text = hint
        mainPanel.visibility = View.GONE
    }

    private fun hideWebView() {
        mainPanel.visibility = View.VISIBLE
    }

    private fun updateStatusHeader(status: String) {
        txtAuthStatus.text = "v${BuildConfig.VERSION_NAME} | $status"
    }

    private fun setUiBusy(busy: Boolean) {
        btnTransfer.isEnabled = !busy
        btnRunSuite.isEnabled = !busy
        btnReauth.isEnabled = !busy
        btnTransfer.text = if (busy) "Выполняется..." else getString(R.string.btn_transfer)
    }

    private fun schedule(delayMs: Long, block: () -> Unit) {
        cancelPendingWork()
        val r = Runnable { block() }
        activeRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun cancelPendingWork() {
        activeRunnable?.let { mainHandler.removeCallbacks(it) }
        activeRunnable = null
    }

    private fun evaluateOnAllowedPage(script: String, onResult: (JSONObject?) -> Unit) {
        val currentUrl = webView.url.orEmpty()
        if (!UrlGuard.isAllowedAutomationUrl(currentUrl)) {
            onResult(null)
            return
        }
        webView.evaluateJavascript(script) { raw ->
            if (raw.isNullOrBlank() || raw == "null") {
                onResult(null)
                return@evaluateJavascript
            }
            try {
                val unescaped = JSONObject("{\"v\":$raw}").getString("v")
                onResult(JSONObject(unescaped))
            } catch (_: Exception) {
                onResult(null)
            }
        }
    }

    private fun appendLog(line: String) {
        logs.add(line)
        txtLog.text = logs.joinToString("\n")
        logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    override fun onPause() {
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onStop() {
        CookieManager.getInstance().flush()
        super.onStop()
    }

    override fun onDestroy() {
        cancelPendingWork()
        CookieManager.getInstance().flush()
        webView.destroy()
        super.onDestroy()
    }
}
