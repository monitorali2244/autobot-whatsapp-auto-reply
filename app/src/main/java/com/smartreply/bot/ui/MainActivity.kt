package com.smartreply.bot.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.speech.RecognizerIntent
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.switchmaterial.SwitchMaterial
import com.smartreply.bot.R
import com.smartreply.bot.data.BotStorage
import com.smartreply.bot.data.QaRule
import com.smartreply.bot.databinding.ActivityMainBinding
import com.smartreply.bot.engine.ReplyEngine
import com.smartreply.bot.engine.SmartMatcher
import com.smartreply.bot.engine.TtsHelper
import com.smartreply.bot.service.WhatsAppNotificationListener
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var storage: BotStorage
    private lateinit var ttsHelper: TtsHelper
    private val bgExecutor = Executors.newSingleThreadExecutor()

    private var editingRuleId: String? = null
    private var voiceTargetIsAnswer = false

    private val languageOptions = listOf("ROMAN_URDU", "AUTO", "ENGLISH")
    private val languageLabels = listOf(
        "Roman Urdu (Recommended)",
        "Auto (Roman Urdu / English)",
        "Sirf English"
    )

    private val logReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshStats()
            if (binding.tabLogs.visibility == View.VISIBLE) renderLogs()
        }
    }

    private val voiceLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                .orEmpty()
            if (spoken.isNotBlank()) {
                val target = if (voiceTargetIsAnswer) binding.etRuleA else binding.etRuleQ
                val prev = target.text.toString().trim()
                target.setText(if (prev.isEmpty()) spoken else "$prev $spoken")
            }
        }
    }

    private val pickTxtLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.openInputStream(uri)?.use { stream ->
                    val text = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).readText()
                    binding.etImportText.setText(text.take(150_000))
                    toast("File load ho gayi! Ab Import Karein dabayein.")
                }
            } catch (e: Exception) {
                toast("File read nahi hui: ${e.message}")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        storage = BotStorage(this)
        ttsHelper = TtsHelper(this)

        setupSpinner()
        setupNavigation()
        setupActions()
        loadSettingsIntoUi()
        renderRules()
        renderLearned()
        renderLogs()
        refreshConnectionStatus()
        refreshStats()
    }

    override fun onResume() {
        super.onResume()
        refreshConnectionStatus()
        refreshStats()
        val filter = IntentFilter(WhatsAppNotificationListener.ACTION_LOG_UPDATED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(logReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(logReceiver, filter)
        }
    }

    override fun onPause() {
        super.onPause()
        try {
            unregisterReceiver(logReceiver)
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        ttsHelper.shutdown()
        bgExecutor.shutdownNow()
    }

    private fun setupSpinner() {
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, languageLabels)
        binding.spLanguage.adapter = adapter
    }

    private fun setupNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            binding.tabHome.visibility = View.GONE
            binding.tabQa.visibility = View.GONE
            binding.tabLearn.visibility = View.GONE
            binding.tabSettings.visibility = View.GONE
            binding.tabLogs.visibility = View.GONE

            when (item.itemId) {
                R.id.nav_home -> {
                    binding.tabHome.visibility = View.VISIBLE
                    refreshStats()
                    refreshConnectionStatus()
                }
                R.id.nav_qa -> {
                    binding.tabQa.visibility = View.VISIBLE
                    renderRules()
                }
                R.id.nav_learn -> {
                    binding.tabLearn.visibility = View.VISIBLE
                    renderLearned()
                }
                R.id.nav_settings -> {
                    binding.tabSettings.visibility = View.VISIBLE
                }
                R.id.nav_logs -> {
                    binding.tabLogs.visibility = View.VISIBLE
                    renderLogs()
                }
            }
            true
        }
    }

    private fun setupActions() {
        // Connect WhatsApp Notification Access
        binding.btnConnectWhatsApp.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                toast("SmartReply Bot ko ON karein!")
            } catch (_: Exception) {
                toast("Notification Settings open nahi ho saki")
            }
        }

        // Ignore battery optimization so Android keeps bot alive long-term
        binding.btnBatteryOpt.setOnClickListener {
            try {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                } else {
                    toast("Battery Optimization pehle se OFF hai!")
                }
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }

        // Quick individual ON/OFF switches on Home tab
        val quickSave = {
            val s = storage.getSettings()
            storage.saveSettings(
                s.copy(
                    botEnabled = binding.swMasterBot.isChecked,
                    replyWhatsAppBusiness = binding.swWaBusiness.isChecked,
                    replyNormalWhatsApp = binding.swWaNormal.isChecked,
                    replyGroups = binding.swGroups.isChecked,
                    fixedRulesEnabled = binding.swFixedEnabled.isChecked,
                    learnedMatchEnabled = binding.swLearnedEnabled.isChecked
                )
            )
        }
        binding.swMasterBot.setOnCheckedChangeListener { _, checked ->
            quickSave()
            if (checked && !WhatsAppNotificationListener.isNotificationAccessEnabled(this)) {
                toast("Pehle Connect WhatsApp button se access allow karein!")
            }
        }
        binding.swWaBusiness.setOnCheckedChangeListener { _, _ -> quickSave() }
        binding.swWaNormal.setOnCheckedChangeListener { _, _ -> quickSave() }
        binding.swGroups.setOnCheckedChangeListener { _, _ -> quickSave() }
        binding.swFixedEnabled.setOnCheckedChangeListener { _, _ -> quickSave() }
        binding.swLearnedEnabled.setOnCheckedChangeListener { _, _ -> quickSave() }

        // Live Test Simulator
        binding.btnSimTest.setOnClickListener {
            val msg = binding.etSimInput.text.toString().trim()
            if (msg.isEmpty()) return@setOnClickListener
            binding.tvSimReply.visibility = View.VISIBLE
            binding.tvSimReply.text = "Soch raha hoon..."
            bgExecutor.execute {
                val res = ReplyEngine.generateReply(this, storage, "Test Customer", msg)
                runOnUiThread {
                    if (res != null) {
                        binding.tvSimReply.text = "[${res.source}]\n${res.reply}"
                    } else {
                        binding.tvSimReply.text = "Koi jawab nahi mila — Fixed Q&A add karein ya Gemini API key lagayein."
                    }
                }
            }
        }

        // Fixed Q&A form
        binding.btnMicQ.setOnClickListener { launchVoiceInput(false) }
        binding.btnMicA.setOnClickListener { launchVoiceInput(true) }
        binding.btnSpeakA.setOnClickListener { ttsHelper.speak(binding.etRuleA.text.toString()) }
        binding.btnSaveRule.setOnClickListener { saveRuleFromForm() }
        binding.btnClearRuleForm.setOnClickListener { resetRuleForm() }

        // Learned chats import
        binding.btnPickTxt.setOnClickListener {
            pickTxtLauncher.launch(arrayOf("text/plain", "*/*"))
        }
        binding.btnImportChats.setOnClickListener {
            val raw = binding.etImportText.text.toString()
            if (raw.isBlank()) {
                toast("Pehle chat text paste karein ya .txt file select karein")
                return@setOnClickListener
            }
            val hint = binding.etOwnerHint.text.toString().trim()
            val pairs = SmartMatcher.parseWhatsAppExport(raw, hint)
            val added = storage.appendChatExamples(pairs)
            binding.etImportText.setText("")
            renderLearned()
            toast("$added naye sawal-jawab seekh liye!")
        }
        binding.btnClearLearned.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Sab Clear Karein?")
                .setMessage("Saari seekhi hui chats delete ho jayengi.")
                .setPositiveButton("Haan") { _, _ ->
                    storage.clearChatExamples()
                    renderLearned()
                    toast("Clear ho gaya")
                }
                .setNegativeButton("Nahi", null)
                .show()
        }

        // Settings save
        binding.btnSaveSettings.setOnClickListener {
            val old = storage.getSettings()
            val langIdx = binding.spLanguage.selectedItemPosition.coerceIn(0, languageOptions.lastIndex)
            val updated = old.copy(
                aiEnabled = binding.swAiEnabled.isChecked,
                geminiApiKey = binding.etApiKey.text.toString().trim(),
                languageMode = languageOptions[langIdx],
                businessName = binding.etBizName.text.toString().trim(),
                businessInfo = binding.etBizInfo.text.toString().trim(),
                scheduleEnabled = binding.swSchedule.isChecked,
                scheduleStartHour = binding.etStartHour.text.toString().toIntOrNull() ?: 9,
                scheduleEndHour = binding.etEndHour.text.toString().toIntOrNull() ?: 22,
                speakRepliesTts = binding.swTts.isChecked,
                ignoreContacts = binding.etIgnoreContacts.text.toString().trim(),
                replyDelaySeconds = binding.etDelay.text.toString().toIntOrNull() ?: 2,
                cooldownSeconds = binding.etCooldown.text.toString().toIntOrNull() ?: 15,
                fallbackEnabled = binding.swFallback.isChecked,
                fallbackMessage = binding.etFallbackMsg.text.toString().trim()
            )
            storage.saveSettings(updated)
            toast("Settings save ho gayin!")
        }

        // Logs clear
        binding.btnClearLogs.setOnClickListener {
            storage.clearLogs()
            renderLogs()
            toast("Logs clear ho gaye")
        }
    }

    private fun launchVoiceInput(forAnswer: Boolean) {
        voiceTargetIsAnswer = forAnswer
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ur-PK")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Boliye...")
            }
            voiceLauncher.launch(intent)
        } catch (_: Exception) {
            toast("Is phone par Voice Input available nahi")
        }
    }

    private fun loadSettingsIntoUi() {
        val s = storage.getSettings()
        binding.swMasterBot.isChecked = s.botEnabled
        binding.swWaBusiness.isChecked = s.replyWhatsAppBusiness
        binding.swWaNormal.isChecked = s.replyNormalWhatsApp
        binding.swGroups.isChecked = s.replyGroups
        binding.swFixedEnabled.isChecked = s.fixedRulesEnabled
        binding.swLearnedEnabled.isChecked = s.learnedMatchEnabled

        binding.swAiEnabled.isChecked = s.aiEnabled
        binding.etApiKey.setText(s.geminiApiKey)
        val idx = languageOptions.indexOf(s.languageMode).coerceAtLeast(0)
        binding.spLanguage.setSelection(idx)
        binding.etBizName.setText(s.businessName)
        binding.etBizInfo.setText(s.businessInfo)

        binding.swSchedule.isChecked = s.scheduleEnabled
        binding.etStartHour.setText(s.scheduleStartHour.toString())
        binding.etEndHour.setText(s.scheduleEndHour.toString())
        binding.swTts.isChecked = s.speakRepliesTts
        binding.etIgnoreContacts.setText(s.ignoreContacts)
        binding.etDelay.setText(s.replyDelaySeconds.toString())
        binding.etCooldown.setText(s.cooldownSeconds.toString())
        binding.swFallback.isChecked = s.fallbackEnabled
        binding.etFallbackMsg.setText(s.fallbackMessage)
    }

    private fun refreshConnectionStatus() {
        val connected = WhatsAppNotificationListener.isNotificationAccessEnabled(this)
        if (connected) {
            binding.tvConnectionBadge.text = "● Connected"
            binding.tvConnectionBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_bright))
            binding.btnConnectWhatsApp.text = "WhatsApp Connected (Settings)"
        } else {
            binding.tvConnectionBadge.text = "● Not Connected"
            binding.tvConnectionBadge.setTextColor(ContextCompat.getColor(this, R.color.warn))
            binding.btnConnectWhatsApp.text = "Connect WhatsApp (Allow Access)"
        }
    }

    private fun refreshStats() {
        val (total, offline, ai) = storage.getTodayStats()
        binding.tvStatTotal.text = total.toString()
        binding.tvStatOffline.text = offline.toString()
        binding.tvStatAi.text = ai.toString()
    }

    private fun saveRuleFromForm() {
        val q = binding.etRuleQ.text.toString().trim()
        val kw = binding.etRuleKw.text.toString().trim()
        val a = binding.etRuleA.text.toString().trim()
        if (a.isEmpty()) {
            toast("Jawab likhna zaroori hai!")
            return
        }
        val rule = QaRule(
            id = editingRuleId ?: UUID.randomUUID().toString(),
            question = q.ifEmpty { kw.ifEmpty { "Rule" } },
            keywords = kw,
            answer = a,
            enabled = true
        )
        storage.addOrUpdateRule(rule)
        resetRuleForm()
        renderRules()
        toast("Q&A save ho gaya!")
    }

    private fun resetRuleForm() {
        editingRuleId = null
        binding.etRuleQ.setText("")
        binding.etRuleKw.setText("")
        binding.etRuleA.setText("")
        binding.tvQaFormTitle.text = "➕ Naya Fixed Q&A Add Karein"
    }

    private fun renderRules() {
        val rules = storage.getRules()
        binding.tvRulesHeader.text = "📚 Saved Sawal-Jawab (${rules.size})"
        binding.llRulesList.removeAllViews()

        if (rules.isEmpty()) {
            binding.llRulesList.addView(emptyHint("Abhi koi Fixed Q&A nahi hai."))
            return
        }

        for (r in rules) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding(32, 26, 32, 24)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = 16 }
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val tvQ = TextView(this).apply {
                text = r.question
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_bright))
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val swRule = SwitchMaterial(this).apply {
                isChecked = r.enabled
                setOnCheckedChangeListener { _, checked ->
                    storage.addOrUpdateRule(r.copy(enabled = checked))
                }
            }
            topRow.addView(tvQ)
            topRow.addView(swRule)
            card.addView(topRow)

            card.addView(TextView(this).apply {
                text = r.answer
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                textSize = 13f
                setPadding(0, 6, 0, 6)
            })

            if (r.keywords.isNotBlank()) {
                card.addView(TextView(this).apply {
                    text = "Keywords: ${r.keywords}"
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
                    textSize = 11f
                })
            }

            val btnRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 10, 0, 0)
            }
            btnRow.addView(smallButton("🔊") { ttsHelper.speak(r.answer) })
            btnRow.addView(smallButton("Edit") {
                editingRuleId = r.id
                binding.etRuleQ.setText(r.question)
                binding.etRuleKw.setText(r.keywords)
                binding.etRuleA.setText(r.answer)
                binding.tvQaFormTitle.text = "✏️ Fixed Q&A Edit Karein"
                binding.tabQa.smoothScrollTo(0, 0)
            })
            btnRow.addView(smallButton("Delete", danger = true) {
                storage.deleteRule(r.id)
                renderRules()
                toast("Delete ho gaya")
            })
            card.addView(btnRow)

            binding.llRulesList.addView(card)
        }
    }

    private fun renderLearned() {
        val list = storage.getChatExamples()
        binding.tvLearnedHeader.text = "✨ Seekhay Huwe Jawab (${list.size})"
        binding.llLearnedList.removeAllViews()

        if (list.isEmpty()) {
            binding.llLearnedList.addView(emptyHint("Abhi koi purani chat import nahi hui."))
            return
        }

        for (ex in list.take(50)) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding(30, 22, 30, 22)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = 14 }
            }
            card.addView(TextView(this).apply {
                text = "Customer: ${ex.incoming}"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
                textSize = 12f
            })
            card.addView(TextView(this).apply {
                text = "Reply: ${ex.reply}"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                textSize = 13f
                setPadding(0, 4, 0, 0)
            })
            binding.llLearnedList.addView(card)
        }
    }

    private fun renderLogs() {
        val logs = storage.getLogs()
        binding.llLogsList.removeAllViews()

        if (logs.isEmpty()) {
            binding.llLogsList.addView(emptyHint("Abhi tak koi auto-reply send nahi hua."))
            return
        }

        val fmt = SimpleDateFormat("dd MMM, hh:mm a", Locale.US)
        for (l in logs.take(60)) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding(30, 22, 30, 22)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = 14 }
            }
            card.addView(TextView(this).apply {
                text = "${l.sender}  •  [${l.source}]"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_bright))
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
            })
            card.addView(TextView(this).apply {
                text = "Customer: ${l.incoming}"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
                textSize = 12f
                setPadding(0, 4, 0, 2)
            })
            card.addView(TextView(this).apply {
                text = "Bot: ${l.reply}"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                textSize = 13f
            })
            card.addView(TextView(this).apply {
                text = fmt.format(Date(l.timestamp))
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
                textSize = 11f
                setPadding(0, 4, 0, 0)
            })
            binding.llLogsList.addView(card)
        }
    }

    private fun smallButton(label: String, danger: Boolean = false, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            setTextColor(
                ContextCompat.getColor(
                    this@MainActivity,
                    if (danger) R.color.danger else R.color.text_primary
                )
            )
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.card_alt))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = 14 }
            setOnClickListener { onClick() }
        }
    }

    private fun emptyHint(msg: String): TextView {
        return TextView(this).apply {
            text = msg
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
            textSize = 13f
            setPadding(8, 24, 8, 24)
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
