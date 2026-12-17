package ru.playinspirits.yandexedamcp

import android.annotation.SuppressLint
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
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private enum class Phase {
        IDLE,
        STARTUP_AUTH_CHECK,
        TRANSFER_ITEM,
        VERIFY_CART
    }

    private enum class AttemptMode { DIRECT, SEARCH }

    private enum class ItemStatus(val label: String) {
        PENDING("ожидание"),
        ADDED_VERIFIED("добавлен (подтверждено)"),
        CLICKED_UNVERIFIED("нажат (ждёт проверки корзины)"),
        ALREADY_IN_CART("уже в корзине (пропущен)"),
        OUT_OF_STOCK("нет в наличии"),
        NOT_FOUND("не найден в филиале"),
        BUTTON_NOT_FOUND("кнопка добавления не найдена"),
        STOPPED("остановлено")
    }

    private lateinit var mainPanel: LinearLayout
    private lateinit var txtAuthStatus: TextView
    private lateinit var txtWebOverlayHint: TextView
    private lateinit var btnTransfer: Button
    private lateinit var btnDiagnostics: Button
    private lateinit var btnReauth: Button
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
    private var currentIndex = -1
    private var currentMode = AttemptMode.DIRECT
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
        btnAuthDone = findViewById(R.id.btnAuthDone)
        txtLog = findViewById(R.id.txtLog)
        logScroll = findViewById(R.id.logScroll)
        webView = findViewById(R.id.webView)

        ProductCatalog.items.forEach { itemStatuses[it.id] = ItemStatus.PENDING }

        setupWebView()
        setupButtons()

        appendLog("Yandex Еда MCP v0.2.0-exp")
        appendLog("Адрес эксперимента: ${ProductCatalog.TARGET_ADDRESS}")
        appendLog("Магазин: ${ProductCatalog.STORE_NAME} (${ProductCatalog.items.size} товаров)")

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
            showWebViewForManualAction("Выполните вход в Яндекс ID и проверьте адрес доставки")
            webView.loadUrl(ProductCatalog.STORE_URL)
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
                    if ((code == 403 || code == 429) && (phase == Phase.TRANSFER_ITEM || phase == Phase.VERIFY_CART)) {
                        abortTransfer("Ограничение доступа HTTP $code на ${request.url}.", showWeb = true)
                    }
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true && (phase == Phase.TRANSFER_ITEM || phase == Phase.VERIFY_CART)) {
                    abortTransfer("Сетевая ошибка WebView: ${error?.description ?: "unknown"}.", showWeb = false)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                val currentUrl = url ?: return
                val token = stepToken

                when (phase) {
                    Phase.STARTUP_AUTH_CHECK -> {
                        if (isAuthUrl(currentUrl)) {
                            handleAuthRequired("Перенаправлено на страницу входа Яндекс ID.")
                            return
                        }
                        if (isCaptchaUrl(currentUrl)) {
                            handleCaptchaRequired("Обнаружена CAPTCHA при проверке сессии.")
                            return
                        }
                        if (isAllowedAutomationUrl(currentUrl)) {
                            pollSessionCheck(token, attempt = 0)
                        }
                    }

                    Phase.TRANSFER_ITEM -> {
                        if (isAuthUrl(currentUrl)) {
                            abortTransfer("Сессия истекла — требуется повторный вход в Яндекс ID.", showWeb = true)
                            return
                        }
                        if (isCaptchaUrl(currentUrl)) {
                            abortTransfer("Обнаружена CAPTCHA (/showcaptcha). Пройдите вручную.", showWeb = true)
                            return
                        }
                        if (!isAllowedAutomationUrl(currentUrl)) {
                            abortTransfer("Страница вне eda.yandex.ru: ${Uri.parse(currentUrl).host}", showWeb = true)
                            return
                        }
                        val idx = currentIndex
                        if (idx in ProductCatalog.items.indices) {
                            pollProductPage(ProductCatalog.items[idx], currentMode, token, attempt = 0)
                        }
                    }

                    Phase.VERIFY_CART -> {
                        if (isAuthUrl(currentUrl)) {
                            abortTransfer("Требуется авторизация при проверке корзины.", showWeb = true)
                            return
                        }
                        if (isCaptchaUrl(currentUrl)) {
                            abortTransfer("CAPTCHA при проверке корзины.", showWeb = true)
                            return
                        }
                        if (isAllowedAutomationUrl(currentUrl)) {
                            pollActualCart(token, attempt = 0)
                        }
                    }

                    Phase.IDLE -> Unit
                }
            }
        }
    }

    // ==================== 1. ПРОВЕРКА И СОХРАНЕНИЕ СЕССИИ ====================

    private fun startStartupSessionCheck() {
        cancelPendingWork()
        phase = Phase.STARTUP_AUTH_CHECK
        stepToken++
        setAuthStatus("Проверка сохранённой сессии...")
        hideWebView()
        appendLog("Проверка сохранённой сессии WebView...")
        webView.loadUrl(ProductCatalog.STORE_URL)
    }

    private fun verifyManualAuthAndHide() {
        val currentUrl = webView.url.orEmpty()
        if (isAuthUrl(currentUrl)) {
            appendLog("Вход ещё не завершён (открыт ${Uri.parse(currentUrl).host}).")
            return
        }
        if (isCaptchaUrl(currentUrl)) {
            appendLog("Сначала завершите CAPTCHA вручную.")
            return
        }
        cancelPendingWork()
        phase = Phase.STARTUP_AUTH_CHECK
        stepToken++
        if (!isAllowedAutomationUrl(currentUrl)) {
            webView.loadUrl(ProductCatalog.STORE_URL)
        } else {
            pollSessionCheck(stepToken, attempt = 0)
        }
    }

    private fun pollSessionCheck(expectedToken: Int, attempt: Int) {
        if (phase != Phase.STARTUP_AUTH_CHECK || stepToken != expectedToken) return

        val js = """
            (function() {
              try {
                var href = String(location.href || '');
                var text = (document.body && document.body.innerText) ? document.body.innerText : '';
                if (href.indexOf('showcaptcha') !== -1 ||
                    document.querySelector('.CheckboxCaptcha, [class*="SmartCaptcha"], iframe[src*="captcha"]') ||
                    /подтвердите,\s*что\s*запросы\s*отправляли\s*вы|я\s*не\s*робот/i.test(text)) {
                  return JSON.stringify({ state: 'CAPTCHA' });
                }
                if (/доступ\s*ограничен|слишком\s*много\s*запросов/i.test(text)) {
                  return JSON.stringify({ state: 'RESTRICTED' });
                }
                if (text.trim().length < 40) {
                  return JSON.stringify({ state: 'LOADING' });
                }
                var els = Array.from(document.querySelectorAll('button, a'));
                var hasLoginBtn = els.some(function(el) {
                  var r = el.getBoundingClientRect();
                  if (r.width <= 0 || r.height <= 0 || r.top > 200) return false;
                  var t = (el.innerText || '').trim().toLowerCase();
                  return t === 'войти' || t === 'log in' || t === 'sign in';
                });
                if (hasLoginBtn) {
                  return JSON.stringify({ state: 'NOT_LOGGED_IN' });
                }
                return JSON.stringify({ state: 'AUTHORIZED' });
              } catch (e) {
                return JSON.stringify({ state: 'ERROR', detail: String(e) });
              }
            })();
        """.trimIndent()

        evaluateOnAllowedPage(js) { json ->
            if (phase != Phase.STARTUP_AUTH_CHECK || stepToken != expectedToken) return@evaluateOnAllowedPage
            when (json?.optString("state")) {
                "AUTHORIZED" -> {
                    isAuthorized = true
                    phase = Phase.IDLE
                    CookieManager.getInstance().flush()
                    setAuthStatus("Авторизован (сессия сохранена, WebView скрыт)")
                    hideWebView()
                    appendLog("Сессия Яндекс ID активна. WebView скрыт.")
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
                    setAuthStatus("Ограничение доступа")
                    showWebViewForManualAction("Ограничение доступа на eda.yandex.ru")
                    appendLog("Ограничение доступа на странице.")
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
        phase = Phase.IDLE
        setAuthStatus("Требуется авторизация Яндекс ID")
        showWebViewForManualAction("Войдите в Яндекс ID и выберите адрес (Архивная ул., 4)")
        appendLog("Авторизация: $reason")
    }

    private fun handleCaptchaRequired(reason: String) {
        phase = Phase.IDLE
        setAuthStatus("Требуется ручное действие (CAPTCHA)")
        showWebViewForManualAction("Пройдите CAPTCHA вручную, затем нажмите «Проверить вход и скрыть»")
        appendLog("CAPTCHA: $reason")
    }

    // ==================== 2. ДЕТЕРМИНИРОВАННЫЙ ПЕРЕНОС 6 ТОВАРОВ ====================

    private fun startTransferFlow() {
        if (phase != Phase.IDLE) return

        if (!isAuthorized) {
            appendLog("СТОП: нет подтверждённой авторизации. Выполните вход в Яндекс ID.")
            showWebViewForManualAction("Войдите в Яндекс ID и нажмите «Проверить вход и скрыть»")
            return
        }

        if (confirmedInCartIds.size == ProductCatalog.items.size) {
            appendLog("Все 6 товаров уже подтверждены в этой сессии — повторное добавление заблокировано.")
            appendLog("Проверяем фактическое содержимое корзины перед открытием приложения...")
            setTransferUiBusy(true)
            startActualCartVerification()
            return
        }

        setTransferUiBusy(true)
        hideWebView()
        appendLog("=== СТАРТ ПЕРЕНОСА (${ProductCatalog.items.size} товаров, скрытый WebView) ===")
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
            appendLog("${skipped.title}: пропущен (уже в корзине)")
            currentIndex++
        }

        if (currentIndex >= ProductCatalog.items.size) {
            startActualCartVerification()
            return
        }

        val item = ProductCatalog.items[currentIndex]
        loadItemAttempt(item, AttemptMode.DIRECT)
    }

    private fun loadItemAttempt(item: ProductItem, mode: AttemptMode) {
        cancelPendingWork()
        phase = Phase.TRANSFER_ITEM
        currentMode = mode
        stepToken++
        val expectedToken = stepToken

        val targetUrl = if (mode == AttemptMode.DIRECT) item.url else item.searchUrl()
        val modeLabel = if (mode == AttemptMode.DIRECT) "прямая карточка" else "поиск в Пятёрочке («${item.searchQuery}»)"
        appendLog("${item.title} [$modeLabel]: загрузка...")

        schedule(20000L) {
            if (phase == Phase.TRANSFER_ITEM && stepToken == expectedToken) {
                appendLog("${item.title} [$modeLabel]: таймаут 20с")
                fallbackOrContinue(item, mode, ItemStatus.STOPPED)
            }
        }
        webView.loadUrl(targetUrl)
    }

    private fun fallbackOrContinue(item: ProductItem, mode: AttemptMode, statusOnFail: ItemStatus) {
        if (mode == AttemptMode.DIRECT) {
            appendLog("${item.title}: переходим к запасному поиску в том же магазине...")
            loadItemAttempt(item, AttemptMode.SEARCH)
        } else {
            itemStatuses[item.id] = statusOnFail
            processNextItem()
        }
    }

    private fun pollProductPage(item: ProductItem, mode: AttemptMode, expectedToken: Int, attempt: Int) {
        if (phase != Phase.TRANSFER_ITEM || stepToken != expectedToken) return

        val isSearch = mode == AttemptMode.SEARCH
        val js = """
            (function() {
              try {
                var href = String(location.href || '');
                var title = String(document.title || '');
                var bodyText = (document.body && document.body.innerText) ? document.body.innerText : '';
                if (href.indexOf('showcaptcha') !== -1 ||
                    document.querySelector('.CheckboxCaptcha, [class*="SmartCaptcha"], iframe[src*="captcha"]') ||
                    /подтвердите,\s*что\s*запросы\s*отправляли\s*вы|я\s*не\s*робот/i.test(bodyText)) {
                  return JSON.stringify({ state: 'CAPTCHA' });
                }
                if (/доступ\s*ограничен|слишком\s*много\s*запросов/i.test(bodyText)) {
                  return JSON.stringify({ state: 'RESTRICTED' });
                }

                function isVisible(el) {
                  if (!el) return false;
                  var r = el.getBoundingClientRect();
                  var s = window.getComputedStyle(el);
                  return r.width > 0 && r.height > 0 && s.visibility !== 'hidden' && s.display !== 'none';
                }

                // Проверка на сброс авторизации
                var headerEls = Array.from(document.querySelectorAll('button, a'));
                var hasLoginBtn = headerEls.some(function(el) {
                  var r = el.getBoundingClientRect();
                  if (r.width <= 0 || r.height <= 0 || r.top > 180) return false;
                  var t = (el.innerText || '').trim().toLowerCase();
                  return t === 'войти' || t === 'log in';
                });
                if (hasLoginBtn) {
                  return JSON.stringify({ state: 'AUTH_REQUIRED' });
                }

                var isSearchMode = ${if (isSearch) "true" else "false"};

                if (!isSearchMode) {
                  if (/страница\s*не\s*найдена|товар\s*не\s*найден|такого\s*товара\s*нет/i.test(bodyText)) {
                    return JSON.stringify({ state: 'NOT_FOUND', url: href });
                  }
                  if (/нет\s*в\s*наличии|товар\s*закончился|разобрали/i.test(bodyText)) {
                    return JSON.stringify({ state: 'OUT_OF_STOCK', url: href });
                  }
                } else {
                  if (/ничего\s*не\s*найдено|по\s*вашему\s*запросу\s*ничего/i.test(bodyText)) {
                    return JSON.stringify({ state: 'NOT_FOUND', url: href });
                  }
                }

                // Для прямой карточки: проверяем, не в корзине ли уже товар
                if (!isSearchMode) {
                  var decSelectors = [
                    '[data-testid="amount-select-decrement"]',
                    '[data-testid*="decrement"]',
                    '[data-testid*="minus"]',
                    '[data-testid*="remove-from-cart"]',
                    'button[aria-label*="Уменьшить" i]',
                    'button[aria-label*="Убрать" i]'
                  ];
                  for (var d = 0; d < decSelectors.length; d++) {
                    var decEl = document.querySelector(decSelectors[d]);
                    if (isVisible(decEl)) {
                      return JSON.stringify({ state: 'ALREADY_IN_CART', url: href });
                    }
                  }
                }

                var forbidden = /оформить|оплат|заказать|перейти\s*к\s*оплате|подтвердить\s*заказ|войти/i;

                // Приоритетный поиск кнопки добавления товара
                var primarySelectors = isSearchMode
                  ? [
                      '[data-testid="add-to-cart"]',
                      '[data-testid="product-card-root"] button[aria-label*="Добавить" i]',
                      '[data-testid="product-card-root"] button'
                    ]
                  : [
                      '[data-testid="product-full-card-add-to-cart"]',
                      '[data-testid="add-to-cart"]',
                      'button[aria-label*="Добавить" i]',
                      'button[aria-label*="В корзину" i]'
                    ];

                var targetBtn = null;
                var matchedBy = '';

                for (var s = 0; s < primarySelectors.length; s++) {
                  var candidates = Array.from(document.querySelectorAll(primarySelectors[s]));
                  for (var c = 0; c < candidates.length; c++) {
                    var cand = candidates[c];
                    if (!isVisible(cand) || cand.disabled) continue;
                    var ct = (cand.innerText || cand.getAttribute('aria-label') || '').trim();
                    if (forbidden.test(ct)) continue;
                    // В режиме поиска пропускаем кнопки минус/удалить, если товар уже в корзине
                    if (isSearchMode && /уменьш|убрать|удалить|−|-/i.test(ct)) {
                      return JSON.stringify({ state: 'ALREADY_IN_CART', url: href });
                    }
                    targetBtn = cand;
                    matchedBy = primarySelectors[s];
                    break;
                  }
                  if (targetBtn) break;
                }

                if (!targetBtn) {
                  var allBtns = Array.from(document.querySelectorAll('button'));
                  for (var b = 0; b < allBtns.length; b++) {
                    var btn = allBtns[b];
                    if (!isVisible(btn) || btn.disabled) continue;
                    var bt = ((btn.innerText || '') + ' ' + (btn.getAttribute('aria-label') || '')).trim();
                    if (forbidden.test(bt)) continue;
                    if (/(добавить|в\s*корзину)/i.test(bt)) {
                      targetBtn = btn;
                      matchedBy = 'text:' + bt.slice(0, 32);
                      break;
                    }
                  }
                }

                if (targetBtn) {
                  targetBtn.scrollIntoView({ block: 'center' });
                  targetBtn.click();
                  return JSON.stringify({ state: 'CLICKED', matchedBy: matchedBy, url: href });
                }

                // Собираем диагностику кнопок для лога (если SPA ещё грузится — вернём LOADING)
                var visibleBtns = Array.from(document.querySelectorAll('button'))
                  .filter(isVisible)
                  .slice(0, 8)
                  .map(function(x) {
                    return (x.getAttribute('data-testid') || '') + ':' + (x.innerText || x.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim().slice(0, 24);
                  });

                return JSON.stringify({
                  state: 'WAITING',
                  url: href,
                  title: title.slice(0, 50),
                  btns: visibleBtns
                });
              } catch (e) {
                return JSON.stringify({ state: 'ERROR', detail: String(e) });
              }
            })();
        """.trimIndent()

        evaluateOnAllowedPage(js) { json ->
            if (phase != Phase.TRANSFER_ITEM || stepToken != expectedToken) return@evaluateOnAllowedPage
            when (json?.optString("state")) {
                "CAPTCHA" -> abortTransfer("CAPTCHA на «${item.title}». Пройдите вручную.", showWeb = true)
                "AUTH_REQUIRED" -> abortTransfer("Потеряна авторизация на «${item.title}».", showWeb = true)
                "RESTRICTED" -> abortTransfer("Ограничение доступа на «${item.title}».", showWeb = true)
                "NOT_FOUND" -> {
                    appendLog("${item.title}: товар не найден (${json.optString("url")})")
                    fallbackOrContinue(item, mode, ItemStatus.NOT_FOUND)
                }
                "OUT_OF_STOCK" -> {
                    appendLog("${item.title}: нет в наличии")
                    fallbackOrContinue(item, mode, ItemStatus.OUT_OF_STOCK)
                }
                "ALREADY_IN_CART" -> {
                    itemStatuses[item.id] = ItemStatus.ALREADY_IN_CART
                    confirmedInCartIds.add(item.id)
                    appendLog("${item.title}: уже в корзине (повторно не добавлялся)")
                    processNextItem()
                }
                "CLICKED" -> {
                    val matchedBy = json.optString("matchedBy")
                    appendLog("${item.title}: клик ($matchedBy), проверка отклика...")
                    schedule(1400L) {
                        verifyClickEffect(item, expectedToken, attempt = 0)
                    }
                }
                "WAITING" -> {
                    if (attempt < 13) {
                        schedule(650L) { pollProductPage(item, mode, expectedToken, attempt + 1) }
                    } else {
                        val btns = json.optJSONArray("btns")?.toString() ?: "[]"
                        appendLog("${item.title}: кнопка не найдена. URL=${json.optString("url")} | btns=$btns")
                        fallbackOrContinue(item, mode, ItemStatus.BUTTON_NOT_FOUND)
                    }
                }
                else -> {
                    if (attempt < 5) {
                        schedule(650L) { pollProductPage(item, mode, expectedToken, attempt + 1) }
                    } else {
                        appendLog("${item.title}: ошибка DOM (${json?.optString("detail") ?: "нет ответа"})")
                        fallbackOrContinue(item, mode, ItemStatus.STOPPED)
                    }
                }
            }
        }
    }

    private fun verifyClickEffect(item: ProductItem, expectedToken: Int, attempt: Int) {
        if (phase != Phase.TRANSFER_ITEM || stepToken != expectedToken) return

        val verifyJs = """
            (function() {
              try {
                function isVisible(el) {
                  if (!el) return false;
                  var r = el.getBoundingClientRect();
                  return r.width > 0 && r.height > 0;
                }
                var decSelectors = [
                  '[data-testid="amount-select-decrement"]',
                  '[data-testid*="decrement"]',
                  '[data-testid*="minus"]',
                  '[data-testid*="counter"]',
                  'button[aria-label*="Уменьшить" i]',
                  'button[aria-label*="Убрать" i]'
                ];
                for (var i = 0; i < decSelectors.length; i++) {
                  if (isVisible(document.querySelector(decSelectors[i]))) {
                    return JSON.stringify({ confirmed: true, reason: 'counter' });
                  }
                }
                var addBtn = document.querySelector('[data-testid="product-full-card-add-to-cart"]');
                if (!addBtn || !isVisible(addBtn)) {
                  var cartBtn = document.querySelector('[data-testid="cart-button"], a[href*="/cart"]');
                  if (cartBtn && /\d/.test(cartBtn.innerText || '')) {
                    return JSON.stringify({ confirmed: true, reason: 'cart-badge' });
                  }
                }
                return JSON.stringify({ confirmed: false });
              } catch (e) {
                return JSON.stringify({ confirmed: false });
              }
            })();
        """.trimIndent()

        evaluateOnAllowedPage(verifyJs) { json ->
            if (phase != Phase.TRANSFER_ITEM || stepToken != expectedToken) return@evaluateOnAllowedPage
            if (json?.optBoolean("confirmed") == true) {
                itemStatuses[item.id] = ItemStatus.ADDED_VERIFIED
                confirmedInCartIds.add(item.id)
                appendLog("${item.title}: ДОБАВЛЕН (${json.optString("reason")})")
                processNextItem()
            } else if (attempt < 3) {
                schedule(700L) { verifyClickEffect(item, expectedToken, attempt + 1) }
            } else {
                itemStatuses[item.id] = ItemStatus.CLICKED_UNVERIFIED
                confirmedInCartIds.add(item.id)
                appendLog("${item.title}: клик выполнен (финальное подтверждение будет на экране корзины)")
                processNextItem()
            }
        }
    }

    // ==================== 3. ПРОВЕРКА ФАКТИЧЕСКОГО СОДЕРЖИМОГО КОРЗИНЫ ====================

    private fun startActualCartVerification() {
        cancelPendingWork()
        phase = Phase.VERIFY_CART
        stepToken++
        val expectedToken = stepToken
        appendLog("=== ПРОВЕРКА ФАКТИЧЕСКОГО СОДЕРЖИМОГО КОРЗИНЫ ===")
        schedule(18000L) {
            if (phase == Phase.VERIFY_CART && stepToken == expectedToken) {
                finishWithCartResult(cartItems = emptyList(), verified = false, note = "таймаут загрузки /cart")
            }
        }
        webView.loadUrl(ProductCatalog.CART_URL)
    }

    private fun pollActualCart(expectedToken: Int, attempt: Int) {
        if (phase != Phase.VERIFY_CART || stepToken != expectedToken) return

        val cartJs = """
            (function() {
              try {
                var href = String(location.href || '');
                var bodyText = (document.body && document.body.innerText) ? document.body.innerText : '';
                if (href.indexOf('showcaptcha') !== -1 ||
                    /подтвердите,\s*что\s*запросы\s*отправляли\s*вы|я\s*не\s*робот/i.test(bodyText)) {
                  return JSON.stringify({ state: 'CAPTCHA' });
                }
                if (/корзина\s*пуста|в\s*корзине\s*пока\s*пусто|пока\s*пусто/i.test(bodyText)) {
                  return JSON.stringify({ state: 'EMPTY', items: [] });
                }

                var selectors = [
                  '[data-testid="cart-item-name"]',
                  '[data-testid*="cart-item"] [class*="name" i]',
                  '[data-testid*="cart-item"] [class*="title" i]',
                  '[data-testid*="cart-item"]'
                ];
                var names = [];
                for (var s = 0; s < selectors.length; s++) {
                  var nodes = Array.from(document.querySelectorAll(selectors[s]));
                  if (nodes.length > 0) {
                    names = nodes.map(function(n) {
                      return (n.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 60);
                    }).filter(function(t) { return t.length > 1; });
                    if (names.length > 0) break;
                  }
                }

                // Запасной способ: ищем счётчики количества товаров в корзине
                if (names.length === 0) {
                  var decs = document.querySelectorAll(
                    '[data-testid="amount-select-decrement"], [data-testid*="decrement"], button[aria-label*="Уменьшить" i]'
                  );
                  if (decs.length > 0) {
                    for (var k = 0; k < decs.length; k++) {
                      names.push('Позиция #' + (k + 1));
                    }
                  }
                }

                if (names.length > 0) {
                  return JSON.stringify({ state: 'READY', items: names });
                }
                return JSON.stringify({ state: 'LOADING', snippet: bodyText.replace(/\s+/g, ' ').trim().slice(0, 140) });
              } catch (e) {
                return JSON.stringify({ state: 'ERROR', detail: String(e) });
              }
            })();
        """.trimIndent()

        evaluateOnAllowedPage(cartJs) { json ->
            if (phase != Phase.VERIFY_CART || stepToken != expectedToken) return@evaluateOnAllowedPage
            when (json?.optString("state")) {
                "CAPTCHA" -> abortTransfer("CAPTCHA при проверке корзины.", showWeb = true)
                "EMPTY" -> finishWithCartResult(cartItems = emptyList(), verified = true, note = "Корзина пуста")
                "READY" -> {
                    val arr = json.optJSONArray("items") ?: JSONArray()
                    val list = (0 until arr.length()).map { arr.getString(it) }
                    finishWithCartResult(cartItems = list, verified = true, note = "Найдено позиций: ${list.size}")
                }
                "LOADING" -> {
                    if (attempt < 12) {
                        schedule(700L) { pollActualCart(expectedToken, attempt + 1) }
                    } else {
                        finishWithCartResult(
                            cartItems = emptyList(),
                            verified = false,
                            note = "Не удалось прочитать корзину (${json.optString("snippet")})"
                        )
                    }
                }
                else -> {
                    if (attempt < 4) {
                        schedule(700L) { pollActualCart(expectedToken, attempt + 1) }
                    } else {
                        finishWithCartResult(cartItems = emptyList(), verified = false, note = "Ошибка чтения корзины")
                    }
                }
            }
        }
    }

    private fun finishWithCartResult(cartItems: List<String>, verified: Boolean, note: String) {
        cancelPendingWork()
        phase = Phase.IDLE
        setTransferUiBusy(false)
        CookieManager.getInstance().flush()

        appendLog("=== ИТОГ ПЕРЕНОСА ===")
        ProductCatalog.items.forEach { item ->
            appendLog("• ${item.title} -> ${itemStatuses[item.id]?.label}")
        }
        appendLog("Фактическая корзина (/cart): $note")
        cartItems.forEachIndexed { i, title ->
            appendLog("  [${i + 1}] $title")
        }

        if (!verified || cartItems.isEmpty()) {
            // Сбрасываем кэш подтверждений, если в реальной корзине 0 товаров, чтобы пользователь мог повторить.
            confirmedInCartIds.clear()
            appendLog("РЕЗУЛЬТАТ: перенос НЕ подтверждён (0 товаров в корзине). Официальное приложение НЕ открывается.")
            return
        }

        appendLog("РЕЗУЛЬТАТ: в корзине подтверждено ${cartItems.size} поз. Открываем официальное приложение Яндекс Еды...")
        val (launched, launchMsg) = IntentDiagnostics.openOfficialYandexEda(this, ProductCatalog.CART_URL)
        appendLog("Запуск ru.foodfox.client: ${if (launched) "OK" else "FAIL"} — $launchMsg")
    }

    private fun abortTransfer(reason: String, showWeb: Boolean) {
        cancelPendingWork()
        phase = Phase.IDLE
        stepToken++
        setTransferUiBusy(false)
        appendLog("ОСТАНОВЛЕНО: $reason")
        appendLog("Официальное приложение НЕ открывается из-за остановки переноса.")
        if (showWeb) {
            setAuthStatus("Требуется ручное действие")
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

    private fun setAuthStatus(status: String) {
        txtAuthStatus.text = "Статус авторизации: $status"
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
        if (!isAllowedAutomationUrl(currentUrl)) {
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

    private fun isAllowedAutomationUrl(rawUrl: String): Boolean {
        val uri = Uri.parse(rawUrl)
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host?.lowercase() ?: return false
        val path = uri.path?.lowercase().orEmpty()
        if (scheme != "https") return false
        if (host != "eda.yandex.ru" && host != "eda.yandex") return false
        if (path.startsWith("/showcaptcha")) return false
        if (path.contains("/auth") || path.contains("/passport")) return false
        return true
    }

    private fun isAuthUrl(rawUrl: String): Boolean {
        val host = Uri.parse(rawUrl).host?.lowercase().orEmpty()
        return host.contains("passport.yandex") ||
            host.contains("id.yandex") ||
            host.contains("oauth.yandex") ||
            host.contains("login.yandex")
    }

    private fun isCaptchaUrl(rawUrl: String): Boolean {
        val path = Uri.parse(rawUrl).path?.lowercase().orEmpty()
        return path.startsWith("/showcaptcha")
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
