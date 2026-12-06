package ai.antigem.ui.components

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which code blocks get the eye (preview) button. */
class CodeBlockPreviewTest {

    @Test
    fun anSvgBlockIsPreviewedWhateverComesBeforeItsTag() {
        assertTrue(isPreviewableCode("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<svg viewBox=\"0 0 1 1\"></svg>", "svg"))
        assertTrue(isPreviewableCode("<!-- logo -->\n<svg viewBox=\"0 0 1 1\"></svg>", "svg"))
        assertTrue(isPreviewableCode("<!DOCTYPE svg PUBLIC \"-//W3C//DTD SVG 1.1//EN\" \"x.dtd\">\n<svg></svg>", " SVG "))
        // a bare shape is a snippet, like a tag or two of html
        assertFalse(isPreviewableCode("<path d=\"M0 0h1\"/>", "svg"))
    }

    @Test
    fun plainXmlAndShortHtmlStayCode() {
        assertFalse(isPreviewableCode("<?xml version=\"1.0\"?>\n<manifest>\n<application/>\n</manifest>", "xml"))
        assertFalse(isPreviewableCode("<b>bold</b>", "html"))
    }
}
