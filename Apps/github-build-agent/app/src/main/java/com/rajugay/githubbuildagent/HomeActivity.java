package com.rajugay.githubbuildagent;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.StatFs;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.Locale;

/**
 * Landing screen: project dashboard, setup health, recent APK builds and the
 * shared bottom navigation. All data comes from the app's own prefs and the
 * APKs the builder saved — nothing is faked.
 */
public class HomeActivity extends Activity {

    private Ui ui;
    private SharedPreferences prefs;
    private LinearLayout content;
    private ScrollView scroll;
    private String lastSignature = "";
    private boolean probingRuntime;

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
            tv.setText("Anti Gem could not start its UI.\n\n" + t);
            tv.setTextSize(13);
            tv.setPadding(40, 80, 40, 40);
            setContentView(tv);
            return;
        }
        renderIfChanged();
        autoSetupAndStart();
        // Zero-setup onboarding: once logged in, the whole project (this
        // app + IDE + compiler, one repo) appears in the user's account.
        AccountSetup.ensureAsync(this);
    }

    private String pipelineDetail() {
        if (prefs.getString("token", "").isEmpty()) {
            return "GitHub Actions · login first";
        }
        if (AccountSetup.isDone(this)) {
            return AccountSetup.project(this) + " · your account project";
        }
        return "Tap to create your project in your GitHub account";
    }

    private void openBuildPipeline() {
        if (!prefs.getString("token", "").isEmpty() && !AccountSetup.isDone(this)) {
            Toast.makeText(this, "Creating your project in your GitHub account…",
                    Toast.LENGTH_LONG).show();
            AccountSetup.ensureAsync(this);
            return;
        }
        Intent i = new Intent(this, MainActivity.class);
        i.putExtra("no_auto_github", true);
        startActivity(i);
    }

    /**
     * Start-of-app auto-setup, like antigem/antigem's terminal: ensure the
     * terminal OpenCode launcher exists and start the bundled server right
     * away (unless the user explicitly stopped it). Background thread so
     * first launch never blocks on file writes or service start.
     */
    private void autoSetupAndStart() {
        if (!localMode()) return;
        final int port = LocalRuntime.port(this);
        new Thread(() -> {
            LocalRuntime.ensureTerminalSetup(HomeActivity.this);
            runOnUiThread(() -> lastSignature = "");
            if (!prefs.getBoolean("oc_enabled", true)) return;
            if (!LocalRuntime.available(HomeActivity.this)) return;
            String st = LocalRuntime.state(HomeActivity.this);
            if ("running".equals(st) || "starting".equals(st)) return;
            try {
                LocalRuntime.start(HomeActivity.this, port);
            } catch (Exception ignored) {}
        }, "antigem-auto-setup").start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Only recreate when the saved theme really differs from this instance.
        if (Ui.isDark(this) != ui.dark) {
            recreate();
            return;
        }
        renderIfChanged();
        probeRuntime();
    }

    /**
     * Home must not claim the managed server is running based on a stored
     * flag. This is a real loopback health probe; failures are reported.
     */
    private void probeRuntime() {
        if (probingRuntime) return;
        if (!prefs.getBoolean("oc_termux", false)) return;
        if (!prefs.getBoolean("termux_ready", false)) return;
        if (!prefs.getBoolean("oc_enabled", true)) return;
        if ("starting".equals(prefs.getString("termux_server_state", ""))) return;
        final String port = prefs.getString("oc_port", "4096");
        probingRuntime = true;
        new Thread(() -> {
            final int code = GitHub.codeBasic("http://127.0.0.1:" + port + "/config",
                    prefs.getString("oc_user", "opencode"),
                    Secret.get(this, prefs, "oc_pass"));
            runOnUiThread(() -> {
                probingRuntime = false;
                if (code > 0) {
                    if (!"running".equals(prefs.getString("termux_server_state", ""))) {
                        prefs.edit()
                                .putString("termux_server_state", "running")
                                .putString("termux_server_detail",
                                        "127.0.0.1:" + port + " \u00b7 HTTP " + code)
                                .apply();
                        lastSignature = "";
                        renderIfChanged();
                    }
                } else if (!"error".equals(prefs.getString("termux_server_state", ""))) {
                    prefs.edit()
                            .putString("termux_server_state", "error")
                            .putString("termux_server_detail",
                                    "not responding on 127.0.0.1:" + port)
                            .apply();
                    lastSignature = "";
                    renderIfChanged();
                }
            });
        }).start();
    }

    private void renderIfChanged() {
        String sig = prefs.getString("token", "") + "|" + prefs.getString("login", "")
                + "|" + prefs.getString("builds", "") + "|" + prefs.getString("oc_url", "")
                + "|" + prefs.getString("oc_state", "") + "|" + prefs.getString("ai_model", "")
                + "|" + prefs.getString("oc_model", "") + "|" + prefs.getBoolean("oc_termux", false)
                + "|" + prefs.getString("oc_port", "") + "|" + prefs.getBoolean("termux_ready", false)
                + "|" + prefs.getString("termux_server_state", "")
                + "|" + prefs.getBoolean("termux_ext_ok", false)
                + "|" + prefs.getString("oc_mode", "") + "|" + LocalRuntime.state(this)
                + "|" + prefs.getString(AccountSetup.PREF_KEY, "")
                + "|" + prefs.getLong(LocalRuntime.SETUP_AT_KEY, 0);
        if (sig.equals(lastSignature)) return;
        try {
            render();
            lastSignature = sig;
        } catch (Throwable t) {
            showError(t);
        }
    }

    /** Never leave an empty screen: show what failed instead of a black window. */
    private void showError(Throwable t) {
        try {
            content.removeAllViews();
            LinearLayout card = ui.card();
            card.addView(ui.text("Dashboard failed to load", 15, ui.red, true));
            TextView msg = ui.text(String.valueOf(t), 11, ui.muted, false);
            msg.setTextIsSelectable(true);
            msg.setPadding(0, ui.dp(6), 0, 0);
            card.addView(msg);
            card.addView(ui.button("Retry", true, this::renderIfChanged));
            content.addView(card, blockLp());
        } catch (Throwable ignored) {
            Toast.makeText(this, "UI error: " + t, Toast.LENGTH_LONG).show();
        }
    }

    private View buildShell() {
        LinearLayout root = new Ui.SwipeRoot(this, "home");
        root.setBackgroundColor(ui.bg);

        root.addView(header());

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(ui.bg);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int p = ui.dp(16);
        content.setPadding(p, ui.dp(4), p, ui.dp(24));
        scroll.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(ui.divider());
        root.addView(ui.bottomNav(this, "home"));
        return root;
    }

    private View header() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(ui.bg);
        bar.setPadding(ui.dp(16), ui.dp(12), ui.dp(10), ui.dp(10));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(ui.text("Anti Gem", 22, ui.text, true));

        String login = prefs.getString("login", "");
        String sub = login.isEmpty()
                ? "All-in-one Android dev platform"
                : "@" + login + " · all-in-one Android dev platform";
        TextView s = ui.text(sub, 11, ui.muted, false);
        s.setPadding(0, ui.dp(2), 0, 0);
        titles.addView(s);
        bar.addView(titles, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView gear = ui.text("⚙", 20, ui.muted, false);
        gear.setPadding(ui.dp(10), ui.dp(4), ui.dp(8), ui.dp(4));
        gear.setOnClickListener(v -> settingsDialog());
        bar.addView(gear);
        return bar;
    }

    /* --------------------------------------------------------------- render */

    private void render() {
        content.removeAllViews();
        View[] cards = {aiCard(), setupCard(), quickCard(), buildsCard()};
        for (int i = 0; i < cards.length; i++) {
            content.addView(cards[i], blockLp());
            ui.animateIn(cards[i], i);
        }
    }

    private LinearLayout.LayoutParams blockLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(12);
        return lp;
    }

    /** Mirrors ChatActivity: "local" (bundled, default), "termux" or "remote". */
    private boolean localMode() {
        String m = prefs.getString("oc_mode", "");
        if ("local".equals(m) || "termux".equals(m) || "remote".equals(m)) {
            return "local".equals(m);
        }
        if (prefs.getBoolean("oc_termux", false)) return false;
        String u = prefs.getString("oc_url", "").trim();
        return u.isEmpty() || u.contains("127.0.0.1") || u.contains("localhost");
    }

    private View aiCard() {
        LinearLayout card = ui.card();
        card.setBackground(ui.pill(ui.accentSoft, 18, 0));

        String ocUrl = prefs.getString("oc_url", "").trim();
        String token = prefs.getString("token", "");
        String ocState = prefs.getString("oc_state", "unconfigured");
        String status;
        int dot;
        if (localMode() && !LocalRuntime.available(this)) {
            status = "Built-in runtime missing from this APK";
            dot = ui.red;
        } else if (localMode()) {
            String local = LocalRuntime.state(this);
            if ("online".equals(ocState) || "running".equals(local)) {
                status = "Built-in OpenCode · ONLINE";
                dot = ui.green;
            } else if ("error".equals(local) || "offline".equals(ocState)) {
                status = "Built-in OpenCode · OFFLINE";
                dot = ui.red;
            } else if ("starting".equals(local) || "checking".equals(ocState)) {
                status = "Built-in OpenCode · starting…";
                dot = ui.amber;
            } else {
                status = "Built-in OpenCode · tap START in the AI tab";
                dot = ui.amber;
            }
        } else if (!ocUrl.isEmpty()) {
            if ("online".equals(ocState)) {
                status = "OpenCode server · ONLINE";
                dot = ui.green;
            } else if ("offline".equals(ocState)) {
                status = "OpenCode server · OFFLINE";
                dot = ui.red;
            } else if ("checking".equals(ocState)) {
                status = "OpenCode server · checking…";
                dot = ui.amber;
            } else {
                status = "OpenCode server · stopped";
                dot = ui.amber;
            }
        } else if (!token.isEmpty()) {
            status = "GitHub Models (API mode) — server not configured";
            dot = ui.amber;
        } else {
            status = "Not configured";
            dot = ui.red;
        }

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView icon = ui.text("✦", 22, ui.accent, true);
        icon.setGravity(Gravity.CENTER);
        icon.setBackground(ui.pill(ui.dark ? 0xFF0D2A48 : 0xFFB6E3FF, 12, 0));
        row.addView(icon, new LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView t = ui.text(ocUrl.isEmpty() ? "AI assistant" : "OpenCode AI", 17, ui.text, true);
        titles.addView(t);
        TextView sub = ui.text(status, 11, ui.muted, false);
        sub.setPadding(0, ui.dp(2), 0, 0);
        titles.addView(sub);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = ui.dp(12);
        row.addView(titles, tlp);

        View dotView = new View(this);
        dotView.setBackground(ui.pill(dot, 10, 0));
        row.addView(dotView, new LinearLayout.LayoutParams(ui.dp(10), ui.dp(10)));
        card.addView(row);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = ui.dp(14);

        TextView open = ui.button("Open AI chat", true,
                () -> startActivity(new Intent(this, ChatActivity.class)));
        buttons.addView(open, weight(1f, 0));

        TextView conf = ui.button("Server", false,
                () -> startActivity(providerIntent()));
        buttons.addView(conf, weight(1f, ui.dp(8)));
        card.addView(buttons, blp);
        return card;
    }

    private Intent providerIntent() {
        Intent i = new Intent(this, ChatActivity.class);
        i.putExtra("open_provider", true);
        return i;
    }

    private View setupCard() {
        LinearLayout card = ui.card();
        card.addView(ui.section("Environment", 0));

        String login = prefs.getString("login", "");
        String token = prefs.getString("token", "");
        String arch = Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "unknown";
        long freeGb = 0;
        try {
            StatFs st = new StatFs(Environment.getDataDirectory().getAbsolutePath());
            freeGb = st.getAvailableBytes() / (1024L * 1024L * 1024L);
        } catch (Exception ignored) {}

        card.addView(infoRow("Device", Build.MANUFACTURER + " " + Build.MODEL));
        card.addView(infoRow("Android", Build.VERSION.RELEASE + " · API " + Build.VERSION.SDK_INT));
        card.addView(infoRow("Architecture", arch));
        card.addView(infoRow("Free storage", freeGb + " GB"));

        card.addView(ui.divider());
        TextView s2 = ui.section("Setup", 12);
        card.addView(s2);

        card.addView(checkRow("GitHub login", !token.isEmpty(),
                login.isEmpty() ? "Sign in" : login,
                () -> startActivity(new Intent(this, MainActivity.class))));

        String ocUrl = prefs.getString("oc_url", "").trim();
        String ocState = prefs.getString("oc_state", "unconfigured");
        boolean termuxMode = prefs.getBoolean("oc_termux", false);
        boolean termuxReady = prefs.getBoolean("termux_ready", false);
        boolean aiReady = !token.isEmpty() || "online".equals(ocState);
        String aiDetail;
        if (localMode()) {
            if (!LocalRuntime.available(this)) aiDetail = "Bundled runtime missing · reinstall";
            else if ("online".equals(ocState) || "running".equals(LocalRuntime.state(this))) {
                aiDetail = "Built-in runtime · ONLINE";
            } else if ("error".equals(LocalRuntime.state(this)) || "offline".equals(ocState)) {
                aiDetail = "Built-in runtime · OFFLINE";
            } else aiDetail = "Built-in runtime · ready to start";
        } else if (termuxMode) {
            if ("online".equals(ocState)) aiDetail = "Termux runtime · ONLINE";
            else if (!TermuxManager.installed(this)) aiDetail = "Termux not installed";
            else if (!TermuxManager.permissionGranted(this)) aiDetail = "Termux permission needed";
            else if (!termuxReady) aiDetail = "Termux · setup incomplete";
            else if ("offline".equals(ocState)) aiDetail = "Termux · server OFFLINE";
            else if ("stopped".equals(ocState)) aiDetail = "Termux · stopped";
            else aiDetail = "Termux · ready";
        } else if (!ocUrl.isEmpty()) {
            if ("online".equals(ocState)) aiDetail = "OpenCode server · ONLINE";
            else if ("offline".equals(ocState)) aiDetail = "OpenCode server · OFFLINE";
            else if ("stopped".equals(ocState)) aiDetail = "OpenCode server · stopped";
            else aiDetail = "OpenCode server · " + ocState;
        } else if (!token.isEmpty()) {
            aiDetail = "GitHub Models · API mode";
        } else {
            aiDetail = "Not configured";
        }
        card.addView(checkRow("AI backend", aiReady, aiDetail, this::openProvider));

        boolean runtimeReady;
        String runtimeDetail;
        if (localMode()) {
            runtimeReady = LocalRuntime.available(this);
            runtimeDetail = runtimeReady
                    ? "Bundled in this APK · 127.0.0.1:"
                    + prefs.getString("oc_port", "4096")
                    + " · " + LocalRuntime.state(this)
                    + (LocalRuntime.terminalReady(this)
                    ? " · terminal OpenCode ready" : " · terminal setup pending")
                    : "Bundled runtime files missing from this APK";
            card.addView(checkRow("OpenCode runtime", runtimeReady, runtimeDetail,
                    () -> startActivity(new Intent(this, ChatActivity.class))));
            card.addView(checkRow("Build pipeline", AccountSetup.isDone(this),
                    pipelineDetail(), this::openBuildPipeline));
            return card;
        }
        runtimeReady = TermuxManager.installed(this)
                && TermuxManager.permissionGranted(this) && termuxReady;
        if (!TermuxManager.installed(this)) {
            runtimeDetail = "Termux not installed · open setup";
        } else if (!TermuxManager.permissionGranted(this)) {
            runtimeDetail = "RUN_COMMAND permission required";
        } else if (!termuxReady) {
            runtimeDetail = "Termux " + TermuxManager.versionName(this) + " · setup incomplete";
        } else {
            String server = prefs.getString("termux_server_state", "");
            runtimeDetail = "Termux " + TermuxManager.versionName(this) + " · ready"
                    + ("running".equals(server) ? " · server running" : "");
        }
        card.addView(checkRow("OpenCode runtime", runtimeReady, runtimeDetail,
                () -> startActivity(new Intent(this, TermuxSetupActivity.class))));

        card.addView(checkRow("Build pipeline", AccountSetup.isDone(this),
                pipelineDetail(), this::openBuildPipeline));
        return card;
    }

    private void openProvider() {
        startActivity(providerIntent());
    }

    private View infoRow(String label, String value) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, ui.dp(5), 0, ui.dp(5));

        row.addView(ui.text(label, 13, ui.muted, false),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView v = ui.text(value, 13, ui.text, true);
        v.setGravity(Gravity.END);
        row.addView(v);
        return row;
    }

    private View checkRow(String label, boolean ok, String detail, Runnable action) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, ui.dp(7), 0, ui.dp(7));

        TextView mark = ui.text(ok ? "✓" : "!", 13, ok ? ui.green : ui.amber, true);
        mark.setGravity(Gravity.CENTER);
        mark.setBackground(ui.pill(ok ? 0x1A1A7F37 : 0x1A9A6700, 8, 0));
        row.addView(mark, new LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(ui.text(label, 13, ui.text, true));
        titles.addView(ui.text(detail, 11, ui.muted, false));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = ui.dp(10);
        row.addView(titles, tlp);

        TextView go = ui.text("›", 20, ui.muted, false);
        go.setPadding(ui.dp(8), 0, ui.dp(4), 0);
        go.setOnClickListener(v -> action.run());
        row.addView(go);
        row.setOnClickListener(v -> action.run());
        return row;
    }

    private View quickCard() {
        LinearLayout card = ui.card();
        card.addView(ui.section("Quick actions", 0));
        card.addView(tile(R.drawable.ic_projects, "Build APK",
                "Upload a project, build on Actions",
                () -> {
                    Intent i = new Intent(this, MainActivity.class);
                    i.putExtra("no_auto_github", true);
                    startActivity(i);
                }));
        card.addView(tile(R.drawable.ic_ai, "AI chat",
                "OpenCode server or GitHub Models",
                () -> startActivity(new Intent(this, ChatActivity.class))));
        card.addView(tile(R.drawable.ic_github, "GitHub",
                "Repos, code, Actions, issues, PRs",
                () -> startActivity(new Intent(this, GitHubActivity.class))));
        return card;
    }

    private View tile(int iconRes, String title, String subtitle, Runnable r) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(ui.pill(ui.soft, 12, 0));
        row.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));

        android.widget.ImageView iv = new android.widget.ImageView(this);
        iv.setImageResource(iconRes);
        iv.setColorFilter(ui.accent);
        row.addView(iv, new LinearLayout.LayoutParams(ui.dp(22), ui.dp(22)));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(ui.text(title, 14, ui.text, true));
        titles.addView(ui.text(subtitle, 11, ui.muted, false));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = ui.dp(12);
        row.addView(titles, tlp);

        row.addView(ui.text("›", 20, ui.muted, false));
        row.setOnClickListener(v -> r.run());
        Ui.pressable(row);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(6);
        row.setLayoutParams(lp);
        return row;
    }

    /* --------------------------------------------------------------- builds */

    private JSONArray builds() {
        try {
            return new JSONArray(prefs.getString("builds", "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private View buildsCard() {
        LinearLayout card = ui.card();
        card.addView(ui.section("Recent builds", 0));

        JSONArray arr = builds();
        if (arr.length() == 0) {
            TextView empty = ui.text("No APKs yet. Projects → select a ZIP or folder → "
                    + "Upload + Build. The finished APK appears here and in Downloads.",
                    12, ui.muted, false);
            card.addView(empty);
            return card;
        }

        int shown = Math.min(arr.length(), 3);
        for (int i = 0; i < shown; i++) {
            JSONObject b = arr.optJSONObject(i);
            if (b == null) continue;
            String name = GitHub.str(b, "name");
            String when = GitHub.str(b, "date");
            String path = GitHub.str(b, "path");

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, ui.dp(8), 0, ui.dp(8));

            LinearLayout titles = new LinearLayout(this);
            titles.setOrientation(LinearLayout.VERTICAL);
            titles.addView(ui.text(name.isEmpty() ? "APK" : name, 13, ui.text, true));
            titles.addView(ui.text(when + (path.isEmpty() ? "" : " · " + path),
                    10, ui.muted, false));
            row.addView(titles, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView install = ui.text("Install", 12, ui.accent, true);
            install.setPadding(ui.dp(8), ui.dp(6), ui.dp(4), ui.dp(6));
            install.setOnClickListener(v -> installApk(name, path));
            row.addView(install);
            card.addView(row);
        }
        return card;
    }

    private void installApk(String name, String path) {
        try {
            Uri uri = findDownloadedApk(name);
            if (uri == null && path != null && path.startsWith("/")) {
                File f = new File(path);
                if (f.isFile()) {
                    uri = new Uri.Builder()
                            .scheme("content")
                            .authority(ApkProvider.AUTHORITY)
                            .appendQueryParameter("path", f.getAbsolutePath())
                            .build();
                }
            }
            if (uri == null) {
                Toast.makeText(this, "APK not found in Downloads — open Files → Downloads",
                        Toast.LENGTH_LONG).show();
                return;
            }
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(this, "Install failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** Finds an APK this app saved to Downloads through MediaStore. */
    private Uri findDownloadedApk(String name) {
        if (name == null || name.isEmpty()) return null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                ContentResolver cr = getContentResolver();
                Cursor c = cr.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        new String[]{MediaStore.Downloads._ID},
                        MediaStore.Downloads.DISPLAY_NAME + "=?",
                        new String[]{name}, MediaStore.Downloads.DATE_ADDED + " DESC");
                if (c != null) {
                    try {
                        if (c.moveToFirst()) {
                            long id = c.getLong(0);
                            return android.content.ContentUris.withAppendedId(
                                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, id);
                        }
                    } finally {
                        c.close();
                    }
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    /* -------------------------------------------------------------- actions */

    private void showRuntimeInfo() {
        new AlertDialog.Builder(this)
                .setTitle("OpenCode on Android")
                .setMessage("OpenCode ships inside this APK — no Termux and no other "
                        + "app is needed. Anti Gem starts the bundled `opencode serve` "
                        + "process on 127.0.0.1 in a foreground service (proot gives it "
                        + "a writable /tmp), health-checks its real HTTP API, and shows "
                        + "the verified state in the AI tab.\n\n"
                        + "The Terminal tab is a real Linux shell inside Anti Gem "
                        + "(Android mksh + toybox) with the bundled OpenCode CLI as "
                        + "`opencode`. Files live in Anti Gem's private storage.\n\n"
                        + "Termux remains available as an optional fallback in AI "
                        + "settings, and the OpenAI-compatible API mode (GitHub Models "
                        + "or your own endpoint) works independently of both.")
                .setPositiveButton("Open terminal",
                        (d, w) -> startActivity(new Intent(this, TerminalActivity.class)))
                .setNegativeButton("Close", null)
                .show();
    }

    private void settingsDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = ui.dp(18);
        box.setPadding(p, ui.dp(8), p, ui.dp(8));
        box.setBackgroundColor(ui.bg);

        TextView theme = ui.button(ui.dark ? "Switch to light theme" : "Switch to dark theme",
                false, () -> {
                    prefs.edit().putBoolean("dark", !ui.dark).apply();
                    recreate();
                });
        box.addView(theme);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(10);

        TextView provider = ui.button("AI provider & OpenCode server", false,
                () -> startActivity(providerIntent()));
        box.addView(provider, lp);

        TextView runtime = ui.button("Terminal (built-in Linux shell)", false,
                () -> startActivity(new Intent(this, TerminalActivity.class)));
        box.addView(runtime, lp);

        TextView termux = ui.button("Termux fallback setup (optional)", false,
                () -> startActivity(new Intent(this, TermuxSetupActivity.class)));
        box.addView(termux, lp);

        TextView why = ui.button("How the built-in runtime works", false,
                this::showRuntimeInfo);
        box.addView(why, lp);

        TextView signOut = ui.button("Sign out of GitHub", false,
                () -> confirmSignOut());
        box.addView(signOut, lp);

        TextView about = ui.text(aboutText(), 11, ui.muted, false);
        about.setPadding(0, ui.dp(14), 0, 0);
        box.addView(about);

        new AlertDialog.Builder(this)
                .setTitle("Settings")
                .setView(box)
                .setNegativeButton("Close", null)
                .show();
    }

    private String aboutText() {
        String version = "?";
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception ignored) {}
        return "Anti Gem · GitHub + Build v" + version
                + "\nAI: GitHub Models or your own OpenAI-compatible API."
                + "\nOpenCode: bundled inside this APK (built-in runtime, no Termux needed)."
                + "\nBuilds run remotely on GitHub Actions.";
    }

    private void confirmSignOut() {
        new AlertDialog.Builder(this)
                .setTitle("Sign out?")
                .setMessage("This removes the saved GitHub token from the app. "
                        + "Repositories and builds on GitHub are not touched.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Sign out", (d, w) -> {
                    prefs.edit().remove("token").remove("login").remove("repo")
                            .remove("branch").remove(AccountSetup.PREF_KEY)
                            .remove(AccountSetup.PREF_AT_KEY).apply();
                    Intent i = new Intent(this, MainActivity.class);
                    i.putExtra("no_auto_github", true);
                    i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
                    startActivity(i);
                    finish();
                })
                .show();
    }

    private LinearLayout.LayoutParams weight(float w, int leftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, w);
        lp.leftMargin = leftMargin;
        return lp;
    }

    private String gb(long bytes) {
        return String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }
}
