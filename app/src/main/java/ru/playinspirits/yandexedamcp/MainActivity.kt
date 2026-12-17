package ru.playinspirits.yandexedamcp

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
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
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private enum class Phase {
        IDLE,
        STARTUP_AUTH_CHECK,
        TRANSFER_ITEM,
        VERIFY_CART_STORE,
        VERIFY_CART_ROUTE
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
    private lateinit var btnDiagnostics: Button
    private lateinit var btnReauth: Button
    private lateinit var btnCopyLog: Button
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

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        mainPanel = findViewById(R.id.mainPanel)
        txtAuthStatus = findViewById(R.id.txtAuthStatus)
        txtWebOverlayHint = findViewById(R.id.txtWebOverlayHint)
        btnTransfer = findViewById(R.id.btnTransfer)
        btnDiagnostics = findViewById(R.id.btnDiagnostics)
        btnReauth = findViewById(R.id.btnReauth)
        btnCopyLog = findViewById(R.id.btnCopyLog)
        btnAuthDone = findViewById(R.id.btnAuthDone)
        txtLog = findViewById(R.id.txtLog)
        logScroll = findViewById(R.id.logScroll)
        webView = findViewById(R.id.webView)

        ProductCatalog.items.forEach { itemStatuses[it.id] = ItemStatus.PENDING }

        setupWebView()
        setupButtons()

        appendLog("Yandex Еда MCP v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLog("Целевой адрес: ${ProductCatalog.TARGET_ADDRESS}")
        appendLog("Магазин: ${ProductCatalog.STORE_NAME} (${ProductCatalog.STORE_SLUG}), товаров: ${ProductCatalog.items.size}")

        startStartupSessionCheck()
    }

    private fun setupButtons() {
        btnTransfer.setOnClickListener { startTransferFlow() }
        btnDiagnostics.setOnClickListener {
            appendLog(IntentDiagnostics.buildReport(this))
        }
        btnReauth.setOnClickListener {
            cancelPendingWork()
            phase = Phase.IDLE
            setTransferUiBusy(false)
            showWebViewForManualAction("Выполните вход в Яндекс ID и выберите адрес доставки")
            webView.loadUrl(ProductCatalog.STORE_URL)
        }
        btnCopyLog.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("YandexEdaMcpLog", logs.joinToString("\n")))
            Toast.makeText(this, "Журнал скопирован", Toast.LENGTH_SHORT).show()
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
                    if ((code == 403 || code == 429) && isTransferActivePhase()) {
                        abortTransfer("Ограничение доступа HTTP $code на ${request.url}.", showWeb = true)
                    }
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true && isTransferActivePhase()) {
                    abortTransfer("Сетевая ошибка WebView: ${error?.description ?: "unknown"}.", showWeb = false)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                val currentUrl = url ?: return
                val token = stepToken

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
                        if (UrlGuard.isAuthUrl(currentUrl)) {
                            abortTransfer("Требуется авторизация при открытии корзины магазина.", showWeb = true)
                            return
                        }
                        if (UrlGuard.isCaptchaUrl(currentUrl)) {
                            abortTransfer("CAPTCHA при открытии корзины магазина.", showWeb = true)
                            return
                        }
                        if (UrlGuard.isAllowedAutomationUrl(currentUrl)) {
                            schedule(1000L) { openStoreCartAndPoll(token) }
                        }
                    }

                    Phase.VERIFY_CART_ROUTE -> {
                        if (UrlGuard.isAuthUrl(currentUrl)) {
                            abortTransfer("Требуется авторизация при проверке /cart.", showWeb = true)
                            return
                        }
                        if (UrlGuard.isCaptchaUrl(currentUrl)) {
                            abortTransfer("CAPTCHA при проверке /cart.", showWeb = true)
                            return
                        }
                        if (UrlGuard.isAllowedAutomationUrl(currentUrl)) {
                            pollCartDom(token, routeLabel = ProductCatalog.CART_URL, allowFallbackRoute = false, attempt = 0)
                        }
                    }

                    Phase.IDLE -> Unit
                }
            }
        }
    }

    private fun isTransferActivePhase(): Boolean =
        phase == Phase.TRANSFER_ITEM || phase == Phase.VERIFY_CART_STORE || phase == Phase.VERIFY_CART_ROUTE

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
                "NOT_LOGGED_IN" -> {
                    handleAuthRequired("Кнопка «Войти» видна на eda.yandex.ru — войдите в Яндекс ID вручную.")
                }
                "CAPTCHA" -> {
                    handleCaptchaRequired("Требуется ручное прохождение SmartCaptcha.")
                }
                "RESTRICTED" -> {
                    isAuthorized = false
                    phase = Phase.IDLE
                    updateStatusHeader("Ограничение доступа")
                    showWebViewForManualAction("Ограничение доступа на eda.yandex.ru")
                    appendLog("Причина ошибки: ограничение доступа на странице.")
                }
                "LOADING" -> {
                    if (attempt < 12) {
                        schedule(700L) { pollSessionCheck(expectedToken, attempt + 1) }
                    } else {
                        handleAuthRequired("Страница долго загружается — проверьте вход вручную.")
                    }
                }
                else -> {
                    if (attempt < 5) {
                        schedule(700L) { pollSessionCheck(expectedToken, attempt + 1) }
                    } else {
                        handleAuthRequired("Не удалось подтвердить сессию — проверьте вход вручную.")
                    }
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

    // ==================== 2. ПЕРЕНОС ПО КАРТОЧКАМ ====================

    private fun startTransferFlow() {
        if (phase != Phase.IDLE) return

        if (!isAuthorized) {
            appendLog("СТОП: нет подтверждённой авторизации.")
            showWebViewForManualAction("Войдите в Яндекс ID и нажмите «Проверить вход и скрыть»")
            return
        }
        if (!isAddressSet) {
            appendLog("СТОП: адрес доставки не задан ($lastAddressText).")
            showWebViewForManualAction("Укажите адрес ${ProductCatalog.TARGET_ADDRESS} и нажмите «Проверить вход и скрыть»")
            return
        }

        if (confirmedInCartIds.size == ProductCatalog.items.size) {
            appendLog("Все ${ProductCatalog.items.size} товаров уже подтверждены в этой сессии — повторное добавление заблокировано.")
            setTransferUiBusy(true)
            startActualCartVerification()
            return
        }

        setTransferUiBusy(true)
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

        evaluateOnAllowedPage(DomScriptBuilder.productCardActionScript(item.id)) { json ->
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
                    appendLog("[${item.id}] ${item.title}: товар не найден по ID (замена поиском отключена). Магазин: $lastPlaceSlug")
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
                    val elem = json.optString("matchedElement")
                    val cardTitle = json.optString("cardTitle")
                    appendLog("[${item.id}] Карточка: «$cardTitle» | Элемент: $elem | Адрес: $lastAddressText | Клик выполнен")
                    schedule(900L) { processNextItem() }
                }
                "WAITING" -> {
                    if (attempt < 13) {
                        schedule(650L) { pollProductPage(item, expectedToken, attempt + 1) }
                    } else {
                        itemStatuses[item.id] = ItemStatus.BUTTON_NOT_FOUND
                        val btns = json.optJSONArray("btns")?.toString() ?: "[]"
                        appendLog("[${item.id}] Причина ошибки: кнопка добавления в карточке не найдена. btns=$btns")
                        processNextItem()
                    }
                }
                else -> {
                    if (attempt < 5) {
                        schedule(650L) { pollProductPage(item, expectedToken, attempt + 1) }
                    } else {
                        itemStatuses[item.id] = ItemStatus.STOPPED
                        appendLog("[${item.id}] Причина ошибки: ${json?.optString("detail") ?: "ошибка DOM"}")
                        processNextItem()
                    }
                }
            }
        }
    }

    // ==================== 3. ФАКТИЧЕСКАЯ ПРОВЕРКА КОРЗИНЫ ====================

    private fun startActualCartVerification() {
        cancelPendingWork()
        phase = Phase.VERIFY_CART_STORE
        stepToken++
        val expectedToken = stepToken
        appendLog("=== ПРОВЕРКА ФАКТИЧЕСКОЙ КОРЗИНЫ ===")
        appendLog("Шаг 1: открытие магазина ${ProductCatalog.STORE_URL} для проверки панели корзины...")
        schedule(18000L) {
            if (phase == Phase.VERIFY_CART_STORE && stepToken == expectedToken) {
                appendLog("Таймаут загрузки магазина для корзины, пробуем маршрут ${ProductCatalog.CART_URL}...")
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
                appendLog("Панель корзины открыта в магазине ($method), читаем позиции...")
                schedule(1200L) {
                    pollCartDom(
                        expectedToken = expectedToken,
                        routeLabel = "${ProductCatalog.STORE_URL} -> drawer($method)",
                        allowFallbackRoute = true,
                        attempt = 0
                    )
                }
            } else {
                appendLog("Кнопка корзины в магазине не найдена, проверяем маршрут ${ProductCatalog.CART_URL}...")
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
                finalizeWithCartState(CartReadState.Unreadable(ProductCatalog.CART_URL, "таймаут маршрута /cart"))
            }
        }
        webView.loadUrl(ProductCatalog.CART_URL)
    }

    private fun pollCartDom(
        expectedToken: Int,
        routeLabel: String,
        allowFallbackRoute: Boolean,
        attempt: Int
    ) {
        if (stepToken != expectedToken) return
        if (phase != Phase.VERIFY_CART_STORE && phase != Phase.VERIFY_CART_ROUTE) return

        evaluateOnAllowedPage(DomScriptBuilder.readCartScript()) { json ->
            if (stepToken != expectedToken) return@evaluateOnAllowedPage
            when (json?.optString("state")) {
                "CAPTCHA" -> abortTransfer("CAPTCHA при чтении корзины ($routeLabel).", showWeb = true)
                "ITEMS_READ" -> {
                    val arr = json.optJSONArray("items") ?: JSONArray()
                    val parsed = (0 until arr.length()).mapNotNull { idx ->
                        val obj = arr.optJSONObject(idx) ?: return@mapNotNull null
                        CartLineItem(
                            name = obj.optString("name"),
                            productId = obj.optString("productId").takeIf { it.isNotBlank() && it != "null" },
                            quantity = obj.optInt("quantity", 1)
                        )
                    }
                    finalizeWithCartState(CartReadState.ItemsRead(parsed, routeLabel))
                }
                "EMPTY" -> {
                    finalizeWithCartState(CartReadState.Empty(routeLabel, json.optString("reason", "пусто")))
                }
                "UNREADABLE" -> {
                    val reason = json.optString("reason", "нечитаемо")
                    if (allowFallbackRoute) {
                        appendLog("Корзина в магазине не прочитана ($reason), проверяем ${ProductCatalog.CART_URL}...")
                        startFallbackCartRouteVerification()
                    } else {
                        finalizeWithCartState(CartReadState.Unreadable(routeLabel, reason))
                    }
                }
                "LOADING" -> {
                    if (attempt < 10) {
                        schedule(700L) { pollCartDom(expectedToken, routeLabel, allowFallbackRoute, attempt + 1) }
                    } else {
                        val snippet = json.optString("snippet")
                        if (allowFallbackRoute) {
                            appendLog("Содержимое корзины в магазине не появилось ($snippet), проверяем ${ProductCatalog.CART_URL}...")
                            startFallbackCartRouteVerification()
                        } else {
                            finalizeWithCartState(CartReadState.Unreadable(routeLabel, "элементы корзины не найдены: $snippet"))
                        }
                    }
                }
                else -> {
                    finalizeWithCartState(CartReadState.Unreadable(routeLabel, "нет ответа DOM"))
                }
            }
        }
    }

    private fun finalizeWithCartState(cartState: CartReadState) {
        cancelPendingWork()
        phase = Phase.IDLE
        setTransferUiBusy(false)
        CookieManager.getInstance().flush()

        val summary = TransferValidator.evaluateCart(ProductCatalog.items, cartState)
        confirmedInCartIds.clear()
        confirmedInCartIds.addAll(summary.matchedProducts.keys)

        summary.matchedProducts.keys.forEach { id ->
            itemStatuses[id] = ItemStatus.CONFIRMED_IN_CART
        }

        appendLog("=== ИТОГ ПРОВЕРКИ КОРЗИНЫ ===")
        when (cartState) {
            is CartReadState.ItemsRead -> {
                appendLog("Маршрут: ${cartState.route} | Позиций в корзине: ${cartState.items.size}")
                cartState.items.forEachIndexed { i, line ->
                    appendLog("  [${i + 1}] ${line.name} | id=${line.productId ?: "нет"} | qty=${line.quantity}")
                }
            }
            is CartReadState.Empty -> {
                appendLog("Маршрут: ${cartState.route} | Состояние: КОРЗИНА ПУСТА (${cartState.reason})")
            }
            is CartReadState.Unreadable -> {
                appendLog("Маршрут: ${cartState.route} | Состояние: НЕВОЗМОЖНО ПРОЧИТАТЬ КОРЗИНУ (${cartState.reason})")
            }
        }

        ProductCatalog.items.forEach { item ->
            val matchedLine = summary.matchedProducts[item.id]
            val lineDesc = if (matchedLine != null) "qty=${matchedLine.quantity}" else itemStatuses[item.id]?.label
            appendLog("• [${item.id}] ${item.title} -> $lineDesc")
        }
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
        setTransferUiBusy(false)
        appendLog("ОСТАНОВЛЕНО: $reason")
        appendLog("Официальное приложение НЕ открывается.")
        if (showWeb) {
            updateStatusHeader("Требуется ручное действие")
            showWebViewForManualAction(reason)
        }
    }

    // ==================== ВСПОМОГАТЕЛЬНЫЕ МЕТОДЫ ====================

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

    private fun setTransferUiBusy(busy: Boolean) {
        btnTransfer.isEnabled = !busy
        btnReauth.isEnabled = !busy
        btnTransfer.text = if (busy) "Перенос выполняется..." else getString(R.string.btn_transfer)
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
