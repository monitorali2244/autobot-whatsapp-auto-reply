package com.smartreply.bot.engine

import android.content.Context
import android.webkit.JavascriptInterface
import com.smartreply.bot.data.BotStorage
import com.smartreply.bot.data.ChatExample
import com.smartreply.bot.data.ReplyLog
import org.json.JSONArray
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
    private val onDebugEvent: (statusText: String) -> Unit,
    private val onSendReplyToWeb: (chatTitle: String, replyText: String) -> Unit,
    private val onLogAdded: () -> Unit,
    private val onLearnedUpdated: (addedCount: Int) -> Unit
) {
    private val executor = Executors.newSingleThreadExecutor()
    private val lastReplyByChat = ConcurrentHashMap<String, Long>()
    private val seenMsgIds = ConcurrentHashMap<String, Long>()

    @JavascriptInterface
    fun onConnectionState(connected: Boolean) {
        onStatusChanged(connected)
    }

    @JavascriptInterface
    fun onDebug(msg: String) {
        onDebugEvent(msg)
    }

    @JavascriptInterface
    fun onLearnedBatch(jsonArrayStr: String) {
        try {
            val arr = JSONArray(jsonArrayStr)
            val list = mutableListOf<ChatExample>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val q = obj.optString("q", "").trim()
                val a = obj.optString("a", "").trim()
                if (q.length in 2..300 && a.length in 2..400) {
                    list.add(ChatExample(UUID.randomUUID().toString(), q, a))
                }
            }
            if (list.isNotEmpty()) {
                val added = storage.appendChatExamples(list)
                if (added > 0) {
                    onDebugEvent("Auto-learned $added new Q&A pairs from your WhatsApp chats!")
                    onLearnedUpdated(added)
                }
            }
        } catch (_: Exception) {
        }
    }

    @JavascriptInterface
    fun onIncomingMessage(msgId: String, chatTitle: String, messageText: String, isGroup: Boolean) {
        val sender = chatTitle.trim()
        val incoming = messageText.trim()
        if (sender.isEmpty() || incoming.isEmpty()) return

        val settings = storage.getSettings()
        if (!settings.botEnabled) {
            onDebugEvent("Message mila ($sender) lekin Bot OFF hai")
            return
        }
        if (isGroup && !settings.replyGroups) {
            onDebugEvent("Group message ignore kiya ($sender)")
            return
        }
        if (isIgnoredContact(sender, settings.ignoreContacts)) {
            onDebugEvent("Ignored contact ($sender)")
            return
        }
        if (settings.scheduleEnabled && !isWithinSchedule(settings.scheduleStartHour, settings.scheduleEndHour)) {
            onDebugEvent("Schedule ke bahar hai, reply nahi diya")
            return
        }

        val now = System.currentTimeMillis()
        val dedupKey = if (msgId.isNotBlank()) msgId else "$sender|${incoming.lowercase()}"
        if (seenMsgIds.containsKey(dedupKey)) return
        seenMsgIds[dedupKey] = now
        if (seenMsgIds.size > 400) {
            seenMsgIds.entries.removeIf { (now - it.value) > 600_000L }
        }

        val lastSent = lastReplyByChat[sender]
        val cooldownMs = settings.cooldownSeconds.toLong() * 1000L
        if (lastSent != null && (now - lastSent) < cooldownMs) {
            onDebugEvent("Cooldown active ($sender) — wait kar raha hai")
            return
        }

        onDebugEvent("Reading message from $sender: \"$incoming\"")

        executor.execute {
            try {
                val match = ReplyEngine.generateReply(context, storage, sender, incoming)
                if (match == null) {
                    onDebugEvent("No matching reply found for $sender")
                    return@execute
                }

                val delaySec = storage.getSettings().replyDelaySeconds.coerceIn(0, 60)
                for (rem in delaySec downTo 1) {
                    if (!storage.getSettings().botEnabled) {
                        onDebugEvent("Bot turned OFF — cancelled reply to $sender")
                        return@execute
                    }
                    onDebugEvent("WORKING|$sender|$incoming|${match.source}|${match.reply}|Sending in ${rem}s...")
                    Thread.sleep(1000L)
                }

                val current = storage.getSettings()
                if (!current.botEnabled) return@execute

                lastReplyByChat[sender] = System.currentTimeMillis()
                onDebugEvent("WORKING|$sender|$incoming|${match.source}|${match.reply}|✅ Sent!")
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
                    ttsHelper.speak("Reply sent: ${match.reply}")
                }
                onLogAdded()
            } catch (e: Exception) {
                onDebugEvent("Reply error: ${e.message}")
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
        val INJECT_JS = """
            (function() {
              if (window.__autobotInjected) return;
              window.__autobotInjected = true;

              const seenIds = new Set();
              let busy = false;
              let lastConnected = null;

              function isConnected() {
                return !!(document.querySelector('#pane-side') || document.querySelector('[data-testid="chat-list"]'));
              }

              function clickElement(el) {
                if (!el) return;
                const opts = { bubbles: true, cancelable: true, view: window };
                el.dispatchEvent(new MouseEvent('mousedown', opts));
                el.dispatchEvent(new MouseEvent('mouseup', opts));
                el.dispatchEvent(new MouseEvent('click', opts));
              }

              function getChatTitleFromRow(row) {
                const titleEl = row.querySelector('span[dir="auto"][title]') || row.querySelector('[title]');
                return titleEl ? (titleEl.getAttribute('title') || titleEl.innerText || '').trim() : '';
              }

              function getActiveChatTitle() {
                const header = document.querySelector('#main header span[dir="auto"][title]') ||
                               document.querySelector('#main header [title]') ||
                               document.querySelector('#main header span[dir="auto"]');
                return header ? (header.getAttribute('title') || header.innerText || '').trim() : '';
              }

              function getLastIncomingInMain() {
                const main = document.querySelector('#main');
                if (!main) return null;
                const incoming = main.querySelectorAll('div.message-in');
                if (!incoming.length) return null;
                const last = incoming[incoming.length - 1];
                const idEl = last.closest('[data-id]') || last;
                const msgId = idEl.getAttribute('data-id') || '';
                const textEl = last.querySelector('span.selectable-text span') ||
                               last.querySelector('span.selectable-text') ||
                               last.querySelector('[data-testid="msg-container"] span[dir="ltr"]');
                const text = textEl ? textEl.innerText.trim() : '';
                if (!text) return null;
                return { msgId, text };
              }

              function hasUnreadBadge(row) {
                // Covers multiple WhatsApp Web versions & locales
                const badge = row.querySelector(
                  'span[aria-label*="unread" i], div[aria-label*="unread" i], span[data-icon="unread-count"], [data-testid="icon-unread-count"]'
                );
                if (badge) return true;
                // Fallback: look for numeric unread pill on the right side of the row
                const spans = row.querySelectorAll('span');
                for (const s of spans) {
                  const aria = (s.getAttribute('aria-label') || '').toLowerCase();
                  if (aria.includes('unread')) return true;
                }
                return false;
              }

              // Main scanner loop (every 1.8s)
              setInterval(() => {
                const conn = isConnected();
                if (conn !== lastConnected) {
                  lastConnected = conn;
                  try { window.BotBridge && window.BotBridge.onConnectionState(conn); } catch (e) {}
                }
                if (!conn || busy) return;

                try {
                  // 1. Check active open chat's latest incoming message
                  const activeTitle = getActiveChatTitle();
                  const lastIn = getLastIncomingInMain();
                  if (activeTitle && lastIn && lastIn.text) {
                    const key = lastIn.msgId || (activeTitle + '|' + lastIn.text);
                    if (!seenIds.has(key)) {
                      seenIds.add(key);
                      const isGroup = !!document.querySelector('#main header span[data-icon="default-group"]');
                      window.BotBridge.onIncomingMessage(key, activeTitle, lastIn.text, isGroup);
                    }
                  }

                  // 2. Check unread chats in #pane-side and open the first unread one
                  const rows = document.querySelectorAll('#pane-side [role="listitem"], #pane-side [role="row"]');
                  for (const row of rows) {
                    if (hasUnreadBadge(row)) {
                      const title = getChatTitleFromRow(row);
                      if (title && title !== activeTitle) {
                        clickElement(row.firstElementChild || row);
                        break;
                      }
                    }
                  }

                  if (seenIds.size > 400) {
                    const first = seenIds.values().next().value;
                    seenIds.delete(first);
                  }
                } catch (e) {}
              }, 1800);

              function insertTextIntoCompose(box, text) {
                box.focus();
                // Method 1: ClipboardEvent paste (works reliably with WhatsApp Web's Lexical editor)
                try {
                  const dt = new DataTransfer();
                  dt.setData('text/plain', text);
                  const pasteEvt = new ClipboardEvent('paste', {
                    clipboardData: dt,
                    bubbles: true,
                    cancelable: true
                  });
                  box.dispatchEvent(pasteEvt);
                } catch (e) {}

                // Method 2: Fallback to execCommand if box is still empty
                if (!box.innerText || !box.innerText.trim()) {
                  try {
                    document.execCommand('insertText', false, text);
                  } catch (e) {}
                }
                box.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: text }));
              }

              window.__autobotSendReply = function(targetTitle, replyText) {
                busy = true;
                try {
                  const activeTitle = getActiveChatTitle();
                  if (targetTitle && activeTitle !== targetTitle) {
                    const rows = document.querySelectorAll('#pane-side [role="listitem"], #pane-side [role="row"]');
                    for (const row of rows) {
                      if (getChatTitleFromRow(row) === targetTitle) {
                        clickElement(row.firstElementChild || row);
                        break;
                      }
                    }
                  }

                  setTimeout(() => {
                    try {
                      const box = document.querySelector('#main footer div[contenteditable="true"][data-tab]') ||
                                  document.querySelector('#main footer div[contenteditable="true"]') ||
                                  document.querySelector('footer div[contenteditable="true"]');
                      if (!box) {
                        window.BotBridge && window.BotBridge.onDebug('Compose box nahi mila');
                        busy = false;
                        return;
                      }
                      insertTextIntoCompose(box, replyText);

                      setTimeout(() => {
                        const sendBtn = document.querySelector('#main footer button span[data-icon="send"]')?.closest('button') ||
                                        document.querySelector('#main footer button[aria-label*="Send" i]') ||
                                        document.querySelector('button span[data-icon="send"]')?.closest('button');
                        if (sendBtn) {
                          clickElement(sendBtn);
                          window.BotBridge && window.BotBridge.onDebug('Reply bhej diya gaya: ' + targetTitle);
                        } else {
                          box.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                          window.BotBridge && window.BotBridge.onDebug('Enter se reply bheja: ' + targetTitle);
                        }
                        setTimeout(() => { busy = false; }, 700);
                      }, 450);
                    } catch (e) {
                      window.BotBridge && window.BotBridge.onDebug('Send error: ' + e.message);
                      busy = false;
                    }
                  }, 550);
                } catch (e) {
                  busy = false;
                }
              };
              function extractVisiblePairs() {
                const main = document.querySelector('#main');
                if (!main) return [];
                const nodes = main.querySelectorAll('div.message-in, div.message-out');
                const pairs = [];
                let lastCustomerText = null;
                for (const node of nodes) {
                  const textEl = node.querySelector('span.selectable-text span') || node.querySelector('span.selectable-text');
                  const txt = textEl ? textEl.innerText.trim() : '';
                  if (!txt) continue;
                  if (node.classList.contains('message-in')) {
                    lastCustomerText = txt;
                  } else if (node.classList.contains('message-out') && lastCustomerText) {
                    pairs.push({ q: lastCustomerText, a: txt });
                    lastCustomerText = null;
                  }
                }
                return pairs;
              }

              window.__autobotScanHistory = function(maxChats) {
                if (!isConnected()) {
                  window.BotBridge && window.BotBridge.onDebug('Connect WhatsApp first to scan old chats!');
                  return;
                }
                const limit = maxChats || 10;
                const rows = Array.from(document.querySelectorAll('#pane-side [role="listitem"], #pane-side [role="row"]')).slice(0, limit);
                if (!rows.length) {
                  window.BotBridge && window.BotBridge.onDebug('No chats visible to scan.');
                  return;
                }
                busy = true;
                let idx = 0;
                const allPairs = [];
                window.BotBridge && window.BotBridge.onDebug('Scanning ' + rows.length + ' WhatsApp chats automatically...');

                function step() {
                  if (idx >= rows.length) {
                    busy = false;
                    if (allPairs.length) {
                      window.BotBridge && window.BotBridge.onLearnedBatch(JSON.stringify(allPairs));
                    } else {
                      window.BotBridge && window.BotBridge.onDebug('Scan finished (no new Q&A pairs found).');
                    }
                    return;
                  }
                  const row = rows[idx++];
                  clickElement(row.firstElementChild || row);
                  setTimeout(() => {
                    try {
                      const pairs = extractVisiblePairs();
                      for (const p of pairs) allPairs.push(p);
                    } catch (e) {}
                    step();
                  }, 1100);
                }
                step();
              };

              // Also auto-learn silently from whichever chat is currently open every 15s
              setInterval(() => {
                if (!isConnected() || busy) return;
                try {
                  const pairs = extractVisiblePairs();
                  if (pairs.length) {
                    window.BotBridge && window.BotBridge.onLearnedBatch(JSON.stringify(pairs));
                  }
                } catch (e) {}
              }, 15000);
            })();
        """.trimIndent()
    }
}
