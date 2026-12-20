package ru.playinspirits.yandexedamcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferValidatorTest {

    @Test
    fun rejectsGoToCartButtonEvenInsideCard() {
        val navCartButton = ButtonCandidate(
            text = "Корзина Перейти в корзину",
            ariaLabel = "Корзина Перейти в корзину",
            testId = "cart-button",
            href = "/cart",
            insideProductCard = true,
            insideNavigation = false
        )
        assertFalse(TransferValidator.isValidAddButton(navCartButton))
    }

    @Test
    fun rejectsCartButtonInNavigationBar() {
        val headerCart = ButtonCandidate(
            text = "В корзину",
            ariaLabel = "В корзину",
            testId = "",
            href = "",
            insideProductCard = true,
            insideNavigation = true
        )
        assertFalse(TransferValidator.isValidAddButton(headerCart))
    }

    @Test
    fun rejectsCheckoutAndLoginButtons() {
        val checkout = ButtonCandidate(
            text = "Оформить заказ",
            ariaLabel = "",
            testId = "checkout-submit",
            href = "/checkout",
            insideProductCard = true,
            insideNavigation = false
        )
        val login = ButtonCandidate(
            text = "Войти",
            ariaLabel = "",
            testId = "",
            href = "",
            insideProductCard = true,
            insideNavigation = false
        )
        assertFalse(TransferValidator.isValidAddButton(checkout))
        assertFalse(TransferValidator.isValidAddButton(login))
    }

    @Test
    fun rejectsAddButtonOutsideProductCard() {
        val outside = ButtonCandidate(
            text = "Добавить",
            ariaLabel = "Добавить",
            testId = "add-to-cart",
            href = "",
            insideProductCard = false,
            insideNavigation = false
        )
        assertFalse(TransferValidator.isValidAddButton(outside))
    }

    @Test
    fun rejectsRecommendationMiniCardButton() {
        val recCardBtn = ButtonCandidate(
            text = "В корзину",
            ariaLabel = "",
            testId = "product-card-v2-counter-increase-btn",
            href = "",
            insideProductCard = true,
            insideNavigation = false
        )
        assertFalse(TransferValidator.isValidAddButton(recCardBtn))
    }

    @Test
    fun acceptsValidProductCardAddButtons() {
        val byTestId = ButtonCandidate(
            text = "Добавить 89 ₽",
            ariaLabel = "",
            testId = "product-full-card-add-to-cart",
            href = "",
            insideProductCard = true,
            insideNavigation = false
        )
        val byText = ButtonCandidate(
            text = "В корзину 129 ₽",
            ariaLabel = "",
            testId = "",
            href = "",
            insideProductCard = true,
            insideNavigation = false
        )
        val byPriceBeforeText = ButtonCandidate(
            text = "89 ₽ Добавить",
            ariaLabel = "",
            testId = "",
            href = "",
            insideProductCard = true,
            insideNavigation = false
        )
        assertTrue(TransferValidator.isValidAddButton(byTestId))
        assertTrue(TransferValidator.isValidAddButton(byText))
        assertTrue(TransferValidator.isValidAddButton(byPriceBeforeText))
    }

    @Test
    fun evaluatesCartDistinguishingEmptyUnreadableAndMatched() {
        val emptySummary = TransferValidator.evaluateCart(
            ProductCatalog.items,
            CartReadState.Empty("https://eda.yandex.ru/cart", "пусто")
        )
        assertFalse(emptySummary.canOpenOfficialApp)
        assertTrue(emptySummary.reason.contains("пуста"))

        val unreadableSummary = TransferValidator.evaluateCart(
            ProductCatalog.items,
            CartReadState.Unreadable("https://eda.yandex.ru/cart", "Укажите адрес")
        )
        assertFalse(unreadableSummary.canOpenOfficialApp)
        assertTrue(unreadableSummary.reason.contains("не прочитана"))

        val mismatchedSummary = TransferValidator.evaluateCart(
            ProductCatalog.items,
            CartReadState.ItemsRead(
                listOf(CartLineItem("Сок апельсиновый", "00000000-0000-0000-0000-000000000001", 1)),
                "https://eda.yandex.ru/retail/paterocka"
            )
        )
        assertFalse(mismatchedSummary.canOpenOfficialApp)

        val matchedSummary = TransferValidator.evaluateCart(
            ProductCatalog.items,
            CartReadState.ItemsRead(
                listOf(
                    CartLineItem("Молоко Станция Молочная", null, 1),
                    CartLineItem("Батон", "4a70e515-c2ec-4931-9897-74dc01f15c11", 2)
                ),
                "https://eda.yandex.ru/retail/paterocka"
            )
        )
        assertTrue(matchedSummary.canOpenOfficialApp)
        assertEquals(2, matchedSummary.matchedProducts.size)
        assertEquals(4, matchedSummary.missingProducts.size)
    }

    @Test
    fun urlGuardBlocksAuthAndCaptchaAndAllowsRetailProduct() {
        assertFalse(UrlGuard.isAllowedAutomationUrl("https://passport.yandex.ru/auth"))
        assertFalse(UrlGuard.isAllowedAutomationUrl("https://eda.yandex.ru/showcaptcha?cc=1"))
        assertTrue(UrlGuard.isAuthUrl("https://id.yandex.ru/"))
        assertTrue(UrlGuard.isCaptchaUrl("https://eda.yandex.ru/showcaptcha"))
        assertTrue(UrlGuard.isAllowedAutomationUrl(ProductCatalog.items.first().url))
        assertEquals("paterocka", UrlGuard.extractPlaceSlug(ProductCatalog.items.first().url))
    }

    @Test
    fun detectsAddressMissingPrompt() {
        assertTrue(TransferValidator.isAddressMissingText("Укажите адрес доставки"))
        assertTrue(TransferValidator.isAddressMissingText("Куда доставить?"))
        assertFalse(TransferValidator.isAddressMissingText("Архивная улица, 4"))
    }
}
