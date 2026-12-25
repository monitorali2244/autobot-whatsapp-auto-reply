package com.smartreply.bot.service

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import com.smartreply.bot.data.BotStorage
import com.smartreply.bot.data.ReplyLog
import com.smartreply.bot.engine.ReplyEngine
import com.smartreply.bot.engine.TtsHelper
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class WhatsAppNotificationListener : NotificationListenerService() {

    private val executor = Executors.newSingleThreadScheduledExecutor()
    private lateinit var storage: BotStorage
    private var ttsHelper: TtsHelper? = null

    private val lastReplyBySender = ConcurrentHashMap<String, Long>()
    private val recentMsgFingerprints = ConcurrentHashMap<String, Long>()

    override fun onCreate() {
        super.onCreate()
        storage = BotStorage(this)
        ttsHelper = TtsHelper(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        ttsHelper?.shutdown()
        executor.shutdownNow()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        if (pkg != PKG_WHATSAPP_BUSINESS && pkg != PKG_WHATSAPP) return

        val settings = storage.getSettings()
        if (!settings.botEnabled) return
        if (pkg == PKG_WHATSAPP_BUSINESS && !settings.replyWhatsAppBusiness) return
        if (pkg == PKG_WHATSAPP && !settings.replyNormalWhatsApp) return

        val notification = sbn.notification ?: return
        // Ignore group summary notifications
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val extras = notification.extras ?: return
        val isGroup = extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false)
        if (isGroup && !settings.replyGroups) return

        val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val rawText = extractLatestMessageText(notification, extras)
        if (rawTitle.isEmpty() || rawText.isEmpty()) return

        // Filter out non-replyable WhatsApp system notifications
        if (isSystemNotification(rawTitle, rawText)) return

        // Check ignore / blocked contacts list
        if (isIgnoredContact(rawTitle, settings.ignoreContacts)) return

        // Check working hours schedule if enabled
        if (settings.scheduleEnabled && !isWithinSchedule(settings.scheduleStartHour, settings.scheduleEndHour)) {
            return
        }

        // Deduplicate rapid repeated notification updates (same sender + text within 20s)
        val now = System.currentTimeMillis()
        val fingerprint = "$pkg|$rawTitle|${rawText.lowercase()}"
        val lastSeen = recentMsgFingerprints[fingerprint]
        if (lastSeen != null && (now - lastSeen) < 20_000L) return
        recentMsgFingerprints[fingerprint] = now
        cleanupCaches(now)

        // Cooldown per sender to avoid replying in loops
        val senderKey = "$pkg|$rawTitle"
        val lastReplied = lastReplyBySender[senderKey]
        val cooldownMs = settings.cooldownSeconds.toLong() * 1000L
        if (lastReplied != null && (now - lastReplied) < cooldownMs) return

        // Find Direct Reply action with RemoteInput
        val replyAction = findReplyAction(notification) ?: return

        val delaySec = settings.replyDelaySeconds.toLong().coerceIn(0L, 15L)
        executor.schedule({
            processAndReply(
                pkg = pkg,
                sender = rawTitle,
                incoming = rawText,
                senderKey = senderKey,
                replyAction = replyAction
            )
        }, delaySec, TimeUnit.SECONDS)
    }

    private fun processAndReply(
        pkg: String,
        sender: String,
        incoming: String,
        senderKey: String,
        replyAction: Notification.Action
    ) {
        try {
            val currentSettings = storage.getSettings()
            if (!currentSettings.botEnabled) return

            val match = ReplyEngine.generateReply(this, storage, sender, incoming) ?: return
            val sent = sendDirectReply(replyAction, match.reply)
            if (sent) {
                lastReplyBySender[senderKey] = System.currentTimeMillis()
                storage.addLog(
                    ReplyLog(
                        id = UUID.randomUUID().toString(),
                        sender = sender,
                        incoming = incoming,
                        reply = match.reply,
                        source = match.source,
                        timestamp = System.currentTimeMillis(),
                        appPackage = pkg
                    )
                )
                if (currentSettings.speakRepliesTts) {
                    ttsHelper?.speak("Reply bhej diya: ${match.reply}")
                }
                sendBroadcast(Intent(ACTION_LOG_UPDATED).setPackage(packageName))
            }
        } catch (_: Exception) {
        }
    }

    private fun extractLatestMessageText(notification: Notification, extras: Bundle): String {
        try {
            val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
            val msgs = style?.messages
            if (!msgs.isNullOrEmpty()) {
                val t = msgs.last().text?.toString()?.trim()
                if (!t.isNullOrEmpty()) return t
            }
        } catch (_: Exception) {
        }
        return extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
    }

    private fun findReplyAction(notification: Notification): Notification.Action? {
        val actions = notification.actions ?: return null
        for (action in actions) {
            val inputs = action.remoteInputs
            if (inputs != null && inputs.isNotEmpty() && action.actionIntent != null) {
                return action
            }
        }
        return null
    }

    private fun sendDirectReply(action: Notification.Action, replyText: String): Boolean {
        val remoteInputs = action.remoteInputs ?: return false
        val intent = Intent()
        val bundle = Bundle()
        for (input in remoteInputs) {
            bundle.putCharSequence(input.resultKey, replyText)
        }
        RemoteInput.addResultsToIntent(remoteInputs, intent, bundle)
        return try {
            action.actionIntent.send(this, 0, intent)
            true
        } catch (_: PendingIntent.CanceledException) {
            false
        }
    }

    private fun isSystemNotification(title: String, text: String): Boolean {
        val tl = text.lowercase()
        val hl = title.lowercase()
        return hl == "whatsapp" ||
            hl == "whatsapp business" ||
            tl.contains("checking for new messages") ||
            tl.contains("backup in progress") ||
            tl.contains("messages from") && tl.contains("chats") ||
            tl.matches(Regex("^\\d+\\s+new\\s+messages?$")) ||
            tl.contains("missed voice call") ||
            tl.contains("incoming voice call") ||
            tl.contains("ongoing voice call")
    }

    private fun isIgnoredContact(sender: String, rawIgnoreList: String): Boolean {
        if (rawIgnoreList.isBlank()) return false
        val lowerSender = sender.lowercase().trim()
        return rawIgnoreList.split(",", "\n", ";")
            .map { it.lowercase().trim() }
            .filter { it.isNotEmpty() }
            .any { lowerSender.contains(it) }
    }

    private fun isWithinSchedule(startHour: Int, endHour: Int): Boolean {
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        return if (startHour <= endHour) {
            hour in startHour..endHour
        } else {
            // Overnight window (e.g. 22:00 to 08:00)
            hour >= startHour || hour <= endHour
        }
    }

    private fun cleanupCaches(now: Long) {
        if (recentMsgFingerprints.size > 200) {
            recentMsgFingerprints.entries.removeIf { (now - it.value) > 60_000L }
        }
        if (lastReplyBySender.size > 200) {
            lastReplyBySender.entries.removeIf { (now - it.value) > 600_000L }
        }
    }

    companion object {
        const val PKG_WHATSAPP_BUSINESS = "com.whatsapp.w4b"
        const val PKG_WHATSAPP = "com.whatsapp"
        const val ACTION_LOG_UPDATED = "com.smartreply.bot.ACTION_LOG_UPDATED"

        fun isNotificationAccessEnabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            val cn = ComponentName(context, WhatsAppNotificationListener::class.java)
            return flat.contains(cn.flattenToString()) || flat.contains(context.packageName)
        }
    }
}
