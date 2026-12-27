package ru.playinspirits.yandexedamcp.chat

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

data class DialogState(
    val dialogId: String,
    val messages: List<ChatMessage> = emptyList(),
    val draftItems: List<DraftItem> = emptyList(),
    val transferStatus: TransferStatus = TransferStatus.NONE,
    val fullConfirmedAtEpochMs: Long? = null,
    val pendingServerClearDialogId: String? = null
)

/**
 * Atomic persistent local store for GroceryAI dialog state (`filesDir/dialog_state_v1.json`).
 * Survives app close, Android process kill, phone reboot, network disconnect, and long inactivity.
 */
class DialogStateStore(
    private val stateFile: File,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() }
) {
    companion object {
        const val STATE_FILE_NAME = "dialog_state_v1.json"
        const val SCHEMA_VERSION = 1
        const val MAX_STORED_MESSAGES = 60

        fun forContext(context: Context): DialogStateStore {
            return DialogStateStore(File(context.filesDir, STATE_FILE_NAME))
        }
    }

    private val ioLock = Any()

    fun exists(): Boolean = synchronized(ioLock) { stateFile.exists() }

    fun load(): DialogState = synchronized(ioLock) {
        if (!stateFile.exists()) {
            return DialogState(dialogId = idGenerator())
        }
        return try {
            val raw = stateFile.readText(Charsets.UTF_8)
            if (raw.isBlank()) {
                return DialogState(dialogId = idGenerator())
            }
            val json = JSONObject(raw)
            val dialogId = json.optCleanString("dialog_id") ?: idGenerator()

            val msgArr = json.optJSONArray("messages") ?: JSONArray()
            val messages = mutableListOf<ChatMessage>()
            for (i in 0 until msgArr.length()) {
                val obj = msgArr.optJSONObject(i) ?: continue
                val msg = ChatMessage.fromJson(obj)
                if (msg.text.isNotBlank() || msg.baskets.isNotEmpty() || msg.products.isNotEmpty() || msg.choicePanel != null) {
                    messages.add(msg)
                }
            }

            val draftArr = json.optJSONArray("draft_items") ?: JSONArray()
            val draftItems = mutableListOf<DraftItem>()
            for (i in 0 until draftArr.length()) {
                draftArr.optJSONObject(i)?.let { draftItems.add(DraftItem.fromJson(it)) }
            }

            val transferStatus = TransferStatus.fromWire(json.optCleanString("transfer_status"))
            val fullConfirmedAt = if (!json.has("full_confirmed_at_epoch_ms") || json.isNull("full_confirmed_at_epoch_ms")) {
                null
            } else {
                json.optLong("full_confirmed_at_epoch_ms", -1L).takeIf { it >= 0L }
            }
            val pendingClearId = json.optCleanString("pending_server_clear_dialog_id")

            DialogState(
                dialogId = dialogId,
                messages = messages,
                draftItems = draftItems,
                transferStatus = transferStatus,
                fullConfirmedAtEpochMs = fullConfirmedAt,
                pendingServerClearDialogId = pendingClearId
            )
        } catch (_: Exception) {
            DialogState(dialogId = idGenerator())
        }
    }

    fun save(state: DialogState) = synchronized(ioLock) {
        val parent = stateFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }

        val messagesArr = JSONArray()
        state.messages
            .filter { !it.isLoading }
            .takeLast(MAX_STORED_MESSAGES)
            .forEach { messagesArr.put(it.toJson()) }

        val draftArr = JSONArray()
        state.draftItems.forEach { draftArr.put(it.toJson()) }

        val payload = JSONObject()
            .put("schema_version", SCHEMA_VERSION)
            .put("dialog_id", state.dialogId.ifBlank { idGenerator() })
            .put("messages", messagesArr)
            .put("draft_items", draftArr)
            .put("transfer_status", state.transferStatus.wireValue)
            .put("full_confirmed_at_epoch_ms", state.fullConfirmedAtEpochMs ?: JSONObject.NULL)
            .put("pending_server_clear_dialog_id", state.pendingServerClearDialogId ?: JSONObject.NULL)

        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        val tmpFile = File(stateFile.parentFile, "${stateFile.name}.tmp")
        FileOutputStream(tmpFile).use { fos ->
            fos.write(bytes)
            fos.flush()
            try {
                fos.fd.sync()
            } catch (_: Exception) {
            }
        }
        try {
            Files.move(
                tmpFile.toPath(),
                stateFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                tmpFile.toPath(),
                stateFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
    }
}
