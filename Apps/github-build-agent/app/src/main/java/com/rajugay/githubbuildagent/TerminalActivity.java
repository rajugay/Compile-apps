package com.rajugay.githubbuildagent;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Small on-device shell plus GitHub shortcuts (newrepo / repos / open).
 * NOTE: opencode itself needs Node.js + Linux and cannot run inside this app;
 * the help text says so honestly.
 */
public class TerminalActivity extends Activity {

    private static final int BG = 0xFFFFFFFF, TEXT = 0xFF1F2328, MUTED = 0xFF656D76,
            BORDER = 0xFFD0D7DE, ACCENT = 0xFF0969DA, SOFT = 0xFFF6F8FA, RED = 0xFFCF222E,
            GREEN = 0xFF1A7F37;

    private SharedPreferences prefs;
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
    private File cwd;
    private String lastCmd = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("agent", MODE_PRIVATE);
        token = prefs.getString("token", "");
        cwd = getFilesDir();

        Window w = getWindow();
        w.setStatusBarColor(BG);
        w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        root.addView(topBar());
        root.addView(divider());

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        output = new TextView(this);
        output.setTypeface(Typeface.MONOSPACE);
        output.setTextSize(12);
        output.setTextColor(TEXT);
        output.setTextIsSelectable(true);
        int p = dp(12);
        output.setPadding(p, p, p, p);
        output.setBackgroundColor(SOFT);
        scroll.addView(output, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(divider());
        root.addView(inputRow());

        setContentView(root);

        print("Android shell — " + cwd.getAbsolutePath());
        print("Type `help` for commands, `termux` for Termux + opencode.");
        print("");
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
        bar.setPadding(dp(8), dp(8), dp(8), dp(8));

        TextView back = text("‹", 30, ACCENT, false);
        back.setPadding(dp(10), 0, dp(12), dp(2));
        back.setOnClickListener(v -> finish());
        bar.addView(back);

        TextView title = text("Terminal", 18, TEXT, true);
        bar.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView termux = text("Termux", 13, 0xFFFFFFFF, true);
        GradientDrawable tg = new GradientDrawable();
        tg.setColor(0xff1f883d);
        tg.setCornerRadius(dp(8));
        termux.setBackground(tg);
        termux.setPadding(dp(12), dp(7), dp(12), dp(7));
        termux.setOnClickListener(v -> termuxMenu());
        bar.addView(termux);

        TextView clear = text("Clear", 13, ACCENT, true);
        clear.setPadding(dp(12), dp(6), dp(8), dp(6));
        clear.setOnClickListener(v -> output.setText(""));
        bar.addView(clear);
        return bar;
    }

    private View inputRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8), dp(8), dp(8), dp(8));

        TextView prompt = text("$", 16, GREEN, true);
        prompt.setPadding(0, 0, dp(8), 0);
        row.addView(prompt);

        input = new EditText(this);
        input.setHint("command…");
        input.setSingleLine(true);
        input.setTextSize(14);
        input.setTextColor(TEXT);
        input.setHintTextColor(MUTED);
        input.setBackground(inputBg());
        input.setPadding(dp(12), dp(8), dp(12), dp(8));
        input.setTypeface(Typeface.MONOSPACE);
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEND);
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
                submit();
                return true;
            }
            return false;
        });
        row.addView(input, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView run = text("Run", 13, 0xFFFFFFFF, true);
        GradientDrawable g = new GradientDrawable();
        g.setColor(ACCENT);
        g.setCornerRadius(dp(8));
        run.setBackground(g);
        run.setPadding(dp(14), dp(10), dp(14), dp(10));
        run.setOnClickListener(v -> submit());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(8);
        row.addView(run, lp);
        return row;
    }

    private void submit() {
        String cmd = input.getText().toString().trim();
        if (cmd.isEmpty()) return;
        input.setText("");
        lastCmd = cmd;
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
            print("opencode is a Linux/Node CLI — it cannot run inside an APK sandbox.");
            print("Chat tab uses GitHub Models instead. For full opencode, use Termux/PC.");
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
            print("Login on the Builder tab first.");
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
            print("Login on the Builder tab first.");
            print("");
            return;
        }
        exec.execute(() -> {
            StringBuilder sb = new StringBuilder();
            try {
                GitHub.Resp r = GitHub.get("/user/repos?per_page=10&sort=updated", token);
                if (!r.ok()) {
                    sb.append("failed: HTTP ").append(r.code).append(" ").append(shortMsg(r.body));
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

    private void print(String s) {
        output.append(s + "\n");
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(BORDER);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        return v;
    }

    private GradientDrawable inputBg() {
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xFFFFFFFF);
        g.setCornerRadius(dp(8));
        g.setStroke(dp(1), BORDER);
        return g;
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s == null ? "" : s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
