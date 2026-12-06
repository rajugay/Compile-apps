package ai.antigem.data.rea

import android.content.Context
import android.os.SystemClock
import ai.antigem.data.local.LocalPtySession
import ai.antigem.data.local.chroot.ChrootInstall
import ai.antigem.data.local.chroot.ChrootSetup
import ai.antigem.data.run.RunManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import ai.antigem.i18n.L

/**
 * The terminal REA's install steps run in (Settings → REA shows it): a real shell, so the user sees everything the
 * setup prints and can type in it, e.g. to fix what made a step fail and then install again.
 *
 * Each step is typed into the shell as `rea_step <id> <step>`. That shell function, defined when the terminal starts,
 * runs `rea-setup.sh <step>` (its PID in .task.pid, as before: Stop kills it) and then prints an invisible marker with
 * the id and the exit code, which [run] waits for. The shell stays after the steps; the next install types into it
 * again, so the user keeps what happened before.
 *
 * In AntiGem's environment (Termux) it is the app's bash. In the Ubuntu chroot it is a root shell inside the chroot,
 * where the setup runs as root, as in [ChrootSetup.runScript] (the app cannot read the chroot's files, hence the marker
 * on screen instead of a status file).
 */
internal object ReaSetupTerminal {
    private val _session = MutableStateFlow<LocalPtySession?>(null)
    val session: StateFlow<LocalPtySession?> = _session.asStateFlow()

    /** Where the shell of [_session] runs: "termux" or the chroot's path. */
    private var runtime: String? = null

    private val STEP_END = Regex("""\[rea-step ([0-9a-f]{12}) (\d+)\]""")
    private val READY = Regex("""\[rea-ready ([0-9a-f]{12})\]""")

    sealed interface End {
        data class Exit(val code: Int) : End
        /** The shell ended (the user typed exit, or root was refused) before the step did. */
        data object Closed : End
        data object TimedOut : End
    }

    /** The terminal of this runtime: the open one, or a new one (none yet, it was closed, or the runtime changed). */
    suspend fun ensure(context: Context, chroot: ChrootInstall?, shareDir: File, chrootShare: String): LocalPtySession {
        val want = chroot?.path ?: "termux"
        val current = _session.value
        if (current != null && !current.isExited.value && runtime == want) return current
        val ready = newId()
        val session = withContext(Dispatchers.Main) {
            current?.let { RunManager.killTree(it) }
            val id = "rea_setup_" + UUID.randomUUID().toString().take(8)
            if (chroot == null) {
                LocalPtySession(
                    id = id,
                    initialTitle = L.rea.setupTerminal.reaSetup,
                    context = context,
                    forceShell = "bash",
                    initialCommand = termuxFunctions(shareDir.absolutePath) + "\n" + readyLine(ready),
                    execShellAfterCommand = true,
                    showExitNotice = false
                )
            } else {
                // /bin/sh runs this: bash defines the function and then becomes the interactive shell (it keeps it: export -f)
                val bash = chrootFunctions(chrootShare, chroot.user) + "\n" + readyLine(ready) + "\ncd /root 2>/dev/null; exec /bin/bash -i"
                LocalPtySession(
                    id = id,
                    initialTitle = L.rea.setupTerminal.reaSetup,
                    context = context,
                    rawShellArgs = ChrootSetup.rootTerminalArgs(context, chroot, "exec /bin/bash -c ${ChrootSetup.quote(bash)}"),
                    showExitNotice = false
                )
            }
        }
        runtime = want
        _session.value = session
        // Typed before the shell reads it, the line would show twice (the tty echoes it, then bash draws it again)
        val until = SystemClock.elapsedRealtime() + 20_000
        while (SystemClock.elapsedRealtime() < until && !session.isExited.value) {
            if (READY.findAll(tail(session)).any { it.groupValues[1] == ready }) break
            delay(150)
        }
        delay(300)
        return session
    }

    /** Types `rea_step` for [step] into [session] and waits for its exit code (at most [timeoutMs]). */
    suspend fun run(session: LocalPtySession, step: String, timeoutMs: Long): End {
        val id = newId()
        withContext(Dispatchers.Main) { session.write("rea_step $id $step\n") }
        val until = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            STEP_END.findAll(tail(session)).lastOrNull { it.groupValues[1] == id }?.let { return End.Exit(it.groupValues[2].toInt()) }
            if (session.isExited.value) return End.Closed
            if (SystemClock.elapsedRealtime() > until) return End.TimedOut
            delay(400)
        }
    }

    /** The last lines on screen (wrapped lines joined), to find the step's error line. */
    suspend fun recentLines(session: LocalPtySession, rows: Int = 200): List<String> =
        tail(session, rows).lines().map { it.trimEnd() }.dropLastWhile { it.isBlank() }

    /** The last [rows] rows of the terminal and its screen. The emulator lives on the main thread. */
    private suspend fun tail(session: LocalPtySession, rows: Int = 400): String = withContext(Dispatchers.Main) {
        runCatching {
            val emulator = session.terminalSession.emulator ?: return@runCatching ""
            val screen = emulator.screen
            screen.getSelectedText(0, -minOf(rows, screen.activeTranscriptRows), emulator.mColumns, emulator.mRows - 1)
        }.getOrDefault("")
    }

    private fun newId() = UUID.randomUUID().toString().replace("-", "").take(12)

    /** Prints the marker [ensure] waits for (invisible on screen: SGR 8). */
    private fun readyLine(id: String) = "printf '\\033[8m[rea-ready %s]\\033[0m\\n' $id"

    private fun quote(value: String) = ChrootSetup.quote(value)

    /**
     * `rea_step <id> <step>` in AntiGem's environment. The bash -c becomes the setup script (exec), so the PID it writes
     * is the script's: [ReaManager.stop] kills that process tree. It runs as its own job, so Ctrl+C stops it too.
     */
    private fun termuxFunctions(share: String): String {
        val dir = quote(share)
        return """
            rea_step() {
                local id="${'$'}1"; shift
                DEBIAN_FRONTEND=noninteractive bash -c 'echo ${'$'}${'$'} > "${'$'}0/.task.pid"; exec bash "${'$'}0/rea-setup.sh" "${'$'}@"' $dir "${'$'}@"
                local rc=${'$'}?
                rm -f $dir/.task.pid
                printf '\033[8m[rea-step %s %d]\033[0m\n' "${'$'}id" "${'$'}rc"
            }
            export -f rea_step
        """.trimIndent()
    }

    /**
     * `rea_step <id> <step>` in the Ubuntu chroot, as root (like [ChrootSetup.runScript]). The subshell becomes the
     * script (exec), so the PID in .task.pid leads the job's process group: [ChrootSetup.stopScript] kills that group.
     */
    private fun chrootFunctions(share: String, user: String): String {
        val dir = quote(share)
        return """
            rea_step() {
                local id="${'$'}1"; shift
                ( cd $dir || exit 1; exec /usr/bin/env ANTIGEM_RUNTIME=chroot ANTIGEM_USER=${quote(user)} DEBIAN_FRONTEND=noninteractive /bin/bash -c 'echo ${'$'}${'$'} > .task.pid; exec /bin/bash ./rea-setup.sh "${'$'}@"' _ "${'$'}@" )
                local rc=${'$'}?
                rm -f $dir/.task.pid
                printf '\033[8m[rea-step %s %d]\033[0m\n' "${'$'}id" "${'$'}rc"
            }
            export -f rea_step
        """.trimIndent()
    }
}
