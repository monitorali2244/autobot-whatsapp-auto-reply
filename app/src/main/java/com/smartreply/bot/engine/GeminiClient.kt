package com.smartreply.bot.engine

import com.smartreply.bot.data.BotSettings
import com.smartreply.bot.data.ChatExample
import com.smartreply.bot.data.QaRule
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

object GeminiClient {

    fun generateReply(
        incomingMessage: String,
        senderName: String,
        settings: BotSettings,
        rules: List<QaRule>,
        examples: List<ChatExample>
    ): Result<String> {
        val apiKey = settings.geminiApiKey.trim()
        if (apiKey.isEmpty()) {
            return Result.failure(IllegalStateException("Gemini API key set nahi hai."))
        }

        val model = settings.geminiModel.trim().ifEmpty { "gemini-2.0-flash" }
        val endpoint =
            "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"

        val systemPrompt = buildSystemPrompt(settings, rules, examples, incomingMessage)

        val requestBody = JSONObject().apply {
            put(
                "system_instruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemPrompt))
                )
            )
            put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put(
                            "parts",
                            JSONArray().put(
                                JSONObject().put(
                                    "text",
                                    "Customer ($senderName) ka message: \"$incomingMessage\"\nIs ka mukhtasar, accurate aur madadgar WhatsApp reply likho."
                                )
                            )
                        )
                )
            )
            put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.5)
                    .put("maxOutputTokens", 180)
            )
        }

        var conn: HttpURLConnection? = null
        return try {
            val url = URL(endpoint)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10000
                readTimeout = 15000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(requestBody.toString())
                writer.flush()
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val responseText = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use {
                it.readText()
            }

            if (code !in 200..299) {
                return Result.failure(RuntimeException("Gemini API Error ($code): ${responseText.take(200)}"))
            }

            val json = JSONObject(responseText)
            val candidates = json.optJSONArray("candidates")
            val text = candidates
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text", "")
                ?.trim()
                ?.removeSurrounding("\"")
                ?: ""

            if (text.isEmpty()) {
                Result.failure(RuntimeException("AI ne khali jawab diya."))
            } else {
                Result.success(text)
            }
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    private fun buildSystemPrompt(
        settings: BotSettings,
        rules: List<QaRule>,
        examples: List<ChatExample>,
        incoming: String
    ): String {
        val sb = StringBuilder()
        sb.appendLine("Tum ek smart, friendly aur accurate WhatsApp Business Auto-Reply Assistant ho.")

        if (settings.businessName.isNotBlank()) {
            sb.appendLine("Business ka naam: ${settings.businessName}")
        }
        if (settings.businessInfo.isNotBlank()) {
            sb.appendLine("Business ki maloomat aur hidayat: ${settings.businessInfo}")
        }

        when (settings.languageMode) {
            "ENGLISH" -> sb.appendLine("Hamesha saaf aur simple English mein reply do.")
            "AUTO" -> sb.appendLine("Agar customer English mein baat kare to English mein, aur agar Roman Urdu ya Urdu mein baat kare to Roman Urdu mein reply do.")
            else -> sb.appendLine("Hamesha natural, asaan aur respectful **Roman Urdu** mein reply do (kabhi Urdu script ya Devanagari na likho).")
        }

        sb.appendLine("Jawab mukhtasar rakho (1 se 3 lines), bilkul human WhatsApp message ki tarah.")
        sb.appendLine("Sirf reply ka text likho — koi extra quotes, headings ya explanation mat likho.")
        sb.appendLine("Agar koi rate ya aisi detail na pata ho to jhoot mat bolo, pyar se pucho ya kaho ke thodi der mein confirm kar diya jaye ga.")

        val activeRules = rules.filter { it.enabled && it.answer.isNotBlank() }.take(20)
        if (activeRules.isNotEmpty()) {
            sb.appendLine("\n--- Saved Fixed Q&A Reference ---")
            for (r in activeRules) {
                sb.appendLine("Q: ${r.question} -> A: ${r.answer}")
            }
        }

        val relevant = SmartMatcher.topRelevantExamples(incoming, examples, limit = 8)
        if (relevant.isNotEmpty()) {
            sb.appendLine("\n--- Purani Chats se Seekhay Huwe Jawab (Is style ko follow karo) ---")
            for (ex in relevant) {
                sb.appendLine("Customer: ${ex.incoming}")
                sb.appendLine("Reply: ${ex.reply}")
            }
        }

        return sb.toString()
    }
}
