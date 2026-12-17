package ru.playinspirits.yandexedamcp

import android.net.Uri

data class ProductItem(
    val id: String,
    val title: String,
    val url: String,
    val searchQuery: String
) {
    fun searchUrl(): String =
        "${ProductCatalog.STORE_URL}/search?query=${Uri.encode(searchQuery)}"
}

object ProductCatalog {
    const val TARGET_ADDRESS = "Санкт-Петербург, Архивная улица, 4"
    const val STORE_NAME = "Пятёрочка"
    const val STORE_URL = "https://eda.yandex.ru/retail/paterocka"
    const val CART_URL = "https://eda.yandex.ru/cart"

    // 6 реальных карточек товаров из одного магазина (Пятёрочка / paterocka) + детерминированный запрос
    // в том же магазине на случай, если конкретный UUID отсутствует в филиале по адресу пользователя.
    val items: List<ProductItem> = listOf(
        ProductItem(
            id = "a1a68b14-0daa-4c56-90cc-c9a2b5d6cf98",
            title = "1. Молоко «Станция Молочная»",
            url = "https://eda.yandex.ru/retail/paterocka/product/a1a68b14-0daa-4c56-90cc-c9a2b5d6cf98",
            searchQuery = "молоко станция молочная"
        ),
        ProductItem(
            id = "4a70e515-c2ec-4931-9897-74dc01f15c11",
            title = "2. Батон «Хлебный дом» Звёздный, 350 г",
            url = "https://eda.yandex.ru/retail/paterocka/product/baton-khlebnyi-dom-zvezdnyi-narezka-350g/4a70e515-c2ec-4931-9897-74dc01f15c11",
            searchQuery = "батон звездный хлебный дом"
        ),
        ProductItem(
            id = "939569c2-eff1-40da-a165-bb7b5a46f64c",
            title = "3. Яйцо куриное «Красная цена» С0, 10 шт",
            url = "https://eda.yandex.ru/retail/paterocka/product/iaitso-kurinoe-krasnaia-tsena-so-10sht/939569c2-eff1-40da-a165-bb7b5a46f64c",
            searchQuery = "яйцо куриное красная цена"
        ),
        ProductItem(
            id = "9be49d3b-91e3-44ec-82d8-175550e055af",
            title = "4. Сыр (Пятёрочка)",
            url = "https://eda.yandex.ru/retail/paterocka/product/9be49d3b-91e3-44ec-82d8-175550e055af",
            searchQuery = "сыр российский"
        ),
        ProductItem(
            id = "d23ee8d8-0dc2-4e44-a1e0-6a3bbd06da36",
            title = "5. Масло сливочное «Брест-Литовск»",
            url = "https://eda.yandex.ru/retail/paterocka/product/d23ee8d8-0dc2-4e44-a1e0-6a3bbd06da36",
            searchQuery = "масло сливочное брест литовск"
        ),
        ProductItem(
            id = "8dec7f9b-9d33-4dff-aec9-482fd7780f49",
            title = "6. Вода питьевая «Святой Источник»",
            url = "https://eda.yandex.ru/retail/paterocka/product/8dec7f9b-9d33-4dff-aec9-482fd7780f49",
            searchQuery = "вода святой источник"
        )
    )
}
