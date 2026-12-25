package com.smartreply.bot.data

data class QaRule(
    val id: String,
    val question: String,
    val keywords: String,
    val answer: String,
    val enabled: Boolean = true
)

data class ChatExample(
    val id: String,
    val incoming: String,
    val reply: String
)

data class ReplyLog(
    val id: String,
    val sender: String,
    val incoming: String,
    val reply: String,
    val source: String,
    val timestamp: Long,
    val appPackage: String
)

data class BotSettings(
    val botEnabled: Boolean = false,
    val replyWhatsAppBusiness: Boolean = true,
    val replyNormalWhatsApp: Boolean = false,
    val replyGroups: Boolean = false,
    val fixedRulesEnabled: Boolean = true,
    val learnedMatchEnabled: Boolean = true,
    val aiEnabled: Boolean = true,
    val fallbackEnabled: Boolean = false,
    val scheduleEnabled: Boolean = false,
    val scheduleStartHour: Int = 9,
    val scheduleEndHour: Int = 22,
    val geminiApiKey: String = "",
    val geminiModel: String = "gemini-2.0-flash",
    val languageMode: String = "ROMAN_URDU", // ROMAN_URDU, ENGLISH, AUTO
    val businessName: String = "",
    val businessInfo: String = "",
    val ownerNameInExport: String = "",
    val ignoreContacts: String = "",
    val replyDelaySeconds: Int = 2,
    val cooldownSeconds: Int = 15,
    val speakRepliesTts: Boolean = false,
    val fallbackMessage: String = ""
)

data class MatchResult(
    val reply: String,
    val source: String,
    val confidence: Double
)
