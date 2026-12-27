package ru.playinspirits.yandexedamcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import ru.playinspirits.yandexedamcp.chat.ChatProductCard
import ru.playinspirits.yandexedamcp.chat.GroceryGatewayClient
import ru.playinspirits.yandexedamcp.chat.MoneyFormatter
import ru.playinspirits.yandexedamcp.chat.StoreBasket

class ChatModelsAndPricingTest {

    @Test
    fun dynamicKopeckRecalculationAndUnconfirmedDelivery() {
        val steak = ChatProductCard(
            id = "s1",
            offerId = "d10657b8-f956-4d0d-9a79-5f4e32a8e9ad",
            name = "Стейк Мираторг 280 г",
            store = "Магнит",
            storePoint = "magnit_celevaya",
            unitPriceKop = 25000,
            packs = 2,
            amount = 280,
            unit = "g",
            imageUrl = "https://avatars.mds.yandex.net/get-eda/test.jpg",
            productUrl = "https://eda.yandex.ru/retail/magnit_celevaya/product/steak/d10657b8-f956-4d0d-9a79-5f4e32a8e9ad",
            promoCondition = null
        )
        val soda = ChatProductCard(
            id = "d1",
            offerId = "9e7bc2bb-37a4-493a-b65d-14334afb640a",
            name = "Лимонад Черноголовка 2 л",
            store = "Магнит",
            storePoint = "magnit_celevaya",
            unitPriceKop = 14600,
            packs = 1,
            amount = 2000,
            unit = "ml",
            imageUrl = null,
            productUrl = null,
            promoCondition = null
        )
        val basket = StoreBasket(
            store = "Магнит",
            isSplit = false,
            placeSlug = "magnit_celevaya",
            deliveryKop = null,
            feesKop = null,
            budgetKop = 100000,
            unknownFields = listOf("delivery", "fees"),
            items = mutableListOf(steak, soda)
        )

        assertEquals(64600, basket.dynamicSubtotalKop())
        assertNull(basket.dynamicConfirmedTotalKop())
        assertEquals(35400, basket.dynamicRemainingBudgetKop())
        assertEquals("280 г", steak.formattedWeight())
        assertEquals("2 л", soda.formattedWeight())
        assertEquals("646 ₽", MoneyFormatter.formatKop(64600))

        // Dynamic quantity update recalculates immediately in kopecks
        steak.packs = 3
        assertEquals(89600, basket.dynamicSubtotalKop())
        assertEquals(10400, basket.dynamicRemainingBudgetKop())

        // CartTransferEngine compatibility preserved
        val transfer = steak.toTransferItem()
        assertEquals("d10657b8-f956-4d0d-9a79-5f4e32a8e9ad", transfer.productId)
        assertEquals("magnit_celevaya", transfer.placeSlug)
        assertEquals(3, transfer.quantity)
    }

    @Test
    fun endpointValidationAllowsLanHttpAndRequiresHttpsForRemoteVps() {
        assertNull(GroceryGatewayClient.validateEndpointUrl("http://10.0.2.2:8765"))
        assertNull(GroceryGatewayClient.validateEndpointUrl("http://192.168.1.42:8765"))
        assertNull(GroceryGatewayClient.validateEndpointUrl("https://grocery.example.com"))
        assertNotNull(GroceryGatewayClient.validateEndpointUrl("http://grocery.example.com"))
        assertNotNull(GroceryGatewayClient.validateEndpointUrl("http://8.8.8.8:8765"))
    }

    @Test
    fun jsonNullFieldsDoNotBecomeLiteralNullString() {
        val raw = org.json.JSONObject(
            """{"id":"p1","offer_id":"o1","name":"Стейк","store":"Пятёрочка","store_point":"paterocka","unit_price_kop":27500,"packs":1,"amount":400,"unit":"g","image_url":null,"product_url":null,"promo_condition":null}"""
        )
        val card = ChatProductCard.fromJson(raw)
        assertNull(card.promoCondition)
        assertNull(card.imageUrl)
        assertNull(card.productUrl)
    }

    @Test
    fun warningFormatterTranslatesCodesAndShowsMissingItemsWithoutDuplicates() {
        val lines = ru.playinspirits.yandexedamcp.chat.WarningFormatter.formatWarningLines(
            warnings = listOf(
                "split_basket",
                "delivery_fees_unconfirmed",
                "below_store_minimum:Магнит:50000",
                "stale_observation_allowed:abc"
            ),
            missingItems = listOf("манго", "авокадо", "манго")
        )
        assertEquals(
            listOf(
                "Корзина разделена между несколькими магазинами",
                "Доставка и сервисный сбор не подтверждены — проверьте в Яндекс Еде",
                "Сумма ниже минимального заказа в «Магнит» (500 ₽)",
                "Используются не самые свежие данные о цене",
                "Не найдено: манго, авокадо"
            ),
            lines
        )

        val dedup = ru.playinspirits.yandexedamcp.chat.WarningFormatter.formatWarningLines(
            warnings = listOf("Не найдено: манго"),
            missingItems = listOf("манго")
        )
        assertEquals(listOf("Не найдено: манго"), dedup)
    }

    @Test
    fun storeBasketEstimatesServiceFeeAndRoundTripsPreviewFlag() {
        val item = ChatProductCard(
            id = "p1", offerId = "o1", name = "Сыр", store = "Магнит",
            storePoint = "magnit", unitPriceKop = 20000, packs = 5,
            amount = 200, unit = "g", imageUrl = null, productUrl = null, promoCondition = null
        )
        val basket = StoreBasket(
            store = "Магнит", isSplit = false, placeSlug = "magnit",
            deliveryKop = 14900, feesKop = null, budgetKop = 150000,
            unknownFields = listOf("fees"), items = mutableListOf(item),
            estimatedFeesKop = 5000, estimatedTotalKop = 119900
        )
        // 5% of 1000 RUB = 50 RUB
        assertEquals(100000, basket.dynamicSubtotalKop())
        assertEquals(5000, basket.dynamicEstimatedFeesKop())
        assertEquals(119900, basket.dynamicEstimatedTotalKop())
        assertNull(basket.dynamicConfirmedTotalKop())

        // Clamp lower bound 29 RUB
        item.packs = 1
        assertEquals(2900, basket.dynamicEstimatedFeesKop())
        // Clamp upper bound 99 RUB
        item.packs = 15
        assertEquals(9900, basket.dynamicEstimatedFeesKop())

        val msg = ru.playinspirits.yandexedamcp.chat.ChatMessage(
            id = "m1", isUser = false, text = "Превью",
            missingItems = listOf("руккола"),
            baskets = listOf(basket),
            isFinalizePreview = true
        )
        val parsed = ru.playinspirits.yandexedamcp.chat.ChatMessage.fromJson(msg.toJson())
        assertEquals(listOf("руккола"), parsed.missingItems)
        assertEquals(true, parsed.isFinalizePreview)
        assertEquals(5000, parsed.baskets[0].estimatedFeesKop)
        assertEquals(119900, parsed.baskets[0].estimatedTotalKop)
    }

    @Test
    fun storeBasketChipLabelShowsConfirmedOrEstimatedTotalWhenDeliveryKnown() {
        val item = ChatProductCard(
            id = "p1", offerId = "o1", name = "Стейк", store = "Магнит",
            storePoint = "magnit", unitPriceKop = 43200, packs = 1,
            amount = 200, unit = "g", imageUrl = null, productUrl = null, promoCondition = null
        )
        val confirmed = StoreBasket(
            store = "Магнит", isSplit = false, placeSlug = "magnit",
            deliveryKop = 5900, feesKop = 2900, budgetKop = null,
            unknownFields = emptyList(), items = mutableListOf(item)
        )
        assertEquals("Магнит · 520 ₽", confirmed.formatChipLabel())

        val deliveryOnly = confirmed.copy(feesKop = null, unknownFields = listOf("fees"))
        assertEquals("Магнит · ~520 ₽", deliveryOnly.formatChipLabel())

        val goodsOnly = confirmed.copy(deliveryKop = null, feesKop = null, unknownFields = listOf("delivery", "fees"))
        assertEquals("Магнит · 432 ₽", goodsOnly.formatChipLabel())
    }
}
