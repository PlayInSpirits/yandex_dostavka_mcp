package ru.playinspirits.yandexedamcp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.playinspirits.yandexedamcp.chat.AiProvider
import ru.playinspirits.yandexedamcp.chat.DraftItem
import ru.playinspirits.yandexedamcp.chat.GatewayConfig
import ru.playinspirits.yandexedamcp.chat.GroceryGatewayClient
import ru.playinspirits.yandexedamcp.chat.HistoryTurn
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class GatewayClientContractAndSecurityTest {

    private class LocalStubHttpServer(
        private val handler: (method: String, path: String, body: String) -> Pair<Int, String>
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        val port: Int = serverSocket.localPort
        private val thread = Thread {
            while (running.get()) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                try {
                    client.use { sock ->
                        val input = sock.getInputStream()
                        val headerBuf = java.io.ByteArrayOutputStream()
                        var prev3 = 0
                        var prev2 = 0
                        var prev1 = 0
                        while (true) {
                            val b = input.read()
                            if (b == -1) break
                            headerBuf.write(b)
                            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                                break
                            }
                            prev3 = prev2
                            prev2 = prev1
                            prev1 = b
                        }
                        val headerLines = headerBuf.toString(Charsets.UTF_8.name()).split("\r\n")
                        val requestLine = headerLines.firstOrNull().orEmpty()
                        val parts = requestLine.split(" ")
                        val method = parts.getOrNull(0) ?: "GET"
                        val path = parts.getOrNull(1) ?: "/"
                        var contentLength = 0
                        for (line in headerLines.drop(1)) {
                            if (line.lowercase().startsWith("content-length:")) {
                                contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                            }
                        }
                        val bodyBytes = ByteArray(contentLength)
                        var readTotal = 0
                        while (readTotal < contentLength) {
                            val n = input.read(bodyBytes, readTotal, contentLength - readTotal)
                            if (n <= 0) break
                            readTotal += n
                        }
                        val body = String(bodyBytes, 0, readTotal, Charsets.UTF_8)
                        val (code, respBody) = handler(method, path, body)
                        val respBytes = respBody.toByteArray(Charsets.UTF_8)
                        val headers = buildString {
                            append("HTTP/1.1 $code OK\r\n")
                            append("Content-Type: application/json; charset=utf-8\r\n")
                            append("Content-Length: ${respBytes.size}\r\n")
                            append("Connection: close\r\n\r\n")
                        }
                        val out = sock.getOutputStream()
                        out.write(headers.toByteArray(Charsets.UTF_8))
                        out.write(respBytes)
                        out.flush()
                    }
                } catch (_: Exception) {
                }
            }
        }.apply { isDaemon = true; start() }

        override fun close() {
            running.set(false)
            try {
                serverSocket.close()
            } catch (_: Exception) {
            }
            thread.join(1000)
        }
    }

    @Test
    fun clearChatEnforcesTlsPinValidationBeforeConnecting() {
        val hits = AtomicInteger(0)
        val capturedBody = AtomicReference("")
        LocalStubHttpServer { _, _, body ->
            hits.incrementAndGet()
            capturedBody.set(body)
            200 to """{"ok":true,"cleared":true,"dialog_id":"dlg-1"}"""
        }.use { server ->
            val client = GroceryGatewayClient()
            val badPinCfg = GatewayConfig(
                baseUrl = "http://127.0.0.1:${server.port}",
                bearerToken = "secret-token-123",
                tlsPinSha256 = "not-a-valid-64-hex-pin"
            )
            // Invalid pin MUST be rejected before making any HTTP call
            assertFalse(client.clearChat(badPinCfg, dialogId = "dlg-1"))
            assertEquals(0, hits.get())

            // Valid empty pin on localhost allows clearChat and sends dialog_id
            val validCfg = badPinCfg.copy(tlsPinSha256 = "")
            assertTrue(client.clearChat(validCfg, dialogId = "dlg-1"))
            assertEquals(1, hits.get())
            assertEquals("dlg-1", JSONObject(capturedBody.get()).optString("dialog_id"))
        }
    }

    @Test
    fun pinnedHostnameVerifierRequiresExactHostAndPrivateIpOrLoopback() {
        assertTrue(GroceryGatewayClient.isAllowedPinnedHostname("192.168.1.10", "192.168.1.10"))
        assertTrue(GroceryGatewayClient.isAllowedPinnedHostname("10.0.2.2", "10.0.2.2"))
        assertTrue(GroceryGatewayClient.isAllowedPinnedHostname("127.0.0.1", "127.0.0.1"))
        assertTrue(GroceryGatewayClient.isAllowedPinnedHostname("localhost", "LOCALHOST"))

        // Different private IP MUST be rejected (strict binding to exact uri.host)
        assertFalse(GroceryGatewayClient.isAllowedPinnedHostname("192.168.1.10", "192.168.1.11"))
        assertFalse(GroceryGatewayClient.isAllowedPinnedHostname("10.0.2.2", "localhost"))

        // Public IP or external hostname MUST be rejected
        assertFalse(GroceryGatewayClient.isAllowedPinnedHostname("8.8.8.8", "8.8.8.8"))
        assertFalse(GroceryGatewayClient.isAllowedPinnedHostname("evil.example.com", "evil.example.com"))
        assertFalse(GroceryGatewayClient.isAllowedPinnedHostname(null, "127.0.0.1"))
        assertFalse(GroceryGatewayClient.isAllowedPinnedHostname("127.0.0.1", ""))
    }

    @Test
    fun healthParsingAndStatusPillSupportGeminiAndLocalProvidersWithoutAntigravity() {
        val healthJson = JSONObject(
            """
            {
              "ok": true,
              "service": "groceryai_mobile_gateway",
              "db_mode": "personal",
              "tls": true,
              "active_provider": "gemini",
              "providers": {
                "gemini": {"available": true, "configured": true, "model": "gemini-3.5-flash-lite", "reason": null},
                "local": {"available": false, "configured": false, "model": null, "reason": "Локальная LLM пока не подключена"}
              },
              "budget": {
                "daily_requests_used": 3,
                "daily_requests_limit": 100,
                "daily_spend_usd": 0.01,
                "daily_spend_limit_usd": 0.5
              },
              "products": 1450,
              "stores": ["Магнит", "Пятёрочка"]
            }
            """.trimIndent()
        )
        val health = GroceryGatewayClient.parseHealthJson(healthJson)
        assertTrue(health.ok)
        assertTrue(health.tls)
        assertEquals(1450, health.products)
        assertEquals("gemini", health.activeProvider)
        assertTrue(health.geminiProvider.available)
        assertEquals("gemini-3.5-flash-lite", health.geminiProvider.model)
        assertFalse(health.localProvider.available)

        val geminiPill = GroceryGatewayClient.formatHealthStatusPill(health, AiProvider.GEMINI)
        assertTrue(geminiPill.contains("Gemini API"))
        assertTrue(geminiPill.contains("gemini-3.5-flash-lite"))
        assertTrue(geminiPill.contains("лимит 97/100"))
        assertFalse(geminiPill.lowercase().contains("antigravity"))

        val dialogCheck = GroceryGatewayClient.formatDialogHealthCheck(health, AiProvider.GEMINI, hasToken = true)
        assertTrue(dialogCheck.contains("остаток Gemini: 97/100 запр."))

        val localPill = GroceryGatewayClient.formatHealthStatusPill(health, AiProvider.LOCAL)
        assertTrue(localPill.contains("Локальная LLM не настроена"))
        assertFalse(localPill.contains("лимит 97/100"))
        assertFalse(localPill.lowercase().contains("antigravity"))
    }

    @Test
    fun sendMessageSendsProviderDialogIdDraftItemsAndHandlesProviderUnconfiguredWithoutFakingBasket() {
        val capturedPayload = AtomicReference("")
        LocalStubHttpServer { _, _, body ->
            capturedPayload.set(body)
            503 to """
                {
                  "ok": false,
                  "dialog_id": "dlg-abc",
                  "status": "provider_unconfigured",
                  "provider": "local",
                  "model": "",
                  "reply": "",
                  "baskets": [{"store": "FAKE", "items": []}],
                  "error_code": "provider_unconfigured"
                }
            """.trimIndent()
        }.use { server ->
            val client = GroceryGatewayClient()
            val cfg = GatewayConfig(
                baseUrl = "http://127.0.0.1:${server.port}",
                bearerToken = "tok-xyz",
                aiProvider = AiProvider.LOCAL
            )
            val resp = client.sendMessage(
                config = cfg,
                message = "Подбери молоко",
                history = listOf(HistoryTurn("user", "Привет")),
                dialogId = "dlg-abc",
                provider = AiProvider.LOCAL,
                draftItems = listOf(DraftItem(offerId = "off-1", name = "Молоко", quantity = 2))
            )

            // Verify outgoing request contract
            val sent = JSONObject(capturedPayload.get())
            assertEquals("dlg-abc", sent.getString("dialog_id"))
            assertEquals("local", sent.getString("provider"))
            assertEquals("Подбери молоко", sent.getString("message"))
            assertEquals(1, sent.getJSONArray("draft_items").length())
            assertEquals("off-1", sent.getJSONArray("draft_items").getJSONObject(0).getString("offer_id"))

            // Verify error handling: clear Russian message, ZERO faked baskets/products
            assertFalse(resp.ok)
            assertEquals("provider_unconfigured", resp.status)
            assertTrue(resp.baskets.isEmpty())
            assertTrue(resp.products.isEmpty())
            assertTrue(resp.reply.contains("Локальная LLM"))
            assertFalse(resp.reply.lowercase().contains("antigravity"))
        }
    }
}
