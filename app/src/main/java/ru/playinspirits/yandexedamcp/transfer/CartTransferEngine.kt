package ru.playinspirits.yandexedamcp.transfer

import android.net.Uri
import android.os.Handler
import android.webkit.CookieManager
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import ru.playinspirits.yandexedamcp.ActualCartTotals
import ru.playinspirits.yandexedamcp.BuildConfig
import ru.playinspirits.yandexedamcp.CartLineItem
import ru.playinspirits.yandexedamcp.CartReadState
import ru.playinspirits.yandexedamcp.CartVerificationSummary
import ru.playinspirits.yandexedamcp.DomScriptBuilder
import ru.playinspirits.yandexedamcp.TransferValidator
import ru.playinspirits.yandexedamcp.UrlGuard

class CartTransferEngine(
    private val webView: WebView,
    private val mainHandler: Handler,
    private val listener: CartTransferListener
) {
    private enum class Phase {
        IDLE,
        TRANSFER_ITEM,
        VERIFY_CART_STORE,
        VERIFY_CART_ROUTE
    }

    private var phase: Phase = Phase.IDLE
    private var activeRequest: TransferCartRequest? = null
    private val itemStatuses = linkedMapOf<String, ItemTransferStatus>()
    private val confirmedQuantities = mutableMapOf<String, Int>()

    private var currentIndex = -1
    private var clicksForCurrentItem = 0
    private var stepToken = 0
    private var activeRunnable: Runnable? = null

    val isBusy: Boolean
        get() = phase != Phase.IDLE

    var lastPlaceSlug: String? = null
        private set

    var lastAddressText: String? = null
        private set

    fun startTransfer(request: TransferCartRequest) {
        if (phase != Phase.IDLE) return
        if (request.items.isEmpty()) {
            listener.onLog("СТОП: передан пустой список товаров для переноса.")
            return
        }

        activeRequest = request
        itemStatuses.clear()
        request.items.forEach { itemStatuses[it.productId] = ItemTransferStatus.PENDING }
        lastPlaceSlug = request.placeSlug

        val allAlreadyConfirmed = request.items.all { item ->
            (confirmedQuantities[item.productId] ?: 0) >= item.quantity
        }
        if (allAlreadyConfirmed) {
            listener.onLog(
                "Все ${request.items.size} товаров уже подтверждены в этой сессии — повторное добавление заблокировано."
            )
            startActualCartVerification(request)
            return
        }

        listener.onLog("=== СТАРТ ПЕРЕНОСА v${BuildConfig.VERSION_NAME} (${request.items.size} товаров) ===")
        val addressLabel = request.targetAddress.ifBlank { lastAddressText ?: "текущий адрес в Яндекс Еде" }
        listener.onLog("Адрес: $addressLabel | Магазин: ${request.storeName} (${request.placeSlug})")
        currentIndex = -1
        clicksForCurrentItem = 0
        processNextItem()
    }

    fun onPageFinished(url: String) {
        val request = activeRequest ?: return
        val token = stepToken

        if (UrlGuard.isAllowedAutomationUrl(url) && isBusy) {
            webView.evaluateJavascript(DomScriptBuilder.installPassiveNetworkObserverScript(), null)
        }

        when (phase) {
            Phase.TRANSFER_ITEM -> {
                if (UrlGuard.isAuthUrl(url)) {
                    abort("Сессия истекла — требуется повторный вход в Яндекс ID.", showWeb = true)
                    return
                }
                if (UrlGuard.isCaptchaUrl(url)) {
                    abort("Обнаружена CAPTCHA (/showcaptcha). Пройдите вручную.", showWeb = true)
                    return
                }
                if (!UrlGuard.isAllowedAutomationUrl(url)) {
                    abort("Страница вне eda.yandex.ru: ${Uri.parse(url).host}", showWeb = true)
                    return
                }
                if (currentIndex in request.items.indices) {
                    pollProductPage(request.items[currentIndex], token, attempt = 0)
                }
            }

            Phase.VERIFY_CART_STORE -> {
                if (UrlGuard.isAuthUrl(url) || UrlGuard.isCaptchaUrl(url)) {
                    abort("Требуется ручное действие при открытии корзины магазина.", showWeb = true)
                    return
                }
                if (UrlGuard.isAllowedAutomationUrl(url)) {
                    schedule(1000L) { openStoreCartAndPoll(request, token) }
                }
            }

            Phase.VERIFY_CART_ROUTE -> {
                if (UrlGuard.isAuthUrl(url) || UrlGuard.isCaptchaUrl(url)) {
                    abort("Требуется ручное действие при проверке /cart.", showWeb = true)
                    return
                }
                if (UrlGuard.isAllowedAutomationUrl(url)) {
                    pollCartDom(request, token, routeLabel = request.cartUrl, allowFallbackRoute = false, attempt = 0)
                }
            }

            Phase.IDLE -> Unit
        }
    }

    fun onMainFrameHttpError(url: String, statusCode: Int) {
        if ((statusCode == 403 || statusCode == 429) && isBusy) {
            abort("Ограничение доступа HTTP $statusCode на $url.", showWeb = true)
        }
    }

    fun onMainFrameNetworkError(description: String) {
        if (isBusy) {
            abort("Сетевая ошибка WebView: $description.", showWeb = false)
        }
    }

    fun cancel() {
        cancelPendingWork()
        phase = Phase.IDLE
        stepToken++
    }

    fun resetConfirmedCache() {
        confirmedQuantities.clear()
    }

    private fun processNextItem() {
        val request = activeRequest ?: return
        cancelPendingWork()
        currentIndex++
        clicksForCurrentItem = 0

        while (currentIndex < request.items.size &&
            (confirmedQuantities[request.items[currentIndex].productId] ?: 0) >= request.items[currentIndex].quantity
        ) {
            val skipped = request.items[currentIndex]
            itemStatuses[skipped.productId] = ItemTransferStatus.ALREADY_IN_CART
            listener.onLog("[${skipped.productId}] ${skipped.title}: пропущен (уже подтверждён в корзине)")
            currentIndex++
        }

        if (currentIndex >= request.items.size) {
            startActualCartVerification(request)
            return
        }

        val item = request.items[currentIndex]
        phase = Phase.TRANSFER_ITEM
        stepToken++
        val expectedToken = stepToken
        listener.onLog("Открытие [${item.productId}] ${item.title} (нужно qty=${item.quantity})")

        schedule(20000L) {
            if (phase == Phase.TRANSFER_ITEM && stepToken == expectedToken) {
                itemStatuses[item.productId] = ItemTransferStatus.STOPPED
                listener.onLog("[${item.productId}] Причина ошибки: таймаут загрузки карточки (20с)")
                processNextItem()
            }
        }
        webView.loadUrl(item.url)
    }

    private fun pollProductPage(item: TransferCartItem, expectedToken: Int, attempt: Int) {
        if (phase != Phase.TRANSFER_ITEM || stepToken != expectedToken) return

        evaluateOnAllowedPage(
            DomScriptBuilder.productCardActionScript(
                expectedProductId = item.productId,
                usePointerEvents = false,
                targetQuantity = item.quantity
            )
        ) { json ->
            if (phase != Phase.TRANSFER_ITEM || stepToken != expectedToken) return@evaluateOnAllowedPage
            val url = json?.optString("url").orEmpty()
            UrlGuard.extractPlaceSlug(url)?.let { lastPlaceSlug = it }
            val addr = json?.optString("addressText").orEmpty()
            if (addr.isNotBlank()) lastAddressText = addr

            when (json?.optString("state")) {
                "CAPTCHA" -> abort("CAPTCHA на товаре [${item.productId}].", showWeb = true)
                "AUTH_REQUIRED" -> abort("Потеряна авторизация на товаре [${item.productId}].", showWeb = true)
                "ADDRESS_REQUIRED" -> abort("Потерян адрес доставки на товаре [${item.productId}] («$addr»).", showWeb = true)
                "RESTRICTED" -> abort("Ограничение доступа на товаре [${item.productId}].", showWeb = true)
                "NOT_FOUND" -> {
                    itemStatuses[item.productId] = ItemTransferStatus.NOT_FOUND
                    listener.onLog("[${item.productId}] ${item.title}: товар не найден по ID.")
                    processNextItem()
                }
                "OUT_OF_STOCK" -> {
                    itemStatuses[item.productId] = ItemTransferStatus.OUT_OF_STOCK
                    listener.onLog("[${item.productId}] ${item.title}: нет в наличии / будет позже (${json.optString("cardTitle")})")
                    processNextItem()
                }
                "ALREADY_IN_CART" -> {
                    itemStatuses[item.productId] = ItemTransferStatus.ALREADY_IN_CART
                    val qtyNum = json.optString("qty").toIntOrNull() ?: item.quantity
                    confirmedQuantities[item.productId] = qtyNum
                    listener.onLog("[${item.productId}] ${item.title}: уже в корзине (qty=${json.optString("qty")}), пропущен")
                    processNextItem()
                }
                "CLICKED" -> {
                    clicksForCurrentItem++
                    itemStatuses[item.productId] = ItemTransferStatus.CLICKED
                    listener.onLog(
                        "[${item.productId}] Карточка: «${json.optString("cardTitle")}» | Элемент: ${json.optString("matchedElement")} | Клик #$clicksForCurrentItem"
                    )
                    if (clicksForCurrentItem < item.quantity) {
                        schedule(900L) { pollProductPage(item, expectedToken, attempt = 0) }
                    } else {
                        schedule(1100L) { processNextItem() }
                    }
                }
                "WAITING" -> {
                    if (attempt < 13) schedule(650L) { pollProductPage(item, expectedToken, attempt + 1) }
                    else {
                        itemStatuses[item.productId] = ItemTransferStatus.BUTTON_NOT_FOUND
                        listener.onLog("[${item.productId}] Причина ошибки: кнопка добавления не найдена. btns=${json.optJSONArray("btns")}")
                        processNextItem()
                    }
                }
                else -> {
                    if (attempt < 5) schedule(650L) { pollProductPage(item, expectedToken, attempt + 1) }
                    else {
                        itemStatuses[item.productId] = ItemTransferStatus.STOPPED
                        listener.onLog("[${item.productId}] Причина ошибки: ${json?.optString("detail") ?: "ошибка DOM"}")
                        processNextItem()
                    }
                }
            }
        }
    }

    private fun startActualCartVerification(request: TransferCartRequest) {
        cancelPendingWork()
        phase = Phase.VERIFY_CART_STORE
        stepToken++
        val expectedToken = stepToken
        listener.onLog("=== ПРОВЕРКА ФАКТИЧЕСКОЙ КОРЗИНЫ ===")
        schedule(22000L) {
            if (phase == Phase.VERIFY_CART_STORE && stepToken == expectedToken) {
                startFallbackCartRouteVerification(request)
            }
        }
        webView.loadUrl(request.storeUrl)
    }

    private fun openStoreCartAndPoll(request: TransferCartRequest, expectedToken: Int) {
        if (phase != Phase.VERIFY_CART_STORE || stepToken != expectedToken) return
        evaluateOnAllowedPage(DomScriptBuilder.openStoreCartDrawerScript()) { json ->
            if (phase != Phase.VERIFY_CART_STORE || stepToken != expectedToken) return@evaluateOnAllowedPage
            if (json?.optBoolean("opened") == true) {
                val method = json.optString("method")
                schedule(1200L) {
                    pollCartDom(request, expectedToken, "${request.storeUrl} -> drawer($method)", true, 0)
                }
            } else {
                startFallbackCartRouteVerification(request)
            }
        }
    }

    private fun startFallbackCartRouteVerification(request: TransferCartRequest) {
        cancelPendingWork()
        phase = Phase.VERIFY_CART_ROUTE
        stepToken++
        val expectedToken = stepToken
        schedule(22000L) {
            if (phase == Phase.VERIFY_CART_ROUTE && stepToken == expectedToken) {
                finalizeWithCartState(request, CartReadState.Unreadable(request.cartUrl, "таймаут /cart"))
            }
        }
        webView.loadUrl(request.cartUrl)
    }

    private fun pollCartDom(
        request: TransferCartRequest,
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
                "CAPTCHA" -> abort("CAPTCHA при чтении корзины ($routeLabel).", showWeb = true)
                "ITEMS_READ" -> {
                    val list = parseCartItems(json.optJSONArray("items"))
                    val totals = parseCartTotals(json.optJSONObject("totals"))
                    val readState = CartReadState.ItemsRead(list, json.optString("route", routeLabel), totals)
                    val prelim = TransferValidator.evaluateCartRequest(request.items, readState)
                    if (prelim.matchedProducts.size < request.items.size) {
                        if (attempt < 6) {
                            listener.onLog("Синхронизация корзины (${prelim.matchedProducts.size}/${request.items.size}), повтор #${attempt + 1}...")
                            schedule(1200L) { pollCartDom(request, expectedToken, routeLabel, allowFallbackRoute, attempt + 1) }
                            return@evaluateOnAllowedPage
                        } else if (allowFallbackRoute) {
                            listener.onLog("В шторке не все позиции (${prelim.matchedProducts.size}/${request.items.size}), перепроверяю /cart...")
                            startFallbackCartRouteVerification(request)
                            return@evaluateOnAllowedPage
                        }
                    }
                    finalizeWithCartState(request, readState)
                }
                "EMPTY" -> {
                    val hadClicks = itemStatuses.values.any {
                        it == ItemTransferStatus.CLICKED || it == ItemTransferStatus.CONFIRMED_IN_CART
                    }
                    if (hadClicks && attempt < 4) {
                        listener.onLog("Корзина ещё синхронизируется (EMPTY), повтор #${attempt + 1}...")
                        schedule(1200L) { pollCartDom(request, expectedToken, routeLabel, allowFallbackRoute, attempt + 1) }
                    } else if (hadClicks && allowFallbackRoute) {
                        startFallbackCartRouteVerification(request)
                    } else {
                        finalizeWithCartState(request, CartReadState.Empty(routeLabel, json.optString("reason", "пусто")))
                    }
                }
                "UNREADABLE" -> {
                    val reason = json.optString("reason", "нечитаемо")
                    if (allowFallbackRoute) startFallbackCartRouteVerification(request)
                    else finalizeWithCartState(request, CartReadState.Unreadable(routeLabel, reason))
                }
                "LOADING" -> {
                    if (attempt < 10) {
                        schedule(700L) { pollCartDom(request, expectedToken, routeLabel, allowFallbackRoute, attempt + 1) }
                    } else if (allowFallbackRoute) {
                        startFallbackCartRouteVerification(request)
                    } else {
                        finalizeWithCartState(request, CartReadState.Unreadable(routeLabel, "элементы корзины не найдены"))
                    }
                }
                else -> finalizeWithCartState(request, CartReadState.Unreadable(routeLabel, "нет ответа DOM"))
            }
        }
    }

    private fun finalizeWithCartState(request: TransferCartRequest, cartState: CartReadState) {
        cancelPendingWork()
        phase = Phase.IDLE
        CookieManager.getInstance().flush()

        val summary = TransferValidator.evaluateCartRequest(request.items, cartState)
        if (cartState is CartReadState.ItemsRead) {
            summary.matchedProducts.forEach { (id, line) ->
                confirmedQuantities[id] = maxOf(confirmedQuantities[id] ?: 0, line.quantity)
                itemStatuses[id] = ItemTransferStatus.CONFIRMED_IN_CART
            }
            request.items.forEach { item ->
                if (!summary.matchedProducts.containsKey(item.productId)) {
                    val partial = cartState.items.firstOrNull {
                        it.productId?.equals(item.productId, ignoreCase = true) == true && it.quantity in 1 until item.quantity
                    }
                    if (partial != null) {
                        confirmedQuantities[item.productId] = maxOf(confirmedQuantities[item.productId] ?: 0, partial.quantity)
                        itemStatuses[item.productId] = ItemTransferStatus.QUANTITY_PARTIAL
                    }
                }
            }
        }

        listener.onLog("=== ИТОГ ПРОВЕРКИ КОРЗИНЫ ===")
        when (cartState) {
            is CartReadState.ItemsRead -> {
                listener.onLog("Маршрут: ${cartState.route} | Позиций в корзине: ${cartState.items.size}")
                cartState.items.forEachIndexed { idx, line ->
                    listener.onLog("  [${idx + 1}] ${line.name} | id=${line.productId ?: "нет"} | qty=${line.quantity}")
                }
            }
            is CartReadState.Empty -> listener.onLog("Состояние: КОРЗИНА ПУСТА (${cartState.reason})")
            is CartReadState.Unreadable -> listener.onLog("Состояние: НЕВОЗМОЖНО ПРОЧИТАТЬ (${cartState.reason})")
        }
        request.items.forEach { item ->
            val matched = summary.matchedProducts[item.productId]
            val st = if (matched != null) {
                "В КОРЗИНЕ (qty=${matched.quantity}/${item.quantity})"
            } else {
                itemStatuses[item.productId]?.label
            }
            listener.onLog("• [${item.productId}] ${item.title} -> $st")
        }
        listener.onLog("Решение: ${summary.reason}")

        listener.onTransferFinished(
            CartTransferResult(
                request = request,
                itemStatuses = itemStatuses.toMap(),
                verification = summary,
                cartState = cartState
            )
        )
    }

    private fun abort(reason: String, showWeb: Boolean) {
        val request = activeRequest
        cancelPendingWork()
        phase = Phase.IDLE
        stepToken++
        listener.onLog("ОСТАНОВЛЕНО: $reason")
        listener.onLog("Официальное приложение НЕ открывается.")
        if (showWeb) {
            listener.onNeedManualAction(reason)
        }
        if (request != null) {
            val emptySummary = CartVerificationSummary(
                matchedProducts = emptyMap(),
                missingProducts = emptyList(),
                canOpenOfficialApp = false,
                reason = reason
            )
            listener.onTransferFinished(
                CartTransferResult(
                    request = request,
                    itemStatuses = itemStatuses.toMap(),
                    verification = emptySummary,
                    cartState = CartReadState.Unreadable(request.cartUrl, reason),
                    abortedReason = reason
                )
            )
        }
    }

    private fun parseCartTotals(obj: JSONObject?): ActualCartTotals? {
        if (obj == null) return null
        fun clean(k: String): String? =
            if (obj.isNull(k)) null else obj.optString(k, "").trim().takeIf { it.isNotEmpty() && !it.equals("null", true) }
        val totals = ActualCartTotals(
            delivery = clean("delivery"),
            serviceFee = clean("serviceFee"),
            total = clean("total")
        )
        return if (totals.hasAny()) totals else null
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
}
