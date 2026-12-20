package ru.playinspirits.yandexedamcp

import ru.playinspirits.yandexedamcp.transfer.TransferCartItem

data class ButtonCandidate(
    val text: String,
    val ariaLabel: String,
    val testId: String,
    val href: String,
    val insideProductCard: Boolean,
    val insideNavigation: Boolean
)

data class CartLineItem(
    val name: String,
    val productId: String?,
    val quantity: Int
)

data class ActualCartTotals(
    val delivery: String? = null,
    val serviceFee: String? = null,
    val total: String? = null
) {
    fun hasAny(): Boolean = !delivery.isNullOrBlank() || !serviceFee.isNullOrBlank() || !total.isNullOrBlank()
}

sealed class CartReadState {
    data class ItemsRead(
        val items: List<CartLineItem>,
        val route: String,
        val actualTotals: ActualCartTotals? = null
    ) : CartReadState()
    data class Empty(val route: String, val reason: String) : CartReadState()
    data class Unreadable(val route: String, val reason: String) : CartReadState()
}

data class CartVerificationSummary(
    val matchedProducts: Map<String, CartLineItem>,
    val missingProducts: List<ProductItem>,
    val canOpenOfficialApp: Boolean,
    val reason: String
)

object TransferValidator {

    private val forbiddenButtonPattern = Regex(
        """(перейти\s+в\s+корзину|корзина|оформить|оплат|заказать|перейти\s+к\s+оплате|подтвердить|войти|укажите\s+адрес|куда\s+доставить|удалить|уменьшить|убрать|каталог|поиск)""",
        RegexOption.IGNORE_CASE
    )

    private val allowedAddTextPattern = Regex(
        """^(([\d\s.,]+₽\s*)?(добавить|в\s+корзину)(\s*[\d\s.,]+₽)?|\+(\s*[\d\s.,]+₽)?)$""",
        RegexOption.IGNORE_CASE
    )

    private val allowedAddTestIds = setOf(
        "product-full-card-add-to-cart",
        "add-to-cart"
    )

    fun isValidAddButton(candidate: ButtonCandidate): Boolean {
        if (!candidate.insideProductCard) return false
        if (candidate.insideNavigation) return false

        val hrefLower = candidate.href.lowercase()
        if (hrefLower.contains("/cart") || hrefLower.contains("/checkout")) return false

        val testIdLower = candidate.testId.lowercase()
        if (testIdLower.contains("cart-button") ||
            testIdLower.contains("checkout") ||
            testIdLower.contains("product-card-v2")
        ) return false

        val combined = listOf(candidate.text, candidate.ariaLabel)
            .joinToString(" ")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (forbiddenButtonPattern.containsMatchIn(combined)) return false

        if (testIdLower in allowedAddTestIds) return true

        val normalizedText = candidate.text.replace(Regex("\\s+"), " ").trim()
        val normalizedAria = candidate.ariaLabel.replace(Regex("\\s+"), " ").trim()
        return allowedAddTextPattern.matches(normalizedText) ||
            allowedAddTextPattern.matches(normalizedAria)
    }

    fun isAddressMissingText(text: String): Boolean {
        return Regex(
            """(укажите\s+адрес|куда\s+доставить|выберите\s+адрес\s+доставки)""",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(text)
    }

    fun evaluateCart(
        targetItems: List<ProductItem>,
        cartState: CartReadState
    ): CartVerificationSummary {
        return when (cartState) {
            is CartReadState.Unreadable -> CartVerificationSummary(
                matchedProducts = emptyMap(),
                missingProducts = targetItems,
                canOpenOfficialApp = false,
                reason = "Корзина не прочитана (${cartState.reason}). Официальное приложение не открывается."
            )
            is CartReadState.Empty -> CartVerificationSummary(
                matchedProducts = emptyMap(),
                missingProducts = targetItems,
                canOpenOfficialApp = false,
                reason = "Корзина фактически пуста (${cartState.reason}). Официальное приложение не открывается."
            )
            is CartReadState.ItemsRead -> {
                val matched = linkedMapOf<String, CartLineItem>()
                val missing = mutableListOf<ProductItem>()
                for (target in targetItems) {
                    val found = cartState.items.firstOrNull { line ->
                        line.quantity >= 1 && matchesProduct(target, line)
                    }
                    if (found != null) {
                        matched[target.id] = found
                    } else {
                        missing.add(target)
                    }
                }
                val canOpen = matched.isNotEmpty()
                val reason = if (canOpen) {
                    "Подтверждено в корзине: ${matched.size} из ${targetItems.size} целевых товаров (всего позиций в корзине: ${cartState.items.size})."
                } else {
                    "В корзине нет совпадений с целевыми товарами (позиций в корзине: ${cartState.items.size}). Официальное приложение не открывается."
                }
                CartVerificationSummary(
                    matchedProducts = matched,
                    missingProducts = missing,
                    canOpenOfficialApp = canOpen,
                    reason = reason
                )
            }
        }
    }

    fun evaluateCartRequest(
        targetItems: List<TransferCartItem>,
        cartState: CartReadState
    ): CartVerificationSummary {
        val asProductItems = targetItems.map {
            ProductItem(
                id = it.productId,
                title = it.title,
                url = it.url,
                matchKeywords = it.matchKeywords
            )
        }
        return when (cartState) {
            is CartReadState.Unreadable -> CartVerificationSummary(
                matchedProducts = emptyMap(),
                missingProducts = asProductItems,
                canOpenOfficialApp = false,
                reason = "Корзина не прочитана (${cartState.reason}). Официальное приложение не открывается."
            )
            is CartReadState.Empty -> CartVerificationSummary(
                matchedProducts = emptyMap(),
                missingProducts = asProductItems,
                canOpenOfficialApp = false,
                reason = "Корзина фактически пуста (${cartState.reason}). Официальное приложение не открывается."
            )
            is CartReadState.ItemsRead -> {
                val matched = linkedMapOf<String, CartLineItem>()
                val missing = mutableListOf<ProductItem>()
                targetItems.forEachIndexed { idx, target ->
                    val found = cartState.items.firstOrNull { line ->
                        line.quantity >= target.quantity && matchesTransferItem(target, line)
                    }
                    if (found != null) {
                        matched[target.productId] = found
                    } else {
                        missing.add(asProductItems[idx])
                    }
                }
                val canOpen = matched.isNotEmpty()
                val reason = if (canOpen) {
                    "Подтверждено в корзине: ${matched.size} из ${targetItems.size} целевых товаров (всего позиций в корзине: ${cartState.items.size})."
                } else {
                    "В корзине нет совпадений с целевыми товарами (позиций в корзине: ${cartState.items.size}). Официальное приложение не открывается."
                }
                CartVerificationSummary(
                    matchedProducts = matched,
                    missingProducts = missing,
                    canOpenOfficialApp = canOpen,
                    reason = reason
                )
            }
        }
    }

    private fun matchesTransferItem(target: TransferCartItem, line: CartLineItem): Boolean {
        if (!line.productId.isNullOrBlank() && line.productId.equals(target.productId, ignoreCase = true)) {
            return true
        }
        if (target.matchKeywords.isEmpty()) return false
        val normalizedName = line.name.lowercase().replace('ё', 'е')
        return target.matchKeywords.all { kw ->
            normalizedName.contains(kw.lowercase().replace('ё', 'е'))
        }
    }

    private fun matchesProduct(target: ProductItem, line: CartLineItem): Boolean {
        if (!line.productId.isNullOrBlank() && line.productId.equals(target.id, ignoreCase = true)) {
            return true
        }
        if (target.matchKeywords.isEmpty()) return false
        val normalizedName = line.name.lowercase().replace('ё', 'е')
        return target.matchKeywords.all { kw ->
            normalizedName.contains(kw.lowercase().replace('ё', 'е'))
        }
    }
}
