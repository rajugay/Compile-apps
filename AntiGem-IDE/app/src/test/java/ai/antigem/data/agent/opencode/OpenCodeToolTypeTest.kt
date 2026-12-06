package ai.antigem.data.agent.opencode

import ai.antigem.domain.model.ToolType
import org.junit.Assert.assertEquals
import org.junit.Test

/** OpenCode tool names map to the right card type; unmapped ones stay UNKNOWN so the card shows their own name. */
class OpenCodeToolTypeTest {
    @Test
    fun toolTypes() {
        assertEquals(ToolType.GENERATE_IMAGE, OpenCodeTranscript.toolTypeFor("generate_image"))
        assertEquals(ToolType.BASH, OpenCodeTranscript.toolTypeFor("shell"))
        assertEquals(ToolType.UNKNOWN, OpenCodeTranscript.toolTypeFor("subagent"))
        assertEquals(ToolType.UNKNOWN, OpenCodeTranscript.toolTypeFor("skill"))
    }
}
