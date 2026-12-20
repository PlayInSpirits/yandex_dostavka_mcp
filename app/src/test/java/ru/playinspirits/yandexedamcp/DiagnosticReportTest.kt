package ru.playinspirits.yandexedamcp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticReportTest {

    @Test
    fun sanitizeTextMasksSecretsAndPersonalData() {
        val dirty = "Cookie: Session_id=abc123; Authorization: Bearer secret.jwt.token; password=qwerty; user@example.com; +7 999 123-45-67"
        val clean = DiagnosticReportBuilder.sanitizeText(dirty)
        assertFalse(clean.contains("abc123"))
        assertFalse(clean.contains("secret.jwt.token"))
        assertFalse(clean.contains("qwerty"))
        assertFalse(clean.contains("user@example.com"))
        assertFalse(clean.contains("123-45-67"))
        assertTrue(clean.contains("[REDACTED]"))
    }

    @Test
    fun sanitizeTextPreservesProductUuidsAndAppVersions() {
        val text = "id=4a70e515-c2ec-4931-9897-74dc01f15c11 v26.30.1 (123456)"
        val clean = DiagnosticReportBuilder.sanitizeText(text)
        assertEquals(text, clean)
    }

    @Test
    fun buildsValidMachineReadableJsonReport() {
        val report = BenchmarkReport(
            generatedAtIso = "2026-12-17T02:30:00Z",
            appVersionName = "0.3.0",
            appVersionCode = 3,
            androidSdkInt = 35,
            androidRelease = "15",
            deviceModel = "Test Device",
            authState = "AUTHORIZED",
            addressState = "Архивная улица, 4",
            storeName = "Пятёрочка",
            placeSlug = "paterocka",
            testedProductId = ProductCatalog.BENCHMARK_ITEM.id,
            testedProductTitle = ProductCatalog.BENCHMARK_ITEM.title,
            testedProductUrl = ProductCatalog.BENCHMARK_ITEM.url,
            methods = listOf(
                MethodReport(
                    id = "dom_product_card_click",
                    name = "Клик по карточке",
                    status = "FAILED",
                    durationMs = 1520L,
                    cartBefore = CartSnapshotReport("EMPTY", "https://eda.yandex.ru/retail/paterocka", emptyList(), "пусто"),
                    actions = listOf("open card", "click add"),
                    urlsVisited = listOf("https://eda.yandex.ru/retail/paterocka/product/123?secret=1"),
                    networkEvents = listOf(
                        NetworkEvent(1700000000L, "POST", "/api/v1/cart", 403, true, listOf("error"), "HTTP 403")
                    ),
                    domElements = listOf("[data-testid=product-full-card-add-to-cart]"),
                    jsResults = listOf("{\"state\":\"CLICKED\"}"),
                    errors = emptyList(),
                    cartAfter = CartSnapshotReport("EMPTY", "https://eda.yandex.ru/retail/paterocka", emptyList(), "пусто"),
                    probableCause = "HTTP 403 при добавлении"
                ),
                MethodReport(
                    id = "direct_http_cart_api",
                    name = "Прямой HTTP API",
                    status = "BLOCKED",
                    durationMs = 0L,
                    cartBefore = null,
                    actions = listOf("Не выполнялся"),
                    urlsVisited = emptyList(),
                    networkEvents = emptyList(),
                    domElements = emptyList(),
                    jsResults = emptyList(),
                    errors = emptyList(),
                    cartAfter = null,
                    probableCause = "Заблокировано политикой безопасности и SmartCaptcha"
                )
            )
        )

        val jsonStr = DiagnosticReportBuilder.toJsonString(report)
        val parsed = JSONObject(jsonStr)

        assertEquals("1.0", parsed.getString("schemaVersion"))
        assertEquals("0.3.0", parsed.getJSONObject("environment").getString("appVersionName"))
        assertEquals(ProductCatalog.BENCHMARK_ITEM.id, parsed.getJSONObject("testedProduct").getString("id"))

        val methods = parsed.getJSONArray("methods")
        assertEquals(2, methods.length())
        assertEquals("FAILED", methods.getJSONObject(0).getString("status"))
        assertEquals("BLOCKED", methods.getJSONObject(1).getString("status"))
        // Query-параметры в URL должны быть отрезаны
        assertEquals(
            "https://eda.yandex.ru/retail/paterocka/product/123",
            methods.getJSONObject(0).getJSONArray("urlsVisited").getString(0)
        )
        assertTrue(parsed.getString("compactSummary").contains("direct_http_cart_api: BLOCKED"))
    }
}
