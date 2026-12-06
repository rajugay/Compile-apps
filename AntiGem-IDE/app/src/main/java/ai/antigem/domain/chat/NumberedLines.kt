package ai.antigem.domain.chat

/**
 * A file read as agents return it, with a number before each line ("   12→text", "12\ttext", "12: text"): the text
 * without the numbers and the number of its first line, so a card can draw the numbers as a gutter.
 */
object NumberedLines {
    private val LINE = Regex("^\\s*(\\d+)(?:→|\\t|\\| ?|:(?: |$))(.*)$")

    /** Null when [text] is not numbered lines counting up by one. */
    fun strip(text: String): Pair<Int, String>? {
        val lines = text.trimEnd('\n').split('\n')
        if (lines.isEmpty() || lines.first().isBlank()) return null
        var first = -1
        var expected = -1
        val out = ArrayList<String>(lines.size)
        for (line in lines) {
            val m = LINE.find(line.trimEnd('\r')) ?: return null
            val n = m.groupValues[1].toIntOrNull() ?: return null
            if (first < 0) { first = n; expected = n }
            if (n != expected) return null
            expected++
            out.add(m.groupValues[2])
        }
        return first to out.joinToString("\n")
    }

    /** " (lines 12-40)" for a card's command: the part of the file that was read. */
    fun range(first: Int, count: Int): String = if (count <= 0) "" else " (lines $first-${first + count - 1})"
}
