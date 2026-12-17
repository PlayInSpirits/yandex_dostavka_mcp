package ru.playinspirits.yandexedamcp

import android.annotation.SuppressLint
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private enum class ItemStatus(val label: String) {
        PENDING("ожидание"),
        OPENING("открытие"),
        ADDED_VERIFIED("добавлен (подтверждено в DOM)"),
        CLICKED_UNVERIFIED("кнопка нажата (счётчик не подтверждён)"),
        ALREADY_IN_CART("уже в корзине (пропущен)"),
        OUT_OF_STOCK("нет в наличии"),
        BUTTON_NOT_FOUND("кнопка добавления не найдена"),
        STOPPED("остановлено")
    }

    private lateinit var btnTransfer: Button
    private lateinit var btnDiagnostics: Button
    private lateinit var txtDiagnostics: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var webView: WebView

    private val mainHandler = Handler(Looper.getMainLooper())
    private val logs = mutableListOf<String>()
    private val itemStatuses = linkedMapOf<String, ItemStatus>()
    private val confirmedInCartIds = mutableSetOf<String>()

    private var isTransferring = false
    private var currentIndex = -1
    private var stepToken = 0
    private var lastHttpErrorCode: Int? = null
    private var timeoutRunnable: Runnable? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnTransfer = findViewById(R.id.btnTransfer)
        btnDiagnostics = findViewById(R.id.btnDiagnostics)
        txtDiagnostics = findViewById(R.id.txtDiagnostics)
        logScroll = findViewById(R.id.logScroll)
        webView = findViewById(R.id.webView)

        ProductCatalog.items.forEach { itemStatuses[it.id] = ItemStatus.PENDING }

        setupWebView()

        btnTransfer.setOnClickListener { startTransferFlow() }
        btnDiagnostics.setOnClickListener {
            appendLog(IntentDiagnostics.buildReport(this))
        }

        appendLog("Адрес эксперимента: ${ProductCatalog.TARGET_ADDRESS}")
        appendLog("Магазин: ${ProductCatalog.STORE_NAME} (${ProductCatalog.items.size} товаров)")
        appendLog("1) Войдите вручную в Яндекс ID в WebView ниже и выберите адрес.")
        appendLog("2) Нажмите «Перенести корзину в Яндекс Еду».")

        webView.loadUrl(ProductCatalog.STORE_URL)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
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
                val scheme = url.scheme?.lowercase() ?: return true
                // Разрешаем в WebView только https (включая ручную авторизацию на passport.yandex.ru).
                // Не перехватываем и не запускаем сторонние схемы во время загрузки.
                return scheme != "https"
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                if (request?.isForMainFrame == true) {
                    val code = errorResponse?.statusCode
                    lastHttpErrorCode = code
                    if (isTransferring && (code == 403 || code == 429)) {
                        abortTransfer("Ограничение доступа HTTP $code на ${request.url}. Автоматизация остановлена.")
                    }
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true && isTransferring) {
                    abortTransfer("Сетевая ошибка WebView: ${error?.description ?: "unknown"}.")
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                val currentUrl = url ?: return
                if (!isTransferring) return

                if (isAuthUrl(currentUrl)) {
                    abortTransfer("Требуется ручная авторизация (${Uri.parse(currentUrl).host}). Скрипты на странице входа не выполняются.")
                    return
                }
                if (isCaptchaUrl(currentUrl)) {
                    abortTransfer("Обнаружена CAPTCHA (/showcaptcha). Пройдите вручную; обход запрещён.")
                    return
                }
                if (!isAllowedAutomationUrl(currentUrl)) {
                    abortTransfer("Страница вне разрешённого домена eda.yandex.ru: ${Uri.parse(currentUrl).host}.")
                    return
                }

                val expectedToken = stepToken
                val idx = currentIndex
                if (idx in ProductCatalog.items.indices) {
                    // Даём SPA-странице дорендерить карточку товара.
                    mainHandler.postDelayed({
                        if (isTransferring && stepToken == expectedToken && currentIndex == idx) {
                            inspectAndAddCurrentProduct(ProductCatalog.items[idx], expectedToken)
                        }
                    }, 2000L)
                }
            }
        }
    }

    private fun startTransferFlow() {
        if (isTransferring) return

        // Исключаем повторное добавление при повторном нажатии.
        if (confirmedInCartIds.size == ProductCatalog.items.size) {
            appendLog("Все 6 товаров уже подтверждены в корзине в этой сессии — повторное добавление заблокировано.")
            val (ok, msg) = IntentDiagnostics.openOfficialYandexEda(this)
            appendLog("Запуск официального приложения: ${if (ok) "OK" else "FAIL"} — $msg")
            return
        }

        val currentUrl = webView.url.orEmpty()
        if (isAuthUrl(currentUrl)) {
            appendLog("СТОП: сейчас открыта страница авторизации. Завершите вход вручную и повторите нажатие.")
            return
        }
        if (isCaptchaUrl(currentUrl)) {
            appendLog("СТОП: открыта CAPTCHA. Пройдите её вручную, автоматизация не запущена.")
            return
        }
        if (!isAllowedAutomationUrl(currentUrl)) {
            appendLog("СТОП: текущая страница не относится к eda.yandex.ru ($currentUrl).")
            return
        }

        lastHttpErrorCode = null
        setTransferUiState(running = true)
        appendLog("=== ПРОВЕРКА ДОПУСТИМОСТИ ПЕРЕД ПЕРЕНОСОМ ===")

        runPreflightCheck { allowed, reason ->
            if (!allowed) {
                abortTransfer("Предпроверка не пройдена: $reason")
                return@runPreflightCheck
            }
            appendLog("Предпроверка пройдена: $reason")
            currentIndex = -1
            processNextItem()
        }
    }

    private fun runPreflightCheck(callback: (Boolean, String) -> Unit) {
        val currentUrl = webView.url.orEmpty()
        if (!isAllowedAutomationUrl(currentUrl)) {
            callback(false, "Неразрешённый домен/путь.")
            return
        }

        val js = """
            (function() {
              try {
                var href = String(location.href || '');
                var bodyText = (document.body && document.body.innerText) ? document.body.innerText : '';
                if (href.indexOf('showcaptcha') !== -1 ||
                    document.querySelector('.CheckboxCaptcha, [class*="SmartCaptcha"], iframe[src*="captcha"]') ||
                    /подтвердите,\s*что\s*запросы\s*отправляли\s*вы|я\s*не\s*робот/i.test(bodyText)) {
                  return JSON.stringify({ status: 'CAPTCHA', detail: 'Обнаружена SmartCaptcha' });
                }
                if (/доступ\s*ограничен|слишком\s*много\s*запросов|403\s*forbidden/i.test(bodyText)) {
                  return JSON.stringify({ status: 'RESTRICTED', detail: 'Ограничение доступа на странице' });
                }
                var buttons = Array.from(document.querySelectorAll('button, a'));
                var hasLoginBtn = buttons.some(function(el) {
                  var rect = el.getBoundingClientRect();
                  if (rect.width <= 0 || rect.height <= 0 || rect.top > 180) return false;
                  var t = (el.innerText || '').trim().toLowerCase();
                  return t === 'войти' || t === 'log in' || t === 'sign in';
                });
                if (hasLoginBtn) {
                  return JSON.stringify({ status: 'NOT_LOGGED_IN', detail: 'В шапке видна кнопка «Войти» — требуется ручной вход в Яндекс ID' });
                }
                return JSON.stringify({ status: 'OK', detail: 'eda.yandex.ru доступен, капча и экран входа не обнаружены' });
              } catch (e) {
                return JSON.stringify({ status: 'ERROR', detail: String(e) });
              }
            })();
        """.trimIndent()

        evaluateOnAllowedPage(js) { json ->
            if (json == null) {
                callback(false, "Не удалось выполнить проверку на странице eda.yandex.ru.")
                return@evaluateOnAllowedPage
            }
            val status = json.optString("status", "ERROR")
            val detail = json.optString("detail", "")
            when (status) {
                "OK" -> callback(true, detail)
                "CAPTCHA" -> callback(false, "CAPTCHA ($detail). Обход запрещён.")
                "RESTRICTED" -> callback(false, "Ограничение доступа ($detail).")
                "NOT_LOGGED_IN" -> callback(false, "Нет авторизации ($detail).")
                else -> callback(false, "Ошибка предпроверки: $detail")
            }
        }
    }

    private fun processNextItem() {
        if (!isTransferring) return
        clearTimeout()

        currentIndex++
        while (currentIndex < ProductCatalog.items.size &&
            confirmedInCartIds.contains(ProductCatalog.items[currentIndex].id)
        ) {
            val skipped = ProductCatalog.items[currentIndex]
            itemStatuses[skipped.id] = ItemStatus.ALREADY_IN_CART
            appendLog("${skipped.title}: пропущен (уже добавлен ранее)")
            currentIndex++
        }

        if (currentIndex >= ProductCatalog.items.size) {
            finishTransfer()
            return
        }

        val item = ProductCatalog.items[currentIndex]
        itemStatuses[item.id] = ItemStatus.OPENING
        stepToken++
        val expectedToken = stepToken
        appendLog("Открытие: ${item.title}")

        val timeout = Runnable {
            if (isTransferring && stepToken == expectedToken) {
                itemStatuses[item.id] = ItemStatus.STOPPED
                appendLog("${item.title}: таймаут загрузки страницы (18с)")
                processNextItem()
            }
        }
        timeoutRunnable = timeout
        mainHandler.postDelayed(timeout, 18000L)

        webView.loadUrl(item.url)
    }

    private fun inspectAndAddCurrentProduct(item: ProductItem, expectedToken: Int) {
        if (!isTransferring || stepToken != expectedToken) return

        // Детерминированный скрипт: только проверка состояния и клик по кнопке добавления товара.
        // Никогда не нажимает оформление/оплату, не читает cookies/пароли.
        val inspectAndClickJs = """
            (function() {
              try {
                var href = String(location.href || '');
                var bodyText = (document.body && document.body.innerText) ? document.body.innerText : '';
                if (href.indexOf('showcaptcha') !== -1 ||
                    document.querySelector('.CheckboxCaptcha, [class*="SmartCaptcha"], iframe[src*="captcha"]') ||
                    /подтвердите,\s*что\s*запросы\s*отправляли\s*вы|я\s*не\s*робот/i.test(bodyText)) {
                  return JSON.stringify({ state: 'CAPTCHA' });
                }
                if (/доступ\s*ограничен|слишком\s*много\s*запросов/i.test(bodyText)) {
                  return JSON.stringify({ state: 'RESTRICTED' });
                }
                if (/нет\s*в\s*наличии|товар\s*закончился|разобрали/i.test(bodyText)) {
                  return JSON.stringify({ state: 'OUT_OF_STOCK' });
                }

                function isVisible(el) {
                  if (!el) return false;
                  var r = el.getBoundingClientRect();
                  var s = window.getComputedStyle(el);
                  return r.width > 0 && r.height > 0 && s.visibility !== 'hidden' && s.display !== 'none';
                }

                // Проверка, не лежит ли товар уже в корзине (видимый счётчик - / + или кнопка уменьшения)
                var minusSelectors = [
                  '[data-testid*="minus"]',
                  '[data-testid*="decrement"]',
                  '[data-testid*="remove-from-cart"]',
                  'button[aria-label*="Уменьшить"]',
                  'button[aria-label*="Убрать"]',
                  'button[aria-label*="Удалить"]'
                ];
                for (var i = 0; i < minusSelectors.length; i++) {
                  var mEl = document.querySelector(minusSelectors[i]);
                  if (isVisible(mEl)) {
                    return JSON.stringify({ state: 'ALREADY_IN_CART' });
                  }
                }

                var forbidden = /оформить|оплат|заказать|далее|подтвердить/i;
                var preferred = document.querySelector(
                  '[data-testid="product-full-card-add-to-cart"], [data-testid="add-to-cart"]'
                );
                var targetBtn = (preferred && isVisible(preferred) && !preferred.disabled) ? preferred : null;

                if (!targetBtn) {
                  var btns = Array.from(document.querySelectorAll('button'));
                  for (var j = 0; j < btns.length; j++) {
                    var b = btns[j];
                    if (!isVisible(b) || b.disabled) continue;
                    var t = (b.innerText || '').trim();
                    if (forbidden.test(t)) continue;
                    if (/^(добавить|в\s*корзину)$/i.test(t)) {
                      targetBtn = b;
                      break;
                    }
                  }
                }

                if (!targetBtn) {
                  return JSON.stringify({ state: 'BUTTON_NOT_FOUND' });
                }

                targetBtn.click();
                return JSON.stringify({ state: 'CLICKED' });
              } catch (e) {
                return JSON.stringify({ state: 'ERROR', detail: String(e) });
              }
            })();
        """.trimIndent()

        evaluateOnAllowedPage(inspectAndClickJs) { json ->
            if (!isTransferring || stepToken != expectedToken) return@evaluateOnAllowedPage
            clearTimeout()

            when (json?.optString("state")) {
                "CAPTCHA" -> abortTransfer("CAPTCHA на товаре «${item.title}». Остановлено.")
                "RESTRICTED" -> abortTransfer("Ограничение доступа на товаре «${item.title}». Остановлено.")
                "OUT_OF_STOCK" -> {
                    itemStatuses[item.id] = ItemStatus.OUT_OF_STOCK
                    appendLog("${item.title}: нет в наличии")
                    processNextItem()
                }
                "ALREADY_IN_CART" -> {
                    itemStatuses[item.id] = ItemStatus.ALREADY_IN_CART
                    confirmedInCartIds.add(item.id)
                    appendLog("${item.title}: уже в корзине (повторно не добавлялся)")
                    processNextItem()
                }
                "BUTTON_NOT_FOUND" -> {
                    itemStatuses[item.id] = ItemStatus.BUTTON_NOT_FOUND
                    appendLog("${item.title}: кнопка добавления не найдена")
                    processNextItem()
                }
                "CLICKED" -> {
                    mainHandler.postDelayed({
                        if (isTransferring && stepToken == expectedToken) {
                            verifyAddition(item, expectedToken)
                        }
                    }, 1300L)
                }
                else -> {
                    itemStatuses[item.id] = ItemStatus.STOPPED
                    appendLog("${item.title}: ошибка (${json?.optString("detail") ?: "нет ответа"})")
                    processNextItem()
                }
            }
        }
    }

    private fun verifyAddition(item: ProductItem, expectedToken: Int) {
        val verifyJs = """
            (function() {
              try {
                function isVisible(el) {
                  if (!el) return false;
                  var r = el.getBoundingClientRect();
                  return r.width > 0 && r.height > 0;
                }
                var minusSelectors = [
                  '[data-testid*="minus"]',
                  '[data-testid*="decrement"]',
                  '[data-testid*="counter"]',
                  'button[aria-label*="Уменьшить"]',
                  'button[aria-label*="Убрать"]'
                ];
                for (var i = 0; i < minusSelectors.length; i++) {
                  if (isVisible(document.querySelector(minusSelectors[i]))) {
                    return JSON.stringify({ confirmed: true });
                  }
                }
                return JSON.stringify({ confirmed: false });
              } catch (e) {
                return JSON.stringify({ confirmed: false });
              }
            })();
        """.trimIndent()

        evaluateOnAllowedPage(verifyJs) { json ->
            if (!isTransferring || stepToken != expectedToken) return@evaluateOnAllowedPage
            val confirmed = json?.optBoolean("confirmed", false) == true
            if (confirmed) {
                itemStatuses[item.id] = ItemStatus.ADDED_VERIFIED
                confirmedInCartIds.add(item.id)
                appendLog("${item.title}: ДОБАВЛЕН (счётчик в DOM подтверждён)")
            } else {
                itemStatuses[item.id] = ItemStatus.CLICKED_UNVERIFIED
                // Не добавляем повторно при следующем клике, чтобы не задвоить, но честно помечаем.
                confirmedInCartIds.add(item.id)
                appendLog("${item.title}: кнопка нажата, но счётчик в DOM не подтвердился")
            }
            processNextItem()
        }
    }

    private fun finishTransfer() {
        clearTimeout()
        setTransferUiState(running = false)

        val addedCount = itemStatuses.values.count { it == ItemStatus.ADDED_VERIFIED }
        val alreadyCount = itemStatuses.values.count { it == ItemStatus.ALREADY_IN_CART }
        val unverifiedCount = itemStatuses.values.count { it == ItemStatus.CLICKED_UNVERIFIED }

        appendLog("=== ИТОГ ПЕРЕНОСА ===")
        ProductCatalog.items.forEach { item ->
            appendLog("• ${item.title} -> ${itemStatuses[item.id]?.label}")
        }
        appendLog("Сводка: добавлено=$addedCount, уже в корзине=$alreadyCount, без подтверждения=$unverifiedCount из ${ProductCatalog.items.size}")

        val (launched, launchMsg) = IntentDiagnostics.openOfficialYandexEda(this, ProductCatalog.CART_URL)
        appendLog("Открытие официального приложения: ${if (launched) "OK" else "FAIL"} — $launchMsg")
        appendLog("Фактическое наличие всех 6 товаров проверьте визуально в открывшейся корзине Яндекс Еды.")
    }

    private fun abortTransfer(reason: String) {
        clearTimeout()
        stepToken++
        setTransferUiState(running = false)
        appendLog("ОСТАНОВЛЕНО: $reason")
    }

    private fun setTransferUiState(running: Boolean) {
        isTransferring = running
        btnTransfer.isEnabled = !running
        btnTransfer.text = if (running) "Перенос выполняется..." else getString(R.string.btn_transfer)
    }

    private fun clearTimeout() {
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        timeoutRunnable = null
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
                // evaluateJavascript возвращает JSON-экранированную строку.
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
        txtDiagnostics.text = logs.joinToString("\n")
        logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    override fun onDestroy() {
        clearTimeout()
        webView.destroy()
        super.onDestroy()
    }
}
