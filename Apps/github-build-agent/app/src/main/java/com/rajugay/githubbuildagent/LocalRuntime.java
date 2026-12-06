package com.rajugay.githubbuildagent;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * The OpenCode runtime that ships inside the APK. There is no Termux and no
 * external app: {@code proot} + the aarch64 OpenCode binary are native
 * libraries of this app, started as a child process of the foreground
 * {@link RuntimeService} and reached over 127.0.0.1.
 */
public final class LocalRuntime {

    public static final String ACTION_START = "com.rajugay.githubbuildagent.runtime.START";
    public static final String ACTION_STOP = "com.rajugay.githubbuildagent.runtime.STOP";
    public static final String EXTRA_PORT = "port";

    public static final String STATE_KEY = "local_state";
    public static final String DETAIL_KEY = "local_detail";
    public static final String PID_KEY = "local_pid";
    public static final String DEFAULT_PORT = "4096";
    /** Bump when the launcher/termrc contents change; setup rewrites on mismatch. */
    public static final int SETUP_VERSION = 3;
    public static final String SETUP_VERSION_KEY = "local_setup_version";
    public static final String SETUP_AT_KEY = "local_setup_at";
    private static final String LAUNCHER_MARKER =
            "# OpenCode launcher written by AntiGem (edits are overwritten)";

    public interface Listener {
        void onRuntimeChanged(String state, String detail);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static Listener listener;

    private LocalRuntime() {}

    public static void setListener(Listener l) {
        listener = l;
    }

    public static void clearListener(Listener l) {
        if (listener == l) listener = null;
    }

    public static File nativeDir(Context c) {
        return new File(c.getApplicationInfo().nativeLibraryDir);
    }

    public static boolean available(Context c) {
        return new File(nativeDir(c), "libopencode_bin.so").isFile()
                && new File(nativeDir(c), "libproot.so").isFile()
                && new File(nativeDir(c), "libproot_loader.so").isFile()
                && new File(nativeDir(c), "libtagfix.so").isFile();
    }

    public static int port(Context c) {
        String p = prefs(c).getString("oc_port", DEFAULT_PORT).trim();
        try {
            int n = Integer.parseInt(p);
            return n > 0 && n < 65536 ? n : Integer.parseInt(DEFAULT_PORT);
        } catch (Exception e) {
            return Integer.parseInt(DEFAULT_PORT);
        }
    }

    public static String base(Context c) {
        return "http://127.0.0.1:" + port(c);
    }

    public static String state(Context c) {
        return prefs(c).getString(STATE_KEY, "stopped");
    }

    public static String detail(Context c) {
        return prefs(c).getString(DETAIL_KEY, "");
    }

    public static void start(Context c, int port) {
        Intent i = new Intent(c, RuntimeService.class);
        i.setAction(ACTION_START);
        i.putExtra(EXTRA_PORT, port);
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            c.startForegroundService(i);
        } else {
            c.startService(i);
        }
    }

    public static void stop(Context c) {
        Intent i = new Intent(c, RuntimeService.class);
        i.setAction(ACTION_STOP);
        c.startService(i);
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("agent", Context.MODE_PRIVATE);
    }

    static void setState(Context c, String state, String detail) {
        prefs(c).edit()
                .putString(STATE_KEY, state)
                .putString(DETAIL_KEY, detail == null ? "" : detail)
                .putLong("local_state_at", System.currentTimeMillis())
                .apply();
        notifyListener(state, detail == null ? "" : detail);
    }

    static void notifyListener(final String state, final String detail) {
        MAIN.post(() -> {
            Listener l = listener;
            if (l != null) l.onRuntimeChanged(state, detail);
        });
    }

    /* ------------------------------------------------- terminal auto-setup */

    public static File homeDir(Context c) {
        return new File(c.getFilesDir(), "home");
    }

    public static File terminalLauncher(Context c) {
        return new File(new File(homeDir(c), "bin"), "opencode");
    }

    /** True once the terminal `opencode` launcher script exists on disk. */
    public static boolean terminalReady(Context c) {
        return terminalLauncher(c).isFile()
                && prefs(c).getInt(SETUP_VERSION_KEY, 0) >= SETUP_VERSION;
    }

    /**
     * Sets up the terminal OpenCode at app start — the same pattern as
     * antigem/antigem's {@code ensureOpenCodeWrapper} (there
     * {@code $PREFIX/bin/opencode}, here {@code ~/bin/opencode}): writes the
     * launcher script and the shell rc, idempotently. Called on app launch,
     * on every server start and on every new terminal session, so
     * {@code opencode} works in the terminal with zero manual setup.
     *
     * One platform difference: antigem targets SDK 28 and execs from its
     * files prefix; this app targets 34, where Android blocks exec from
     * app-private storage, so the binaries stay in nativeLibraryDir and the
     * terminal also defines {@code opencode()}/{@code oc()} shell functions
     * (in the rc below) which call the same proot line. Both point at the
     * identical bundled binary.
     */
    public static synchronized boolean ensureTerminalSetup(Context c) {
        if (!available(c)) return false;
        try {
            File home = homeDir(c);
            File bin = new File(home, "bin");
            File etc = new File(home, ".antigem");
            if (!bin.isDirectory()) bin.mkdirs();
            if (!etc.isDirectory()) etc.mkdirs();

            String nd = nativeDir(c).getAbsolutePath();
            writeIfChanged(terminalLauncher(c), launcherScript(nd));
            terminalLauncher(c).setExecutable(true, false);
            terminalLauncher(c).setReadable(true, false);
            writeIfChanged(new File(etc, "termrc"), termRc(nd));

            prefs(c).edit()
                    .putInt(SETUP_VERSION_KEY, SETUP_VERSION)
                    .putLong(SETUP_AT_KEY, System.currentTimeMillis())
                    .apply();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean writeIfChanged(File f, String content) {
        try {
            if (f.isFile() && f.length() == content.length()) {
                byte[] existing = new byte[content.length()];
                try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                    int off = 0;
                    while (off < existing.length) {
                        int n = in.read(existing, off, existing.length - off);
                        if (n <= 0) break;
                        off += n;
                    }
                    if (off == existing.length
                            && content.equals(new String(existing, StandardCharsets.UTF_8))) {
                        return false;
                    }
                }
            }
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(content.getBytes(StandardCharsets.UTF_8));
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String launcherScript(String nd) {
        return "#!/system/bin/sh\n"
                + LAUNCHER_MARKER + " (removed when the runtime is uninstalled).\n"
                + "# Starts the bundled OpenCode binary through proot (binds a real\n"
                + "# /tmp, supplies proot's loader/tmp and the talloc/tagfix preloads).\n"
                + "AG_NATIVE='" + nd + "'\n"
                + "TARGET=\"$AG_NATIVE/libopencode_bin.so\"\n"
                + "if [ ! -f \"$TARGET\" ]; then\n"
                + "  echo \"OpenCode is not installed. Reinstall Anti Gem.\" >&2\n"
                + "  exit 127\n"
                + "fi\n"
                + "[ -n \"$TMPDIR\" ] || TMPDIR=\"$HOME/tmp\"\n"
                + "mkdir -p \"$TMPDIR\"\n"
                + "export PROOT_LOADER=\"$AG_NATIVE/libproot_loader.so\"\n"
                + "export PROOT_TMP_DIR=\"$TMPDIR\"\n"
                + "export LD_LIBRARY_PATH=\"$AG_NATIVE\"\n"
                + "export LD_PRELOAD=\"$AG_NATIVE/libtalloc.so:$AG_NATIVE/libtagfix.so\"\n"
                + "export OPENTUI_LIB_PATH=\"$AG_NATIVE/libopentui.so\"\n"
                + "export OPENCODE_DISABLE_TUI_AUDIO=\"${OPENCODE_DISABLE_TUI_AUDIO:-1}\"\n"
                + "# Bare `opencode` opens the full-screen TUI, which needs a PTY\n"
                + "# this line terminal does not have — explain instead of a cryptic error.\n"
                + "if [ \"$#\" -eq 0 ]; then\n"
                + "  echo \"OpenCode TUI (bare opencode) needs a full-screen terminal.\"\n"
                + "  echo \"In this terminal use one of:\"\n"
                + "  echo \"  opencode run \\\"your prompt\\\"   one-shot question\"\n"
                + "  echo \"  opencode models            providers/models\"\n"
                + "  echo \"  opencode serve --port 4096  headless server\"\n"
                + "  echo \"Or chat in the AI tab (the bundled server auto-starts).\"\n"
                + "  exit 0\n"
                + "fi\n"
                // The binary falls back to a hard-coded Termux path for
                // libopentui.so and throws "opentui is not supported..." when
                // it is missing; the bind makes that path exist under proot.
                + "exec \"$AG_NATIVE/libproot.so\" -b \"$TMPDIR:/tmp\" "
                + "-b \"$AG_NATIVE/libopentui.so:/data/data/com.termux/files/usr/lib/libopentui.so\" "
                + "\"$TARGET\" \"$@\"\n";
    }

    private static String termRc(String nd) {
        return "AG_NATIVE='" + nd + "'\n"
                + "export PATH=\"$HOME/bin:$PATH\"\n"
                + "oc() { if [ \"$#\" -eq 0 ]; then "
                + "echo \"OpenCode TUI (bare opencode) needs a full-screen terminal.\"; "
                + "echo \"Use: opencode run \\\"prompt\\\" | opencode models | opencode serve --port 4096\"; "
                + "echo \"Or chat in the AI tab (bundled server auto-starts).\"; "
                + "return 0; fi; "
                + "PROOT_LOADER=\"$AG_NATIVE/libproot_loader.so\" "
                + "PROOT_TMP_DIR=\"$TMPDIR\" LD_LIBRARY_PATH=\"$AG_NATIVE\" "
                + "OPENTUI_LIB_PATH=\"$AG_NATIVE/libopentui.so\" "
                + "OPENCODE_DISABLE_TUI_AUDIO=1 "
                + "LD_PRELOAD=\"$AG_NATIVE/libtalloc.so:$AG_NATIVE/libtagfix.so\" "
                + "\"$AG_NATIVE/libproot.so\" -b \"$TMPDIR:/tmp\" "
                + "-b \"$AG_NATIVE/libopentui.so:/data/data/com.termux/files/usr/lib/libopentui.so\" "
                + "\"$AG_NATIVE/libopencode_bin.so\" \"$@\"; }\n"
                + "opencode() { oc \"$@\"; }\n"
                + "alias ll='ls -la'\n"
                + "alias la='ls -a'\n"
                + "aghelp() {\n"
                + "  cat <<'AGEOF'\n"
                + "Anti Gem terminal\n"
                + "  Real Android Linux shell: mksh + toybox (ls, cat, cp, mv, rm,\n"
                + "  mkdir, grep, sed, awk, find, sort, tar, gzip, wget, ...).\n"
                + "  Files: $HOME (private to Anti Gem). Temp: $TMPDIR.\n"
                + "\n"
                + "  opencode / oc   bundled OpenCode CLI (auto-set-up at app\n"
                + "                    start, launcher at ~/bin/opencode), e.g.\n"
                + "                    opencode --help\n"
                + "                    opencode models\n"
                + "                    opencode run \"your prompt\"\n"
                + "                    opencode serve --port 5000\n"
                + "                    (bare opencode = full-screen TUI, which\n"
                + "                     needs a PTY — use the AI tab instead)\n"
                + "\n"
                + "  Not available: apt/pkg, root, full-screen TUI apps (no PTY),\n"
                + "  interactive editors. Long output stays in the scrollback.\n"
                + "AGEOF\n"
                + "}\n";
    }

    /** Adds the provider API key using the environment name OpenCode expects. */
    public static void providerEnv(Map<String, String> env, String provider, String key) {
        if (key == null || key.trim().isEmpty()) return;
        switch (provider == null ? "" : provider) {
            case "openai":
                env.put("OPENAI_API_KEY", key);
                break;
            case "anthropic":
                env.put("ANTHROPIC_API_KEY", key);
                break;
            case "google":
                env.put("GOOGLE_GENERATIVE_AI_API_KEY", key);
                env.put("GEMINI_API_KEY", key);
                break;
            case "groq":
                env.put("GROQ_API_KEY", key);
                break;
            case "openrouter":
                env.put("OPENROUTER_API_KEY", key);
                break;
            default:
                break;
        }
    }
}
