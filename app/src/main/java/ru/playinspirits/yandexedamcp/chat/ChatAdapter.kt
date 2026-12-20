package ru.playinspirits.yandexedamcp.chat

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import ru.playinspirits.yandexedamcp.R

class ChatAdapter(
    private val messages: MutableList<ChatMessage>,
    private val onTransferBasket: (StoreBasket) -> Unit,
    private val onDialogInteraction: ((StoreBasket?) -> Unit)? = null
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
            if (msg.warnings.isNotEmpty()) {
                txtWarnings.visibility = View.VISIBLE
                txtWarnings.text = msg.warnings.joinToString("\n") { "⚠ $it" }
            } else {
                txtWarnings.visibility = View.GONE
            }

            if (msg.baskets.isNotEmpty()) {
                val safeIdx = msg.selectedBasketIndex.coerceIn(0, msg.baskets.lastIndex)
                msg.selectedBasketIndex = safeIdx
                renderStoreChips(msg)
                renderBasket(msg, msg.baskets[safeIdx])
            } else if (msg.products.isNotEmpty()) {
                scrollStores.visibility = View.GONE
                containerBasketFooter.visibility = View.GONE
                renderProductCards(msg.products, onQtyChanged = null)
            } else {
                scrollStores.visibility = View.GONE
                containerProducts.visibility = View.GONE
                containerBasketFooter.visibility = View.GONE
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
                    text = "${basket.store} · ${MoneyFormatter.formatKop(basket.dynamicSubtotalKop())}"
                    textSize = 13f
                    setTextColor(0xFF111827.toInt())
                    setPadding(28, 14, 28, 14)
                    setBackgroundResource(
                        if (idx == msg.selectedBasketIndex) R.drawable.bg_chip_store_selected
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
                        onDialogInteraction?.invoke(msg.baskets[idx])
                    }
                }
                containerStoreChips.addView(chip)
            }
        }

        private fun renderBasket(msg: ChatMessage, basket: StoreBasket) {
            renderProductCards(basket.items) {
                updateBasketFooter(msg, basket)
                renderStoreChips(msg)
                onDialogInteraction?.invoke(basket)
            }
            containerBasketFooter.visibility = View.VISIBLE
            updateBasketFooter(msg, basket)
            btnTransfer.setOnClickListener { onTransferBasket(basket) }
        }

        private fun updateBasketFooter(msg: ChatMessage, basket: StoreBasket) {
            val sub = basket.dynamicSubtotalKop()
            val confirmedTotal = basket.dynamicConfirmedTotalKop()
            txtBasketTotal.text = if (confirmedTotal != null) {
                "Итого в «${basket.store}»: ${MoneyFormatter.formatKop(confirmedTotal)} (с доставкой)"
            } else {
                "Товары в «${basket.store}»: ${MoneyFormatter.formatKop(sub)}"
            }

            val metaParts = mutableListOf<String>()
            val rem = basket.dynamicRemainingBudgetKop()
            if (basket.budgetKop != null && rem != null) {
                if (rem >= 0) {
                    metaParts.add("Запас до бюджета ${MoneyFormatter.formatKop(basket.budgetKop)}: ${MoneyFormatter.formatKop(rem)}")
                } else {
                    metaParts.add("Сверх бюджета на ${MoneyFormatter.formatKop(-rem)}")
                }
            }
            val alreadyWarnedDelivery = msg.warnings.any { w ->
                val low = w.lowercase()
                low.contains("доставк") || low.contains("сбор")
            }
            if (confirmedTotal == null && !alreadyWarnedDelivery) {
                metaParts.add("Доставка и сборы уточняются в Яндекс Еде")
            }
            txtBasketMeta.text = metaParts.joinToString(" · ")
            txtBasketMeta.visibility = if (metaParts.isEmpty()) View.GONE else View.VISIBLE
        }

        private fun renderProductCards(
            cards: List<ChatProductCard>,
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
                txtName.text = card.name
                val subParts = listOfNotNull(
                    card.store.ifBlank { null },
                    card.formattedWeight().ifBlank { null },
                    card.promoCondition?.ifBlank { null }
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
