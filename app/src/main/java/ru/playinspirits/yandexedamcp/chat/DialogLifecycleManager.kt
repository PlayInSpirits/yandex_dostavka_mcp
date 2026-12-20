package ru.playinspirits.yandexedamcp.chat

import ru.playinspirits.yandexedamcp.CartReadState
import ru.playinspirits.yandexedamcp.transfer.CartTransferResult
import java.util.UUID

sealed class AutoClearEvaluation {
    object NotDue : AutoClearEvaluation()
    data class Scheduled(val remainingMs: Long, val expiresAtEpochMs: Long) : AutoClearEvaluation()
    data class Cleared(val oldDialogId: String, val newDialogId: String) : AutoClearEvaluation()
}

/**
 * Manages GroceryAI dialog lifecycle and the 300-second post-full-confirmation auto-clear rule.
 *
 * Auto-clear fires ONLY when ALL 3 conditions hold:
 *  (a) ALL target items AND quantities were confirmed in the official Yandex Eda cart;
 *  (b) 300 seconds (300_000 ms) have elapsed since full confirmation;
 *  (c) the user has NOT continued the dialog, interacted to modify it, or reported an error.
 *
 * Uses wall-clock timestamps persisted via [DialogStateStore] so the timer survives app close,
 * process kill, and phone reboot without any background service or daemon.
 *
 * Successful cart transfer is NEVER treated as a confirmed purchase and NEVER clears
 * long-term memory or purchase history.
 */
class DialogLifecycleManager(
    private val store: DialogStateStore,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { UUID.randomUUID().toString() }
) {
    companion object {
        const val AUTO_CLEAR_DELAY_MS: Long = 300_000L

        /**
         * Strict condition (a): ALL requested items AND their requested quantities are confirmed
         * in the actual Yandex Eda cart, with zero missing items and no abort.
         */
        fun isFullTransferConfirmed(result: CartTransferResult): Boolean {
            if (result.abortedReason != null) return false
            if (result.cartState !is CartReadState.ItemsRead) return false
            val requestedItems = result.request.items
            if (requestedItems.isEmpty()) return false
            val verification = result.verification
            if (verification.missingProducts.isNotEmpty()) return false
            if (verification.matchedProducts.size != requestedItems.size) return false
            return requestedItems.all { target ->
                val matchedLine = verification.matchedProducts[target.productId]
                matchedLine != null && matchedLine.quantity >= target.quantity
            }
        }
    }

    private val lock = Any()
    private var currentState: DialogState = store.load()

    fun state(): DialogState = synchronized(lock) { currentState }

    fun reloadFromDisk(): DialogState = synchronized(lock) {
        currentState = store.load()
        currentState
    }

    fun updateDialogContent(
        messages: List<ChatMessage>,
        draftItems: List<DraftItem>? = null,
        cancelTimer: Boolean = false
    ): DialogState = synchronized(lock) {
        val nextTransferStatus = if (cancelTimer && currentState.transferStatus == TransferStatus.FULL_CONFIRMED) {
            TransferStatus.NONE
        } else {
            currentState.transferStatus
        }
        val nextConfirmedAt = if (cancelTimer) null else currentState.fullConfirmedAtEpochMs
        currentState = currentState.copy(
            messages = messages.filter { !it.isLoading },
            draftItems = draftItems ?: currentState.draftItems,
            transferStatus = nextTransferStatus,
            fullConfirmedAtEpochMs = nextConfirmedAt
        )
        store.save(currentState)
        currentState
    }

    /**
     * Records a finished cart transfer.
     * - Full confirmation (all items & quantities matched) starts the 300s countdown.
     * - Partial transfer (e.g. 3/4), quantity mismatch, unreadable cart, or abort NEVER starts the timer.
     */
    fun onTransferFinished(result: CartTransferResult): TransferStatus = synchronized(lock) {
        if (isFullTransferConfirmed(result)) {
            currentState = currentState.copy(
                transferStatus = TransferStatus.FULL_CONFIRMED,
                fullConfirmedAtEpochMs = clock()
            )
        } else {
            currentState = currentState.copy(
                transferStatus = TransferStatus.PARTIAL,
                fullConfirmedAtEpochMs = null
            )
        }
        store.save(currentState)
        currentState.transferStatus
    }

    /**
     * Condition (c): Sending any message or interacting to continue/edit the dialog cancels the timer immediately.
     */
    fun onUserContinuedDialog(): DialogState = synchronized(lock) {
        if (currentState.fullConfirmedAtEpochMs != null || currentState.transferStatus == TransferStatus.FULL_CONFIRMED) {
            currentState = currentState.copy(
                transferStatus = if (currentState.transferStatus == TransferStatus.FULL_CONFIRMED) {
                    TransferStatus.NONE
                } else {
                    currentState.transferStatus
                },
                fullConfirmedAtEpochMs = null
            )
            store.save(currentState)
        }
        currentState
    }

    /**
     * Condition (c): Reporting an error cancels the timer immediately.
     */
    fun onErrorReported(): DialogState = synchronized(lock) {
        if (currentState.fullConfirmedAtEpochMs != null || currentState.transferStatus == TransferStatus.FULL_CONFIRMED) {
            currentState = currentState.copy(
                transferStatus = TransferStatus.NONE,
                fullConfirmedAtEpochMs = null
            )
            store.save(currentState)
        }
        currentState
    }

    /**
     * Evaluates whether the 300-second post-full-confirmation auto-clear should execute now.
     * Safe to invoke on app start, resume, or foreground timer tick.
     */
    fun evaluateAutoClear(): AutoClearEvaluation = synchronized(lock) {
        val confirmedAt = currentState.fullConfirmedAtEpochMs
        if (currentState.transferStatus != TransferStatus.FULL_CONFIRMED || confirmedAt == null) {
            return AutoClearEvaluation.NotDue
        }
        val now = clock()
        val elapsed = now - confirmedAt
        if (elapsed >= AUTO_CLEAR_DELAY_MS) {
            return performLocalClearLocked()
        }
        val safeElapsed = elapsed.coerceAtLeast(0L)
        val remaining = (AUTO_CLEAR_DELAY_MS - safeElapsed).coerceAtLeast(1L)
        return AutoClearEvaluation.Scheduled(
            remainingMs = remaining,
            expiresAtEpochMs = confirmedAt + AUTO_CLEAR_DELAY_MS
        )
    }

    /**
     * Manual user-triggered dialog clear. Uses the same synced clear protocol as auto-clear.
     */
    fun clearManually(): AutoClearEvaluation.Cleared = synchronized(lock) {
        performLocalClearLocked()
    }

    fun pendingServerClearDialogId(): String? = synchronized(lock) {
        currentState.pendingServerClearDialogId
    }

    fun markServerClearCompleted(clearedDialogId: String) = synchronized(lock) {
        if (currentState.pendingServerClearDialogId == clearedDialogId) {
            currentState = currentState.copy(pendingServerClearDialogId = null)
            store.save(currentState)
        }
    }

    /**
     * Flushes any pending server-side dialog clear before sending the next chat request.
     * Returns true if nothing was pending or the server clear succeeded.
     */
    fun flushPendingServerClear(clearOnServer: (String) -> Boolean): Boolean {
        val pendingId = pendingServerClearDialogId() ?: return true
        val cleared = try {
            clearOnServer(pendingId)
        } catch (_: Exception) {
            false
        }
        if (cleared) {
            markServerClearCompleted(pendingId)
        }
        return cleared
    }

    private fun performLocalClearLocked(): AutoClearEvaluation.Cleared {
        val oldId = currentState.dialogId
        val newId = idGenerator()
        currentState = DialogState(
            dialogId = newId,
            messages = emptyList(),
            draftItems = emptyList(),
            transferStatus = TransferStatus.NONE,
            fullConfirmedAtEpochMs = null,
            pendingServerClearDialogId = oldId
        )
        store.save(currentState)
        return AutoClearEvaluation.Cleared(oldDialogId = oldId, newDialogId = newId)
    }
}
