package com.smartreply.bot

import com.smartreply.bot.data.ChatExample
import com.smartreply.bot.data.QaRule
import com.smartreply.bot.engine.SmartMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartMatcherTest {

    private val sampleRules = listOf(
        QaRule("1", "Assalam o Alaikum", "salam, aoa, hi, hello", "Wa Alaikum Assalam!", true),
        QaRule("2", "Price kya hai?", "price, rate, qeemat, kitne ka", "Rate Rs. 1500 hai.", true),
        QaRule("3", "Disabled rule", "secret", "Should not reply", false)
    )

    @Test
    fun fixedRuleMatchesExactAndKeywords() {
        val r1 = SmartMatcher.matchFixedRule("Assalam o Alaikum", sampleRules)
        assertNotNull(r1)
        assertEquals("Wa Alaikum Assalam!", r1?.reply)

        val r2 = SmartMatcher.matchFixedRule("bhai iski qeemat kya hai", sampleRules)
        assertNotNull(r2)
        assertEquals("Rate Rs. 1500 hai.", r2?.reply)
    }

    @Test
    fun fixedRuleHandlesTyposAndDisabled() {
        // Typo "pricce" should still match "price"
        val rTypo = SmartMatcher.matchFixedRule("pricce batao", sampleRules)
        assertNotNull(rTypo)
        assertEquals("Rate Rs. 1500 hai.", rTypo?.reply)

        // Disabled rule must not trigger
        val rDisabled = SmartMatcher.matchFixedRule("secret", sampleRules)
        assertNull(rDisabled)
    }

    @Test
    fun learnedChatMatchesCustomerQuestions() {
        val examples = listOf(
            ChatExample("e1", "Cash on delivery mil jaye gi?", "Ji bilkul, COD pure Pakistan mein available hai!"),
            ChatExample("e2", "Lahore mein kitne din mein aaye ga?", "Lahore mein 1 se 2 din mein parcel mil jata hai.")
        )
        val match = SmartMatcher.matchLearnedChat("cash on delivery available hai?", examples, 0.65)
        assertNotNull(match)
        assertTrue(match!!.reply.contains("COD"))
    }

    @Test
    fun parsesWhatsAppExportDashAndBracketFormats() {
        val exportDash = """
            12/24/26, 10:00 AM - Messages and calls are end-to-end encrypted.
            12/24/26, 10:01 AM - Customer Ali: Salam bhai rate kya hai?
            12/24/26, 10:02 AM - My Shop: Wa Alaikum Assalam, Rs 1200 ka hai.
            12/24/26, 10:03 AM - Customer Ali: <Media omitted>
            12/24/26, 10:04 AM - Customer Ali: Delivery free hai?
            12/24/26, 10:05 AM - My Shop: Delivery Rs 200 hai.
        """.trimIndent()

        val parsed = SmartMatcher.parseWhatsAppExport(exportDash, "My Shop")
        assertEquals(2, parsed.size)
        assertEquals("Salam bhai rate kya hai?", parsed[0].incoming)
        assertEquals("Wa Alaikum Assalam, Rs 1200 ka hai.", parsed[0].reply)
        assertEquals("Delivery Rs 200 hai.", parsed[1].reply)
    }
}
