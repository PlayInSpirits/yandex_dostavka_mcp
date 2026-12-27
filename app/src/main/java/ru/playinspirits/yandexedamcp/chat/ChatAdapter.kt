package ru.playinspirits.yandexedamcp.chat

import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.RecyclerView
import ru.playinspirits.yandexedamcp.R

class ChatAdapter(
    private val messages: MutableList<ChatMessage>,
    private val onTransferBasket: (StoreBasket) -> Unit,
    private val onDialogInteraction: ((StoreBasket?, Boolean) -> Unit)? = null,
    private val onChooseOption: ((String, String, String) -> Unit)? = null,
    private val onRetryChoices: ((String) -> Unit)? = null
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        private const val TYPE_USER = 1
        private const val TYPE_ASSISTANT = 2
    }

    override fun getItemViewType(position: Int): Int =
        if (messages[position].isUser) TYPE_USER else TYPE_ASSISTANT

    override fun getItemCount(): Int = messages.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_USER) {
            UserVH(inflater.inflate(R.layout.item_chat_user, parent, false))
        } else {
            AssistantVH(inflater.inflate(R.layout.item_chat_assistant, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val msg = messages[position]
        if (holder is UserVH) {
            holder.txtUser.text = msg.text
        } else if (holder is AssistantVH) {
            holder.bind(msg)
        }
    }

    class UserVH(view: View) : RecyclerView.ViewHolder(view) {
        val txtUser: TextView = view.findViewById(R.id.txtUserMessage)
    }

    inner class AssistantVH(view: View) : RecyclerView.ViewHolder(view) {
        private val txtMessage: TextView = view.findViewById(R.id.txtAssistantMessage)
        private val txtWarnings: TextView = view.findViewById(R.id.txtWarnings)
        private val scrollStores: HorizontalScrollView = view.findViewById(R.id.scrollStores)
        private val containerStoreChips: LinearLayout = view.findViewById(R.id.containerStoreChips)
        private val containerProducts: LinearLayout = view.findViewById(R.id.containerProducts)
        private val containerBasketFooter: LinearLayout = view.findViewById(R.id.containerBasketFooter)
        private val txtBasketTotal: TextView = view.findViewById(R.id.txtBasketTotal)
        private val txtBasketMeta: TextView = view.findViewById(R.id.txtBasketMeta)
        private val btnTransfer: Button = view.findViewById(R.id.btnTransferBasket)

        fun bind(msg: ChatMessage) {
            txtMessage.text = msg.text
            val warningLines = WarningFormatter.formatWarningLines(msg.warnings, msg.missingItems)
            if (warningLines.isNotEmpty()) {
                txtWarnings.visibility = View.VISIBLE
                txtWarnings.text = warningLines.joinToString("\n") { "⚠ $it" }
            } else {
                txtWarnings.visibility = View.GONE
            }

            val panel = msg.choicePanel
            if (panel != null) {
                scrollStores.visibility = View.GONE
                containerBasketFooter.visibility = View.GONE
                btnTransfer.setOnClickListener(null)
                renderChoiceGroups(msg, panel)
            } else if (msg.baskets.isNotEmpty() && !msg.isChoicePreview) {
                val safeIdx = msg.selectedBasketIndex.coerceIn(0, msg.baskets.lastIndex)
                msg.selectedBasketIndex = safeIdx
                renderStoreChips(msg)
                renderBasket(msg, msg.baskets[safeIdx])
            } else if (msg.products.isNotEmpty()) {
                scrollStores.visibility = View.GONE
                containerBasketFooter.visibility = View.GONE
                btnTransfer.setOnClickListener(null)
                renderProductCards(msg.products, readOnly = msg.isChoicePreview, onQtyChanged = null)
            } else {
                scrollStores.visibility = View.GONE
                containerProducts.removeAllViews()
                containerProducts.visibility = View.GONE
                containerBasketFooter.visibility = View.GONE
                btnTransfer.setOnClickListener(null)
            }
        }

        private fun renderStoreChips(msg: ChatMessage) {
            containerStoreChips.removeAllViews()
            if (msg.baskets.size <= 1) {
                scrollStores.visibility = View.GONE
                return
            }
            scrollStores.visibility = View.VISIBLE
            val ctx = itemView.context
            msg.baskets.forEachIndexed { idx, basket ->
                val chip = TextView(ctx).apply {
                    text = basket.formatChipLabel()
                    textSize = 13f
                    val isSelectedChip = idx == msg.selectedBasketIndex
                    setTextColor(0xFF0F172A.toInt())
                    setTypeface(typeface, if (isSelectedChip) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                    setPadding(30, 14, 30, 14)
                    setBackgroundResource(
                        if (isSelectedChip) R.drawable.bg_chip_store_selected
                        else R.drawable.bg_chip_store
                    )
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    lp.marginEnd = 12
                    layoutParams = lp
                    setOnClickListener {
                        msg.selectedBasketIndex = idx
                        renderStoreChips(msg)
                        renderBasket(msg, msg.baskets[idx])
                        val mutateDraft = !msg.isFinalizePreview && !msg.isChoicePreview
                        onDialogInteraction?.invoke(msg.baskets[idx], mutateDraft)
                    }
                }
                containerStoreChips.addView(chip)
            }
        }

        private fun renderBasket(msg: ChatMessage, basket: StoreBasket) {
            renderProductCards(basket.items) {
                updateBasketFooter(msg, basket)
                renderStoreChips(msg)
                val mutateDraft = !msg.isFinalizePreview && !msg.isChoicePreview
                onDialogInteraction?.invoke(basket, mutateDraft)
            }
            containerBasketFooter.visibility = View.VISIBLE
            updateBasketFooter(msg, basket)
            btnTransfer.setOnClickListener { onTransferBasket(basket) }
        }

        private fun updateBasketFooter(msg: ChatMessage, basket: StoreBasket) {
            val sub = basket.dynamicSubtotalKop()
            val confirmedTotal = basket.dynamicConfirmedTotalKop()
            val estTotal = basket.dynamicEstimatedTotalKop()
            val metaParts = mutableListOf<String>()

            if (confirmedTotal != null) {
                txtBasketTotal.text = "Итого в «${basket.store}»: ${MoneyFormatter.formatKop(confirmedTotal)} (с доставкой)"
                if (basket.deliveryKop != null && basket.feesKop != null) {
                    metaParts.add("Доставка ${MoneyFormatter.formatKop(basket.deliveryKop)} · сбор ${MoneyFormatter.formatKop(basket.feesKop)}")
                }
            } else if (basket.deliveryKop != null && estTotal != null) {
                val estFee = basket.dynamicEstimatedFeesKop()
                txtBasketTotal.text = "В «${basket.store}»: ~${MoneyFormatter.formatKop(estTotal)} (ориентир)"
                metaParts.add(
                    "Товары ${MoneyFormatter.formatKop(sub)} + доставка ${MoneyFormatter.formatKop(basket.deliveryKop)} + сбор ~5% (~${MoneyFormatter.formatKop(estFee)}, 29–99 ₽)"
                )
            } else {
                txtBasketTotal.text = "Товары в «${basket.store}»: ${MoneyFormatter.formatKop(sub)}"
            }

            val rem = basket.dynamicRemainingBudgetKop()
            if (basket.budgetKop != null && rem != null) {
                if (rem >= 0) {
                    metaParts.add("Запас до бюджета ${MoneyFormatter.formatKop(basket.budgetKop)}: ${MoneyFormatter.formatKop(rem)}")
                } else {
                    metaParts.add("Сверх бюджета на ${MoneyFormatter.formatKop(-rem)}")
                }
            }
            val alreadyWarnedDelivery = msg.warnings.any { w ->
                val low = WarningFormatter.formatWarning(w).lowercase()
                low.contains("доставк") || low.contains("сбор")
            }
            if (confirmedTotal == null && basket.deliveryKop == null && !alreadyWarnedDelivery) {
                metaParts.add("Доставка и сборы уточняются в Яндекс Еде")
            }
            txtBasketMeta.text = metaParts.joinToString(" · ")
            txtBasketMeta.visibility = if (metaParts.isEmpty()) View.GONE else View.VISIBLE
        }

        private fun dp(value: Int): Int = (value * itemView.resources.displayMetrics.density + 0.5f).toInt()

        private fun openPhoto(card: ChatProductCard) {
            if (card.imageUrl.isNullOrBlank()) return
            val photo = ImageView(itemView.context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = "Фото: ${card.name}"
                adjustViewBounds = true
                minimumHeight = dp(180)
            }
            ImageLoader.load(photo, card.imageUrl)
            AlertDialog.Builder(itemView.context).setTitle(card.name).setView(photo)
                .setPositiveButton("Закрыть", null).show()
        }

        private fun renderChoiceGroups(msg: ChatMessage, panel: ChoicePanel) {
            val ctx = itemView.context
            containerProducts.removeAllViews()
            containerProducts.visibility = View.VISIBLE
            fun line(value: String, prominent: Boolean = false) = TextView(ctx).apply {
                text = value
                textSize = if (prominent) 15f else 13f
                setTextColor(if (prominent) 0xFF111827.toInt() else 0xFF374151.toInt())
                if (prominent) setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, dp(8), 0, dp(4))
            }
            for (group in panel.plan.groups) {
                val quantityLabel = if (group.by == "pieces") "шт." else "уп."
                containerProducts.addView(line("${group.label} · ${group.quantity} $quantityLabel", true))
                if (group.options.isEmpty()) {
                    containerProducts.addView(line("Подходящих вариантов нет. Набор не будет отправлен."))
                    continue
                }
                for (option in group.options) {
                    val card = option.product
                    val isSelected = panel.selected[group.id] == option.id
                    val isEnabledChoice = panel.phase == ChoicePhase.CHOOSING
                    val row = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(10), dp(10), dp(10), dp(10))
                        setBackgroundResource(
                            if (isSelected) R.drawable.bg_product_card_selected
                            else R.drawable.bg_product_card
                        )
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(8) }
                        isClickable = isEnabledChoice
                        isFocusable = isEnabledChoice
                        if (isEnabledChoice) {
                            setOnClickListener { onChooseOption?.invoke(msg.id, group.id, option.id) }
                        }
                    }
                    val image = ImageView(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)).apply { marginEnd = dp(10) }
                        setBackgroundResource(R.drawable.bg_thumb_frame)
                        setPadding(dp(4), dp(4), dp(4), dp(4))
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        contentDescription = "Открыть фото: ${card.name}"
                        if (!card.imageUrl.isNullOrBlank()) {
                            setOnClickListener { openPhoto(card) }
                            isFocusable = true
                        }
                    }
                    ImageLoader.load(image, card.imageUrl)
                    row.addView(image)

                    val infoCol = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    val txtTitle = TextView(ctx).apply {
                        text = card.name
                        textSize = 14f
                        setTextColor(0xFF111827.toInt())
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }
                    val weight = card.formattedWeight()
                    val showWeight = weight.isNotBlank() && !card.name.lowercase().contains(weight.lowercase())
                    val storesHint = if (card.storesCount > 1) "в ${card.storesCount} магазинах" else null
                    val metaText = listOfNotNull(
                        weight.takeIf { showWeight },
                        storesHint
                    ).joinToString(" · ")
                    val txtMeta = TextView(ctx).apply {
                        text = metaText
                        textSize = 12f
                        setTextColor(0xFF6B7280.toInt())
                        setPadding(0, dp(2), 0, dp(2))
                    }
                    val minKop = card.minPriceKop ?: card.unitPriceKop
                    val maxKop = card.maxPriceKop ?: card.unitPriceKop
                    val priceLabel = if (maxKop > minKop) {
                        "от ${MoneyFormatter.formatKop(minKop)} до ${MoneyFormatter.formatKop(maxKop)}"
                    } else {
                        MoneyFormatter.formatKop(minKop)
                    }
                    val txtPrice = TextView(ctx).apply {
                        text = priceLabel
                        textSize = 15f
                        setTextColor(0xFF111827.toInt())
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                    }
                    infoCol.addView(txtTitle)
                    if (metaText.isNotBlank()) infoCol.addView(txtMeta)
                    infoCol.addView(txtPrice)
                    row.addView(infoCol)

                    val radio = RadioButton(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { marginStart = dp(6) }
                        buttonTintList = android.content.res.ColorStateList.valueOf(0xFF0F766E.toInt())
                        contentDescription = "${group.label}: ${card.name}"
                        isChecked = isSelected
                        isEnabled = isEnabledChoice
                        setOnClickListener { onChooseOption?.invoke(msg.id, group.id, option.id) }
                    }
                    row.addView(radio)
                    containerProducts.addView(row)
                }
            }
            when (panel.phase) {
                ChoicePhase.SUBMITTING -> containerProducts.addView(line("Проверяю выбранный набор…"))
                ChoicePhase.RETRYABLE -> {
                    containerProducts.addView(line(panel.detail ?: "Подтверждение не получено."))
                    containerProducts.addView(Button(ctx).apply {
                        text = "Повторить проверку"
                        setTextColor(0xFF111827.toInt())
                        setBackgroundColor(0xFFFCE000.toInt())
                        setOnClickListener { onRetryChoices?.invoke(msg.id) }
                    })
                }
                ChoicePhase.STALE, ChoicePhase.FAILED ->
                    containerProducts.addView(line(panel.detail ?: "Попроси показать варианты снова."))
                ChoicePhase.CHOOSING -> Unit
            }
        }

        private fun renderProductCards(
            cards: List<ChatProductCard>,
            readOnly: Boolean = false,
            onQtyChanged: (() -> Unit)?
        ) {
            containerProducts.removeAllViews()
            if (cards.isEmpty()) {
                containerProducts.visibility = View.GONE
                return
            }
            containerProducts.visibility = View.VISIBLE
            val inflater = LayoutInflater.from(itemView.context)
            for (card in cards) {
                val cardView = inflater.inflate(R.layout.item_product_card, containerProducts, false)
                val img = cardView.findViewById<ImageView>(R.id.imgProduct)
                val txtName = cardView.findViewById<TextView>(R.id.txtProductName)
                val txtSub = cardView.findViewById<TextView>(R.id.txtProductSub)
                val txtPrice = cardView.findViewById<TextView>(R.id.txtProductPrice)
                val txtQty = cardView.findViewById<TextView>(R.id.txtQty)
                val btnMinus = cardView.findViewById<Button>(R.id.btnQtyMinus)
                val btnPlus = cardView.findViewById<Button>(R.id.btnQtyPlus)

                ImageLoader.load(img, card.imageUrl)
                if (readOnly && !card.imageUrl.isNullOrBlank()) {
                    img.contentDescription = "Открыть фото: ${card.name}"
                    img.setOnClickListener { openPhoto(card) }
                }
                if (readOnly) {
                    btnMinus.visibility = View.GONE
                    btnPlus.visibility = View.GONE
                }
                txtName.text = card.name
                val subParts = listOfNotNull(
                    card.store.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) },
                    card.formattedWeight().takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) },
                    card.promoCondition?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
                )
                txtSub.text = subParts.joinToString(" · ")

                fun refreshLine() {
                    txtQty.text = card.packs.toString()
                    txtPrice.text = if (card.packs > 1) {
                        "${MoneyFormatter.formatKop(card.lineTotalKop)} (${card.packs} × ${MoneyFormatter.formatKop(card.unitPriceKop)})"
                    } else {
                        MoneyFormatter.formatKop(card.unitPriceKop)
                    }
                }
                refreshLine()

                btnMinus.setOnClickListener {
                    if (card.packs > 1) {
                        card.packs -= 1
                        refreshLine()
                        onQtyChanged?.invoke()
                    }
                }
                btnPlus.setOnClickListener {
                    if (card.packs < 20) {
                        card.packs += 1
                        refreshLine()
                        onQtyChanged?.invoke()
                    }
                }
                containerProducts.addView(cardView)
            }
        }
    }
}
