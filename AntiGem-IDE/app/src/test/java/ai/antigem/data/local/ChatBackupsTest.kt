package ai.antigem.data.local

import ai.antigem.data.local.ChatBackups.Agent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Which agents a chats backup holds, read from the zip's file names (also when the zip is encrypted or ZIP64). */
class ChatBackupsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun zipOf(vararg names: String): File {
        val f = tmp.newFile()
        ZipOutputStream(f.outputStream()).use { z ->
            names.forEach { z.putNextEntry(ZipEntry(it)); if (!it.endsWith("/")) z.write(1); z.closeEntry() }
        }
        return f
    }

    @Test
    fun agentsByFolder() {
        val z = zipOf(".gemini/", ".gemini/antigravity-cli/conversations/a.db", ".claude.json", ".claude/projects/x/s.jsonl",
            ".local/share/opencode/opencode.db", ".config/opencode/opencode.json")
        assertEquals(setOf(Agent.AGY, Agent.CLAUDE, Agent.OPENCODE), ChatBackups.agentsIn(z))
        assertEquals(setOf(Agent.CODEX), ChatBackups.agentsIn(zipOf(".codex/sessions/r.jsonl")))
    }

    @Test
    fun olderAgyBackups() {
        // zipped from inside .gemini
        assertEquals(setOf(Agent.AGY), ChatBackups.agentsIn(zipOf("antigravity-cli/conversations/a.db", "config/c.json")))
        assertEquals(setOf(Agent.AGY), ChatBackups.agentsIn(zipOf("conversations/a.db")))
        // a folder of the same name inside another agent's folder is not AGY
        assertEquals(setOf(Agent.CODEX), ChatBackups.agentsIn(zipOf(".codex/conversations/a.db")))
        assertEquals(emptySet<Agent>(), ChatBackups.agentsIn(zipOf("notes/readme.txt")))
    }

    @Test
    fun notAZip() {
        val f = tmp.newFile().apply { writeText("hello, not a zip") }
        assertNull(ChatBackups.agentsIn(f))
        assertNull(ChatBackups.agentsIn(tmp.newFile()))
    }

    @Test
    fun zip64() {
        // over 65535 files: Java writes the ZIP64 end records
        val f = tmp.newFile()
        ZipOutputStream(f.outputStream()).use { z ->
            z.putNextEntry(ZipEntry(".claude/settings.json")); z.closeEntry()
            for (i in 0 until 70_000) { z.putNextEntry(ZipEntry(".codex/sessions/$i.jsonl")); z.closeEntry() }
        }
        assertEquals(70_001, ChatBackups.zipEntryNames(f)?.size)
        assertEquals(setOf(Agent.CLAUDE, Agent.CODEX), ChatBackups.agentsIn(f))
    }

    @Test
    fun encryptedZip() {
        // made like backup_chats does it (zip -P); java.util.zip.ZipFile can't open this one
        val zip = listOf("/usr/bin/zip", "/bin/zip").firstOrNull { File(it).canExecute() }
        assumeTrue("zip is not installed", zip != null)
        val home = tmp.newFolder()
        File(home, ".gemini/antigravity-cli").mkdirs()
        File(home, ".gemini/antigravity-cli/token").writeText("secret")
        File(home, ".claude").mkdirs()
        File(home, ".claude/.credentials.json").writeText("{}")
        val out = File(tmp.root, "enc.zip")
        val p = ProcessBuilder(zip!!, "-q", "-r", "-P", "pw", out.path, ".gemini", ".claude").directory(home).redirectErrorStream(true).start()
        assertEquals(0, p.waitFor())
        assertEquals(setOf(Agent.AGY, Agent.CLAUDE), ChatBackups.agentsIn(out))
    }
}
