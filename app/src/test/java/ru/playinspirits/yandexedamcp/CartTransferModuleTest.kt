package ru.playinspirits.yandexedamcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.playinspirits.yandexedamcp.transfer.TransferCartItem

class CartTransferModuleTest {

    @Test
    fun `fromGroceryOffer builds URL from store_point and offer_id when product_url missing`() {
        val item = TransferCartItem.fromGroceryOffer(
            offerId = "4a70e515-c2ec-4931-9897-74dc01f15c11",
            title = "Батон Хлебный дом Звёздный 350 г",
            placeSlug = "pyatyorochka_lswmj",
            storeName = "Пятёрочка",
            productUrl = null,
            quantity = 2
        )

        assertEquals(
            "https://eda.yandex.ru/retail/pyatyorochka_lswmj/product/4a70e515-c2ec-4931-9897-74dc01f15c11",
            item.url
        )
        assertEquals(2, item.quantity)
        assertEquals(listOf("батон", "хлебный"), item.matchKeywords)
    }

    @Test
    fun `fromGroceryOffer preserves explicit eda yandex ru productUrl`() {
        val explicitUrl = "https://eda.yandex.ru/retail/magnit_celevaya/product/milk-1/11111111-2222-3333-4444-555555555555"
        val item = TransferCartItem.fromGroceryOffer(
            offerId = "11111111-2222-3333-4444-555555555555",
            title = "Молоко 3.2%",
            placeSlug = "magnit_celevaya",
            storeName = "Магнит",
            productUrl = explicitUrl,
            quantity = 1
        )
        assertEquals(explicitUrl, item.url)
    }

    @Test
    fun `evaluateCartRequest enforces requested quantity and rejects empty keywords`() {
        val itemQty2 = TransferCartItem(
            productId = "id-milk-1",
            title = "Молоко 1 л",
            placeSlug = "magnit_celevaya",
            storeName = "Магнит",
            url = "https://eda.yandex.ru/retail/magnit_celevaya/product/id-milk-1",
            quantity = 2,
            matchKeywords = emptyList()
        )
        val itemOther = TransferCartItem(
            productId = "id-bread-2",
            title = "Хлеб",
            placeSlug = "magnit_celevaya",
            storeName = "Магнит",
            url = "https://eda.yandex.ru/retail/magnit_celevaya/product/id-bread-2",
            quantity = 1,
            matchKeywords = emptyList()
        )

        val partialState = CartReadState.ItemsRead(
            items = listOf(
                CartLineItem(name = "Чужой товар", productId = "other-id", quantity = 5),
                CartLineItem(name = "Молоко 1 л", productId = "id-milk-1", quantity = 1)
            ),
            route = "https://eda.yandex.ru/cart"
        )
        val partialSummary = TransferValidator.evaluateCartRequest(listOf(itemQty2, itemOther), partialState)
        assertFalse(partialSummary.canOpenOfficialApp)
        assertEquals(0, partialSummary.matchedProducts.size)

        val fullState = CartReadState.ItemsRead(
            items = listOf(
                CartLineItem(name = "Молоко 1 л", productId = "id-milk-1", quantity = 2)
            ),
            route = "https://eda.yandex.ru/cart"
        )
        val fullSummary = TransferValidator.evaluateCartRequest(listOf(itemQty2, itemOther), fullState)
        assertTrue(fullSummary.canOpenOfficialApp)
        assertEquals(1, fullSummary.matchedProducts.size)
        assertEquals(2, fullSummary.matchedProducts["id-milk-1"]?.quantity)
    }
}
