package ai.antigem.data.teams

import ai.antigem.data.teams.mcp.TeamTools
import ai.antigem.data.teams.run.FinalText
import ai.antigem.data.teams.run.Persona
import ai.antigem.data.teams.store.TeamFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TeamsPhase0Test {
    @get:Rule val temporary = TemporaryFolder()

    private fun member(name: String, teams: List<String> = listOf("t1"), role: String = "") =
        Member(id = "m_$name", name = name, role = role, agent = "CLAUDE", teams = teams)

    @Test fun peopleNotesReadSectionsAndLines() {
        val notes = Persona.peopleNotes("""
            ## Tess
            - Strict reviewer
            - Wants tests first

            ## you
            - prefers short answers
        """.trimIndent())
        assertEquals("Strict reviewer Wants tests first", notes["tess"])
        assertEquals("prefers short answers", notes["you"])
        assertEquals("Builds APIs", Persona.peopleNotes("- Raj: Builds APIs")["raj"])
    }

    @Test fun personaHasSoulRulesColleaguesAndNotes() {
        val raj = member("Raj", role = "Backend developer")
        val tess = member("Tess", role = "Tester")
        val other = member("Ivy", teams = listOf("t2"))
        val text = Persona.build(Persona.Input(
            member = raj, soul = "Careful with data.", self = "", people = "## Tess\n- Strict reviewer", memory = "",
            you = "- Name: Sam", teams = listOf(Team(id = "t1", name = "Backend", lead = "m_Raj", members = listOf("m_Raj", "m_Tess"))),
            teamNotes = mapOf("t1" to "Every API change gets a review."), roster = listOf(raj, tess, other), hasTools = true
        ))
        assertTrue(text.contains("# You are Raj"))
        assertTrue(text.contains("Careful with data."))
        assertTrue(text.contains("### Backend (lead: you)"))
        assertTrue(text.contains("Every API change gets a review."))
        assertTrue(text.contains("- Tess · Tester"))
        assertTrue(text.contains("Your notes: Strict reviewer"))
        assertFalse("a member of another team is not a colleague here", text.contains("Ivy"))
        assertTrue(text.contains("team_info"))
        assertFalse(text.contains("Pass me="))
    }

    @Test fun personaWithoutToolsOrWithSharedTokenSaysSo() {
        val raj = member("Raj")
        val base = Persona.Input(raj, "", "", "", "", "", emptyList(), emptyMap(), listOf(raj), hasTools = false)
        assertTrue(Persona.build(base).contains("no team tools"))
        assertTrue(Persona.build(base.copy(hasTools = true, meToken = "s_1.abc")).contains("Pass me=\"s_1.abc\""))
    }

    @Test fun personaIsByteStableAndHashChangesWithIt() {
        val raj = member("Raj")
        val i = Persona.Input(raj, "Soul", "", "", "", "", emptyList(), emptyMap(), listOf(raj), hasTools = true)
        assertEquals(Persona.build(i), Persona.build(i))
        assertEquals(Persona.hash(Persona.build(i), "edit"), Persona.hash(Persona.build(i), "edit"))
        assertFalse(Persona.hash(Persona.build(i), "edit") == Persona.hash(Persona.build(i.copy(soul = "Other")), "edit"))
    }

    @Test fun finalTextIsTheWordsAfterTheLastToolCall() {
        val raw = "Let me look.\n<!-- tool_call:1 -->\nStill looking.\n<!-- tool_call:2 -->\n\nRaj here: the API is ready."
        assertEquals("Raj here: the API is ready.", FinalText.ofRaw(raw).text)
        assertEquals("Just words.", FinalText.ofRaw("Just words.").text)
        // thinking is never what a member said
        assertEquals("Answer.", FinalText.ofRaw("<!-- thought -->secret plan<!-- /thought -->Answer.").text)
        assertNull(FinalText.ofRaw("ok").error)
    }

    @Test fun redactRemovesSecrets() {
        val s = TeamTools.redact("key sk-abcdefghijklmnopqrstuv and password: hunter2 and ghp_abcdefghijklmnopqrstuvwxyz123")
        assertFalse(s.contains("sk-abc"))
        assertFalse(s.contains("hunter2"))
        assertFalse(s.contains("ghp_"))
        assertEquals("nothing secret here", TeamTools.redact("nothing secret here"))
    }

    @Test fun filesRoundTripMembersAndTeams() {
        val f = TeamFiles(temporary.newFolder("teams"))
        val m = member("Raj").copy(talk = ModelChoice("sonnet", "low"), backupModels = listOf("haiku"))
        f.writeMember(m)
        f.writeMemberFile(m.id, "SOUL.md", "Soul text\n")
        f.writeTeam(Team(id = "t1", name = "Backend", lead = m.id))
        assertEquals(m, f.readMember(m.id))
        assertEquals("Soul text\n", f.readMemberFile(m.id, "SOUL.md"))
        assertEquals(listOf("Backend"), f.listTeams().map { it.name })
        assertEquals("", f.readMemberFile(m.id, "SELF.md"))
        f.deleteMember(m.id)
        assertTrue(f.listMembers().isEmpty())
        assertEquals("a-b_c", TeamFiles.safeId("a/../-b_c"))
    }

    @Test fun accessRanksAndUnknownLevelsCountAsEdit() {
        assertTrue(Access.rank(Access.FULL) > Access.rank(Access.EDIT))
        assertEquals(Access.rank(Access.EDIT), Access.rank("weird"))
    }
}
