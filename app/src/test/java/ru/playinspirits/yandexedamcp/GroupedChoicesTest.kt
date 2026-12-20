package ru.playinspirits.yandexedamcp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import ru.playinspirits.yandexedamcp.chat.*

class GroupedChoicesTest {
    private val cfg = GatewayConfig("https://127.0.0.1:8765", "test-token", "c".repeat(64), AiProvider.LOCAL)

    private fun group(id: String, option: String?): JSONObject {
        val options = JSONArray()
        if (option != null) options.put(JSONObject().put("option_id", option).put("id", "sku-$option")
            .put("offer_id", "offer-$option").put("name", "Товар $option").put("store", "Магазин")
            .put("unit_price_kop", 12000).put("packs", 1).put("amount", 250).put("unit", "g")
            .put("image_url", "https://example.invalid/photo.png"))
        return JSONObject().put("group_id", id).put("label", "Группа $id").put("quantity", 1)
            .put("by", "packs").put("required", true).put("options", options)
    }

    private fun response(second: String? = "b") = JSONObject()
        .put("ok", true).put("status", if (second != null) "options" else "no_match")
        .put("dialog_id", "dialog").put("plan_id", "plan").put("plan_revision", 1)
        .put("provider", "local").put("baskets", JSONArray())
        .put("groups", JSONArray().put(group("food", "a")).put(group("drink", second)))

    private fun panel(second: String? = "b"): ChoicePanel {
        val response = GroceryGatewayClient.parseChatResponseJson(response(second), 200, AiProvider.LOCAL)
        assertTrue(response.ok)
        assertFalse(response.hasDraftField)
        assertTrue(response.baskets.isEmpty())
        return ChoicePanel.new(checkNotNull(response.choicePlan), cfg)
    }

    @Test fun onlyLastRadioBuildsOneFinalRequest() {
        val first = panel().select("food", "a")
        assertNull(first.request())
        val final = first.select("drink", "b") { "same-key" }
        val body = checkNotNull(final.request()).toJson()
        assertEquals("same-key", body.optString("idempotency_key"))
        assertEquals(2, body.optJSONArray("selections")?.length())
        assertFalse(body.has("provider"))
        assertFalse(body.has("draft"))
        assertEquals(final, final.select("drink", "b") { error("Cannot create a second key") })
    }

    @Test fun missingGroupAndWrongOptionCannotSubmit() {
        val state = panel(second = null).select("food", "a").select("drink", "out-of-catalog")
        assertEquals(ChoicePhase.CHOOSING, state.phase)
        assertNull(state.request())
    }

    @Test fun restorationDoesNotSendAndRetryUsesIdenticalKeyAndChoices() {
        val state = panel().select("food", "a").select("drink", "b") { "persist-this" }
        val message = ChatMessage("m", false, "Выберите", choicePanel = state)
        val restored = checkNotNull(ChatMessage.fromJson(JSONObject(message.toJson().toString())).choicePanel)
        assertEquals(ChoicePhase.RETRYABLE, restored.phase)
        assertNull(restored.request())
        assertEquals(state.request(), restored.retry().request())
        assertFalse(restored.matches(cfg.copy(aiProvider = AiProvider.GEMINI)))
        assertFalse(restored.matches(cfg.copy(baseUrl = "https://127.0.0.2:8765")))
    }

    @Test fun groupedResponseRejectsInjectedBasketOrDraft() {
        val withDraft = response().put("draft", JSONArray())
        val parsed = GroceryGatewayClient.parseChatResponseJson(withDraft, 200, AiProvider.LOCAL)
        assertFalse(parsed.ok)
        assertNull(parsed.choicePlan)
        val withBasket = response().put("baskets", JSONArray().put(JSONObject()))
        assertFalse(GroceryGatewayClient.parseChatResponseJson(withBasket, 200, AiProvider.LOCAL).ok)
    }

    @Test fun groupedEndpointsRefusePlainHttpBeforeConnecting() {
        val plain = cfg.copy(baseUrl = "http://127.0.0.1:8765")
        val client = GroceryGatewayClient()
        assertEquals("https_required", client.sendMessage(plain, "помидоры и огурцы", groupedChoices = true).errorCode)
        val request = checkNotNull(panel().select("food", "a").select("drink", "b").request())
        assertEquals("invalid_config", client.finalizeChoices(plain, request).status)
    }


    private class FixtureConnection(raw: String, private val code: Int, private val reply: JSONObject) :
        HttpURLConnection(URI(raw).toURL()) {
        val sent = ByteArrayOutputStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode() = code
        override fun getOutputStream() = sent
        override fun getInputStream() = ByteArrayInputStream(reply.toString().toByteArray(Charsets.UTF_8))
        override fun getErrorStream() = inputStream
    }

    @Test fun oldGatewayOnlyReceivesHealthAndOrdinaryChatIsStillUsable() {
        val calls = mutableListOf<FixtureConnection>()
        val client = GroceryGatewayClient { raw, _ ->
            val result = if (raw.endsWith("/health")) JSONObject().put("ok", true)
                else JSONObject().put("ok", true).put("reply", "Обычный чат")
            FixtureConnection(raw, 200, result).also { calls.add(it) }
        }
        val denied = client.sendMessage(cfg, "говядина и йогурт", dialogId = "dialog", groupedChoices = true)
        assertFalse(denied.ok)
        assertEquals("grouped_gateway_unsupported", denied.errorCode)
        assertEquals(listOf("/health"), calls.map { it.url.path })
        assertEquals("GET", calls.single().requestMethod)
        assertEquals(0, calls.single().sent.size())
        assertFalse(calls.single().instanceFollowRedirects)
        assertTrue(client.sendMessage(cfg, "обычный запрос").ok)
        assertEquals("/api/v1/chat", calls.last().url.path)
    }

    @Test fun matchingGatewayUsesDedicatedVoiceRouteNeverLegacyUnderDowngrade() {
        val calls = mutableListOf<FixtureConnection>()
        var voiceFound = true
        val health = JSONObject().put("ok", true).put("capabilities", JSONObject().put("grouped_choices", 1))
        val client = GroceryGatewayClient { raw, _ ->
            val preflight = raw.endsWith("/health")
            val result = if (preflight) health else if (voiceFound) response() else JSONObject().put("ok", false)
            FixtureConnection(raw, if (preflight || voiceFound) 200 else 404, result).also { calls.add(it) }
        }
        val ok = client.sendMessage(cfg, "говядина и йогурт", dialogId = "dialog", groupedChoices = true)
        assertNotNull(ok.choicePlan)
        assertEquals(listOf("/health", "/api/v1/choices/voice"), calls.map { it.url.path })
        val request = JSONObject(calls[1].sent.toString(Charsets.UTF_8.name()))
        assertEquals("говядина и йогурт", request.optString("message"))
        assertFalse(request.has("draft_items"))
        assertFalse(request.has("history"))
        assertFalse(calls[1].instanceFollowRedirects)
        calls.clear()
        voiceFound = false
        assertFalse(client.sendMessage(cfg, "говядина и йогурт", dialogId = "dialog", groupedChoices = true).ok)
        assertEquals(listOf("/health", "/api/v1/choices/voice"), calls.map { it.url.path })
    }

}
