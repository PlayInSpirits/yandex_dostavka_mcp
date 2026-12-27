package ru.playinspirits.yandexedamcp.chat

import org.json.JSONArray
import org.json.JSONObject
import ru.playinspirits.yandexedamcp.transfer.TransferCartItem

enum class AiProvider(val wireValue: String, val displayLabel: String) {
    GEMINI("gemini", "Google Gemini API"),
    LOCAL("local", "Локальная LLM (ПК)");

    companion object {
        fun fromWire(raw: String?): AiProvider {
            val clean = raw?.trim()?.lowercase()
            return values().firstOrNull { it.wireValue == clean } ?: GEMINI
        }
    }
}

enum class TransferStatus(val wireValue: String) {
    NONE("NONE"),
    PARTIAL("PARTIAL"),
    FULL_CONFIRMED("FULL_CONFIRMED");

    companion object {
        fun fromWire(raw: String?): TransferStatus {
            val clean = raw?.trim()?.uppercase()
            return values().firstOrNull { it.wireValue == clean } ?: NONE
        }
    }
}

data class HistoryTurn(
    val role: String,
    val text: String
)

internal fun JSONObject.optCleanString(key: String): String? {
    if (isNull(key)) return null
    val raw = optString(key, "").trim()
    return if (raw.isEmpty() || raw.equals("null", ignoreCase = true)) null else raw
}

data class GatewayConfig(
    val baseUrl: String,
    val bearerToken: String,
    val tlsPinSha256: String = "",
    val aiProvider: AiProvider = AiProvider.GEMINI
) {
    val isConfigured: Boolean
        get() = baseUrl.isNotBlank() && bearerToken.isNotBlank()
}

data class DraftItem(
    val id: String = "",
    val offerId: String = "",
    val name: String = "",
    val query: String = "",
    val quantity: Int = 1,
    val store: String = "",
    val storePoint: String = "",
    val unitPriceKop: Int? = null,
    val amount: Int? = null,
    val unit: String = "pcs"
) {
    fun toJson(): JSONObject {
        val obj = JSONObject()
        if (id.isNotBlank()) {
            obj.put("id", id)
            obj.put("product_id", id)
        }
        if (offerId.isNotBlank()) obj.put("offer_id", offerId)
        if (name.isNotBlank()) {
            obj.put("name", name)
            obj.put("label", name)
        }
        if (query.isNotBlank()) obj.put("query", query)
        obj.put("quantity", quantity.coerceAtLeast(1))
        obj.put("packs", quantity.coerceAtLeast(1))
        if (store.isNotBlank()) obj.put("store", store)
        if (storePoint.isNotBlank()) obj.put("store_point", storePoint)
        if (unitPriceKop != null) obj.put("unit_price_kop", unitPriceKop)
        if (amount != null) obj.put("amount", amount)
        if (unit.isNotBlank()) obj.put("unit", unit)
        return obj
    }

    companion object {
        fun fromJson(obj: JSONObject): DraftItem {
            val qty = when {
                !obj.isNull("packs") && obj.has("packs") -> obj.optInt("packs", 1)
                !obj.isNull("quantity") && obj.has("quantity") -> obj.optInt("quantity", 1)
                else -> 1
            }.coerceAtLeast(1)
            val resolvedId = obj.optCleanString("product_id") ?: obj.optCleanString("id") ?: ""
            return DraftItem(
                id = resolvedId,
                offerId = obj.optCleanString("offer_id") ?: resolvedId,
                name = obj.optCleanString("name") ?: obj.optCleanString("label") ?: obj.optCleanString("title") ?: "",
                query = obj.optCleanString("query") ?: "",
                quantity = qty,
                store = obj.optCleanString("store") ?: "",
                storePoint = obj.optCleanString("store_point") ?: "",
                unitPriceKop = if (!obj.has("unit_price_kop") || obj.isNull("unit_price_kop")) null else obj.optInt("unit_price_kop"),
                amount = if (!obj.has("amount") || obj.isNull("amount")) null else obj.optInt("amount"),
                unit = obj.optCleanString("unit") ?: "pcs"
            )
        }

        fun fromProductCard(card: ChatProductCard): DraftItem {
            return DraftItem(
                id = card.id,
                offerId = card.offerId,
                name = card.name,
                quantity = card.packs.coerceAtLeast(1),
                store = card.store,
                storePoint = card.storePoint,
                unitPriceKop = card.unitPriceKop,
                amount = card.amount,
                unit = card.unit
            )
        }
    }
}

data class ChatProductCard(
    val id: String,
    val offerId: String,
    val name: String,
    val store: String,
    val storePoint: String,
    val unitPriceKop: Int,
    var packs: Int,
    val amount: Int?,
    val unit: String,
    val imageUrl: String?,
    val productUrl: String?,
    val promoCondition: String?,
    val minPriceKop: Int? = null,
    val maxPriceKop: Int? = null,
    val storesCount: Int = 1
) {
    val lineTotalKop: Int
        get() = unitPriceKop * packs

    fun formattedWeight(): String {
        val a = amount ?: return ""
        return when (unit) {
            "g" -> if (a >= 1000 && a % 100 == 0) "${a / 1000.0} кг".replace(".0 ", " ") else "$a г"
            "ml" -> if (a >= 1000 && a % 100 == 0) "${a / 1000.0} л".replace(".0 ", " ") else "$a мл"
            "pcs" -> "$a шт"
            else -> "$a $unit"
        }
    }

    fun toTransferItem(): TransferCartItem {
        return TransferCartItem.fromGroceryOffer(
            offerId = offerId,
            title = name,
            placeSlug = storePoint.ifBlank { "magnit_celevaya" },
            storeName = store.ifBlank { "Магнит" },
            productUrl = productUrl,
            quantity = packs.coerceAtLeast(1)
        )
    }

    fun toJson(): JSONObject {
        return JSONObject()
            .put("id", id)
            .put("offer_id", offerId)
            .put("name", name)
            .put("store", store)
            .put("store_point", storePoint)
            .put("unit_price_kop", unitPriceKop)
            .put("packs", packs.coerceAtLeast(1))
            .put("amount", amount ?: JSONObject.NULL)
            .put("unit", unit)
            .put("image_url", imageUrl ?: JSONObject.NULL)
            .put("product_url", productUrl ?: JSONObject.NULL)
            .put("promo_condition", promoCondition ?: JSONObject.NULL)
            .put("min_price_kop", minPriceKop ?: JSONObject.NULL)
            .put("max_price_kop", maxPriceKop ?: JSONObject.NULL)
            .put("stores_count", storesCount)
    }

    companion object {
        fun fromJson(obj: JSONObject): ChatProductCard {
            return ChatProductCard(
                id = obj.optString("id", ""),
                offerId = obj.optString("offer_id", obj.optString("id", "")),
                name = obj.optString("name", ""),
                store = obj.optString("store", ""),
                storePoint = obj.optString("store_point", ""),
                unitPriceKop = obj.optInt("unit_price_kop", 0),
                packs = obj.optInt("packs", 1).coerceAtLeast(1),
                amount = if (!obj.has("amount") || obj.isNull("amount")) null else obj.optInt("amount"),
                unit = obj.optString("unit", "pcs"),
                imageUrl = obj.optCleanString("image_url"),
                productUrl = obj.optCleanString("product_url"),
                promoCondition = obj.optCleanString("promo_condition"),
                minPriceKop = if (!obj.has("min_price_kop") || obj.isNull("min_price_kop")) null else obj.optInt("min_price_kop"),
                maxPriceKop = if (!obj.has("max_price_kop") || obj.isNull("max_price_kop")) null else obj.optInt("max_price_kop"),
                storesCount = obj.optInt("stores_count", 1).coerceAtLeast(1)
            )
        }
    }
}

data class StoreBasket(
    val store: String,
    val isSplit: Boolean,
    val placeSlug: String,
    val deliveryKop: Int?,
    val feesKop: Int?,
    val budgetKop: Int?,
    val unknownFields: List<String>,
    val items: MutableList<ChatProductCard>,
    val estimatedFeesKop: Int? = null,
    val estimatedTotalKop: Int? = null
) {
    /** Dynamically calculated subtotal in exact integer kopecks whenever quantities change. */
    fun dynamicSubtotalKop(): Int = items.sumOf { it.lineTotalKop }

    /** Reference Yandex Eda service fee estimate (~5%, clamped 29..99 RUB) matching server logic. */
    fun dynamicEstimatedFeesKop(): Int {
        if (feesKop != null) return feesKop
        val sub = dynamicSubtotalKop()
        if (sub <= 0) return estimatedFeesKop ?: 0
        val raw = (sub * 500 + 5000) / 10000
        return raw.coerceIn(2900, 9900)
    }

    /** Exact total only when delivery & fees are confirmed; null otherwise (never fabricated). */
    fun dynamicConfirmedTotalKop(): Int? {
        if (deliveryKop == null || feesKop == null) return null
        return dynamicSubtotalKop() + deliveryKop + feesKop
    }

    /** Estimated total when delivery is confirmed but service fee is not yet confirmed. */
    fun dynamicEstimatedTotalKop(): Int? {
        val del = deliveryKop ?: return null
        return dynamicSubtotalKop() + del + dynamicEstimatedFeesKop()
    }

    /** Store chip label showing confirmed or estimated total (including delivery and ~5% fee) when available. */
    fun formatChipLabel(): String {
        val confirmed = dynamicConfirmedTotalKop()
        if (confirmed != null) return "$store · ${MoneyFormatter.formatKop(confirmed)}"
        val est = if (deliveryKop != null) dynamicEstimatedTotalKop() else null
        if (est != null) return "$store · ~${MoneyFormatter.formatKop(est)}"
        return "$store · ${MoneyFormatter.formatKop(dynamicSubtotalKop())}"
    }

    fun dynamicRemainingBudgetKop(): Int? {
        val b = budgetKop ?: return null
        val known = dynamicConfirmedTotalKop() ?: (deliveryKop?.let { dynamicSubtotalKop() + it } ?: dynamicSubtotalKop())
        return b - known
    }

    fun toJson(): JSONObject {
        val unkArr = JSONArray()
        unknownFields.forEach { unkArr.put(it) }
        val itemsArr = JSONArray()
        items.forEach { itemsArr.put(it.toJson()) }
        return JSONObject()
            .put("store", store)
            .put("is_split", isSplit)
            .put("place_slug", placeSlug)
            .put("delivery_kop", deliveryKop ?: JSONObject.NULL)
            .put("fees_kop", feesKop ?: JSONObject.NULL)
            .put("estimated_fees_kop", estimatedFeesKop ?: JSONObject.NULL)
            .put("estimated_total_kop", estimatedTotalKop ?: JSONObject.NULL)
            .put("budget_kop", budgetKop ?: JSONObject.NULL)
            .put("unknown_fields", unkArr)
            .put("items", itemsArr)
    }

    companion object {
        fun fromJson(obj: JSONObject): StoreBasket {
            val itemsArr = obj.optJSONArray("items") ?: JSONArray()
            val items = mutableListOf<ChatProductCard>()
            for (i in 0 until itemsArr.length()) {
                val itObj = itemsArr.optJSONObject(i) ?: continue
                items.add(ChatProductCard.fromJson(itObj))
            }
            val unkArr = obj.optJSONArray("unknown_fields") ?: JSONArray()
            val unk = mutableListOf<String>()
            for (i in 0 until unkArr.length()) {
                unk.add(unkArr.optString(i))
            }
            return StoreBasket(
                store = obj.optString("store", ""),
                isSplit = obj.optBoolean("is_split", false),
                placeSlug = obj.optString("place_slug", ""),
                deliveryKop = if (!obj.has("delivery_kop") || obj.isNull("delivery_kop")) null else obj.optInt("delivery_kop"),
                feesKop = if (!obj.has("fees_kop") || obj.isNull("fees_kop")) null else obj.optInt("fees_kop"),
                budgetKop = if (!obj.has("budget_kop") || obj.isNull("budget_kop")) null else obj.optInt("budget_kop"),
                unknownFields = unk,
                items = items,
                estimatedFeesKop = if (!obj.has("estimated_fees_kop") || obj.isNull("estimated_fees_kop")) null else obj.optInt("estimated_fees_kop"),
                estimatedTotalKop = if (!obj.has("estimated_total_kop") || obj.isNull("estimated_total_kop")) null else obj.optInt("estimated_total_kop")
            )
        }
    }
}

data class ChatMessage(
    val id: String,
    val isUser: Boolean,
    val text: String,
    val warnings: List<String> = emptyList(),
    val missingItems: List<String> = emptyList(),
    val baskets: List<StoreBasket> = emptyList(),
    val products: List<ChatProductCard> = emptyList(),
    var selectedBasketIndex: Int = 0,
    val isLoading: Boolean = false,
    val choicePanel: ChoicePanel? = null,
    val isChoicePreview: Boolean = false,
    val isFinalizePreview: Boolean = false
) {
    fun toJson(): JSONObject {
        val warningsArr = JSONArray()
        warnings.forEach { warningsArr.put(it) }
        val missingArr = JSONArray()
        missingItems.forEach { missingArr.put(it) }
        val basketsArr = JSONArray()
        baskets.forEach { basketsArr.put(it.toJson()) }
        val productsArr = JSONArray()
        products.forEach { productsArr.put(it.toJson()) }
        return JSONObject()
            .put("id", id)
            .put("is_user", isUser)
            .put("text", text)
            .put("warnings", warningsArr)
            .put("missing_items", missingArr)
            .put("baskets", basketsArr)
            .put("products", productsArr)
            .put("selected_basket_index", selectedBasketIndex)
            .put("choice_panel", choicePanel?.toJson() ?: JSONObject.NULL)
            .put("is_choice_preview", isChoicePreview)
            .put("is_finalize_preview", isFinalizePreview)
    }

    companion object {
        fun fromJson(obj: JSONObject): ChatMessage {
            val warningsArr = obj.optJSONArray("warnings") ?: JSONArray()
            val warnings = mutableListOf<String>()
            for (i in 0 until warningsArr.length()) {
                val w = warningsArr.optString(i, "")
                if (w.isNotBlank()) warnings.add(w)
            }
            val missingArr = obj.optJSONArray("missing_items") ?: JSONArray()
            val missingItems = mutableListOf<String>()
            for (i in 0 until missingArr.length()) {
                val m = missingArr.optString(i, "")
                if (m.isNotBlank()) missingItems.add(m)
            }
            val basketsArr = obj.optJSONArray("baskets") ?: JSONArray()
            val baskets = mutableListOf<StoreBasket>()
            for (i in 0 until basketsArr.length()) {
                basketsArr.optJSONObject(i)?.let { baskets.add(StoreBasket.fromJson(it)) }
            }
            val productsArr = obj.optJSONArray("products") ?: JSONArray()
            val products = mutableListOf<ChatProductCard>()
            for (i in 0 until productsArr.length()) {
                productsArr.optJSONObject(i)?.let { products.add(ChatProductCard.fromJson(it)) }
            }
            val isUser = if (obj.has("is_user")) obj.optBoolean("is_user", false) else obj.optBoolean("isUser", false)
            val selIdx = obj.optInt("selected_basket_index", 0)
            val safeSelIdx = if (baskets.isNotEmpty()) selIdx.coerceIn(0, baskets.lastIndex) else 0
            return ChatMessage(
                id = obj.optCleanString("id") ?: java.util.UUID.randomUUID().toString(),
                isUser = isUser,
                text = obj.optString("text", ""),
                warnings = warnings,
                missingItems = missingItems,
                baskets = baskets,
                products = products,
                selectedBasketIndex = safeSelIdx,
                isLoading = false,
                choicePanel = obj.optJSONObject("choice_panel")?.let { ChoicePanel.fromStorage(it) },
                isChoicePreview = obj.optBoolean("is_choice_preview", false),
                isFinalizePreview = obj.optBoolean("is_finalize_preview", false)
            )
        }
    }
}

object WarningFormatter {
    fun formatWarning(raw: String): String {
        val clean = raw.trim()
        if (clean.isEmpty()) return ""
        return when {
            clean == "split_basket" -> "Корзина разделена между несколькими магазинами"
            clean == "delivery_fees_unconfirmed" -> "Доставка и сервисный сбор не подтверждены — проверьте в Яндекс Еде"
            clean == "quote_unavailable" -> "Расчёт стоимости сейчас недоступен"
            clean == "unconfirmed_promos" -> "Скидки и акции не подтверждены"
            clean == "mixed_areas" -> "Товары из разных районов или филиалов"
            clean == "nothing_requested" -> "Список покупок пуст"
            clean == "basket_not_built" -> "Не удалось собрать корзину"
            clean == "response_truncated" -> "Ответ сокращён из-за большого объёма"
            clean == "response_too_large" -> "Ответ слишком большой для отображения"
            clean == "budget_limit_reached" -> "Достигнут дневной лимит запросов Gemini API"
            clean == "provider_unconfigured" -> "Выбранный провайдер ИИ не настроен на шлюзе"
            clean == "api_error" -> "Ошибка обращения к ИИ через шлюз"
            clean.startsWith("below_store_minimum:") -> {
                val parts = clean.split(":")
                val store = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: "магазине"
                val minKop = parts.getOrNull(2)?.toIntOrNull()
                if (minKop != null) {
                    "Сумма ниже минимального заказа в «$store» (${MoneyFormatter.formatKop(minKop)})"
                } else {
                    "Сумма ниже минимального заказа в «$store»"
                }
            }
            clean.startsWith("duplicate_offer_merged:") -> "Повторяющийся товар объединён"
            clean.startsWith("stale_observation_allowed:") -> "Используются не самые свежие данные о цене"
            clean.startsWith("stock_unverified:") -> "Наличие товара не подтверждено"
            else -> clean
        }
    }

    fun formatWarningLines(warnings: List<String>, missingItems: List<String>): List<String> {
        val lines = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        for (w in warnings) {
            val formatted = formatWarning(w)
            if (formatted.isNotBlank() && seen.add(formatted)) {
                lines.add(formatted)
            }
        }
        val cleanMissing = missingItems.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (cleanMissing.isNotEmpty()) {
            val alreadyMentioned = lines.any { line ->
                val low = line.lowercase()
                low.startsWith("не найдено:") || low.startsWith("нет вариантов для:")
            }
            if (!alreadyMentioned) {
                lines.add("Не найдено: ${cleanMissing.joinToString(", ")}")
            }
        }
        return lines
    }
}

object MoneyFormatter {
    fun formatKop(kop: Int): String {
        val abs = kotlin.math.abs(kop)
        val sign = if (kop < 0) "−" else ""
        return if (abs % 100 == 0) {
            "$sign${abs / 100} ₽"
        } else {
            val rub = abs / 100
            val rem = abs % 100
            "$sign$rub,${rem.toString().padStart(2, '0')} ₽"
        }
    }
}
