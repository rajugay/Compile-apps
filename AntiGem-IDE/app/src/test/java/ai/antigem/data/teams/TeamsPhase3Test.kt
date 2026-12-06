package ai.antigem.data.teams

import ai.antigem.data.teams.tasks.TaskEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamsPhase3Test {
    private fun task(id: String, owner: String, requester: String, depth: Int, parent: String? = null) =
        TeamTask(id = id, num = 1, title = id, brief = "b", owner = owner, requester = requester, rootId = "r", depth = depth, parent = parent)

    @Test fun guardsDepthBackUpSelfAndBudget() {
        assertNull(TaskEngine.guard("m_lin", "user", null, emptyList(), 0))
        assertTrue(TaskEngine.guard("m_raj", "m_raj", null, emptyList(), 0)!!.contains("you"))
        val root = task("a", "m_maya", "user", 0)
        val child = task("b", "m_raj", "m_maya", 1, "a")
        // Raj (owner of b) may not hand work back to Maya (above him)
        assertTrue(TaskEngine.guard("m_maya", "m_raj", child, listOf(child, root), 2)!!.contains("back up"))
        assertNull(TaskEngine.guard("m_tess", "m_raj", child, listOf(child, root), 2))
        val deep = task("d", "m_x", "m_y", TaskEngine.MAX_DEPTH)
        assertTrue(TaskEngine.guard("m_z", "m_x", deep, listOf(deep), 3)!!.contains("deep"))
        assertTrue(TaskEngine.guard("m_tess", "m_raj", child, listOf(child, root), TaskEngine.MAX_TASKS_PER_ROOT)!!.contains("already"))
    }

    @Test fun statusWordsAndSettled() {
        assertEquals("done ✓", TaskEngine.statusWord(TaskStatus.DONE))
        assertEquals("needs you", TaskEngine.statusWord(TaskStatus.NEEDS_YOU))
        assertTrue(task("a", "o", "user", 0).copy(status = TaskStatus.FAILED).settled)
    }

    @Test fun titlesFromBriefs() {
        assertEquals("Plan a password-reset feature", TaskEngine.titleOf("Plan a password-reset feature. Use team_task three times."))
        assertEquals("Fix login", TaskEngine.titleOf("Fix login\nthen test it"))
        assertTrue(TaskEngine.titleOf("x".repeat(100)).length <= 60)
    }
}
