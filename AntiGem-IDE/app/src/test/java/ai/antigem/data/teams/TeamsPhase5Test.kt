package ai.antigem.data.teams

import ai.antigem.data.teams.growth.GrowthText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamsPhase5Test {
    @Test fun correctionsAreSpottedAndFriendlyNosAreNot() {
        listOf("no, the API is /v2", "No. That's the old one", "wrong file", "That's not what I asked", "instead use pnpm",
            "don't push to main", "Stop doing that", "you forgot the tests", "why did you delete it?", "not quite", "it’s wrong")
            .forEach { assertTrue(it, GrowthText.isCorrection(it)) }
        listOf("no problem, thanks", "No worries", "don't forget the docs", "nothing else for now", "nice work", "notice the log",
            "now add tests", "")
            .forEach { assertFalse(it, GrowthText.isCorrection(it)) }
    }

    @Test fun feedbackBlockAndStatsLine() {
        assertNull(GrowthText.feedbackBlock(emptyList()))
        val b = GrowthText.feedbackBlock(listOf("The user reacted 👎 to your line in \"Core\": \"skip tests\""))!!
        assertTrue(b.startsWith("Feedback since your last turn:\n- The user reacted 👎"))
        assertTrue(b.contains("team_note about=\"lesson\""))
        assertNull(GrowthText.statsLine(0, null, 0, 0, 0, 0))
        assertEquals("your reviews of them: 5 pass, 1 issues", GrowthText.statsLine(0, null, 5, 1, 0, 0))
        val s = GrowthText.statsLine(7, 1_764_720_000_000L, 0, 0, 2, 0)!!
        assertTrue(s, s.startsWith("worked together 7× · last ") && s.endsWith(" · their reviews of you: 2 pass, 0 issues"))
    }

    @Test fun lineEditsForNotesAndUndo() {
        val people = GrowthText.addUnder(GrowthText.addUnder("", "Tess", "- strict reviewer"), "Lin", "- likes tests")
        assertEquals("## Tess\n- strict reviewer\n\n## Lin\n- likes tests\n", people)
        val more = GrowthText.addUnder(people, "Tess", "- wants tests first")
        assertEquals(listOf("- strict reviewer", "- wants tests first"), GrowthText.linesOf(more, "Tess").filter { it.isNotBlank() })
        assertEquals(listOf("- wants tests first"), GrowthText.matching(more, "TESTS", "Tess"))
        // removing the last line of a person drops the heading too
        val noLin = GrowthText.removeLine(more, "- likes tests", "Lin")!!
        assertEquals("## Tess\n- strict reviewer\n- wants tests first\n", noLin)
        assertNull(GrowthText.removeLine(more, "- not there", "Tess"))
        assertEquals("", GrowthText.removeLine("- only\n", "- only"))
        // undo of a reset keeps what was written since
        assertEquals("- a\n- b\n- c\n", GrowthText.mergeBack("- a\n- b\n", "- c\n"))
        assertEquals(2, GrowthText.lineCount("# x\n- a\n\n- b\n"))
    }
}
