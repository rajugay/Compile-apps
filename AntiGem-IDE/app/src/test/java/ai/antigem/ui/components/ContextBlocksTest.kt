package ai.antigem.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

/** The user-message marker counts the context blocks AntiGem added to a sent prompt (a plain search, no regex). */
class ContextBlocksTest {

    @Test
    fun countsWholeExpansionTagsOnly() {
        assertEquals(0, countContextBlocks("just a prompt"))
        assertEquals(1, countContextBlocks("<antigem-expansion command=\"\">ctx</antigem-expansion>\nhi"))
        assertEquals(2, countContextBlocks("<antigem-expansion>a</antigem-expansion><antigem-expansion>b</antigem-expansion>"))
        // a longer tag name is another tag (as the old `\b` pattern had it); the closing tag is not counted
        assertEquals(0, countContextBlocks("<antigem-expansions>x</antigem-expansions>"))
        // at the very end, and before a non-word character
        assertEquals(1, countContextBlocks("text <antigem-expansion"))
        assertEquals(1, countContextBlocks("<antigem-expansion-v2>"))
    }
}
