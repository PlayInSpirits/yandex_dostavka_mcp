package ru.playinspirits.yandexedamcp.transfer

import ru.playinspirits.yandexedamcp.CartReadState
import ru.playinspirits.yandexedamcp.CartVerificationSummary

data class TransferCartItem(
    val productId: String,
    val title: String,
    val placeSlug: String,
    val storeName: String,
    val url: String,
    val quantity: Int = 1,
    val matchKeywords: List<String> = emptyList()
) {
    init {
        require(productId.isNotBlank()) { "productId must not be blank" }
        require(placeSlug.isNotBlank()) { "placeSlug must not be blank" }
        require(quantity >= 1) { "quantity must be >= 1" }
    }

    companion object {
        fun fromGroceryOffer(
            offerId: String,
            title: String,
            placeSlug: String,
            storeName: String,
            productUrl: String? = null,
            quantity: Int = 1
        ): TransferCartItem {
            val cleanId = offerId.trim()
            val cleanSlug = placeSlug.trim()
            val resolvedUrl = productUrl
                ?.trim()
                ?.takeIf { it.startsWith("https://eda.yandex.ru/") }
                ?: "https://eda.yandex.ru/retail/$cleanSlug/product/$cleanId"
            val keywords = title
                .lowercase()
                .replace('ё', 'е')
                .split(Regex("[^a-zа-я0-9]+"))
                .filter { it.length >= 4 }
                .take(2)
            return TransferCartItem(
                productId = cleanId,
                title = title.trim(),
                placeSlug = cleanSlug,
                storeName = storeName.trim(),
                url = resolvedUrl,
                quantity = quantity,
                matchKeywords = keywords
            )
        }
    }
}

data class TransferCartRequest(
    val storeName: String,
    val placeSlug: String,
    val targetAddress: String = "",
    val items: List<TransferCartItem>
) {
    val storeUrl: String
        get() = "https://eda.yandex.ru/retail/$placeSlug"

    val cartUrl: String
        get() = "https://eda.yandex.ru/cart"
}

enum class ItemTransferStatus(val label: String) {
    PENDING("ожидание"),
    CLICKED("клик по карточке выполнен (ждёт проверки корзины)"),
    CONFIRMED_IN_CART("подтверждён в корзине"),
    ALREADY_IN_CART("уже в корзине (пропущен)"),
    QUANTITY_PARTIAL("в корзине меньше запрошенного"),
    OUT_OF_STOCK("нет в наличии / будет позже"),
    NOT_FOUND("не найден по ID в филиале"),
    BUTTON_NOT_FOUND("кнопка добавления в карточке не найдена"),
    STOPPED("остановлено")
}

data class CartTransferResult(
    val request: TransferCartRequest,
    val itemStatuses: Map<String, ItemTransferStatus>,
    val verification: CartVerificationSummary,
    val cartState: CartReadState,
    val abortedReason: String? = null
)

interface CartTransferListener {
    fun onLog(line: String)
    fun onNeedManualAction(reason: String)
    fun onTransferFinished(result: CartTransferResult)
}
