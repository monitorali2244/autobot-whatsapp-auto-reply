package com.smartreply.bot.engine

import com.smartreply.bot.data.BotStorage
import com.smartreply.bot.data.ChatExample
import com.smartreply.bot.data.MatchResult
import com.smartreply.bot.data.QaRule
import java.util.UUID
import java.util.regex.Pattern
import kotlin.math.max
import kotlin.math.min

object SmartMatcher {

    private val NON_ALNUM = Pattern.compile("[^a-z0-9\\s\\u0600-\\u06FF]")
    private val MULTI_SPACE = Pattern.compile("\\s+")

    // Standard WhatsApp export patterns:
    // "12/04/24, 14:22 - Name: Message" or "[12/04/2024, 2:22:10 PM] Name: Message"
    private val WA_DASH_LINE = Pattern.compile(
        "^\\d{1,2}[/.-]\\d{1,2}[/.-]\\d{2,4},?\\s+\\d{1,2}:\\d{2}(?::\\d{2})?(?:\\s*[AaPp][Mm])?\\s*-\\s*([^:]+):\\s*(.+)$"
    )
    private val WA_BRACKET_LINE = Pattern.compile(
        "^\\[\\d{1,2}[/.-]\\d{1,2}[/.-]\\d{2,4},?\\s+\\d{1,2}:\\d{2}(?::\\d{2})?(?:\\s*[AaPp][Mm])?]\\s*([^:]+):\\s*(.+)$"
    )

    private val STOP_WORDS = setOf(
        "hai", "hain", "ho", "ka", "ki", "ke", "ko", "me", "mein", "se", "ne",
        "ye", "yeh", "wo", "woh", "aur", "ya", "bhi", "to", "na", "hi", "ji",
        "mil", "jaye", "gi", "ga", "ge", "milega", "milegi", "bhai", "sir", "yaar",
        "kya", "batao", "bata", "dein", "do", "karo", "karein", "please", "pls", "plz",
        "is", "are", "the", "a", "an", "of", "to", "in", "for", "on", "with"
    )

    fun normalize(text: String): String {
        val lower = text.lowercase().trim()
        val cleaned = NON_ALNUM.matcher(lower).replaceAll(" ")
        return MULTI_SPACE.matcher(cleaned).replaceAll(" ").trim()
    }

    private fun tokenize(text: String): Set<String> {
        val norm = normalize(text)
        if (norm.isEmpty()) return emptySet()
        return norm.split(" ").filter { it.isNotBlank() }.toSet()
    }

    private fun contentTokens(text: String): Set<String> {
        val all = tokenize(text)
        val filtered = all.filter { it !in STOP_WORDS && it.length > 1 }.toSet()
        return filtered.ifEmpty { all }
    }

    fun matchFixedRule(incoming: String, rules: List<QaRule>): MatchResult? {
        val normIn = normalize(incoming)
        if (normIn.isEmpty()) return null
        val inTokens = tokenize(incoming)
        val inContent = contentTokens(incoming)

        var bestScore = 0.0
        var bestRule: QaRule? = null

        for (rule in rules) {
            if (!rule.enabled || rule.answer.isBlank()) continue

            val normQ = normalize(rule.question)
            if (normQ.isNotEmpty() && normQ == normIn) {
                return MatchResult(rule.answer, BotStorage.SOURCE_FIXED, 1.0)
            }

            // 1. Keyword check (supports comma-separated phrases)
            val kwList = rule.keywords
                .split(",", "\n", "|")
                .map { normalize(it) }
                .filter { it.isNotEmpty() }

            var ruleScore = 0.0
            for (kw in kwList) {
                if (normIn == kw) {
                    ruleScore = max(ruleScore, 0.98)
                } else if (kw.contains(" ") && normIn.contains(kw)) {
                    ruleScore = max(ruleScore, 0.92)
                } else if (kw in inTokens) {
                    // Single keyword exact word match
                    ruleScore = max(ruleScore, 0.85)
                } else if (kw.length >= 4 && normIn.contains(kw)) {
                    ruleScore = max(ruleScore, 0.78)
                } else if (kw.length >= 4) {
                    // Fuzzy match against individual words (handles typos)
                    for (t in inTokens) {
                        if (t.length >= 3 && similarity(kw, t) >= 0.82) {
                            ruleScore = max(ruleScore, 0.74)
                        }
                    }
                }
            }

            // 2. Question text similarity check
            if (normQ.isNotEmpty()) {
                val qContent = contentTokens(rule.question)
                val jaccard = jaccardScore(inContent, qContent)
                val editSim = similarity(normIn, normQ)
                ruleScore = max(ruleScore, max(jaccard * 0.95, editSim * 0.90))
            }

            if (ruleScore > bestScore) {
                bestScore = ruleScore
                bestRule = rule
            }
        }

        return if (bestRule != null && bestScore >= 0.65) {
            MatchResult(bestRule.answer, BotStorage.SOURCE_FIXED, bestScore)
        } else {
            null
        }
    }

    fun matchLearnedChat(
        incoming: String,
        examples: List<ChatExample>,
        minConfidence: Double = 0.72
    ): MatchResult? {
        val normIn = normalize(incoming)
        if (normIn.isEmpty() || examples.isEmpty()) return null
        val inContent = contentTokens(incoming)

        var bestScore = 0.0
        var bestEx: ChatExample? = null

        for (ex in examples) {
            val normEx = normalize(ex.incoming)
            if (normEx.isEmpty() || ex.reply.isBlank()) continue
            if (normEx == normIn) {
                return MatchResult(ex.reply, BotStorage.SOURCE_LEARNED, 1.0)
            }
            val exContent = contentTokens(ex.incoming)
            val jaccard = jaccardScore(inContent, exContent)
            val inter = inContent.intersect(exContent).size
            val minSize = min(inContent.size, exContent.size).coerceAtLeast(1)
            val overlap = if (inter >= 2 || (minSize == 1 && inter == 1)) inter.toDouble() / minSize else 0.0
            val editSim = similarity(normIn, normEx)
            val score = max(max(jaccard, 0.7 * overlap + 0.3 * jaccard), editSim * 0.92)
            if (score > bestScore) {
                bestScore = score
                bestEx = ex
            }
        }

        return if (bestEx != null && bestScore >= minConfidence) {
            MatchResult(bestEx.reply, BotStorage.SOURCE_LEARNED, bestScore)
        } else {
            null
        }
    }

    fun topRelevantExamples(incoming: String, examples: List<ChatExample>, limit: Int = 8): List<ChatExample> {
        if (examples.isEmpty()) return emptyList()
        val normIn = normalize(incoming)
        val inContent = contentTokens(incoming)
        return examples.map { ex ->
            val exContent = contentTokens(ex.incoming)
            val score = max(jaccardScore(inContent, exContent), similarity(normIn, normalize(ex.incoming)))
            ex to score
        }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
    }

    fun parseWhatsAppExport(rawText: String, ownerNameHint: String = ""): List<ChatExample> {
        val lines = rawText.split("\n", "\r\n")
        val messages = mutableListOf<Pair<String, String>>() // sender -> text
        val senderCounts = mutableMapOf<String, Int>()

        for (rawLine in lines) {
            val line = rawLine.trim().removePrefix("\u200E").removePrefix("\u202A")
            if (line.isEmpty()) continue

            val m1 = WA_DASH_LINE.matcher(line)
            val m2 = if (!m1.matches()) WA_BRACKET_LINE.matcher(line) else null
            val matcher = when {
                m1.matches() -> m1
                m2 != null && m2.matches() -> m2
                else -> null
            }

            if (matcher != null) {
                val sender = matcher.group(1)?.trim() ?: continue
                val body = matcher.group(2)?.trim() ?: continue
                if (isNoiseMessage(body)) continue
                messages.add(sender to body)
                senderCounts[sender] = (senderCounts[sender] ?: 0) + 1
            } else if (messages.isNotEmpty()) {
                // Multi-line continuation of previous message
                val last = messages.removeAt(messages.size - 1)
                messages.add(last.first to (last.second + " " + line).take(400))
            }
        }

        if (messages.size < 2) {
            // Fallback: try parsing simple "Q: ... / A: ..." or "Sawal: ... / Jawab: ..." pairs
            return parseSimplePairs(rawText)
        }

        val hintLower = ownerNameHint.lowercase().trim()
        val ownerSender = when {
            hintLower.isNotEmpty() -> {
                senderCounts.keys.firstOrNull { it.lowercase().contains(hintLower) }
            }
            senderCounts.size >= 2 -> {
                // Pick the sender who sends slightly shorter/direct replies or appears second
                senderCounts.entries.maxByOrNull { it.value }?.key
            }
            else -> null
        } ?: return parseSimplePairs(rawText)

        val pairs = mutableListOf<ChatExample>()
        for (i in 0 until messages.size - 1) {
            val (s1, m1Text) = messages[i]
            val (s2, m2Text) = messages[i + 1]
            if (s1 != ownerSender && s2 == ownerSender) {
                if (m1Text.length in 2..300 && m2Text.length in 2..400) {
                    pairs.add(
                        ChatExample(
                            id = UUID.randomUUID().toString(),
                            incoming = m1Text,
                            reply = m2Text
                        )
                    )
                }
            }
        }
        return pairs
    }

    private fun parseSimplePairs(rawText: String): List<ChatExample> {
        val pairs = mutableListOf<ChatExample>()
        val lines = rawText.split("\n", "\r\n").map { it.trim() }.filter { it.isNotEmpty() }
        var pendingQ: String? = null
        for (line in lines) {
            val lower = line.lowercase()
            when {
                lower.startsWith("q:") || lower.startsWith("sawal:") || lower.startsWith("customer:") || lower.startsWith("user:") -> {
                    pendingQ = line.substringAfter(":").trim()
                }
                (lower.startsWith("a:") || lower.startsWith("jawab:") || lower.startsWith("reply:") || lower.startsWith("me:")) && pendingQ != null -> {
                    val ans = line.substringAfter(":").trim()
                    if (pendingQ.isNotEmpty() && ans.isNotEmpty()) {
                        pairs.add(ChatExample(UUID.randomUUID().toString(), pendingQ, ans))
                    }
                    pendingQ = null
                }
            }
        }
        return pairs
    }

    private fun isNoiseMessage(body: String): Boolean {
        val l = body.lowercase()
        return l.contains("<media omitted>") ||
            l.contains("this message was deleted") ||
            l.contains("you deleted this message") ||
            l.contains("messages and calls are end-to-end encrypted") ||
            l.contains("missed voice call") ||
            l.contains("missed video call") ||
            l == "null"
    }

    private fun jaccardScore(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val inter = a.intersect(b).size.toDouble()
        val union = a.union(b).size.toDouble()
        return if (union == 0.0) 0.0 else inter / union
    }

    private fun similarity(s1: String, s2: String): Double {
        val maxLen = max(s1.length, s2.length)
        if (maxLen == 0) return 1.0
        if (s1 == s2) return 1.0
        val dist = levenshtein(s1.take(80), s2.take(80))
        return 1.0 - dist.toDouble() / max(min(s1.length, 80), min(s2.length, 80)).coerceAtLeast(1)
    }

    private fun levenshtein(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        if (m == 0) return n
        if (n == 0) return m
        val prev = IntArray(n + 1) { it }
        val curr = IntArray(n + 1)
        for (i in 1..m) {
            curr[0] = i
            for (j in 1..n) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            System.arraycopy(curr, 0, prev, 0, n + 1)
        }
        return prev[n]
    }
}
