package ru.playinspirits.yandexedamcp

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ru.playinspirits.yandexedamcp.chat.AiProvider
import ru.playinspirits.yandexedamcp.chat.AutoClearEvaluation
import ru.playinspirits.yandexedamcp.chat.ChatAdapter
import ru.playinspirits.yandexedamcp.chat.ChatMessage
import ru.playinspirits.yandexedamcp.chat.ChoicePanel
import ru.playinspirits.yandexedamcp.chat.ChoicePhase
import ru.playinspirits.yandexedamcp.chat.DialogLifecycleManager
import ru.playinspirits.yandexedamcp.chat.DialogStateStore
import ru.playinspirits.yandexedamcp.chat.DraftItem
import ru.playinspirits.yandexedamcp.chat.GatewayConfig
import ru.playinspirits.yandexedamcp.chat.GroceryGatewayClient
import ru.playinspirits.yandexedamcp.chat.HistoryTurn
import ru.playinspirits.yandexedamcp.chat.MoneyFormatter
import ru.playinspirits.yandexedamcp.chat.StoreBasket
import ru.playinspirits.yandexedamcp.chat.TransferStatus
import ru.playinspirits.yandexedamcp.transfer.CartTransferEngine
import ru.playinspirits.yandexedamcp.transfer.CartTransferListener
import ru.playinspirits.yandexedamcp.transfer.CartTransferResult
import ru.playinspirits.yandexedamcp.transfer.ItemTransferStatus
import ru.playinspirits.yandexedamcp.transfer.TransferCartRequest
import ru.playinspirits.yandexedamcp.voice.RussianTextFormatter
import ru.playinspirits.yandexedamcp.voice.VoskVoiceInputController
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "groceryai_mobile_prefs"
        private const val KEY_GATEWAY_URL = "gateway_url"
        private const val KEY_GATEWAY_TOKEN = "gateway_token"
        private const val KEY_GATEWAY_TLS_PIN = "gateway_tls_pin"
        private const val KEY_AI_PROVIDER = "ai_provider"
        private const val KEY_GROUPED_CHOICES = "grouped_choices_enabled"
        private const val KEY_LEGACY_CHAT_HISTORY = "chat_history_v1"
        private const val DEFAULT_EMULATOR_URL = "https://10.0.2.2:8765"
        private const val WELCOME_TEXT =
            "Привет! Я GroceryAI. Напишите или продиктуйте, какие продукты подобрать — я сравню магазины и подготовлю корзину для переноса в Яндекс Еду."
    }

    private lateinit var mainPanel: LinearLayout
    private lateinit var webOverlayPanel: LinearLayout
    private lateinit var txtStatusSubtitle: TextView
    private lateinit var txtWebOverlayHint: TextView
    private lateinit var txtVoiceStatus: TextView
    private lateinit var btnClearChatTop: Button
    private lateinit var btnSettings: Button
    private lateinit var btnAuthDone: Button
    private lateinit var btnMic: Button
    private lateinit var btnSend: Button
    private lateinit var checkboxGrouped: CheckBox
    private lateinit var editMessage: EditText
    private lateinit var recyclerChat: RecyclerView
    private lateinit var webView: WebView

    private lateinit var transferEngine: CartTransferEngine
    private lateinit var chatAdapter: ChatAdapter
    private lateinit var voiceController: VoskVoiceInputController
    private lateinit var dialogStateStore: DialogStateStore
    private lateinit var lifecycleManager: DialogLifecycleManager

    private val gatewayClient = GroceryGatewayClient()
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val updateExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val messages = mutableListOf<ChatMessage>()
    private val transferLogs = ArrayDeque<String>(100)
    private var voiceBaseText: String = ""
    private var autoClearRunnable: Runnable? = null
    private var latestChatTurnId: String? = null
    private var isChatRequestInFlight: Boolean = false

    private fun setSendInFlight(inFlight: Boolean) {
        isChatRequestInFlight = inFlight
        btnSend.isEnabled = !inFlight
        btnSend.alpha = if (inFlight) 0.5f else 1f
    }

    private fun appendTransferLog(line: String) {
        if (transferLogs.size >= 100) transferLogs.removeFirst()
        transferLogs.addLast(line.take(400))
    }

    private val requestMicPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startOrToggleVoice()
        } else {
            Toast.makeText(this, "Для локальной диктовки нужен доступ к микрофону", Toast.LENGTH_SHORT).show()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        mainPanel = findViewById(R.id.mainPanel)
        webOverlayPanel = findViewById(R.id.webOverlayPanel)
        txtStatusSubtitle = findViewById(R.id.txtStatusSubtitle)
        findViewById<TextView>(R.id.txtAppVersion).text = "v${BuildConfig.VERSION_NAME}"
        txtWebOverlayHint = findViewById(R.id.txtWebOverlayHint)
        txtVoiceStatus = findViewById(R.id.txtVoiceStatus)
        btnClearChatTop = findViewById(R.id.btnClearChatTop)
        btnSettings = findViewById(R.id.btnSettings)
        btnAuthDone = findViewById(R.id.btnAuthDone)
        btnMic = findViewById(R.id.btnMic)
        btnSend = findViewById(R.id.btnSend)
        checkboxGrouped = findViewById(R.id.checkboxGroupedChoices)
        editMessage = findViewById(R.id.editMessage)
        recyclerChat = findViewById(R.id.recyclerChat)
        webView = findViewById(R.id.webView)

        dialogStateStore = DialogStateStore.forContext(applicationContext)
        lifecycleManager = DialogLifecycleManager(dialogStateStore)
        migrateLegacyHistoryIfNeeded()

        applySystemInsets()
        setupTransferEngine()
        setupWebView()
        setupChatList()
        setupVoiceInput()
        setupControls()

        restoreDialogAndCheckAutoClear()
        refreshGatewayStatus()
        startAutoUpdateCheck()
    }

    private fun startAutoUpdateCheck() {
        val banner = findViewById<View>(R.id.layoutUpdateBanner)
        val txtStatus = findViewById<TextView>(R.id.txtUpdateStatus)
        val progress = findViewById<android.widget.ProgressBar>(R.id.progressUpdate)
        val btnInstall = findViewById<Button>(R.id.btnInstallUpdate)

        AppUpdater.checkAndAutoUpdate(
            context = applicationContext,
            currentVersion = BuildConfig.VERSION_NAME,
            executor = updateExecutor,
            mainHandler = mainHandler,
            callback = object : AppUpdater.Callback {
                override fun onProgress(statusText: String, percent: Int, indeterminate: Boolean) {
                    banner.visibility = View.VISIBLE
                    btnInstall.visibility = View.GONE
                    txtStatus.text = statusText
                    progress.visibility = View.VISIBLE
                    progress.isIndeterminate = indeterminate
                    if (!indeterminate) progress.progress = percent
                }

                override fun onReadyToInstall(version: String, apkFile: java.io.File) {
                    banner.visibility = View.VISIBLE
                    progress.visibility = View.GONE
                    txtStatus.text = "Обновление $version скачано — запускаю установку..."
                    btnInstall.visibility = View.VISIBLE
                    btnInstall.setOnClickListener { AppUpdater.launchInstall(this@MainActivity, apkFile) }
                    AppUpdater.launchInstall(this@MainActivity, apkFile)
                }

                override fun onError(message: String) {
                    banner.visibility = View.VISIBLE
                    progress.visibility = View.GONE
                    btnInstall.visibility = View.GONE
                    txtStatus.text = message
                }

                override fun onUpToDate() {
                    banner.visibility = View.GONE
                }
            }
        )
    }

    override fun onResume() {
        super.onResume()
        checkAutoClearAndScheduleForegroundTimer()
    }

    override fun onPause() {
        super.onPause()
        cancelForegroundAutoClearTimer()
    }

    private fun migrateLegacyHistoryIfNeeded() {
        if (dialogStateStore.exists()) return
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_LEGACY_CHAT_HISTORY, null) ?: return
        try {
            val arr = org.json.JSONArray(raw)
            val migrated = mutableListOf<ChatMessage>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val txt = obj.optString("text", "")
                if (txt.isBlank()) continue
                migrated.add(
                    ChatMessage(
                        id = obj.optString("id", UUID.randomUUID().toString()),
                        isUser = obj.optBoolean("isUser", false),
                        text = txt
                    )
                )
            }
            if (migrated.isNotEmpty()) {
                lifecycleManager.updateDialogContent(migrated)
            }
            prefs.edit().remove(KEY_LEGACY_CHAT_HISTORY).apply()
        } catch (_: Exception) {
        }
    }

    private fun restoreDialogAndCheckAutoClear() {
        when (val eval = lifecycleManager.evaluateAutoClear()) {
            is AutoClearEvaluation.Cleared -> {
                resetUiToWelcome()
                flushPendingServerClearAsync()
            }
            is AutoClearEvaluation.Scheduled -> {
                loadMessagesFromState()
                scheduleForegroundAutoClearTimer(eval.remainingMs)
                if (lifecycleManager.pendingServerClearDialogId() != null) {
                    flushPendingServerClearAsync()
                }
            }
            AutoClearEvaluation.NotDue -> {
                loadMessagesFromState()
                if (lifecycleManager.pendingServerClearDialogId() != null) {
                    flushPendingServerClearAsync()
                }
            }
        }
    }

    private fun loadMessagesFromState() {
        val persisted = lifecycleManager.state().messages
        messages.clear()
        if (persisted.isNotEmpty()) {
            messages.addAll(persisted)
        } else {
            messages.add(ChatMessage(id = UUID.randomUUID().toString(), isUser = false, text = WELCOME_TEXT))
        }
        chatAdapter.notifyDataSetChanged()
        recyclerChat.scrollToPosition(messages.size - 1)
    }

    private fun resetUiToWelcome() {
        cancelForegroundAutoClearTimer()
        messages.clear()
        messages.add(ChatMessage(id = UUID.randomUUID().toString(), isUser = false, text = WELCOME_TEXT))
        chatAdapter.notifyDataSetChanged()
        recyclerChat.scrollToPosition(messages.size - 1)
    }

    private fun checkAutoClearAndScheduleForegroundTimer() {
        cancelForegroundAutoClearTimer()
        when (val eval = lifecycleManager.evaluateAutoClear()) {
            is AutoClearEvaluation.Cleared -> {
                resetUiToWelcome()
                flushPendingServerClearAsync()
            }
            is AutoClearEvaluation.Scheduled -> {
                scheduleForegroundAutoClearTimer(eval.remainingMs)
            }
            AutoClearEvaluation.NotDue -> Unit
        }
    }

    private fun scheduleForegroundAutoClearTimer(delayMs: Long) {
        cancelForegroundAutoClearTimer()
        val runnable = Runnable {
            autoClearRunnable = null
            checkAutoClearAndScheduleForegroundTimer()
        }
        autoClearRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs.coerceAtLeast(1L))
    }

    private fun cancelForegroundAutoClearTimer() {
        autoClearRunnable?.let { mainHandler.removeCallbacks(it) }
        autoClearRunnable = null
    }

    private fun flushPendingServerClearAsync() {
        val cfg = loadGatewayConfig()
        ioExecutor.execute {
            lifecycleManager.flushPendingServerClear { oldDialogId ->
                gatewayClient.clearChat(cfg, oldDialogId)
            }
        }
    }

    private fun applySystemInsets() {
        val insetTypes = WindowInsetsCompat.Type.systemBars() or
            WindowInsetsCompat.Type.displayCutout() or
            WindowInsetsCompat.Type.ime()
        for (panel in listOf(mainPanel, webOverlayPanel)) {
            ViewCompat.setOnApplyWindowInsetsListener(panel) { v, windowInsets ->
                val bars = windowInsets.getInsets(insetTypes)
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                windowInsets
            }
            ViewCompat.requestApplyInsets(panel)
        }
    }

    private fun setupChatList() {
        chatAdapter = ChatAdapter(
            messages = messages,
            onTransferBasket = { basket -> confirmAndTransferBasket(basket) },
            onDialogInteraction = { interactedBasket, mutateDraft ->
                cancelForegroundAutoClearTimer()
                lifecycleManager.onUserContinuedDialog()
                val updatedDraft = if (mutateDraft) {
                    interactedBasket?.items?.map { DraftItem.fromProductCard(it) }
                } else {
                    null
                }
                lifecycleManager.updateDialogContent(
                    messages = messages,
                    draftItems = updatedDraft,
                    cancelTimer = true
                )
            },
            onChooseOption = { msgId, groupId, optionId -> chooseOption(msgId, groupId, optionId) },
            onRetryChoices = { msgId -> retryChoice(msgId) }
        )
        recyclerChat.layoutManager = LinearLayoutManager(this).apply {
            stackFromEnd = true
        }
        recyclerChat.adapter = chatAdapter
    }

    private fun setupVoiceInput() {
        voiceController = VoskVoiceInputController(
            context = applicationContext,
            onStateChanged = { state, msg ->
                mainHandler.post {
                    when (state) {
                        VoskVoiceInputController.State.LISTENING -> {
                            btnMic.text = "⏹"
                            txtVoiceStatus.visibility = View.VISIBLE
                            txtVoiceStatus.text = msg ?: "Слушаю локально (офлайн)..."
                        }
                        VoskVoiceInputController.State.LOADING_MODEL -> {
                            txtVoiceStatus.visibility = View.VISIBLE
                            txtVoiceStatus.text = msg ?: "Загрузка локальной русской модели..."
                        }
                        VoskVoiceInputController.State.ERROR -> {
                            btnMic.text = "🎤"
                            txtVoiceStatus.visibility = View.VISIBLE
                            txtVoiceStatus.text = msg ?: "Ошибка микрофона"
                        }
                        else -> {
                            btnMic.text = "🎤"
                            txtVoiceStatus.visibility = View.GONE
                        }
                    }
                }
            },
            onPartialText = { partial ->
                mainHandler.post {
                    val combined = RussianTextFormatter.mergeWithExisting(voiceBaseText, partial, isPartial = true)
                    editMessage.setText(combined)
                    editMessage.setSelection(combined.length)
                }
            },
            onFinalSegment = { segment ->
                mainHandler.post {
                    voiceBaseText = RussianTextFormatter.mergeWithExisting(voiceBaseText, segment, isPartial = false)
                    editMessage.setText(voiceBaseText)
                    editMessage.setSelection(voiceBaseText.length)
                }
            }
        )
        // Warm up offline Russian Vosk model in background on launch
        voiceController.initModelAsync()
    }

    private fun setupControls() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        checkboxGrouped.isChecked = prefs.getBoolean(KEY_GROUPED_CHOICES, true)
        checkboxGrouped.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(KEY_GROUPED_CHOICES, checked).apply()
            if (!checked && messages.isNotEmpty()) {
                invalidateChoicePanels()
                lifecycleManager.updateDialogContent(messages, cancelTimer = true)
            }
        }
        btnClearChatTop.setOnClickListener {
            clearDialogHistory()
            Toast.makeText(this, "Диалог очищен", Toast.LENGTH_SHORT).show()
        }
        btnSettings.setOnClickListener { showSettingsDialog() }

        btnAuthDone.setOnClickListener {
            hideWebOverlay()
            Toast.makeText(this, "Возврат в чат", Toast.LENGTH_SHORT).show()
        }

        btnMic.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED
            ) {
                startOrToggleVoice()
            } else {
                requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
            }
        }

        btnSend.setOnClickListener {
            if (isChatRequestInFlight) return@setOnClickListener
            if (voiceController.state == VoskVoiceInputController.State.LISTENING) {
                voiceController.stopListening()
            }
            val text = editMessage.text?.toString()?.trim().orEmpty()
            if (text.isBlank()) return@setOnClickListener
            editMessage.setText("")
            voiceBaseText = ""
            sendChatMessage(text)
        }
    }

    private fun startOrToggleVoice() {
        if (voiceController.state != VoskVoiceInputController.State.LISTENING) {
            voiceBaseText = editMessage.text?.toString()?.trimEnd().orEmpty()
        }
        voiceController.toggleListening()
    }

    private fun loadGatewayConfig(): GatewayConfig {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val url = prefs.getString(KEY_GATEWAY_URL, DEFAULT_EMULATOR_URL).orEmpty()
        val token = prefs.getString(KEY_GATEWAY_TOKEN, "").orEmpty()
        val pin = prefs.getString(KEY_GATEWAY_TLS_PIN, "").orEmpty()
        val provider = AiProvider.fromWire(prefs.getString(KEY_AI_PROVIDER, AiProvider.GEMINI.wireValue))
        return GatewayConfig(url, token, pin, provider)
    }

    private fun saveGatewayConfig(config: GatewayConfig) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_GATEWAY_URL, config.baseUrl.trim())
            .putString(KEY_GATEWAY_TOKEN, config.bearerToken.trim())
            .putString(KEY_GATEWAY_TLS_PIN, GroceryGatewayClient.normalizePin(config.tlsPinSha256))
            .putString(KEY_AI_PROVIDER, config.aiProvider.wireValue)
            .apply()
    }

    private fun refreshGatewayStatus(quiet: Boolean = false) {
        val cfg = loadGatewayConfig()
        if (!quiet) {
            txtStatusSubtitle.setTextColor(0xFF475569.toInt())
            txtStatusSubtitle.text = "Подключение к ${cfg.baseUrl}..."
        }
        ioExecutor.execute {
            val health = gatewayClient.checkHealth(cfg)
            mainHandler.post {
                val ready = health.ok && health.providerInfo(cfg.aiProvider).available
                txtStatusSubtitle.setTextColor(
                    when {
                        !health.ok -> 0xFFB91C1C.toInt()
                        ready -> 0xFF065F46.toInt()
                        else -> 0xFF92400E.toInt()
                    }
                )
                txtStatusSubtitle.text = GroceryGatewayClient.formatHealthStatusPill(health, cfg.aiProvider)
            }
        }
    }

    private fun sendChatMessage(text: String) {
        if (isChatRequestInFlight) return
        setSendInFlight(true)
        // Any user message cancels post-transfer auto-clear timer immediately.
        cancelForegroundAutoClearTimer()
        lifecycleManager.onUserContinuedDialog()
        invalidateChoicePanels()
        val grouped = checkboxGrouped.isChecked

        val recentHistory = messages
            .filter { !it.isLoading && it.text.isNotBlank() }
            .takeLast(8)
            .map { HistoryTurn(role = if (it.isUser) "user" else "assistant", text = it.text) }

        messages.add(ChatMessage(id = UUID.randomUUID().toString(), isUser = true, text = text))
        lifecycleManager.updateDialogContent(messages, cancelTimer = true)

        val cfg = loadGatewayConfig()
        val loadingText = when (cfg.aiProvider) {
            AiProvider.GEMINI -> "Запрашиваю Gemini API + GroceryAI..."
            AiProvider.LOCAL -> "Запрашиваю локальную LLM + GroceryAI..."
        }
        val loadingId = UUID.randomUUID().toString()
        latestChatTurnId = loadingId
        messages.add(ChatMessage(id = loadingId, isUser = false, text = loadingText, isLoading = true))
        chatAdapter.notifyItemRangeInserted(messages.size - 2, 2)
        recyclerChat.scrollToPosition(messages.size - 1)

        ioExecutor.execute {
            // Ensure any pending clear of a previous dialog reaches the server before this request.
            lifecycleManager.flushPendingServerClear { oldDialogId ->
                gatewayClient.clearChat(cfg, oldDialogId)
            }
            val currentState = lifecycleManager.state()
            val requestDialogId = currentState.dialogId
            val resp = gatewayClient.sendMessage(
                config = cfg,
                message = text,
                history = recentHistory,
                dialogId = requestDialogId,
                provider = cfg.aiProvider,
                draftItems = currentState.draftItems,
                groupedChoices = grouped
            )
            mainHandler.post {
                if (isDestroyed || isFinishing) return@post
                if (latestChatTurnId == loadingId) {
                    setSendInFlight(false)
                }
                if (lifecycleManager.state().dialogId != requestDialogId) {
                    return@post
                }
                val idx = messages.indexOfFirst { it.id == loadingId }
                val chooseHere = resp.choicePlan?.takeIf {
                    resp.ok && grouped && checkboxGrouped.isChecked && latestChatTurnId == loadingId &&
                        it.dialogId == requestDialogId
                }
                val skipPlan = resp.choicePlan != null && chooseHere == null
                val replyMsg = ChatMessage(
                    id = loadingId,
                    isUser = false,
                    text = if (skipPlan) "Эти варианты относятся к предыдущему запросу и больше недоступны."
                        else resp.reply.ifBlank { "Готово." },
                    warnings = resp.warnings,
                    missingItems = if (resp.ok) resp.missingItems else emptyList(),
                    baskets = if (resp.ok && !grouped) resp.baskets else emptyList(),
                    products = if (resp.ok) resp.products else emptyList(),
                    choicePanel = chooseHere?.let { ChoicePanel.new(it, cfg) }
                )
                if (idx >= 0) {
                    messages[idx] = replyMsg
                    chatAdapter.notifyItemChanged(idx)
                } else {
                    messages.add(replyMsg)
                    chatAdapter.notifyItemInserted(messages.size - 1)
                }

                if (resp.ok) {
                    val nextDraft = when {
                        grouped -> null
                        resp.hasDraftField -> resp.draftItems
                        resp.baskets.isNotEmpty() -> resp.baskets[0].items.map { DraftItem.fromProductCard(it) }
                        else -> null
                    }
                    lifecycleManager.updateDialogContent(
                        messages = messages,
                        draftItems = nextDraft,
                        cancelTimer = true
                    )
                    refreshGatewayStatus(quiet = true)
                } else {
                    lifecycleManager.onErrorReported()
                    lifecycleManager.updateDialogContent(
                        messages = messages,
                        draftItems = null,
                        cancelTimer = true
                    )
                }
                recyclerChat.scrollToPosition(messages.size - 1)
            }
        }
    }

    private fun invalidateChoicePanels() {
        messages.indices.forEach { index ->
            val panel = messages[index].choicePanel ?: return@forEach
            if (panel.phase in setOf(ChoicePhase.CHOOSING, ChoicePhase.SUBMITTING, ChoicePhase.RETRYABLE)) {
                messages[index] = messages[index].copy(choicePanel = panel.copy(phase = ChoicePhase.STALE,
                    detail = "Открыт новый запрос. Если нужно, попроси показать варианты ещё раз."))
                chatAdapter.notifyItemChanged(index)
            }
        }
    }

    private fun chooseOption(msgId: String, groupId: String, optionId: String) {
        updateChoicePanel(msgId) { old -> old.select(groupId, optionId) }
    }

    private fun retryChoice(msgId: String) {
        updateChoicePanel(msgId) { old -> old.retry() }
    }

    private fun updateChoicePanel(msgId: String, transform: (ChoicePanel) -> ChoicePanel) {
        val index = messages.indexOfFirst { it.id == msgId }
        val msg = messages.getOrNull(index) ?: return
        val panel = msg.choicePanel ?: return
        val cfg = loadGatewayConfig()
        if (lifecycleManager.state().dialogId != panel.plan.dialogId) return
        val next = if (!panel.matches(cfg)) {
            panel.copy(phase = ChoicePhase.STALE, detail = "Подключение или модель изменились. Запроси варианты снова.")
        } else transform(panel)
        if (next == panel) return
        cancelForegroundAutoClearTimer()
        lifecycleManager.onUserContinuedDialog()
        messages[index] = msg.copy(choicePanel = next)
        // Persist explicit selections and the key before launching the one network operation.
        lifecycleManager.updateDialogContent(messages, cancelTimer = true)
        chatAdapter.notifyItemChanged(index)
        val request = next.request() ?: return
        ioExecutor.execute {
            val outcome = gatewayClient.finalizeChoices(cfg, request)
            mainHandler.post {
                if (isDestroyed || isFinishing || lifecycleManager.state().dialogId != request.dialogId) return@post
                val updatedIndex = messages.indexOfFirst { it.id == msgId }
                val previous = messages.getOrNull(updatedIndex) ?: return@post
                val active = previous.choicePanel ?: return@post
                if (active.phase != ChoicePhase.SUBMITTING || active.key != request.idempotencyKey ||
                    active.plan.planId != request.planId) return@post
                messages[updatedIndex] = if (outcome.status == "preview") {
                    if (outcome.storeBaskets.isNotEmpty()) {
                        previous.copy(
                            text = outcome.detail,
                            choicePanel = null,
                            products = emptyList(),
                            baskets = outcome.storeBaskets,
                            selectedBasketIndex = 0,
                            isChoicePreview = false,
                            isFinalizePreview = true,
                            warnings = outcome.warnings
                        )
                    } else {
                        val sum = outcome.merchandiseKop?.let(MoneyFormatter::formatKop)
                        val note = sum?.let { "\nТовары: $it, без доставки и сборов." }.orEmpty()
                        previous.copy(text = "${outcome.detail}$note\nВ Яндекс Еду ничего не перенесено.",
                            choicePanel = null, products = outcome.items, baskets = emptyList(),
                            isChoicePreview = true, warnings = outcome.warnings)
                    }
                } else {
                    val phase = when {
                        outcome.retryable -> ChoicePhase.RETRYABLE
                        outcome.status in setOf("stale_options", "plan_expired", "revision_conflict") -> ChoicePhase.STALE
                        else -> ChoicePhase.FAILED
                    }
                    previous.copy(choicePanel = active.copy(phase = phase, detail = outcome.detail))
                }
                // Preview is never a draft mutation, basket transfer, or order.
                lifecycleManager.updateDialogContent(messages, cancelTimer = true)
                chatAdapter.notifyItemChanged(updatedIndex)
            }
        }
    }

    private fun addAssistantMessage(text: String, cancelTimer: Boolean = true) {
        messages.add(ChatMessage(id = UUID.randomUUID().toString(), isUser = false, text = text))
        chatAdapter.notifyItemInserted(messages.size - 1)
        lifecycleManager.updateDialogContent(messages, cancelTimer = cancelTimer)
        recyclerChat.scrollToPosition(messages.size - 1)
    }

    private fun clearDialogHistory() {
        latestChatTurnId = null
        setSendInFlight(false)
        lifecycleManager.clearManually()
        resetUiToWelcome()
        flushPendingServerClearAsync()
    }

    private fun confirmAndTransferBasket(basket: StoreBasket) {
        if (basket.isSplit) {
            val byStore = basket.items.groupBy { it.store.ifBlank { basket.store } }
            if (byStore.size > 1) {
                val entries = byStore.entries.toList()
                val labels = entries.map { (storeName, items) ->
                    val sum = items.sumOf { it.lineTotalKop }
                    "$storeName (${items.size} поз. · ${MoneyFormatter.formatKop(sum)})"
                }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("Мультизаказ: выберите магазин для переноса")
                    .setItems(labels) { _, which ->
                        val (storeName, storeItems) = entries[which]
                        val subBasket = basket.copy(
                            store = storeName,
                            isSplit = false,
                            placeSlug = storeItems.firstOrNull { it.storePoint.isNotBlank() }?.storePoint.orEmpty(),
                            deliveryKop = null,
                            feesKop = null,
                            items = storeItems.toMutableList()
                        )
                        confirmAndTransferBasket(subBasket)
                    }
                    .setNegativeButton("Отмена", null)
                    .show()
                return
            }
        }
        val summary = basket.items.joinToString("\n") {
            "• ${it.name} × ${it.packs} (${MoneyFormatter.formatKop(it.lineTotalKop)})"
        }
        AlertDialog.Builder(this)
            .setTitle("Перенести корзину в Яндекс Еду?")
            .setMessage("Магазин: ${basket.store}\nТовары: ${MoneyFormatter.formatKop(basket.dynamicSubtotalKop())}\n\n$summary")
            .setPositiveButton("Перенести") { _, _ ->
                startCartTransfer(basket)
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun startCartTransfer(basket: StoreBasket) {
        if (transferEngine.isBusy) {
            Toast.makeText(this, "Перенос уже выполняется", Toast.LENGTH_SHORT).show()
            return
        }
        cancelForegroundAutoClearTimer()
        lifecycleManager.onUserContinuedDialog()

        val transferItems = basket.items.map { it.toTransferItem() }
        val placeSlug = basket.placeSlug.ifBlank {
            transferItems.firstOrNull()?.placeSlug ?: ProductCatalog.STORE_SLUG
        }
        val request = TransferCartRequest(
            storeName = basket.store,
            placeSlug = placeSlug,
            targetAddress = transferEngine.lastAddressText.orEmpty(),
            items = transferItems
        )
        transferLogs.clear()
        lifecycleManager.updateDialogContent(
            messages = messages,
            draftItems = basket.items.map { DraftItem.fromProductCard(it) },
            cancelTimer = true
        )
        addAssistantMessage(
            "Запускаю перенос ${transferItems.size} поз. в корзину Яндекс Еды (${basket.store})...",
            cancelTimer = true
        )
        transferEngine.startTransfer(request)
    }

    private fun showSettingsDialog() {
        val cfg = loadGatewayConfig()
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)
        val editUrl = view.findViewById<EditText>(R.id.editGatewayUrl)
        val editToken = view.findViewById<EditText>(R.id.editGatewayToken)
        val editPin = view.findViewById<EditText>(R.id.editGatewayTlsPin)
        val radioGroupProvider = view.findViewById<RadioGroup>(R.id.radioGroupAiProvider)
        val radioGemini = view.findViewById<RadioButton>(R.id.radioProviderGemini)
        val radioLocal = view.findViewById<RadioButton>(R.id.radioProviderLocal)
        val btnTest = view.findViewById<Button>(R.id.btnDialogTestConnection)
        val txtConnStatus = view.findViewById<TextView>(R.id.txtDialogConnectionStatus)
        val btnReauth = view.findViewById<Button>(R.id.btnDialogReauth)
        val btnClearChat = view.findViewById<Button>(R.id.btnDialogClearChat)
        val btnCopyLogs = view.findViewById<Button>(R.id.btnDialogCopyLogs)

        editUrl.setText(cfg.baseUrl)
        editToken.setText(cfg.bearerToken)
        editPin.setText(cfg.tlsPinSha256)
        if (cfg.aiProvider == AiProvider.LOCAL) {
            radioLocal.isChecked = true
        } else {
            radioGemini.isChecked = true
        }

        fun selectedProvider(): AiProvider =
            if (radioGroupProvider.checkedRadioButtonId == R.id.radioProviderLocal) {
                AiProvider.LOCAL
            } else {
                AiProvider.GEMINI
            }

        btnTest.setOnClickListener {
            val testUrl = editUrl.text?.toString()?.trim().orEmpty()
            val testToken = editToken.text?.toString()?.trim().orEmpty()
            val testPin = editPin.text?.toString()?.trim().orEmpty()
            val testProvider = selectedProvider()
            val urlErr = GroceryGatewayClient.validateEndpointUrl(testUrl)
            val pinErr = GroceryGatewayClient.validatePin(testPin)
            txtConnStatus.visibility = View.VISIBLE
            if (urlErr != null || pinErr != null) {
                txtConnStatus.setTextColor(0xFFB91C1C.toInt())
                txtConnStatus.text = "Ошибка: ${urlErr ?: pinErr}"
                return@setOnClickListener
            }
            txtConnStatus.setTextColor(0xFF4B5563.toInt())
            txtConnStatus.text = "Проверяю подключение к $testUrl..."
            ioExecutor.execute {
                val health = gatewayClient.checkHealth(GatewayConfig(testUrl, testToken, testPin, testProvider))
                mainHandler.post {
                    val providerReady = health.ok && health.providerInfo(testProvider).available
                    txtConnStatus.setTextColor(
                        when {
                            !health.ok -> 0xFFB91C1C.toInt()
                            providerReady -> 0xFF15803D.toInt()
                            else -> 0xFFB45309.toInt()
                        }
                    )
                    txtConnStatus.text = GroceryGatewayClient.formatDialogHealthCheck(
                        health = health,
                        selectedProvider = testProvider,
                        hasToken = testToken.isNotBlank()
                    )
                }
            }
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("Подключение GroceryAI")
            .setView(view)
            .setPositiveButton("Сохранить") { _, _ ->
                val newUrl = editUrl.text?.toString()?.trim().orEmpty()
                val newPin = editPin.text?.toString()?.trim().orEmpty()
                val err = GroceryGatewayClient.validateEndpointUrl(newUrl) ?: GroceryGatewayClient.validatePin(newPin)
                if (err != null) {
                    Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                // Switching provider MUST NOT reset dialog history, draft basket, or preferences.
                saveGatewayConfig(
                    GatewayConfig(
                        baseUrl = newUrl,
                        bearerToken = editToken.text?.toString()?.trim().orEmpty(),
                        tlsPinSha256 = newPin,
                        aiProvider = selectedProvider()
                    )
                )
                refreshGatewayStatus()
            }
            .setNegativeButton("Отмена", null)
            .create()

        btnReauth.setOnClickListener {
            dialog.dismiss()
            showWebOverlay("Войдите в Яндекс ID, выберите адрес доставки и нажмите «Готово».")
            webView.loadUrl("https://eda.yandex.ru/")
        }

        btnClearChat.setOnClickListener {
            dialog.dismiss()
            clearDialogHistory()
            Toast.makeText(this, "Диалог очищен", Toast.LENGTH_SHORT).show()
        }

        btnCopyLogs.setOnClickListener {
            val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText("GroceryAI Logs", transferLogs.joinToString("\n")))
            Toast.makeText(this, "Журнал скопирован", Toast.LENGTH_SHORT).show()
        }

        dialog.show()
    }

    private fun setupTransferEngine() {
        transferEngine = CartTransferEngine(
            webView = webView,
            mainHandler = mainHandler,
            listener = object : CartTransferListener {
                override fun onLog(line: String) {
                    appendTransferLog(line)
                }

                override fun onNeedManualAction(reason: String) {
                    showWebOverlay(reason)
                }

                override fun onTransferFinished(result: CartTransferResult) {
                    val v = result.verification
                    val matched = v.matchedProducts.size
                    val requested = result.request.items.size
                    val addFailures = result.itemStatuses.values.count {
                        it == ItemTransferStatus.OUT_OF_STOCK ||
                            it == ItemTransferStatus.NOT_FOUND ||
                            it == ItemTransferStatus.BUTTON_NOT_FOUND
                    }
                    val totalsNote = buildString {
                        val cs = result.cartState
                        if (cs is CartReadState.ItemsRead && cs.actualTotals != null) {
                            val parts = listOfNotNull(
                                cs.actualTotals.total?.let { "Итого в Яндекс Еде: $it" },
                                cs.actualTotals.delivery?.let { "доставка: $it" },
                                cs.actualTotals.serviceFee?.let { "сервисный сбор: $it" }
                            )
                            if (parts.isNotEmpty()) {
                                append("\nФактический расчёт корзины: ")
                                append(parts.joinToString(", "))
                                append(".")
                            }
                        }
                    }

                    val transferStatus = lifecycleManager.onTransferFinished(result)
                    val msg = when {
                        result.abortedReason != null ->
                            "Перенос остановлен (требуется ручное действие): ${result.abortedReason}"
                        transferStatus == TransferStatus.FULL_CONFIRMED ->
                            "Корзина перенесена в Яндекс Еду! Подтверждено $matched/$requested поз.$totalsNote\nОформление и оплата — в официальном приложении."
                        result.cartState !is CartReadState.ItemsRead ->
                            "Ошибка проверки корзины (добавление выполнено, но экран корзины не прочитан: ${v.reason}). Проверьте корзину в Яндекс Еде перед повторным переносом."
                        addFailures > 0 ->
                            "Ошибка добавления $addFailures поз. из $requested; подтверждено в корзине: $matched/$requested.$totalsNote"
                        else ->
                            "Частичное подтверждение: в корзине найдено $matched/$requested поз. (${v.reason}).$totalsNote"
                    }
                    // Keep the newly set FULL_CONFIRMED timer intact when appending the confirmation message.
                    addAssistantMessage(msg, cancelTimer = false)
                    if (transferStatus == TransferStatus.FULL_CONFIRMED) {
                        checkAutoClearAndScheduleForegroundTimer()
                    }
                }
            }
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadsImagesAutomatically = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            userAgentString = userAgentString.replace("; wv", "")
        }
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                if (!UrlGuard.isAllowedAutomationUrl(url) && !UrlGuard.isAuthUrl(url)) {
                    appendTransferLog("Блокирован переход вне allowlist: $url")
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                val safeUrl = url ?: return
                if (transferEngine.isBusy) {
                    transferEngine.onPageFinished(safeUrl)
                }
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame == true) {
                    val desc = error?.description?.toString() ?: "ошибка сети"
                    appendTransferLog("WebView ошибка: $desc")
                    if (transferEngine.isBusy) {
                        transferEngine.onMainFrameNetworkError(desc)
                    }
                }
            }

            override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                if (request?.isForMainFrame == true) {
                    val code = errorResponse?.statusCode ?: 0
                    appendTransferLog("WebView HTTP $code")
                    if (transferEngine.isBusy) {
                        transferEngine.onMainFrameHttpError(request.url?.toString().orEmpty(), code)
                    }
                }
            }
        }
    }

    private fun showWebOverlay(hint: String) {
        txtWebOverlayHint.text = hint
        webOverlayPanel.visibility = View.VISIBLE
        mainPanel.visibility = View.GONE
    }

    private fun hideWebOverlay() {
        webOverlayPanel.visibility = View.INVISIBLE
        mainPanel.visibility = View.VISIBLE
    }

    override fun onDestroy() {
        super.onDestroy()
        cancelForegroundAutoClearTimer()
        voiceController.release()
        transferEngine.cancel()
        ioExecutor.shutdownNow()
        updateExecutor.shutdownNow()
    }
}
