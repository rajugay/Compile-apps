package ai.antigem.data.teams

import ai.antigem.data.teams.safety.Policy
import ai.antigem.data.teams.safety.Policy.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamsPhase4Test {
    @Test fun editRunsEverydayWorkAndAsksForRiskyAndOutward() {
        assertEquals(Decision.ALLOW, Policy.decide(Access.EDIT, "approval", "bash", "npm test"))
        assertEquals(Decision.ALLOW, Policy.decide(Access.EDIT, "approval", "edit", "src/app.ts"))
        assertEquals(Decision.ASK, Policy.decide(Access.EDIT, "approval", "bash", "rm -rf build"))
        assertEquals(Decision.ASK, Policy.decide(Access.EDIT, "approval", "bash", "sudo apt install x"))
        assertEquals(Decision.ASK, Policy.decide(Access.EDIT, "approval", "bash", "git push origin main"))
        assertEquals(Decision.ASK, Policy.decide(Access.FULL, "approval", "bash", "git push"))
        assertEquals(Decision.ALLOW, Policy.decide(Access.FULL, "approval", "bash", "rm -rf build"))
        assertEquals(Decision.ASK, Policy.decide(Access.FULL, "approval", "bash", "curl -X POST https://api.example.com/x"))
        assertEquals(Decision.ALLOW, Policy.decide(Access.EDIT, "approval", "bash", "curl https://example.com"))
    }

    @Test fun talkAndReadLevels() {
        assertEquals(Decision.DENY, Policy.decide(Access.TALK, "approval", "bash", "ls"))
        assertEquals(Decision.ALLOW, Policy.decide(Access.READ, "approval", "read", "README.md"))
        assertEquals(Decision.DENY, Policy.decide(Access.READ, "approval", "edit", "README.md"))
    }

    @Test fun teamToolsQuestionsAndAlwaysRules() {
        assertEquals(Decision.ALLOW, Policy.decide(Access.TALK, "approval", "mcp", "antigem_team_team_info"))
        assertEquals(Decision.ASK, Policy.decide(Access.FULL, "question", "ask", "Which API?"))
        val key = Policy.keyOf("bash", "git push origin main")
        assertEquals("Bash(git push)", key)
        assertEquals(Decision.ALLOW, Policy.decide(Access.EDIT, "approval", "bash", "git push origin main", setOf(key)))
        assertTrue(Policy.isOutward("mcp", "slack_send_message"))
        assertFalse(Policy.isOutward("bash", "git status"))
    }
}
