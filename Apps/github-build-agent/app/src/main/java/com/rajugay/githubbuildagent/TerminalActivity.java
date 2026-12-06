package com.rajugay.githubbuildagent;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * A real shell inside Anti Gem: Android's Linux userland (mksh + toybox) with
 * the bundled OpenCode CLI available as {@code opencode}. File access and the
 * server run in this app's private storage; nothing outside the app is used.
 *
 * The shell is line oriented: it runs commands, keeps cwd/variables between
 * them, but cannot show full-screen curses UIs (there is no PTY). That is
 * stated in the banner instead of pretending otherwise.
 */
public class TerminalActivity extends Activity {

    private static final String READY = "__AG_READY__";
    private static final String DONE = "__AG_DONE__";
    private static final String CLOSED = "__AG_CLOSED__";

    private Ui ui;
    private SharedPreferences prefs;
    private TextView output;
    private TextView status;
    private TextView dot;
    private EditText input;
    private TextView runBtn;
    private ScrollView scroll;

    private Process shell;
    private BufferedWriter shellIn;
    private Thread reader;
    private volatile boolean sessionReady;
    private volatile boolean commandRunning;
    private String pendingCommand;

    private final List<String> history = new ArrayList<>();
    private int historyPos;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("agent", MODE_PRIVATE);
        Ui.theme(this);
        ui = Ui.of(this);
        try {
            setContentView(buildShell());
        } catch (Throwable t) {
            TextView tv = new TextView(this);
            tv.setText("Terminal could not start.\n\n" + t);
            tv.setTextSize(13);
            tv.setPadding(40, 80, 40, 40);
            setContentView(tv);
            return;
        }
        loadHistory();
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        startSession();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (Ui.isDark(this) != ui.dark) {
            recreate();
        }
    }

    @Override
    protected void onDestroy() {
        stopSession();
        super.onDestroy();
    }

    /* ------------------------------------------------------------- layout */

    private View buildShell() {
        Ui.SwipeRoot root = new Ui.SwipeRoot(this, "terminal");
        root.setBackgroundColor(ui.bg);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(ui.dp(18), ui.dp(16), ui.dp(12), ui.dp(6));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView title = ui.text("Terminal", 22, ui.text, true);
        TextView sub = ui.text("Linux shell inside Anti Gem · no root, no external app",
                11, ui.muted, false);
        titles.addView(title);
        titles.addView(sub);
        header.addView(titles, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout state = new LinearLayout(this);
        state.setOrientation(LinearLayout.HORIZONTAL);
        state.setGravity(Gravity.CENTER_VERTICAL);
        dot = new TextView(this);
        dot.setBackground(ui.pill(ui.amber, 10, 0));
        state.addView(dot, new LinearLayout.LayoutParams(ui.dp(8), ui.dp(8)));
        status = ui.text("starting", 10, ui.muted, true);
        status.setPadding(ui.dp(6), 0, 0, 0);
        state.addView(status);
        header.addView(state);
        root.addView(header);

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(ui.dark ? 0xFF0B0F14 : 0xFFF6F8FA);
        output = new TextView(this);
        output.setTextSize(12);
        output.setTypeface(Typeface.MONOSPACE);
        output.setTextColor(ui.text);
        output.setTextIsSelectable(true);
        output.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        output.setLineSpacing(ui.dp(2), 1f);
        scroll.addView(output, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        sp.setMargins(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(4));
        root.addView(scroll, sp);

        root.addView(ui.divider());
        root.addView(inputRow());
        root.addView(actionRow());

        root.addView(ui.divider());
        root.addView(ui.bottomNav(this, "terminal"));
        return root;
    }

    private View inputRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(6));

        TextView prompt = ui.text("$", 14, ui.green, true);
        prompt.setTypeface(Typeface.MONOSPACE);
        prompt.setPadding(0, 0, ui.dp(8), 0);
        row.addView(prompt);

        input = new EditText(this);
        input.setHint("command (try: ls, pwd, opencode --help)");
        input.setSingleLine(true);
        input.setTextSize(13);
        input.setTypeface(Typeface.MONOSPACE);
        input.setBackground(ui.inputBg());
        input.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submit();
                return true;
            }
            return false;
        });
        input.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                recall(-1);
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                recall(1);
                return true;
            }
            return false;
        });
        row.addView(input, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        runBtn = ui.button("Run", true, this::submit);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = ui.dp(8);
        row.addView(runBtn, lp);
        return row;
    }

    private View actionRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.dp(12), 0, ui.dp(12), ui.dp(8));

        row.addView(small("Help", this::showHelp), weight());
        row.addView(small("Clear", () -> {
            output.setText("");
            appendBanner();
        }), weight());
        row.addView(small("Interrupt", () -> {
            appendLine("^C · session restarted");
            startSession();
        }), weight());
        row.addView(small("Copy", this::copyOutput), weight());
        return row;
    }

    private TextView small(String label, Runnable r) {
        TextView t = ui.text(label, 11, ui.accent, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(ui.dp(6), ui.dp(8), ui.dp(6), ui.dp(8));
        t.setOnClickListener(v -> r.run());
        Ui.pressable(t);
        return t;
    }

    private LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    /* ------------------------------------------------------------ session */

    private void startSession() {
        stopSession();
        sessionReady = false;
        commandRunning = false;
        setStatus("starting", ui.amber);
        pendingCommand = null;

        File home = new File(getFilesDir(), "home");
        File tmp = new File(getCacheDir(), "opencode-tmp");
        File etc = new File(home, ".antigem");
        if (!etc.isDirectory()) etc.mkdirs();
        tmp.mkdirs();
        writeTermRc(new File(etc, "termrc"));

        String script = "set +m\n"
                + "PS1=''\n"
                + "export PS1\n"
                + ". \"$HOME/.antigem/termrc\" 2>/dev/null\n"
                + "printf '" + READY + "\\n'\n"
                + "while IFS= read -r __ag_c; do\n"
                + "  if [ \"$__ag_c\" = \"__AG_EXIT__\" ]; then break; fi\n"
                + "  eval \"$__ag_c\" </dev/null\n"
                + "  printf '\\n" + DONE + "%s\\n' \"$?\"\n"
                + "done\n"
                + "printf '" + CLOSED + "\\n'\n";

        ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", script);
        pb.directory(home);
        pb.redirectErrorStream(true);
        java.util.Map<String, String> env = pb.environment();
        env.put("HOME", home.getAbsolutePath());
        env.put("TMPDIR", tmp.getAbsolutePath());
        env.put("TEMP", tmp.getAbsolutePath());
        env.put("TERM", "dumb");
        env.put("ANDROID_ROOT", "/system");
        env.put("PATH", "/system/bin:/system/xbin:/product/bin");
        env.put("AG_NATIVE", LocalRuntime.nativeDir(this).getAbsolutePath());
        if (LocalRuntime.available(this)) {
            // Deliberately no LD_PRELOAD/LD_LIBRARY_PATH for the shell
            // itself: the oc() helper sets them only for proot/OpenCode,
            // so plain shell commands stay untouched.
            env.put("OPENCODE_TMPDIR", tmp.getAbsolutePath());
            env.put("OPENCODE_EXPERIMENTAL_DISABLE_FILEWATCHER", "true");
        }

        try {
            shell = pb.start();
            shellIn = new BufferedWriter(new OutputStreamWriter(
                    shell.getOutputStream(), StandardCharsets.UTF_8));
        } catch (Exception e) {
            appendLine("Could not start the shell: " + e);
            setStatus("error", ui.red);
            return;
        }

        reader = new Thread(this::readLoop, "terminal-reader");
        reader.setDaemon(true);
        reader.start();
    }

    private void stopSession() {
        Process p = shell;
        shell = null;
        sessionReady = false;
        if (p != null) {
            try {
                if (p.isAlive() && shellIn != null) {
                    shellIn.write("__AG_EXIT__\n");
                    shellIn.flush();
                }
            } catch (Exception ignored) {}
            p.destroy();
            if (p.isAlive()) p.destroyForcibly();
        }
        shellIn = null;
    }

    private void writeTermRc(File f) {
        String nativeDir = LocalRuntime.nativeDir(this).getAbsolutePath();
        String rc = "AG_NATIVE='" + nativeDir + "'\n"
                + "oc() { PROOT_LOADER=\"$AG_NATIVE/libproot_loader.so\" "
                + "PROOT_TMP_DIR=\"$TMPDIR\" LD_LIBRARY_PATH=\"$AG_NATIVE\" "
                + "LD_PRELOAD=\"$AG_NATIVE/libtalloc.so:$AG_NATIVE/libtagfix.so\" "
                + "\"$AG_NATIVE/libproot.so\" -b \"$TMPDIR:/tmp\" "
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
                + "  opencode / oc   bundled OpenCode CLI, e.g.\n"
                + "                    opencode --help\n"
                + "                    opencode models\n"
                + "                    opencode serve --port 5000\n"
                + "\n"
                + "  Not available: apt/pkg, root, full-screen TUI apps (no PTY),\n"
                + "  interactive editors. Long output stays in the scrollback.\n"
                + "AGEOF\n"
                + "}\n";
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(rc.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
    }

    private void readLoop() {
        Process p = shell;
        if (p == null) return;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                final String l = stripAnsi(line);
                if (READY.equals(l.trim())) {
                    sessionReady = true;
                    runOnUiThread(() -> {
                        setStatus("ready", ui.green);
                        appendBanner();
                        enableInput(true);
                        if (pendingCommand != null) {
                            String c = pendingCommand;
                            pendingCommand = null;
                            send(c);
                        }
                    });
                } else if (l.startsWith(DONE)) {
                    commandRunning = false;
                    runOnUiThread(() -> {
                        setStatus("ready", ui.green);
                        enableInput(true);
                        String c = pendingCommand;
                        pendingCommand = null;
                        if (c != null) send(c);
                    });
                } else if (CLOSED.equals(l.trim())) {
                    runOnUiThread(() -> {
                        setStatus("session ended", ui.amber);
                        enableInput(true);
                    });
                } else if (!l.trim().isEmpty()) {
                    runOnUiThread(() -> appendLine(l));
                }
            }
        } catch (Exception ignored) {
        }
        runOnUiThread(() -> {
            if (shell != null && !sessionReady) setStatus("error", ui.red);
            else setStatus("session ended", ui.amber);
            enableInput(true);
        });
    }

    private void appendBanner() {
        boolean bundled = LocalRuntime.available(this);
        appendLine("Anti Gem terminal · " + android.os.Build.VERSION.RELEASE
                + " · " + (android.os.Build.SUPPORTED_ABIS.length > 0
                ? android.os.Build.SUPPORTED_ABIS[0] : "?"));
        appendLine("Type `aghelp` for commands" + (bundled
                ? " · `opencode --help` for the bundled CLI" : ""));
        appendLine("");
    }

    /* ------------------------------------------------------------- actions */

    private void submit() {
        if (input == null) return;
        String cmd = input.getText().toString().trim();
        if (cmd.isEmpty()) return;
        input.setText("");
        remember(cmd);
        if (!sessionReady || shell == null || !shell.isAlive()) {
            pendingCommand = cmd;
            startSession();
            return;
        }
        send(cmd);
    }

    private void send(String cmd) {
        appendLine("$ " + cmd);
        commandRunning = true;
        enableInput(false);
        setStatus("running", ui.amber);
        try {
            shellIn.write(cmd + "\n");
            shellIn.flush();
        } catch (Exception e) {
            appendLine("shell write failed: " + e);
            commandRunning = false;
            enableInput(true);
            setStatus("error", ui.red);
        }
    }

    private void showHelp() {
        if (!sessionReady) {
            appendLine("Shell is not ready yet.");
            return;
        }
        send("aghelp");
    }

    private void copyOutput() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Anti Gem terminal",
                    output.getText().toString()));
            android.widget.Toast.makeText(this, "Terminal output copied",
                    android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private void enableInput(boolean on) {
        if (input != null) input.setEnabled(on);
        if (runBtn != null) runBtn.setAlpha(on ? 1f : 0.5f);
    }

    private void setStatus(String text, int color) {
        if (status != null) {
            status.setText(text);
            status.setTextColor(color);
        }
        if (dot != null) dot.setBackground(ui.pill(color, 10, 0));
    }

    private void appendLine(String line) {
        if (output == null) return;
        output.append(line + "\n");
        if (output.length() > 160000) {
            CharSequence all = output.getText();
            output.setText(all.subSequence(all.length() - 100000, all.length()));
        }
        if (scroll != null) scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    private static String stripAnsi(String s) {
        // Also drops carriage returns used by progress bars so lines stay clean.
        return s.replaceAll("\u001B\\[[0-9;?]*[ -/]*[@-~]", "").replace('\r', ' ');
    }

    /* ------------------------------------------------------------- history */

    private void loadHistory() {
        try {
            JSONArray a = new JSONArray(prefs.getString("term_history", "[]"));
            for (int i = 0; i < a.length(); i++) {
                String s = a.optString(i, "");
                if (!s.isEmpty()) history.add(s);
            }
        } catch (Exception ignored) {}
        historyPos = history.size();
    }

    private void remember(String cmd) {
        if (cmd.isEmpty()) return;
        if (!history.isEmpty() && history.get(history.size() - 1).equals(cmd)) {
            historyPos = history.size();
            return;
        }
        history.add(cmd);
        while (history.size() > 80) history.remove(0);
        historyPos = history.size();
        try {
            prefs.edit().putString("term_history", new JSONArray(history).toString()).apply();
        } catch (Exception ignored) {}
    }

    private void recall(int dir) {
        if (history.isEmpty()) return;
        historyPos = Math.max(0, Math.min(history.size(), historyPos + dir));
        if (historyPos >= history.size()) {
            input.setText("");
        } else {
            input.setText(history.get(historyPos));
        }
        input.setSelection(input.getText().length());
    }
}
