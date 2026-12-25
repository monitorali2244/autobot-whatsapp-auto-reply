package com.smartreply.bot.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.smartreply.bot.data.BotStorage
import com.smartreply.bot.data.MatchResult

object ReplyEngine {

    fun isOnline(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * Resolves a reply using priority order (respecting individual feature ON/OFF toggles):
     * 1. Fixed Q&A Rules (100% Offline, instant)
     * 2. Learned Past Chat Examples (Offline high-confidence match)
     * 3. Google Gemini AI (Online, uses business info + rules + past chats)
     * 4. Soft Learned Match fallback
     * 5. Optional Away / Fallback Message
     */
    fun generateReply(
        context: Context,
        storage: BotStorage,
        senderName: String,
        incomingMessage: String
    ): MatchResult? {
        val settings = storage.getSettings()
        val rules = storage.getRules()
        val examples = storage.getChatExamples()

        // 1. Fixed Q&A (Offline first)
        if (settings.fixedRulesEnabled) {
            val fixed = SmartMatcher.matchFixedRule(incomingMessage, rules)
            if (fixed != null) return fixed
        }

        // 2. Learned past chats (Offline strong match)
        if (settings.learnedMatchEnabled) {
            val learnedStrong = SmartMatcher.matchLearnedChat(incomingMessage, examples, minConfidence = 0.78)
            if (learnedStrong != null) return learnedStrong
        }

        // 3. Free Gemini AI (When online & API key configured)
        if (settings.aiEnabled && settings.geminiApiKey.isNotBlank() && isOnline(context)) {
            val aiResult = GeminiClient.generateReply(
                incomingMessage = incomingMessage,
                senderName = senderName,
                settings = settings,
                rules = rules,
                examples = examples
            )
            aiResult.getOrNull()?.let { text ->
                if (text.isNotBlank()) {
                    return MatchResult(text, BotStorage.SOURCE_AI, 0.9)
                }
            }
        }

        // 4. Learned past chats (slightly lower confidence offline fallback)
        if (settings.learnedMatchEnabled) {
            val learnedSoft = SmartMatcher.matchLearnedChat(incomingMessage, examples, minConfidence = 0.60)
            if (learnedSoft != null) return learnedSoft
        }

        // 5. Optional fallback / away message
        if (settings.fallbackEnabled && settings.fallbackMessage.isNotBlank()) {
            return MatchResult(settings.fallbackMessage, BotStorage.SOURCE_FALLBACK, 0.5)
        }

        return null
    }
}
