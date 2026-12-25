package com.smartreply.bot.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class BotStorage(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        if (!prefs.contains(KEY_INITIALIZED)) {
            seedDefaultRules()
            prefs.edit().putBoolean(KEY_INITIALIZED, true).apply()
        }
    }

    private fun seedDefaultRules() {
        val defaults = listOf(
            QaRule(
                id = UUID.randomUUID().toString(),
                question = "Assalam o Alaikum / Hi / Hello",
                keywords = "salam, assalam, assalam o alaikum, aoa, hi, hello, hey, hy",
                answer = "Wa Alaikum Assalam! Khush amdeed. Bataiye main aap ki kya madad kar sakta hoon?",
                enabled = true
            ),
            QaRule(
                id = UUID.randomUUID().toString(),
                question = "Price / Rate kya hai?",
                keywords = "price, rate, qeemat, kitne ka, cost, fees, charges, kitna",
                answer = "Ji bilkul! Behtar rate ke liye mujhe product ya service ka naam bata dein, main foran detail share kar doon ga.",
                enabled = true
            ),
            QaRule(
                id = UUID.randomUUID().toString(),
                question = "Timing / Kab open hota hai?",
                keywords = "time, timing, open, close, kab khulta, band, hours",
                answer = "Humari timing subah 10 baje se raat 10 baje tak hai. Aap kisi bhi waqt message kar sakte hain!",
                enabled = true
            ),
            QaRule(
                id = UUID.randomUUID().toString(),
                question = "Location / Address kya hai?",
                keywords = "location, address, kahan, jagah, shop, office, map",
                answer = "Location aur address ke liye apna shehar bata dein ya thoda intezar karein, main abhi location bhej deta hoon.",
                enabled = true
            ),
            QaRule(
                id = UUID.randomUUID().toString(),
                question = "Shukriya / Thank you",
                keywords = "shukriya, thanks, thank you, jazakallah, thx",
                answer = "Aap ka bohat shukriya! Koi aur sawal ho to zaroor poochiyega.",
                enabled = true
            )
        )
        saveRules(defaults)
    }

    @Synchronized
    fun getSettings(): BotSettings {
        return BotSettings(
            botEnabled = prefs.getBoolean("bot_enabled", false),
            replyWhatsAppBusiness = prefs.getBoolean("reply_wab", true),
            replyNormalWhatsApp = prefs.getBoolean("reply_wa", false),
            replyGroups = prefs.getBoolean("reply_groups", false),
            fixedRulesEnabled = prefs.getBoolean("fixed_enabled", true),
            learnedMatchEnabled = prefs.getBoolean("learned_enabled", true),
            aiEnabled = prefs.getBoolean("ai_enabled", true),
            fallbackEnabled = prefs.getBoolean("fallback_enabled", false),
            scheduleEnabled = prefs.getBoolean("schedule_enabled", false),
            scheduleStartHour = prefs.getInt("schedule_start", 9),
            scheduleEndHour = prefs.getInt("schedule_end", 22),
            geminiApiKey = prefs.getString("gemini_api_key", "") ?: "",
            geminiModel = prefs.getString("gemini_model", "gemini-2.0-flash") ?: "gemini-2.0-flash",
            languageMode = prefs.getString("language_mode", "ROMAN_URDU") ?: "ROMAN_URDU",
            businessName = prefs.getString("business_name", "") ?: "",
            businessInfo = prefs.getString("business_info", "") ?: "",
            ownerNameInExport = prefs.getString("owner_name_export", "") ?: "",
            ignoreContacts = prefs.getString("ignore_contacts", "") ?: "",
            replyDelaySeconds = prefs.getInt("reply_delay_sec", 2),
            cooldownSeconds = prefs.getInt("cooldown_sec", 15),
            speakRepliesTts = prefs.getBoolean("speak_tts", false),
            fallbackMessage = prefs.getString("fallback_msg", "") ?: ""
        )
    }

    @Synchronized
    fun saveSettings(s: BotSettings) {
        prefs.edit()
            .putBoolean("bot_enabled", s.botEnabled)
            .putBoolean("reply_wab", s.replyWhatsAppBusiness)
            .putBoolean("reply_wa", s.replyNormalWhatsApp)
            .putBoolean("reply_groups", s.replyGroups)
            .putBoolean("fixed_enabled", s.fixedRulesEnabled)
            .putBoolean("learned_enabled", s.learnedMatchEnabled)
            .putBoolean("ai_enabled", s.aiEnabled)
            .putBoolean("fallback_enabled", s.fallbackEnabled)
            .putBoolean("schedule_enabled", s.scheduleEnabled)
            .putInt("schedule_start", s.scheduleStartHour.coerceIn(0, 23))
            .putInt("schedule_end", s.scheduleEndHour.coerceIn(0, 23))
            .putString("gemini_api_key", s.geminiApiKey.trim())
            .putString("gemini_model", s.geminiModel.trim().ifEmpty { "gemini-2.0-flash" })
            .putString("language_mode", s.languageMode)
            .putString("business_name", s.businessName.trim())
            .putString("business_info", s.businessInfo.trim())
            .putString("owner_name_export", s.ownerNameInExport.trim())
            .putString("ignore_contacts", s.ignoreContacts.trim())
            .putInt("reply_delay_sec", s.replyDelaySeconds.coerceIn(0, 15))
            .putInt("cooldown_sec", s.cooldownSeconds.coerceIn(0, 300))
            .putBoolean("speak_tts", s.speakRepliesTts)
            .putString("fallback_msg", s.fallbackMessage.trim())
            .apply()
    }

    @Synchronized
    fun getRules(): List<QaRule> {
        val raw = prefs.getString(KEY_RULES, "[]") ?: "[]"
        val list = mutableListOf<QaRule>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    QaRule(
                        id = o.optString("id", UUID.randomUUID().toString()),
                        question = o.optString("question", ""),
                        keywords = o.optString("keywords", ""),
                        answer = o.optString("answer", ""),
                        enabled = o.optBoolean("enabled", true)
                    )
                )
            }
        } catch (_: Exception) {
        }
        return list
    }

    @Synchronized
    fun saveRules(rules: List<QaRule>) {
        val arr = JSONArray()
        for (r in rules) {
            arr.put(
                JSONObject()
                    .put("id", r.id)
                    .put("question", r.question)
                    .put("keywords", r.keywords)
                    .put("answer", r.answer)
                    .put("enabled", r.enabled)
            )
        }
        prefs.edit().putString(KEY_RULES, arr.toString()).apply()
    }

    @Synchronized
    fun addOrUpdateRule(rule: QaRule) {
        val rules = getRules().toMutableList()
        val idx = rules.indexOfFirst { it.id == rule.id }
        if (idx >= 0) {
            rules[idx] = rule
        } else {
            rules.add(0, rule)
        }
        saveRules(rules)
    }

    @Synchronized
    fun deleteRule(id: String) {
        val rules = getRules().filterNot { it.id == id }
        saveRules(rules)
    }

    @Synchronized
    fun getChatExamples(): List<ChatExample> {
        val raw = prefs.getString(KEY_EXAMPLES, "[]") ?: "[]"
        val list = mutableListOf<ChatExample>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    ChatExample(
                        id = o.optString("id", UUID.randomUUID().toString()),
                        incoming = o.optString("incoming", ""),
                        reply = o.optString("reply", "")
                    )
                )
            }
        } catch (_: Exception) {
        }
        return list
    }

    @Synchronized
    fun saveChatExamples(examples: List<ChatExample>) {
        val capped = examples.take(MAX_EXAMPLES)
        val arr = JSONArray()
        for (ex in capped) {
            arr.put(
                JSONObject()
                    .put("id", ex.id)
                    .put("incoming", ex.incoming)
                    .put("reply", ex.reply)
            )
        }
        prefs.edit().putString(KEY_EXAMPLES, arr.toString()).apply()
    }

    @Synchronized
    fun appendChatExamples(newExamples: List<ChatExample>): Int {
        val existing = getChatExamples().toMutableList()
        val seen = existing.map { "${it.incoming.lowercase().trim()}=>${it.reply.lowercase().trim()}" }.toMutableSet()
        var added = 0
        for (ex in newExamples) {
            val sig = "${ex.incoming.lowercase().trim()}=>${ex.reply.lowercase().trim()}"
            if (ex.incoming.isNotBlank() && ex.reply.isNotBlank() && seen.add(sig)) {
                existing.add(0, ex)
                added++
            }
        }
        saveChatExamples(existing)
        return added
    }

    @Synchronized
    fun clearChatExamples() {
        prefs.edit().putString(KEY_EXAMPLES, "[]").apply()
    }

    @Synchronized
    fun getLogs(): List<ReplyLog> {
        val raw = prefs.getString(KEY_LOGS, "[]") ?: "[]"
        val list = mutableListOf<ReplyLog>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    ReplyLog(
                        id = o.optString("id", ""),
                        sender = o.optString("sender", ""),
                        incoming = o.optString("incoming", ""),
                        reply = o.optString("reply", ""),
                        source = o.optString("source", ""),
                        timestamp = o.optLong("timestamp", 0L),
                        appPackage = o.optString("appPackage", "")
                    )
                )
            }
        } catch (_: Exception) {
        }
        return list
    }

    @Synchronized
    fun addLog(log: ReplyLog) {
        val logs = getLogs().toMutableList()
        logs.add(0, log)
        val trimmed = logs.take(MAX_LOGS)
        val arr = JSONArray()
        for (l in trimmed) {
            arr.put(
                JSONObject()
                    .put("id", l.id)
                    .put("sender", l.sender)
                    .put("incoming", l.incoming)
                    .put("reply", l.reply)
                    .put("source", l.source)
                    .put("timestamp", l.timestamp)
                    .put("appPackage", l.appPackage)
            )
        }
        prefs.edit().putString(KEY_LOGS, arr.toString()).apply()
        incrementDailyStats(log.source)
    }

    @Synchronized
    fun clearLogs() {
        prefs.edit().putString(KEY_LOGS, "[]").apply()
    }

    private fun todayKey(): String {
        return SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
    }

    @Synchronized
    private fun incrementDailyStats(source: String) {
        val today = todayKey()
        val savedDay = prefs.getString("stats_day", "")
        val editor = prefs.edit()
        if (savedDay != today) {
            editor.putString("stats_day", today)
            editor.putInt("stats_total", 1)
            editor.putInt("stats_fixed", if (source == SOURCE_FIXED) 1 else 0)
            editor.putInt("stats_learned", if (source == SOURCE_LEARNED) 1 else 0)
            editor.putInt("stats_ai", if (source == SOURCE_AI) 1 else 0)
        } else {
            editor.putInt("stats_total", prefs.getInt("stats_total", 0) + 1)
            when (source) {
                SOURCE_FIXED -> editor.putInt("stats_fixed", prefs.getInt("stats_fixed", 0) + 1)
                SOURCE_LEARNED -> editor.putInt("stats_learned", prefs.getInt("stats_learned", 0) + 1)
                SOURCE_AI -> editor.putInt("stats_ai", prefs.getInt("stats_ai", 0) + 1)
            }
        }
        editor.apply()
    }

    @Synchronized
    fun getTodayStats(): Triple<Int, Int, Int> {
        val today = todayKey()
        if (prefs.getString("stats_day", "") != today) {
            return Triple(0, 0, 0)
        }
        val total = prefs.getInt("stats_total", 0)
        val offline = prefs.getInt("stats_fixed", 0) + prefs.getInt("stats_learned", 0)
        val ai = prefs.getInt("stats_ai", 0)
        return Triple(total, offline, ai)
    }

    companion object {
        private const val PREFS_NAME = "smart_reply_bot_prefs"
        private const val KEY_INITIALIZED = "initialized"
        private const val KEY_RULES = "qa_rules_json"
        private const val KEY_EXAMPLES = "chat_examples_json"
        private const val KEY_LOGS = "reply_logs_json"
        private const val MAX_EXAMPLES = 500
        private const val MAX_LOGS = 150

        const val SOURCE_FIXED = "Fixed Q&A"
        const val SOURCE_LEARNED = "Learned Chat"
        const val SOURCE_AI = "Gemini AI"
        const val SOURCE_FALLBACK = "Fallback"
    }
}
