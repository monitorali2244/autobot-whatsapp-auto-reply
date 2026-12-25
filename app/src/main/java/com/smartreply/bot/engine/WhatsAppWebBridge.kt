package com.smartreply.bot.engine

import android.content.Context
import android.webkit.JavascriptInterface
import com.smartreply.bot.data.BotStorage
import com.smartreply.bot.data.ReplyLog
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Bridges WhatsApp Web (Linked Device) inside WebView with Kotlin ReplyEngine.
 * Zero notification permission required — works even when WhatsApp notifications are OFF.
 */
class WhatsAppWebBridge(
    private val context: Context,
    private val storage: BotStorage,
    private val ttsHelper: TtsHelper,
    private val onStatusChanged: (connected: Boolean) -> Unit,
    private val onSendReplyToWeb: (chatTitle: String, replyText: String) -> Unit,
    private val onLogAdded: () -> Unit
) {
    private val executor = Executors.newSingleThreadExecutor()
    private val lastReplyByChat = ConcurrentHashMap<String, Long>()
    private val recentFingerprints = ConcurrentHashMap<String, Long>()

    @JavascriptInterface
    fun onConnectionState(connected: Boolean) {
        onStatusChanged(connected)
    }

    @JavascriptInterface
    fun onIncomingMessage(chatTitle: String, messageText: String, isGroup: Boolean) {
        val sender = chatTitle.trim()
        val incoming = messageText.trim()
        if (sender.isEmpty() || incoming.isEmpty()) return

        val settings = storage.getSettings()
        if (!settings.botEnabled) return
        if (isGroup && !settings.replyGroups) return
        if (isIgnoredContact(sender, settings.ignoreContacts)) return
        if (settings.scheduleEnabled && !isWithinSchedule(settings.scheduleStartHour, settings.scheduleEndHour)) {
            return
        }

        val now = System.currentTimeMillis()
        val fp = "$sender|${incoming.lowercase()}"
        val prevFp = recentFingerprints[fp]
        if (prevFp != null && (now - prevFp) < 25_000L) return
        recentFingerprints[fp] = now

        val lastSent = lastReplyByChat[sender]
        val cooldownMs = settings.cooldownSeconds.toLong() * 1000L
        if (lastSent != null && (now - lastSent) < cooldownMs) return

        executor.execute {
            try {
                val delayMs = settings.replyDelaySeconds.toLong().coerceIn(0L, 15L) * 1000L
                if (delayMs > 0) Thread.sleep(delayMs)

                val current = storage.getSettings()
                if (!current.botEnabled) return@execute

                val match = ReplyEngine.generateReply(context, storage, sender, incoming) ?: return@execute

                lastReplyByChat[sender] = System.currentTimeMillis()
                onSendReplyToWeb(sender, match.reply)

                storage.addLog(
                    ReplyLog(
                        id = UUID.randomUUID().toString(),
                        sender = sender,
                        incoming = incoming,
                        reply = match.reply,
                        source = match.source,
                        timestamp = System.currentTimeMillis(),
                        appPackage = "whatsapp.web"
                    )
                )

                if (current.speakRepliesTts) {
                    ttsHelper.speak("Reply bhej diya: ${match.reply}")
                }
                onLogAdded()
            } catch (_: Exception) {
            }
        }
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
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return if (startHour <= endHour) {
            hour in startHour..endHour
        } else {
            hour >= startHour || hour <= endHour
        }
    }

    fun shutdown() {
        executor.shutdownNow()
    }

    companion object {
        /**
         * Injected into web.whatsapp.com to:
         * 1) Detect when Linked Device is connected (#pane-side exists)
         * 2) Poll unread chats / latest incoming messages cleanly
         * 3) Type and send replies into WhatsApp Web's compose box
         */
        val INJECT_JS = """
            (function() {
              if (window.__autobotInjected) return;
              window.__autobotInjected = true;

              const seen = new Map();
              let busy = false;

              function isConnected() {
                return !!document.querySelector('#pane-side');
              }

              setInterval(() => {
                try {
                  if (window.BotBridge) {
                    window.BotBridge.onConnectionState(isConnected());
                  }
                } catch (e) {}
              }, 2500);

              function getChatTitleFromRow(row) {
                const titleEl = row.querySelector('span[dir="auto"][title]') || row.querySelector('[title]');
                return titleEl ? (titleEl.getAttribute('title') || titleEl.innerText || '').trim() : '';
              }

              function getLastIncomingTextInMain() {
                const main = document.querySelector('#main');
                if (!main) return null;
                const incoming = main.querySelectorAll('div.message-in');
                if (!incoming.length) return null;
                const last = incoming[incoming.length - 1];
                const textEl = last.querySelector('span.selectable-text span') || last.querySelector('span.selectable-text');
                return textEl ? textEl.innerText.trim() : null;
              }

              function getActiveChatTitle() {
                const header = document.querySelector('#main header span[dir="auto"][title]') || document.querySelector('#main header [title]');
                return header ? (header.getAttribute('title') || header.innerText || '').trim() : '';
              }

              // Check unread chats in sidebar or currently open chat
              setInterval(() => {
                if (!isConnected() || busy) return;
                try {
                  // 1. Check currently open chat's latest incoming message
                  const activeTitle = getActiveChatTitle();
                  const activeText = getLastIncomingTextInMain();
                  if (activeTitle && activeText) {
                    const key = activeTitle + '|' + activeText;
                    if (!seen.has(key)) {
                      seen.set(key, Date.now());
                      const isGroup = !!document.querySelector('#main header span[data-icon="default-group"]');
                      window.BotBridge.onIncomingMessage(activeTitle, activeText, isGroup);
                    }
                  }

                  // 2. Check unread badges in chat list (#pane-side)
                  const rows = document.querySelectorAll('#pane-side [role="listitem"], #pane-side [role="row"]');
                  for (const row of rows) {
                    const unread = row.querySelector('span[aria-label*="unread" i], span[aria-label*="Unread" i], div[aria-label*="unread" i]');
                    if (unread) {
                      const title = getChatTitleFromRow(row);
                      if (title && title !== activeTitle) {
                        row.click();
                        break;
                      }
                    }
                  }

                  if (seen.size > 300) {
                    const now = Date.now();
                    for (const [k, ts] of seen.entries()) {
                      if (now - ts > 600000) seen.delete(k);
                    }
                  }
                } catch (e) {}
              }, 2200);

              window.__autobotSendReply = function(targetTitle, replyText) {
                busy = true;
                try {
                  const activeTitle = getActiveChatTitle();
                  if (targetTitle && activeTitle !== targetTitle) {
                    const rows = document.querySelectorAll('#pane-side [role="listitem"], #pane-side [role="row"]');
                    for (const row of rows) {
                      if (getChatTitleFromRow(row) === targetTitle) {
                        row.click();
                        break;
                      }
                    }
                  }
                  setTimeout(() => {
                    try {
                      const box = document.querySelector('#main footer div[contenteditable="true"][data-tab]') ||
                                  document.querySelector('#main footer div[contenteditable="true"]');
                      if (!box) { busy = false; return; }
                      box.focus();
                      document.execCommand('insertText', false, replyText);
                      box.dispatchEvent(new InputEvent('input', { bubbles: true }));
                      setTimeout(() => {
                        const sendBtn = document.querySelector('#main footer button span[data-icon="send"]')?.closest('button') ||
                                        document.querySelector('#main footer button[aria-label*="Send" i]');
                        if (sendBtn) {
                          sendBtn.click();
                        } else {
                          box.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                        }
                        setTimeout(() => { busy = false; }, 600);
                      }, 350);
                    } catch (e) { busy = false; }
                  }, 450);
                } catch (e) { busy = false; }
              };
            })();
        """.trimIndent()
    }
}
