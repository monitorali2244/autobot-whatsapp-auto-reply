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
    private val onTapWebView: (xCss: Float, yCss: Float) -> Unit,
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
    fun tapAt(xCss: Float, yCss: Float) {
        onTapWebView(xCss, yCss)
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
            onDebugEvent("Message from $sender ignored (Bot is OFF)")
            return
        }
        if (isGroup && !settings.replyGroups) {
            onDebugEvent("Group message ignored ($sender)")
            return
        }
        if (isIgnoredContact(sender, settings.ignoreContacts)) {
            onDebugEvent("Ignored contact ($sender)")
            return
        }
        if (settings.scheduleEnabled && !isWithinSchedule(settings.scheduleStartHour, settings.scheduleEndHour)) {
            onDebugEvent("Outside schedule hours — skipped $sender")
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
            onDebugEvent("Cooldown active for $sender")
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
                onDebugEvent("WORKING|$sender|$incoming|${match.source}|${match.reply}|Sending now...")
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
              const rowPreviews = new Map();
              let initializedPreviews = false;
              let busy = false;
              let lastConnected = null;
              let tickCount = 0;

              function isConnected() {
                return !!(document.querySelector('#pane-side') || document.querySelector('[data-testid="chat-list"]'));
              }

              function clickElement(el) {
                if (!el) return;
                try { if (typeof el.click === 'function') el.click(); } catch (e) {}
                const opts = { bubbles: true, cancelable: true, view: window };
                el.dispatchEvent(new PointerEvent('pointerdown', opts));
                el.dispatchEvent(new MouseEvent('mousedown', opts));
                el.dispatchEvent(new PointerEvent('pointerup', opts));
                el.dispatchEvent(new MouseEvent('mouseup', opts));
                el.dispatchEvent(new MouseEvent('click', opts));
              }

              function openChatRow(row) {
                if (!row) return;
                const titleSpan = row.querySelector('span[dir="auto"][title]') || row.querySelector('[title]');
                const cell = row.querySelector('[role="gridcell"]') || row.querySelector('[tabindex]') || row.firstElementChild || row;
                clickElement(titleSpan);
                clickElement(cell);
                try {
                  const rect = (titleSpan || cell).getBoundingClientRect();
                  if (rect && rect.width > 0 && rect.height > 0 && window.BotBridge && window.BotBridge.tapAt) {
                    window.BotBridge.tapAt(rect.left + rect.width / 2, rect.top + rect.height / 2);
                  }
                } catch (e) {}
              }

              function getChatRows() {
                const pane = document.querySelector('#pane-side') || document.querySelector('[data-testid="chat-list"]');
                if (!pane) return [];
                let rows = Array.from(pane.querySelectorAll('[role="listitem"], [role="row"]'));
                if (!rows.length) {
                  rows = Array.from(pane.querySelectorAll('[data-testid="cell-frame-container"]'));
                }
                if (!rows.length) {
                  const grid = pane.querySelector('[role="grid"]') || pane.firstElementChild;
                  if (grid) rows = Array.from(grid.children);
                }
                return rows;
              }

              function getChatTitleFromRow(row) {
                const titleEl = row.querySelector('span[dir="auto"][title]') ||
                                row.querySelector('[title]') ||
                                row.querySelector('span[dir="auto"]');
                return titleEl ? (titleEl.getAttribute('title') || titleEl.innerText || '').trim() : '';
              }

              function getRowPreview(row) {
                // Skip rows where the last message was sent by us (has checkmarks)
                if (row.querySelector('span[data-icon="status-check"], span[data-icon="status-dblcheck"], span[data-icon="status-time"]')) {
                  return '';
                }
                const lastMsgEl = row.querySelector('[data-testid="last-msg-status"] ~ span, span[title]:not([dir="auto"])') ||
                                  row.querySelectorAll('span[dir="ltr"], span[dir="auto"]')[1];
                return lastMsgEl ? (lastMsgEl.getAttribute('title') || lastMsgEl.innerText || '').trim() : '';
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
                let incoming = Array.from(main.querySelectorAll('div.message-in'));
                if (!incoming.length) {
                  incoming = Array.from(main.querySelectorAll('[data-id^="false_"]'));
                }
                if (!incoming.length) return null;

                const allMsgs = Array.from(main.querySelectorAll('div.message-in, div.message-out, [data-id^="false_"], [data-id^="true_"]'));
                if (allMsgs.length) {
                  const veryLast = allMsgs[allMsgs.length - 1];
                  const lastId = veryLast.getAttribute('data-id') || '';
                  if (veryLast.classList.contains('message-out') || lastId.startsWith('true_')) {
                    return null;
                  }
                }

                const last = incoming[incoming.length - 1];
                const idEl = last.closest('[data-id]') || last;
                const msgId = idEl.getAttribute('data-id') || '';
                const textEl = last.querySelector('span.selectable-text span') ||
                               last.querySelector('span.selectable-text') ||
                               last.querySelector('[data-testid="msg-container"] span[dir]') ||
                               last.querySelector('span[dir="ltr"], span[dir="rtl"], span[dir="auto"]');
                const text = (textEl ? textEl.innerText : '').trim();
                if (!text) return null;
                return { msgId, text };
              }

              function hasUnreadBadge(row) {
                if (row.querySelector('span[aria-label*="unread" i], div[aria-label*="unread" i], span[data-icon="unread-count"], [data-testid="icon-unread-count"]')) {
                  return true;
                }
                const spans = row.querySelectorAll('span');
                for (const s of spans) {
                  const aria = (s.getAttribute('aria-label') || '').toLowerCase();
                  if (aria.includes('unread')) return true;
                  const txt = (s.innerText || '').trim();
                  if (/^\d{1,3}$/.test(txt) && s.children.length === 0) {
                    const bg = window.getComputedStyle(s).backgroundColor;
                    if (bg && bg !== 'rgba(0, 0, 0, 0)' && bg !== 'transparent') return true;
                  }
                }
                return false;
              }

              // Main scanner loop (every 1.6s)
              setInterval(() => {
                const conn = isConnected();
                if (conn !== lastConnected) {
                  lastConnected = conn;
                  try { window.BotBridge && window.BotBridge.onConnectionState(conn); } catch (e) {}
                }
                if (!conn || busy) return;

                try {
                  tickCount++;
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

                  const rows = getChatRows();
                  let unreadCount = 0;
                  let openedUnread = false;

                  for (let i = 0; i < rows.length; i++) {
                    const row = rows[i];
                    const title = getChatTitleFromRow(row);
                    const isUnread = hasUnreadBadge(row);
                    if (isUnread) unreadCount++;

                    let previewChanged = false;
                    if (i < 6 && title) {
                      const prevText = getRowPreview(row);
                      if (prevText) {
                        if (initializedPreviews && rowPreviews.get(title) !== prevText) {
                          previewChanged = true;
                        }
                        rowPreviews.set(title, prevText);
                      }
                    }

                    if ((isUnread || previewChanged) && !openedUnread && title && title !== activeTitle) {
                      openChatRow(row);
                      openedUnread = true;
                      window.BotBridge && window.BotBridge.onDebug('Opening chat: ' + title);
                    }
                  }
                  if (rows.length > 0) initializedPreviews = true;

                  if (tickCount % 6 === 0 && !openedUnread) {
                    window.BotBridge && window.BotBridge.onDebug('Linked • Watching ' + rows.length + ' chats (' + unreadCount + ' unread)');
                  }

                  if (seenIds.size > 400) {
                    const first = seenIds.values().next().value;
                    seenIds.delete(first);
                  }
                } catch (e) {}
              }, 1600);

              function insertTextIntoCompose(box, text) {
                box.focus();
                try {
                  const dt = new DataTransfer();
                  dt.setData('text/plain', text);
                  box.dispatchEvent(new ClipboardEvent('paste', {
                    clipboardData: dt,
                    bubbles: true,
                    cancelable: true
                  }));
                } catch (e) {}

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
                    const rows = getChatRows();
                    for (const row of rows) {
                      if (getChatTitleFromRow(row) === targetTitle) {
                        const target = row.querySelector('[tabindex], [role="gridcell"]') || row.firstElementChild || row;
                        clickElement(target);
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
                        window.BotBridge && window.BotBridge.onDebug('Error: Compose box not found');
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
                          window.BotBridge && window.BotBridge.onDebug('✅ Reply sent to ' + targetTitle);
                        } else {
                          box.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                          window.BotBridge && window.BotBridge.onDebug('✅ Sent via Enter to ' + targetTitle);
                        }
                        setTimeout(() => { busy = false; }, 700);
                      }, 500);
                    } catch (e) {
                      window.BotBridge && window.BotBridge.onDebug('Send error: ' + e.message);
                      busy = false;
                    }
                  }, 600);
                } catch (e) {
                  busy = false;
                }
              };

              function extractVisiblePairs() {
                const main = document.querySelector('#main');
                if (!main) return [];
                const nodes = main.querySelectorAll('div.message-in, div.message-out, [data-id^="false_"], [data-id^="true_"]');
                const pairs = [];
                let lastCustomerText = null;
                for (const node of nodes) {
                  const textEl = node.querySelector('span.selectable-text span') || node.querySelector('span.selectable-text');
                  const txt = textEl ? textEl.innerText.trim() : '';
                  if (!txt) continue;
                  const id = node.getAttribute('data-id') || '';
                  const isIn = node.classList.contains('message-in') || id.startsWith('false_');
                  const isOut = node.classList.contains('message-out') || id.startsWith('true_');
                  if (isIn) {
                    lastCustomerText = txt;
                  } else if (isOut && lastCustomerText) {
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
                const rows = getChatRows().slice(0, limit);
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
                  const target = row.querySelector('[tabindex], [role="gridcell"]') || row.firstElementChild || row;
                  clickElement(target);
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
