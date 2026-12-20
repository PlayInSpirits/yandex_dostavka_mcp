package ru.playinspirits.yandexedamcp

import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class WebViewPipelineInstrumentedTest {

    @get:Rule
    val activityRule = ActivityScenarioRule(MainActivity::class.java)

    @Test
    fun findsStickyBottomAddButtonIgnoresGoToCartAndReadsPassiveCart() {
        val latch = CountDownLatch(1)
        var actionJson: JSONObject? = null
        var cartEmptyJson: JSONObject? = null
        var cartFilledJson: JSONObject? = null
        var clickedGoToCart = false

        val mockHtml = """
            <!doctype html>
            <html>
            <head><meta name="viewport" content="width=device-width, initial-scale=1.0"></head>
            <body style="margin:0;height:1200px;">
              <header>
                <a href="/cart" data-testid="cart-button" onclick="window.__wrongCartClick=true">Корзина Перейти в корзину</a>
              </header>
              <main>
                <section><h1>Батон Хлебный дом Звездный нарезанный 350 г</h1></section>
              </main>
              <div style="position:fixed;left:0;right:0;bottom:0;height:80px;">
                <button id="realAdd" style="width:300px;height:56px;" onclick="window.__added=true">89 ₽ Добавить</button>
              </div>
            </body>
            </html>
        """.trimIndent()

        activityRule.scenario.onActivity { activity ->
            val wv = activity.findViewById<WebView>(R.id.webView)
            wv.stopLoading()
            var handled = false
            wv.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    if (handled || url?.contains("4a70e515") != true) return
                    handled = true
                    wv.evaluateJavascript(DomScriptBuilder.installPassiveNetworkObserverScript()) {
                        wv.evaluateJavascript(
                            "window.__mcpLastCart = { tsMs: Date.now(), sourcePath: '/eats/v1/cart/v2/full-carts', placeSlug: 'pyatyorochka_lswmj', items: [] }; 'ok';"
                        ) {
                            wv.evaluateJavascript(DomScriptBuilder.readCartScript()) { rawEmpty ->
                                cartEmptyJson = parseJsJson(rawEmpty)
                                wv.evaluateJavascript(
                                    DomScriptBuilder.productCardActionScript("4a70e515-c2ec-4931-9897-74dc01f15c11", false)
                                ) { rawAct ->
                                    actionJson = parseJsJson(rawAct)
                                    wv.evaluateJavascript(
                                        "window.__mcpLastCart = { tsMs: Date.now(), sourcePath: '/eats/v1/cart/v2/full-carts', placeSlug: 'pyatyorochka_lswmj', items: [{ name: 'Батон Хлебный дом Звездный нарезанный 350 г', productId: '4a70e515-c2ec-4931-9897-74dc01f15c11', quantity: 1 }] }; Boolean(window.__wrongCartClick);"
                                    ) { rawWrong ->
                                        clickedGoToCart = rawWrong == "true"
                                        wv.evaluateJavascript(DomScriptBuilder.readCartScript()) { rawFilled ->
                                            cartFilledJson = parseJsJson(rawFilled)
                                            latch.countDown()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            wv.loadDataWithBaseURL(
                "https://eda.yandex.ru/retail/paterocka/product/baton-khlebnyi-dom-zvezdnyi-narezka-350g/4a70e515-c2ec-4931-9897-74dc01f15c11",
                mockHtml,
                "text/html",
                "UTF-8",
                null
            )
        }

        assertTrue("WebView test timed out", latch.await(15, TimeUnit.SECONDS))
        assertEquals("EMPTY", cartEmptyJson?.optString("state"))
        assertEquals("CLICKED", actionJson?.optString("state"))
        assertFalse("Must NEVER click 'Корзина Перейти в корзину'", clickedGoToCart)
        assertEquals("ITEMS_READ", cartFilledJson?.optString("state"))
        assertEquals(1, cartFilledJson?.optJSONArray("items")?.length())
    }

    private fun parseJsJson(raw: String?): JSONObject? {
        if (raw.isNullOrBlank() || raw == "null") return null
        val unescaped = JSONObject("{\"v\":$raw}").getString("v")
        return JSONObject(unescaped)
    }
}
