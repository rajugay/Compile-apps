package com.rajugay.githubbuildagent;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Real on-device shell (/system/bin/sh) with ANSI colours, command history,
 * working directory and a Termux bridge for the opencode CLI (Node/Linux
 * binaries cannot run inside an APK sandbox — Termux is the supported route).
 */
public class TerminalActivity extends Activity {

    private static final int TERM_BG = 0xFF0D1117;
    private static final int TERM_TEXT = 0xFFE6EDF3;

    private SharedPreferences prefs;
    private Ui ui;
    private String token;
    private final ExecutorService exec = Executors.newSingleThreadExecutor();

    private static final String TERMUX_APK_URL =
            "https://github.com/termux/termux-app/releases/download/v0.118.3/"
                    + "termux-app_v0.118.3+github-debug_arm64-v8a.apk";
    private static final String OPENCODE_SETUP =
            "pkg update -y && pkg install -y nodejs-lts && "
                    + "npm install -g @nemoobc/opencode-termux && opencode --version";

    private TextView output;
    private ScrollView scroll;
    private EditText input;
    private View navBar;
    private File cwd;
    private final List<String> history = new ArrayList<>();
    private int historyPos = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("agent", MODE_PRIVATE);
        token = prefs.getString("token", "");
        Ui.theme(this);
        ui = Ui.of(this);
        cwd = getFilesDir();
        loadHistory();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ui.bg);

        root.addView(topBar());
        root.addView(ui.divider());

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        output = new TextView(this);
        output.setTypeface(Typeface.MONOSPACE);
        output.setTextSize(12);
        output.setTextColor(TERM_TEXT);
        output.setLineSpacing(ui.dp(2), 1f);
        output.setTextIsSelectable(true);
        int p = ui.dp(12);
        output.setPadding(p, p, p, p);
        output.setBackground(ui.pill(TERM_BG, 14, 0));
        scroll.addView(output, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        int m = ui.dp(10);
        slp.setMargins(m, 0, m, 0);
        root.addView(scroll, slp);

        root.addView(ui.divider());
        root.addView(inputRow());
        navBar = ui.bottomNav(this, "terminal");
        root.addView(navBar);

        setContentView(root);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        root.setFocusableInTouchMode(true);
        root.requestFocus();
        input.clearFocus();
        input.setShowSoftInputOnFocus(false);

        print("Android shell — " + cwd.getAbsolutePath());
        print("Type `help` for commands, `termux` for Termux + opencode.");
        print("");

        if (getIntent().getBooleanExtra("termux_menu", false)) {
            output.post(this::termuxMenu);
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        exec.shutdownNow();
    }

    private View topBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(ui.bg);
        bar.setPadding(ui.dp(14), ui.dp(8), ui.dp(8), ui.dp(8));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(ui.text("Terminal", 18, ui.text, true));
        TextView sub = ui.text(cwd.getAbsolutePath(), 10, ui.muted, false);
        sub.setSingleLine(true);
        sub.setEllipsize(android.text.TextUtils.TruncateAt.START);
        titles.addView(sub);
        bar.addView(titles, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView termux = ui.text("Termux", 13, 0xFFFFFFFF, true);
        GradientDrawable tg = new GradientDrawable();
        tg.setColor(0xff1f883d);
        tg.setCornerRadius(ui.dp(10));
        termux.setBackground(tg);
        termux.setPadding(ui.dp(12), ui.dp(7), ui.dp(12), ui.dp(7));
        termux.setOnClickListener(v -> termuxMenu());
        bar.addView(termux);

        TextView clear = ui.text("Clear", 13, ui.accent, true);
        clear.setPadding(ui.dp(12), ui.dp(6), ui.dp(4), ui.dp(6));
        clear.setOnClickListener(v -> output.setText(""));
        bar.addView(clear);
        return bar;
    }

    private View inputRow() {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setBackgroundColor(ui.bg);
        wrap.setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView prompt = ui.text("$", 16, ui.green, true);
        prompt.setPadding(0, 0, ui.dp(8), 0);
        row.addView(prompt);

        input = new EditText(this);
        input.setHint("command…");
        input.setSingleLine(true);
        input.setTextSize(14);
        input.setTextColor(ui.text);
        input.setHintTextColor(ui.muted);
        input.setBackground(ui.inputBg());
        input.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));
        input.setTypeface(Typeface.MONOSPACE);
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEND);
        input.setOnClickListener(v -> {
            input.setShowSoftInputOnFocus(true);
            input.requestFocus();
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager)
                            getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(input, 0);
        });
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
                submit();
                return true;
            }
            return false;
        });
        row.addView(input, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView up = ui.text("↑", 15, ui.muted, true);
        up.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        up.setOnClickListener(v -> recall(-1));
        row.addView(up);

        TextView down = ui.text("↓", 15, ui.muted, true);
        down.setPadding(ui.dp(10), ui.dp(8), ui.dp(4), ui.dp(8));
        down.setOnClickListener(v -> recall(1));
        row.addView(down);

        TextView run = ui.text("Run", 13, ui.onAccent, true);
        GradientDrawable g = new GradientDrawable();
        g.setColor(ui.accent);
        g.setCornerRadius(ui.dp(10));
        run.setBackground(g);
        run.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10));
        run.setOnClickListener(v -> submit());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = ui.dp(8);
        row.addView(run, lp);

        wrap.addView(row);
        return wrap;
    }

    /* -------------------------------------------------------------- history */

    private void loadHistory() {
        try {
            JSONArray arr = new JSONArray(prefs.getString("term_history", "[]"));
            for (int i = 0; i < arr.length(); i++) history.add(arr.optString(i, ""));
        } catch (Exception ignored) {}
        historyPos = history.size();
    }

    private void saveHistory() {
        JSONArray arr = new JSONArray();
        for (int i = 0; i < history.size(); i++) arr.put(history.get(i));
        prefs.edit().putString("term_history", arr.toString()).apply();
    }

    private void remember(String cmd) {
        if (cmd.isEmpty()) return;
        if (history.isEmpty() || !history.get(history.size() - 1).equals(cmd)) {
            history.add(cmd);
            while (history.size() > 100) history.remove(0);
            saveHistory();
        }
        historyPos = history.size();
    }

    private void recall(int dir) {
        if (history.isEmpty()) return;
        historyPos += dir;
        if (historyPos < 0) historyPos = 0;
        if (historyPos > history.size()) historyPos = history.size();
        if (historyPos == history.size()) {
            input.setText("");
            return;
        }
        String cmd = history.get(historyPos);
        input.setText(cmd);
        input.setSelection(cmd.length());
    }

    private void submit() {
        String cmd = input.getText().toString().trim();
        if (cmd.isEmpty()) return;
        input.setText("");
        remember(cmd);
        print("$ " + cmd);
        handle(cmd);
    }

    private void handle(String cmd) {
        String lower = cmd.toLowerCase();
        if (lower.equals("help")) {
            print("Commands:");
            print("  help                      this help");
            print("  clear                     clear screen");
            print("  pwd / ls / cat / echo     normal shell commands");
            print("  cd <dir>                  change directory");
            print("  history                   command history");
            print("  newrepo <name> [--public] create a GitHub repo");
            print("  repos                     list your 10 latest repos");
            print("  whoami                    show GitHub login");
            print("  open <url>                open in browser");
            print("  termux                    Termux + opencode setup menu");
            print("  exit                      close terminal");
            print("Everything else runs via /system/bin/sh.");
            print("");
            return;
        }
        if (lower.equals("clear")) {
            output.setText("");
            return;
        }
        if (lower.equals("exit")) {
            finish();
            return;
        }
        if (lower.equals("history")) {
            for (int i = 0; i < history.size(); i++) {
                print("  " + (i + 1) + "  " + history.get(i));
            }
            print("");
            return;
        }
        if (lower.startsWith("cd ")) {
            File next = new File(cwd, cmd.substring(3).trim());
            if (next.isDirectory()) {
                cwd = next;
                print("now in " + cwd.getAbsolutePath());
            } else {
                print("not a directory: " + next.getAbsolutePath());
            }
            print("");
            return;
        }
        if (lower.equals("termux")) {
            termuxMenu();
            return;
        }
        if (lower.equals("whoami")) {
            String login = prefs.getString("login", "");
            print(login.isEmpty() ? "not logged in" : login);
            print("");
            return;
        }
        if (lower.equals("repos")) {
            listRepos();
            return;
        }
        if (lower.startsWith("newrepo ")) {
            createRepo(cmd.substring(8).trim());
            return;
        }
        if (lower.startsWith("open ")) {
            openUrl(cmd.substring(5).trim());
            return;
        }
        if (lower.equals("opencode") || lower.startsWith("opencode ")) {
            print("opencode CLI needs Node.js on Linux — an APK sandbox cannot run it.");
            print("Use `termux` here to install the native opencode in Termux, or point");
            print("the AI tab at `opencode serve` running on your PC (⚙ → OpenCode server).");
            print("");
            return;
        }
        runShell(cmd);
    }

    private void runShell(final String cmd) {
        exec.execute(() -> {
            String out;
            try {
                ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", cmd);
                pb.directory(cwd);
                pb.redirectErrorStream(true);
                Process p = pb.start();
                p.getOutputStream().close();
                InputStream in = p.getInputStream();
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
                in.close();
                int code = p.waitFor();
                out = new String(bos.toByteArray(), "UTF-8");
                if (out.length() > 100000) out = out.substring(0, 100000) + "\n… truncated";
                if (out.isEmpty()) out = "(no output)";
                if (code != 0) out += "\n[exit " + code + "]";
            } catch (Exception e) {
                out = "error: " + e.getMessage();
            }
            final String o = out;
            runOnUiThread(() -> {
                print(o);
                print("");
            });
        });
    }

    private void createRepo(String args) {
        if (token.isEmpty()) {
            print("Login on the Projects tab first.");
            print("");
            return;
        }
        boolean pub = args.contains("--public");
        String name = args.replace("--public", "").trim();
        if (name.isEmpty()) {
            print("usage: newrepo <name> [--public]");
            print("");
            return;
        }
        print("creating repo " + name + "…");
        final String repoName = name;
        exec.execute(() -> {
            String msg;
            try {
                JSONObject body = new JSONObject();
                body.put("name", repoName);
                body.put("private", !pub);
                body.put("auto_init", true);
                body.put("description", "Created from GitHub + Build app");
                GitHub.Resp r = GitHub.request("POST", "/user/repos", token, body.toString());
                if (r.ok()) {
                    JSONObject repo = new JSONObject(r.body);
                    msg = "created ✅ " + GitHub.str(repo, "html_url");
                } else {
                    msg = "failed: HTTP " + r.code + " " + shortMsg(r.body);
                }
            } catch (Exception e) {
                msg = "error: " + e.getMessage();
            }
            final String m = msg;
            runOnUiThread(() -> {
                print(m);
                print("");
            });
        });
    }

    private void listRepos() {
        if (token.isEmpty()) {
            print("Login on the Projects tab first.");
            print("");
            return;
        }
        exec.execute(() -> {
            StringBuilder sb = new StringBuilder();
            try {
                GitHub.Resp r = GitHub.get("/user/repos?per_page=10&sort=updated", token);
                if (!r.ok()) {
                    sb.append("failed: HTTP ").append(r.code).append(" ")
                            .append(shortMsg(r.body));
                } else {
                    JSONArray arr = new JSONArray(r.body);
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.getJSONObject(i);
                        sb.append(o.optBoolean("private") ? "• " : "○ ")
                                .append(GitHub.str(o, "full_name")).append("\n");
                    }
                }
            } catch (Exception e) {
                sb.append("error: ").append(e.getMessage());
            }
            final String s = sb.toString();
            runOnUiThread(() -> {
                print(s);
                print("");
            });
        });
    }

    private String shortMsg(String body) {
        try {
            String m = GitHub.str(new JSONObject(body), "message");
            if (!m.isEmpty()) return m;
        } catch (Exception ignored) {}
        return body.length() > 120 ? body.substring(0, 120) : body;
    }

    private void openUrl(String url) {
        if (url.isEmpty()) {
            print("usage: open <url>");
            print("");
            return;
        }
        if (!url.startsWith("http")) url = "https://" + url;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            print("opened " + url);
        } catch (Exception e) {
            print("no browser found");
        }
        print("");
    }

    /* -------------------------------------------------------- Termux + opencode */

    private boolean isTermuxInstalled() {
        try {
            getPackageManager().getPackageInfo("com.termux", 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void termuxMenu() {
        final boolean installed = isTermuxInstalled();
        String[] items = installed
                ? new String[]{"Open Termux", "Copy opencode setup command",
                        "Run opencode setup in Termux"}
                : new String[]{"Download & install Termux", "Copy opencode setup command"};
        new AlertDialog.Builder(this)
                .setTitle("Termux + opencode")
                .setItems(items, (d, which) -> {
                    if (installed) {
                        if (which == 0) openTermux();
                        else if (which == 1) copyOpenCode(false);
                        else copyOpenCode(true);
                    } else {
                        if (which == 0) downloadTermux();
                        else copyOpenCode(false);
                    }
                })
                .show();
    }

    private void openTermux() {
        Intent i = getPackageManager().getLaunchIntentForPackage("com.termux");
        if (i == null) {
            i = new Intent();
            i.setClassName("com.termux", "com.termux.app.TermuxActivity");
        }
        try {
            startActivity(i);
        } catch (Exception e) {
            toast("Termux kholo manually");
        }
    }

    private void downloadTermux() {
        try {
            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(TERMUX_APK_URL));
            req.setTitle("Termux installer");
            req.setDescription("Downloading Termux APK…");
            req.setMimeType("application/vnd.android.package-archive");
            req.setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS,
                    "Termux-0.118.3.apk");
            dm.enqueue(req);
            toast("Download shuru — notification se APK install karo");
            print("Termux download shuru. Notification se install karo, phir `termux`.");
            print("");
        } catch (Exception e) {
            toast("Download failed: " + e.getMessage());
        }
    }

    private void copyOpenCode(boolean runNow) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("opencode setup", OPENCODE_SETUP));
        if (runNow) {
            try {
                Intent i = new Intent("com.termux.RUN_COMMAND");
                i.setClassName("com.termux", "com.termux.app.RunCommandService");
                i.putExtra("com.termux.RUN_COMMAND_PATH",
                        "/data/data/com.termux/files/usr/bin/bash");
                i.putExtra("com.termux.RUN_COMMAND_ARGUMENTS",
                        new String[]{"-c", OPENCODE_SETUP});
                i.putExtra("com.termux.RUN_COMMAND_WORKDIR",
                        "/data/data/com.termux/files/home");
                i.putExtra("com.termux.RUN_COMMAND_BACKGROUND", true);
                startService(i);
                toast("Setup Termux me chalu ho gaya");
                return;
            } catch (Exception ignored) {
                // fall through to manual instructions
            }
        }
        showSetupHelp();
    }

    private void showSetupHelp() {
        new AlertDialog.Builder(this)
                .setTitle("opencode setup")
                .setMessage("Command clipboard me copy hai.\n\n"
                        + "1) Termux kholo\n"
                        + "2) Long-press → Paste\n"
                        + "3) Enter\n\n"
                        + "Setup ke baad `opencode` chalao.\n\n"
                        + "Agar Termux settings me external apps allowed hain to app khud bhi "
                        + "setup chala sakta hai (Run opencode setup in Termux).")
                .setPositiveButton("Open Termux", (d, w) -> {
                    if (isTermuxInstalled()) openTermux();
                    else downloadTermux();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    /* ------------------------------------------------------------- ANSI text */

    private void print(String s) {
        appendAnsi(s);
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    /** Minimal SGR parser: colours, bold and reset. Unknown escapes are dropped. */
    private void appendAnsi(String text) {
        if (text == null) return;
        text = text.replace("\r\n", "\n").replace("\r", "\n");
        SpannableStringBuilder sb = new SpannableStringBuilder();
        int fg = TERM_TEXT;
        int bg = 0;
        boolean bold = false;
        int i = 0;

        while (i < text.length()) {
            int esc = text.indexOf("\u001B[", i);
            if (esc < 0) {
                appendRun(sb, text.substring(i), fg, bg, bold);
                break;
            }
            if (esc > i) appendRun(sb, text.substring(i, esc), fg, bg, bold);
            int m = text.indexOf('m', esc);
            if (m < 0) {
                appendRun(sb, text.substring(esc), fg, bg, bold);
                break;
            }
            String codes = text.substring(esc + 2, m);
            if (codes.isEmpty()) codes = "0";
            for (String part : codes.split(";")) {
                int c;
                try {
                    c = part.isEmpty() ? 0 : Integer.parseInt(part);
                } catch (Exception e) {
                    c = 0;
                }
                if (c == 0) {
                    fg = TERM_TEXT;
                    bg = 0;
                    bold = false;
                } else if (c == 1) {
                    bold = true;
                } else if (c == 22) {
                    bold = false;
                } else if (c == 39) {
                    fg = TERM_TEXT;
                } else if (c == 49) {
                    bg = 0;
                } else if (c >= 30 && c <= 37) {
                    fg = ansiColor(c - 30, false);
                } else if (c >= 90 && c <= 97) {
                    fg = ansiColor(c - 90, true);
                } else if (c >= 40 && c <= 47) {
                    bg = ansiColor(c - 40, false);
                } else if (c >= 100 && c <= 107) {
                    bg = ansiColor(c - 100, true);
                }
            }
            i = m + 1;
        }
        output.append(sb);
    }

    private int ansiColor(int index, boolean bright) {
        int[] normal = {0xFF484F58, 0xFFFF7B72, 0xFF3FB950, 0xFFD29922,
                0xFF58A6FF, 0xFFD2A8FF, 0xFF56D4DD, 0xFFB1BAC4};
        int[] light = {0xFF6E7681, 0xFFFFA198, 0xFF56D364, 0xFFE3B341,
                0xFF79C0FF, 0xFFE2C5FF, 0xFF76E3EA, 0xFFF0F6FC};
        int[] table = bright ? light : normal;
        return table[Math.max(0, Math.min(index, table.length - 1))];
    }

    private void appendRun(SpannableStringBuilder sb, String t, int fg, int bg, boolean bold) {
        if (t.isEmpty()) return;
        int start = sb.length();
        sb.append(t);
        int end = sb.length();
        sb.setSpan(new ForegroundColorSpan(fg), start, end,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (bg != 0) {
            sb.setSpan(new BackgroundColorSpan(bg), start, end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (bold) {
            sb.setSpan(new StyleSpan(Typeface.BOLD), start, end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
