package ru.playinspirits.yandexedamcp.chat

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class ChoicePhase { CHOOSING, SUBMITTING, RETRYABLE, STALE, FAILED }

data class ChoiceOption(val id: String, val product: ChatProductCard) {
    fun toJson(): JSONObject = product.toJson().put("option_id", id)
}

data class ChoiceGroup(
    val id: String,
    val label: String,
    val required: Boolean,
    val quantity: Int,
    val by: String,
    val options: List<ChoiceOption>
) {
    fun toJson(): JSONObject = JSONObject()
        .put("group_id", id).put("label", label).put("required", required)
        .put("quantity", quantity).put("by", by)
        .put("options", JSONArray().also { a -> options.forEach { a.put(it.toJson()) } })
}

data class ChoicePlan(
    val dialogId: String,
    val planId: String,
    val revision: Int,
    val expiresAt: Long,
    val groups: List<ChoiceGroup>
) {
    fun toJson(): JSONObject = JSONObject()
        .put("dialog_id", dialogId).put("plan_id", planId).put("plan_revision", revision)
        .put("expires_at", expiresAt)
        .put("groups", JSONArray().also { a -> groups.forEach { a.put(it.toJson()) } })

    companion object {
        fun fromJson(obj: JSONObject): ChoicePlan? {
            val dialogId = obj.optCleanString("dialog_id") ?: return null
            val planId = obj.optCleanString("plan_id") ?: return null
            val revision = obj.optInt("plan_revision", 0)
            if (revision <= 0) return null
            val groupsArr = obj.optJSONArray("groups") ?: return null
            if (groupsArr.length() !in 1..16) return null
            val groups = mutableListOf<ChoiceGroup>()
            for (i in 0 until groupsArr.length()) {
                val group = groupsArr.optJSONObject(i) ?: return null
                val id = group.optCleanString("group_id") ?: return null
                val label = group.optCleanString("label") ?: return null
                val required = group.opt("required") as? Boolean ?: return null
                val qty = group.optInt("quantity", 0)
                val by = group.optString("by", "")
                if (qty !in 1..20 || by !in setOf("packs", "pieces")) return null
                val choices = group.optJSONArray("options") ?: return null
                if (choices.length() > 24) return null
                val options = mutableListOf<ChoiceOption>()
                for (j in 0 until choices.length()) {
                    val entry = choices.optJSONObject(j) ?: return null
                    val optionId = entry.optCleanString("option_id") ?: return null
                    val card = ChatProductCard.fromJson(entry)
                    if (card.id.isBlank() || card.offerId.isBlank() || card.store.isBlank() ||
                        card.name.isBlank() || card.unitPriceKop <= 0 || card.packs !in 1..20) return null
                    options.add(ChoiceOption(optionId, card))
                }
                if (options.map { it.id }.toSet().size != options.size) return null
                groups.add(ChoiceGroup(id, label, required, qty, by, options))
            }
            if (groups.map { it.id }.toSet().size != groups.size || groups.none { it.required }) return null
            return ChoicePlan(dialogId, planId, revision, obj.optLong("expires_at", 0), groups)
        }
    }
}

data class ChoiceFinalizeRequest(
    val dialogId: String,
    val planId: String,
    val revision: Int,
    val idempotencyKey: String,
    val selections: List<Pair<String, String>>
) {
    fun toJson(): JSONObject = JSONObject()
        .put("dialog_id", dialogId).put("plan_id", planId).put("plan_revision", revision)
        .put("idempotency_key", idempotencyKey)
        .put("selections", JSONArray().also { a -> selections.forEach { (group, option) ->
            a.put(JSONObject().put("group_id", group).put("option_id", option))
        } })
}

data class ChoicePanel(
    val plan: ChoicePlan,
    val gatewayUrl: String,
    val tlsPin: String,
    val provider: AiProvider,
    val selected: Map<String, String> = emptyMap(),
    val phase: ChoicePhase = ChoicePhase.CHOOSING,
    val key: String? = null,
    val detail: String? = null
) {
    fun matches(config: GatewayConfig): Boolean = gatewayUrl == config.baseUrl.trimEnd('/') &&
        tlsPin == config.tlsPinSha256.trim().lowercase() && provider == config.aiProvider

    fun select(groupId: String, optionId: String, nextKey: () -> String = { UUID.randomUUID().toString() }): ChoicePanel {
        if (phase != ChoicePhase.CHOOSING || plan.groups.none { g ->
            g.id == groupId && g.options.any { it.id == optionId }
        }) return this
        val next = selected + (groupId to optionId)
        val allChosen = plan.groups.filter { it.required }.all { it.id in next }
        return copy(selected = next, phase = if (allChosen) ChoicePhase.SUBMITTING else ChoicePhase.CHOOSING,
            key = if (allChosen) nextKey() else null)
    }

    fun retry(): ChoicePanel = if (phase == ChoicePhase.RETRYABLE && key != null) {
        copy(phase = ChoicePhase.SUBMITTING, detail = null)
    } else this

    fun request(): ChoiceFinalizeRequest? {
        val requestKey = key ?: return null
        if (phase != ChoicePhase.SUBMITTING) return null
        return ChoiceFinalizeRequest(plan.dialogId, plan.planId, plan.revision, requestKey,
            plan.groups.mapNotNull { g -> selected[g.id]?.let { g.id to it } })
    }

    fun toJson(): JSONObject = JSONObject().put("plan", plan.toJson())
        .put("gateway_url", gatewayUrl).put("tls_pin", tlsPin).put("provider", provider.wireValue)
        .put("selected", JSONObject().also { o -> selected.forEach { (group, option) -> o.put(group, option) } })
        .put("phase", phase.name).put("key", key ?: JSONObject.NULL).put("detail", detail ?: JSONObject.NULL)

    companion object {
        fun new(plan: ChoicePlan, cfg: GatewayConfig): ChoicePanel = ChoicePanel(
            plan, cfg.baseUrl.trimEnd('/'), cfg.tlsPinSha256.trim().lowercase(), cfg.aiProvider
        )

        fun fromStorage(obj: JSONObject): ChoicePanel? {
            val planJson = obj.optJSONObject("plan") ?: return null
            val plan = ChoicePlan.fromJson(planJson) ?: return null
            val rawPicked = obj.optJSONObject("selected") ?: JSONObject()
            val picked = plan.groups.mapNotNull { group ->
                val option = rawPicked.optCleanString(group.id)
                if (group.options.any { it.id == option }) group.id to option!! else null
            }.toMap()
            val phase = runCatching { ChoicePhase.valueOf(obj.optString("phase")) }.getOrNull() ?: return null
            val key = obj.optCleanString("key")
            val waiting = phase == ChoicePhase.SUBMITTING || phase == ChoicePhase.RETRYABLE
            if (waiting && (key == null || !plan.groups.filter { it.required }.all { it.id in picked })) return null
            // A restored screen never starts a second request by rebinding checked radios.
            return ChoicePanel(plan, obj.optString("gateway_url"), obj.optString("tls_pin"),
                AiProvider.fromWire(obj.optCleanString("provider")), picked,
                if (waiting) ChoicePhase.RETRYABLE else phase, key, obj.optCleanString("detail"))
        }
    }
}

data class ChoicePreview(
    val status: String,
    val detail: String,
    val retryable: Boolean = false,
    val items: List<ChatProductCard> = emptyList(),
    val storeBaskets: List<StoreBasket> = emptyList(),
    val merchandiseKop: Int? = null,
    val warnings: List<String> = emptyList()
)
