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
}
