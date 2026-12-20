package ru.playinspirits.yandexedamcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.playinspirits.yandexedamcp.chat.AiProvider
import ru.playinspirits.yandexedamcp.chat.AutoClearEvaluation
import ru.playinspirits.yandexedamcp.chat.ChatMessage
import ru.playinspirits.yandexedamcp.chat.ChatProductCard
import ru.playinspirits.yandexedamcp.chat.DialogLifecycleManager
import ru.playinspirits.yandexedamcp.chat.DialogStateStore
import ru.playinspirits.yandexedamcp.chat.DraftItem
import ru.playinspirits.yandexedamcp.chat.GatewayConfig
import ru.playinspirits.yandexedamcp.chat.StoreBasket
import ru.playinspirits.yandexedamcp.chat.TransferStatus
import ru.playinspirits.yandexedamcp.transfer.CartTransferResult
import ru.playinspirits.yandexedamcp.transfer.ItemTransferStatus
import ru.playinspirits.yandexedamcp.transfer.TransferCartItem
import ru.playinspirits.yandexedamcp.transfer.TransferCartRequest
import java.io.File

class DialogLifecycleAndPersistenceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sampleCard(id: String, name: String, packs: Int = 1, priceKop: Int = 15000): ChatProductCard {
        return ChatProductCard(
            id = id,
            offerId = "offer-$id",
            name = name,
            store = "Магнит",
            storePoint = "magnit_celevaya",
            unitPriceKop = priceKop,
            packs = packs,
            amount = 500,
            unit = "g",
            imageUrl = "https://avatars.mds.yandex.net/get-eda/$id.jpg",
            productUrl = "https://eda.yandex.ru/retail/magnit_celevaya/product/offer-$id",
            promoCondition = null
        )
    }

    private fun sampleMessages(): List<ChatMessage> {
        val basket1 = StoreBasket(
            store = "Магнит",
            isSplit = false,
            placeSlug = "magnit_celevaya",
            deliveryKop = null,
            feesKop = null,
            budgetKop = 200000,
            unknownFields = listOf("delivery", "fees"),
            items = mutableListOf(
                sampleCard("1", "Говядина 500 г", packs = 2, priceKop = 45000),
                sampleCard("2", "Молоко 1 л", packs = 1, priceKop = 9900)
            )
        )
        val basket2 = StoreBasket(
            store = "Пятёрочка",
            isSplit = false,
            placeSlug = "paterocka",
            deliveryKop = 14900,
            feesKop = 4900,
            budgetKop = 200000,
            unknownFields = emptyList(),
            items = mutableListOf(
                sampleCard("3", "Говядина Пятёрочка", packs = 1, priceKop = 42000)
            )
        )
        return listOf(
            ChatMessage(id = "u1", isUser = true, text = "Собери говядину и молоко"),
            ChatMessage(
                id = "a1",
                isUser = false,
                text = "Собрал 2 варианта корзины",
                warnings = listOf("Доставка уточняется в Яндекс Еде"),
                baskets = listOf(basket1, basket2),
                products = listOf(sampleCard("p1", "Доп. товар", packs = 1, priceKop = 8000)),
                selectedBasketIndex = 1
            )
        )
    }

    private fun buildTransferResult(
        requestedCount: Int,
        confirmedCount: Int,
        requestedQtyPerItem: Int = 1,
        confirmedQtyOverride: Map<Int, Int> = emptyMap(),
        abortedReason: String? = null,
        unreadableCart: Boolean = false
    ): CartTransferResult {
        val items = (1..requestedCount).map { idx ->
            TransferCartItem(
                productId = "offer-$idx",
                title = "Товар $idx",
                placeSlug = "magnit_celevaya",
                storeName = "Магнит",
                url = "https://eda.yandex.ru/retail/magnit_celevaya/product/offer-$idx",
                quantity = requestedQtyPerItem,
                matchKeywords = listOf("товар", idx.toString())
            )
        }
        val request = TransferCartRequest(
            storeName = "Магнит",
            placeSlug = "magnit_celevaya",
            targetAddress = "Санкт-Петербург, Архивная улица, 4",
            items = items
        )
        val cartState: CartReadState = if (unreadableCart) {
            CartReadState.Unreadable(request.cartUrl, "DOM unavailable")
        } else {
            val cartLines = (1..confirmedCount).map { idx ->
                CartLineItem(
                    name = "Товар $idx",
                    productId = "offer-$idx",
                    quantity = confirmedQtyOverride[idx] ?: requestedQtyPerItem
                )
            }
            CartReadState.ItemsRead(items = cartLines, route = request.cartUrl)
        }
        val verification = TransferValidator.evaluateCartRequest(items, cartState)
        val statuses = items.associate { it.productId to ItemTransferStatus.CONFIRMED_IN_CART }
        return CartTransferResult(
            request = request,
            itemStatuses = statuses,
            verification = verification,
            cartState = cartState,
            abortedReason = abortedReason
        )
    }

    @Test
    fun dialogPersistsFullStateAcrossProcessKillAndReboot() {
        val stateFile = File(tempFolder.root, DialogStateStore.STATE_FILE_NAME)
        var now = 1_700_000_000_000L
        val store1 = DialogStateStore(stateFile, idGenerator = { "dialog-uuid-1" })
        val mgr1 = DialogLifecycleManager(store1, clock = { now }, idGenerator = { "dialog-uuid-1" })

        val msgs = sampleMessages()
        val draft = listOf(
            DraftItem(id = "1", offerId = "offer-1", name = "Говядина 500 г", quantity = 2, store = "Магнит", storePoint = "magnit_celevaya", unitPriceKop = 45000)
        )
        mgr1.updateDialogContent(msgs, draftItems = draft)

        // Simulate app kill + phone reboot by creating brand-new store & manager instances on same file
        val store2 = DialogStateStore(stateFile, idGenerator = { "should-not-be-used" })
        val mgr2 = DialogLifecycleManager(store2, clock = { now + 86_400_000L }, idGenerator = { "should-not-be-used" })
        val restored = mgr2.state()

        assertEquals("dialog-uuid-1", restored.dialogId)
        assertEquals(2, restored.messages.size)
        assertEquals("Собери говядину и молоко", restored.messages[0].text)
        assertTrue(restored.messages[0].isUser)

        val restoredAssistant = restored.messages[1]
        assertFalse(restoredAssistant.isUser)
        assertEquals(listOf("Доставка уточняется в Яндекс Еде"), restoredAssistant.warnings)
        assertEquals(2, restoredAssistant.baskets.size)
        assertEquals(1, restoredAssistant.selectedBasketIndex)
        assertEquals(2, restoredAssistant.baskets[0].items[0].packs)
        assertNull(restoredAssistant.baskets[0].deliveryKop)
        assertEquals(14900, restoredAssistant.baskets[1].deliveryKop)
        assertEquals(1, restoredAssistant.products.size)
        assertEquals("offer-p1", restoredAssistant.products[0].offerId)

        assertEquals(1, restored.draftItems.size)
        assertEquals("offer-1", restored.draftItems[0].offerId)
        assertEquals(2, restored.draftItems[0].quantity)
        assertEquals(TransferStatus.NONE, restored.transferStatus)
        assertNull(restored.fullConfirmedAtEpochMs)
        assertEquals(AutoClearEvaluation.NotDue, mgr2.evaluateAutoClear())
    }

    @Test
    fun partialTransfer3Of4NeverStartsAutoClearTimer() {
        val stateFile = File(tempFolder.root, DialogStateStore.STATE_FILE_NAME)
        var now = 1_700_000_000_000L
        val mgr = DialogLifecycleManager(
            DialogStateStore(stateFile, idGenerator = { "dialog-partial" }),
            clock = { now }
        )
        mgr.updateDialogContent(sampleMessages(), draftItems = listOf(DraftItem(offerId = "offer-1", name = "Товар 1", quantity = 1)))

        val partialResult = buildTransferResult(requestedCount = 4, confirmedCount = 3)
        val status = mgr.onTransferFinished(partialResult)

        assertEquals(TransferStatus.PARTIAL, status)
        assertEquals(TransferStatus.PARTIAL, mgr.state().transferStatus)
        assertNull(mgr.state().fullConfirmedAtEpochMs)

        // Advance fake clock well past 300s (1 hour) — dialog MUST remain intact
        now += 3_600_000L
        assertEquals(AutoClearEvaluation.NotDue, mgr.evaluateAutoClear())
        assertEquals(2, mgr.state().messages.size)
        assertEquals("dialog-partial", mgr.state().dialogId)

        // Quantity shortage (4/4 items present, but 1 item has qty 1 instead of requested 2) also MUST NOT start timer
        val qtyPartialResult = buildTransferResult(
            requestedCount = 4,
            confirmedCount = 4,
            requestedQtyPerItem = 2,
            confirmedQtyOverride = mapOf(2 to 1)
        )
        assertEquals(TransferStatus.PARTIAL, mgr.onTransferFinished(qtyPartialResult))
        assertNull(mgr.state().fullConfirmedAtEpochMs)
    }

    @Test
    fun fullTransfer4Of4StartsTimerAnd300sExpiryClearsAndSyncsServerAcrossReboot() {
        val stateFile = File(tempFolder.root, DialogStateStore.STATE_FILE_NAME)
        var now = 1_700_000_000_000L
        val ids = ArrayDeque(listOf("dialog-old-44", "dialog-fresh-45"))
        val nextId = { ids.removeFirst() }

        val mgrBeforeKill = DialogLifecycleManager(
            DialogStateStore(stateFile, idGenerator = nextId),
            clock = { now },
            idGenerator = nextId
        )
        mgrBeforeKill.updateDialogContent(
            sampleMessages(),
            draftItems = listOf(DraftItem(offerId = "offer-1", name = "Товар 1", quantity = 2))
        )

        val fullResult = buildTransferResult(requestedCount = 4, confirmedCount = 4, requestedQtyPerItem = 2)
        val status = mgrBeforeKill.onTransferFinished(fullResult)

        assertEquals(TransferStatus.FULL_CONFIRMED, status)
        assertEquals(now, mgrBeforeKill.state().fullConfirmedAtEpochMs)

        // At +299 seconds after simulated process kill/reboot -> NOT cleared yet, still scheduled
        now += 299_000L
        val mgrAfterRestart1 = DialogLifecycleManager(
            DialogStateStore(stateFile, idGenerator = nextId),
            clock = { now },
            idGenerator = nextId
        )
        val eval299 = mgrAfterRestart1.evaluateAutoClear()
        assertTrue("Expected Scheduled at 299s", eval299 is AutoClearEvaluation.Scheduled)
        assertEquals(1_000L, (eval299 as AutoClearEvaluation.Scheduled).remainingMs)
        assertEquals(2, mgrAfterRestart1.state().messages.size)
        assertEquals("dialog-old-44", mgrAfterRestart1.state().dialogId)

        // At +300 seconds (still zero real sleeping!) -> auto-clear fires and persists pending server clear
        now += 1_000L
        val mgrAfterRestart2 = DialogLifecycleManager(
            DialogStateStore(stateFile, idGenerator = nextId),
            clock = { now },
            idGenerator = nextId
        )
        val eval300 = mgrAfterRestart2.evaluateAutoClear()
        assertTrue("Expected Cleared at 300s", eval300 is AutoClearEvaluation.Cleared)
        val cleared = eval300 as AutoClearEvaluation.Cleared
        assertEquals("dialog-old-44", cleared.oldDialogId)
        assertEquals("dialog-fresh-45", cleared.newDialogId)
        assertNotEquals(cleared.oldDialogId, cleared.newDialogId)

        val clearedState = mgrAfterRestart2.state()
        assertTrue(clearedState.messages.isEmpty())
        assertTrue(clearedState.draftItems.isEmpty())
        assertEquals(TransferStatus.NONE, clearedState.transferStatus)
        assertNull(clearedState.fullConfirmedAtEpochMs)
        assertEquals("dialog-old-44", clearedState.pendingServerClearDialogId)

        // Offline clear failure keeps pendingServerClearDialogId persisted across another restart
        assertFalse(mgrAfterRestart2.flushPendingServerClear { false })
        val mgrOnlineAgain = DialogLifecycleManager(
            DialogStateStore(stateFile, idGenerator = { "unused" }),
            clock = { now + 10_000L },
            idGenerator = { "unused" }
        )
        assertEquals("dialog-old-44", mgrOnlineAgain.pendingServerClearDialogId())

        // Once online before next chat request, flush sends old dialog_id and clears pending marker
        val clearedOnServer = mutableListOf<String>()
        assertTrue(mgrOnlineAgain.flushPendingServerClear { oldId ->
            clearedOnServer.add(oldId)
            true
        })
        assertEquals(listOf("dialog-old-44"), clearedOnServer)
        assertNull(mgrOnlineAgain.pendingServerClearDialogId())
        assertEquals("dialog-fresh-45", mgrOnlineAgain.state().dialogId)
    }

    @Test
    fun continuingDialogOrReportingErrorCancelsTimerImmediately() {
        val stateFile = File(tempFolder.root, DialogStateStore.STATE_FILE_NAME)
        var now = 1_700_000_000_000L
        val mgr = DialogLifecycleManager(
            DialogStateStore(stateFile, idGenerator = { "dialog-cancel" }),
            clock = { now },
            idGenerator = { "dialog-should-not-rotate" }
        )
        mgr.updateDialogContent(sampleMessages())

        val fullResult = buildTransferResult(requestedCount = 4, confirmedCount = 4)
        assertEquals(TransferStatus.FULL_CONFIRMED, mgr.onTransferFinished(fullResult))
        assertNotNull(mgr.state().fullConfirmedAtEpochMs)

        // User sends a follow-up message after 120 seconds
        now += 120_000L
        mgr.onUserContinuedDialog()
        assertNull(mgr.state().fullConfirmedAtEpochMs)
        assertEquals(TransferStatus.NONE, mgr.state().transferStatus)

        // Even 10 minutes later, auto-clear MUST NOT fire
        now += 600_000L
        assertEquals(AutoClearEvaluation.NotDue, mgr.evaluateAutoClear())
        assertEquals(2, mgr.state().messages.size)
        assertEquals("dialog-cancel", mgr.state().dialogId)

        // Also test reporting an error cancels timer immediately
        assertEquals(TransferStatus.FULL_CONFIRMED, mgr.onTransferFinished(fullResult))
        assertNotNull(mgr.state().fullConfirmedAtEpochMs)
        mgr.onErrorReported()
        assertNull(mgr.state().fullConfirmedAtEpochMs)
        now += 600_000L
        assertEquals(AutoClearEvaluation.NotDue, mgr.evaluateAutoClear())
    }

    @Test
    fun switchingAiProviderPreservesDialogHistoryAndDraft() {
        val stateFile = File(tempFolder.root, DialogStateStore.STATE_FILE_NAME)
        val mgr = DialogLifecycleManager(
            DialogStateStore(stateFile, idGenerator = { "dialog-provider-keep" })
        )
        val draft = listOf(DraftItem(offerId = "offer-1", name = "Говядина", quantity = 1))
        mgr.updateDialogContent(sampleMessages(), draftItems = draft)

        val geminiConfig = GatewayConfig("https://192.168.1.10:8765", "tok", "", AiProvider.GEMINI)
        val localConfig = geminiConfig.copy(aiProvider = AiProvider.LOCAL)

        assertEquals("gemini", geminiConfig.aiProvider.wireValue)
        assertEquals("local", localConfig.aiProvider.wireValue)
        assertEquals(AiProvider.GEMINI, AiProvider.fromWire(null))
        assertEquals(AiProvider.LOCAL, AiProvider.fromWire("local"))

        // Switching GatewayConfig provider does not touch DialogStateStore or reset dialog
        val stateAfterSwitch = mgr.reloadFromDisk()
        assertEquals("dialog-provider-keep", stateAfterSwitch.dialogId)
        assertEquals(2, stateAfterSwitch.messages.size)
        assertEquals(1, stateAfterSwitch.draftItems.size)
    }
}
