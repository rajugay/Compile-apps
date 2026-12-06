package ai.antigem.data.teams

import ai.antigem.data.teams.run.FreshChats
import ai.antigem.data.teams.run.TurnNotes
import ai.antigem.data.teams.store.TeamsDb
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamsPhase1Test {
    private val min = 60_000L

    @Test fun smartRulesNeedIdleAndSize() {
        val card = FreshCard()
        assertFalse("not idle long enough", FreshChats.shouldStartFresh(card, Place.DM, 59 * min, 100_000))
        assertFalse("too small", FreshChats.shouldStartFresh(card, Place.DM, 120 * min, 20_000))
        assertTrue(FreshChats.shouldStartFresh(card, Place.DM, 61 * min, 50_000))
        assertFalse("tasks are off by default", FreshChats.shouldStartFresh(card, Place.TASK, 600 * min, 500_000))
    }

    @Test fun extraRulesHardLimitAndModes() {
        val card = FreshCard(rules = listOf(FreshRule(60, 40_000), FreshRule(240, 0)), neverBelowTokens = 0, hardLimitTokens = 150_000)
        assertTrue("second rule: long idle, any size", FreshChats.shouldStartFresh(card, Place.DM, 300 * min, 1_000))
        assertTrue("hard limit, not idle", FreshChats.shouldStartFresh(card, Place.DM, 0, 160_000))
        assertFalse(FreshChats.shouldStartFresh(card.copy(mode = "continue"), Place.DM, 9_999 * min, 999_999))
        assertTrue(FreshChats.shouldStartFresh(card.copy(mode = "fresh"), Place.DM, 61 * min, 10))
        assertFalse(FreshChats.shouldStartFresh(card.copy(mode = "fresh"), Place.DM, 10 * min, 999_999))
        assertFalse("small sessions always continue", FreshChats.shouldStartFresh(FreshCard(neverBelowTokens = 8_000, rules = listOf(FreshRule(1, 0))), Place.DM, 99 * min, 7_000))
    }

    @Test fun cardsMemberThenModelThenAgent() {
        val agentCard = FreshCard(keepLines = 1)
        val modelCard = FreshCard(keepLines = 2)
        val own = FreshCard(keepLines = 3)
        val company = CompanySettings(fresh = mapOf("CLAUDE" to agentCard, "CLAUDE:opus" to modelCard))
        val m = Member(id = "m", name = "Raj", agent = "CLAUDE")
        assertEquals(2, FreshChats.cardFor(company, m, "opus").keepLines)
        assertEquals(1, FreshChats.cardFor(company, m, "haiku").keepLines)
        assertEquals(3, FreshChats.cardFor(company, m.copy(fresh = own), "opus").keepLines)
        assertEquals(10, FreshChats.cardFor(CompanySettings(), m, "x").keepLines)
    }

    @Test fun sinceLastHereFoldsOldLines() {
        val now = 1_800_000_000_000L
        val lines = (1..12).map { TeamsDb.LifeLine(it.toLong(), now - (12 - it) * min, "#product", "did thing $it", "s_other") }
        val text = TurnNotes.sinceLastHere(lines, now, maxLines = 8)!!
        assertTrue(text.contains("…and 4 earlier things"))
        assertTrue(text.contains("did thing 12"))
        assertFalse(text.contains("did thing 4\n"))
        assertNull(TurnNotes.sinceLastHere(emptyList(), now))
    }

    @Test fun transcriptAndLastLinesUseFinalWords() {
        val msgs = listOf(
            ChatMessage(conversationId = "c", role = MessageRole.USER, content = "Fix the login"),
            ChatMessage(conversationId = "c", role = MessageRole.ASSISTANT, content = "Looking.\n<!-- tool_call:1 -->\nDone: login fixed."),
            ChatMessage(conversationId = "c", role = MessageRole.USER, content = "Thanks")
        )
        val t = FreshChats.transcriptOf(msgs)
        assertTrue(t.contains("User: Fix the login"))
        assertTrue(t.contains("Member: Done: login fixed."))
        assertFalse(t.contains("tool_call"))
        assertEquals("User: Thanks", FreshChats.lastLines(msgs, 1))
        assertTrue(FreshChats.estimateTokens(msgs) > 0)
    }
}
