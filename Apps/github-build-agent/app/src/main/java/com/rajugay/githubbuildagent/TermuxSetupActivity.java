package com.rajugay.githubbuildagent;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.ArrayAdapter;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Setup + control screen for the real Termux runtime.
 *
 * Everything is real: Termux detection/version, the RUN_COMMAND permission,
 * resumable setup commands, a managed server process with a pidfile, and the
 * actual exit codes/output returned by Termux. There is no shell UI here.
 */
public class TermuxSetupActivity extends Activity implements TermuxManager.Callback {

    private static final String[] PROVIDERS = {
            "None (OpenCode config)", "OpenAI", "Anthropic", "Google", "Groq", "OpenRouter"
    };
    private static final String[] PROVIDER_ENV = {
            "", "openai", "anthropic", "google", "groq", "openrouter"
    };

    private Ui ui;
    private SharedPreferences prefs;
    private LinearLayout content;
    private ScrollView scroll;

    private TextView termuxRow, permRow, extRow;
    private TextView stepPrep, stepInstall, stepVerify;
    private TextView serverStatus;
    private TextView logView;
    private EditText portField, keyField, passField;
    private Spinner providerSpinner;
    private TextView installBtn;
    private TextView startBtn, stopBtn, restartBtn;

    private boolean busy;
    private boolean checkingStatus;
    private long sentAt;
    private String logText = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("agent", MODE_PRIVATE);
        Ui.theme(this);
        ui = Ui.of(this);
        try {
            setContentView(buildShell());
            render();
        } catch (Throwable t) {
            TextView tv = new TextView(this);
            tv.setText("Runtime screen failed to load.\n\n" + t);
            tv.setTextSize(13);
            tv.setPadding(40, 80, 40, 40);
            setContentView(tv);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        TermuxManager.setCallback(this);
        clearStaleBusy();
        render();
        probeServer();
    }

    @Override
    protected void onPause() {
        super.onPause();
        TermuxManager.clearCallback(this);
    }

    /* ------------------------------------------------------------------- UI */

    private View buildShell() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ui.bg);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(ui.dp(6), ui.dp(10), ui.dp(12), ui.dp(8));
        TextView back = ui.text("\u2039", 28, ui.accent, false);
        back.setPadding(ui.dp(10), 0, ui.dp(10), ui.dp(4));
        back.setOnClickListener(v -> finish());
        Ui.pressable(back);
        bar.addView(back);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(ui.text("OpenCode runtime", 18, ui.text, true));
        titles.addView(ui.text("Termux \u00b7 background engine", 11, ui.muted, false));
        bar.addView(titles, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(bar);
        root.addView(ui.divider());

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int p = ui.dp(14);
        content.setPadding(p, ui.dp(8), p, ui.dp(28));
        scroll.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(ui.divider());
        root.addView(ui.bottomNav(this, "ai"));

        content.addView(termuxCard());
        content.addView(setupCard());
        content.addView(serverCard());
        content.addView(reliabilityCard());
        return root;
    }

    private View termuxCard() {
        LinearLayout card = ui.card();
        card.addView(ui.section("Termux app", 0));

        termuxRow = statusRow(card, "Termux");
        permRow = statusRow(card, "RUN_COMMAND permission");
        extRow = statusRow(card, "External commands");

        TextView hint = ui.text("Anti Gem cannot bundle or silently install Termux. "
                + "Install it yourself from F-Droid or the official GitHub releases, "
                + "then grant the permission below.", 11, ui.muted, false);
        hint.setPadding(0, ui.dp(10), 0, ui.dp(4));
        card.addView(hint);

        LinearLayout row1 = buttons();
        row1.addView(ui.button("Get Termux", true, this::openTermuxDownload), weight(1f, 0));
        row1.addView(ui.button("Open Termux", false, this::openTermux), weight(1f, ui.dp(8)));
        card.addView(row1, top());

        LinearLayout row2 = buttons();
        row2.addView(ui.button("App permissions", false, this::openAppPermissions),
                weight(1f, 0));
        row2.addView(ui.button("Check again", false, this::checkAgain), weight(1f, ui.dp(8)));
        card.addView(row2, top());

        card.addView(ui.button("Copy allow-external-apps line", false,
                this::copyAllowLine), top());

        card.addView(explain("After granting the permission, open Termux once and add this "
                + "line to ~/.termux/termux.properties:\nallow-external-apps=true\n"
                + "Then restart Termux. Android requires this; Anti Gem never bypasses it."));
        return card;
    }

    private View setupCard() {
        LinearLayout card = ui.card();
        card.addView(ui.section("Automatic setup", 0));
        TextView hint = ui.text("Runs fixed, resumable scripts through Termux RUN_COMMAND: "
                + "packages \u2192 OpenCode CLI \u2192 server launcher. You never type commands.",
                11, ui.muted, false);
        hint.setPadding(0, 0, 0, ui.dp(6));
        card.addView(hint);

        stepPrep = stepRow(card, "1. Termux packages (curl, unzip, ripgrep)");
        stepInstall = stepRow(card, "2. OpenCode CLI (official, native fallback)");
        stepVerify = stepRow(card, "3. Verify binary + write server launcher");

        installBtn = ui.button("Install / resume runtime", true, this::startSetup);
        card.addView(installBtn, top());

        logView = ui.text("No setup run yet.", 10, ui.muted, false);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);
        logView.setBackground(ui.pill(ui.soft, 10, ui.border));
        logView.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        logView.setOnClickListener(v -> showFullLog());
        card.addView(logView, top());

        TextView unstick = ui.text("Termux command stuck? Release the UI lock \u203a",
                10, ui.accent, true);
        unstick.setPadding(0, ui.dp(8), 0, 0);
        unstick.setOnClickListener(v -> {
            busy = false;
            appendLog("UI lock released manually. This does not stop a Termux job; "
                    + "tapping setup again resumes at the first incomplete step.");
            render();
        });
        card.addView(unstick);

        card.addView(explain("Tap the log for the full output. On the first run the official "
                + "Linux build may fail on Android; Anti Gem then installs the native Android "
                + "aarch64 OpenCode build automatically."));
        return card;
    }

    private View serverCard() {
        LinearLayout card = ui.card();
        card.addView(ui.section("Server", 0));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView portLabel = ui.text("Port", 12, ui.muted, false);
        row.addView(portLabel, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        portField = new EditText(this);
        portField.setText(prefs.getString("oc_port", "4096"));
        portField.setInputType(InputType.TYPE_CLASS_NUMBER);
        portField.setTextSize(13);
        portField.setTextColor(ui.text);
        portField.setBackground(ui.inputBg());
        portField.setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ui.dp(110), ViewGroup.LayoutParams.WRAP_CONTENT);
        row.addView(portField, plp);
        card.addView(row, top());

        providerSpinner = new Spinner(this);
        ArrayAdapter<String> pa = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, PROVIDERS);
        providerSpinner.setAdapter(pa);
        String saved = prefs.getString("oc_provider", "");
        for (int i = 0; i < PROVIDER_ENV.length; i++) {
            if (PROVIDER_ENV[i].equals(saved)) providerSpinner.setSelection(i);
        }
        card.addView(providerSpinner, top());

        keyField = new EditText(this);
        keyField.setHint("Provider API key (optional, encrypted)");
        keyField.setText(Secret.get(this, prefs, "oc_key"));
        keyField.setTextSize(12);
        keyField.setSingleLine(true);
        keyField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        keyField.setBackground(ui.inputBg());
        keyField.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        card.addView(keyField, top());

        passField = new EditText(this);
        passField.setHint("Server password (optional, Basic auth, encrypted)");
        passField.setText(Secret.get(this, prefs, "oc_pass"));
        passField.setTextSize(12);
        passField.setSingleLine(true);
        passField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        passField.setBackground(ui.inputBg());
        passField.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        card.addView(passField, top());

        card.addView(ui.button("Save server config", false, this::saveConfig), top());

        serverStatus = ui.text("", 12, ui.text, true);
        serverStatus.setPadding(0, ui.dp(10), 0, ui.dp(4));
        card.addView(serverStatus);

        LinearLayout row3 = buttons();
        startBtn = ui.button("START SERVER", true, this::confirmStart);
        stopBtn = ui.button("STOP", false, this::confirmStop);
        restartBtn = ui.button("RESTART", false, this::confirmRestart);
        row3.addView(startBtn, weight(1f, 0));
        row3.addView(stopBtn, weight(1f, ui.dp(6)));
        row3.addView(restartBtn, weight(1f, ui.dp(6)));
        card.addView(row3, top());

        card.addView(explain("START launches the actual opencode serve process inside Termux "
                + "on 127.0.0.1. STOP only stops the process Anti Gem started (pidfile + "
                + "cmdline check). RESTART replaces it. The AI screen has the same controls."));

        card.addView(explain("Custom OpenCode providers: add them to "
                + "~/.config/opencode/opencode.json inside Termux. They appear in the AI "
                + "model list after a refresh. Known providers can also use the API key above."));
        card.addView(explain("Saved keys and the password apply the next time the server "
                + "starts; tap RESTART after changing them."));
        return card;
    }

    private View reliabilityCard() {
        LinearLayout card = ui.card();
        card.addView(ui.section("Reliability", 0));
        card.addView(explain("Android can stop background apps. For a stable server:\n"
                + "\u2022 allow Termux notifications (required for its foreground service)\n"
                + "\u2022 disable battery optimisation for Termux and Anti Gem\n"
                + "\u2022 reopen the AI screen after a reboot; Anti Gem health-checks and "
                + "offers recovery instead of claiming ONLINE."));
        card.addView(ui.button("Open battery optimisation settings", false, () -> {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception e) {
                toast("Settings unavailable: " + e.getMessage());
            }
        }), top());
        card.addView(ui.button("Open AI chat", true, () -> {
            startActivity(new Intent(this, ChatActivity.class));
            finish();
        }), top());
        return card;
    }

    /* -------------------------------------------------------------- widgets */

    private LinearLayout buttons() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        return row;
    }

    private LinearLayout.LayoutParams top() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(8);
        return lp;
    }

    private LinearLayout.LayoutParams weight(float w, int leftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, w);
        lp.leftMargin = leftMargin;
        return lp;
    }

    private TextView statusRow(LinearLayout parent, String label) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, ui.dp(5), 0, ui.dp(5));
        row.addView(ui.text(label, 13, ui.text, false),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView v = ui.text("", 12, ui.muted, true);
        v.setGravity(Gravity.END);
        row.addView(v);
        parent.addView(row);
        return v;
    }

    private TextView stepRow(LinearLayout parent, String label) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, ui.dp(4), 0, ui.dp(4));
        TextView mark = ui.text("\u2013", 13, ui.muted, true);
        mark.setGravity(Gravity.CENTER);
        row.addView(mark, new LinearLayout.LayoutParams(ui.dp(22), ui.dp(22)));
        TextView v = ui.text(label, 12, ui.text, false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = ui.dp(8);
        row.addView(v, lp);
        parent.addView(row);
        return v;
    }

    private TextView explain(String s) {
        TextView t = ui.text(s, 11, ui.muted, false);
        t.setPadding(0, ui.dp(8), 0, 0);
        t.setLineSpacing(ui.dp(2), 1f);
        return t;
    }

    /* -------------------------------------------------------------- render */

    private void render() {
        boolean installed = TermuxManager.installed(this);
        String version = TermuxManager.versionName(this);
        boolean old = installed && !TermuxManager.supportsResults(this);
        boolean perm = installed && TermuxManager.permissionGranted(this);

        if (termuxRow != null) {
            termuxRow.setText(installed
                    ? (old ? "Update needed \u00b7 " + version : "\u2713 " + version)
                    : "\u2717 not installed");
            termuxRow.setTextColor(installed ? (old ? ui.amber : ui.green) : ui.red);
        }
        if (permRow != null) {
            permRow.setText(perm ? "\u2713 granted" : "\u2717 not granted");
            permRow.setTextColor(perm ? ui.green : ui.amber);
        }
        if (extRow != null) {
            boolean verified = prefs.getBoolean("termux_ext_ok", false);
            extRow.setText(verified ? "\u2713 verified" : "not verified yet");
            extRow.setTextColor(verified ? ui.green : ui.muted);
        }

        boolean prep = prefs.getBoolean("termux_prep_ok", false);
        boolean inst = prefs.getBoolean("termux_install_ok", false);
        boolean ready = prefs.getBoolean("termux_ready", false);
        stepMark(stepPrep, prep);
        stepMark(stepInstall, inst);
        stepMark(stepVerify, ready);

        if (installBtn != null) {
            installBtn.setText(busy ? "Running\u2026"
                    : ready ? "Re-run setup / repair" : "Install / resume runtime");
            installBtn.setAlpha(busy ? 0.6f : 1f);
        }

        String state = prefs.getString("termux_server_state", "");
        String detail = prefs.getString("termux_server_detail", "");
        if (serverStatus != null) {
            if ("running".equals(state)) {
                serverStatus.setText("\u25cf Running \u00b7 " + detail);
                serverStatus.setTextColor(ui.green);
            } else if ("stopped".equals(state)) {
                serverStatus.setText("\u25cb Stopped" + (detail.isEmpty() ? "" : " \u00b7 " + detail));
                serverStatus.setTextColor(ui.muted);
            } else if ("starting".equals(state)) {
                serverStatus.setText("Starting\u2026 " + detail);
                serverStatus.setTextColor(ui.amber);
            } else if ("error".equals(state)) {
                serverStatus.setText("\u25cf Error \u00b7 " + detail);
                serverStatus.setTextColor(ui.red);
            } else {
                serverStatus.setText("Not started");
                serverStatus.setTextColor(ui.muted);
            }
        }

        if (logView != null) {
            String shown = logText;
            if (shown.isEmpty()) {
                TermuxManager.Result lastRun = TermuxManager.last(this,
                        prefs.getString("termux_last_step", TermuxManager.VERIFY));
                if (lastRun != null) shown = "Last " + lastRun.action + ":\n" + lastRun.log();
            }
            if (shown.isEmpty()) shown = "No setup run yet.";
            if (shown.length() > 1400) shown = "\u2026" + shown.substring(shown.length() - 1400);
            logView.setText(shown);
            logView.setTextColor(logText.isEmpty() ? ui.muted : ui.text);
        }
    }

    private void stepMark(TextView v, boolean ok) {
        if (v == null) return;
        LinearLayout row = (LinearLayout) v.getParent();
        TextView mark = (TextView) row.getChildAt(0);
        mark.setText(ok ? "\u2713" : "\u2013");
        mark.setTextColor(ok ? ui.green : ui.muted);
        v.setTextColor(ok ? ui.text : ui.muted);
    }

    /* -------------------------------------------------------------- actions */

    private void checkAgain() {
        render();
        if (TermuxManager.installed(this)) {
            toast("Termux " + TermuxManager.versionName(this)
                    + (TermuxManager.permissionGranted(this)
                    ? " \u00b7 permission granted" : " \u00b7 permission missing"));
        } else {
            toast("Termux is not installed on this device");
        }
    }

    private void openTermuxDownload() {
        openUrl("https://f-droid.org/packages/com.termux/");
    }

    private void openTermux() {
        Intent i = getPackageManager().getLaunchIntentForPackage(TermuxManager.PKG);
        if (i == null) {
            toast("Termux is not installed");
            return;
        }
        try {
            startActivity(i);
        } catch (Exception e) {
            toast("Could not open Termux: " + e.getMessage());
        }
    }

    private void copyAllowLine() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("termux.properties",
                    "allow-external-apps=true"));
            toast("Copied. Paste it in ~/.termux/termux.properties, then restart Termux");
        } catch (Exception e) {
            toast("Could not copy: " + e.getMessage());
        }
    }

    private void openAppPermissions() {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
            toast("Permissions \u2192 Additional permissions \u2192 Run commands in Termux environment");
        } catch (Exception e) {
            toast("Unable to open settings: " + e.getMessage());
        }
    }

    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            toast("No browser available");
        }
    }

    /* ---------------------------------------------------------------- setup */

    /**
     * Verifies a stored "running" state against the real listener, so the
     * screen never shows a running server that is not answering.
     */
    private void probeServer() {
        if (busy || checkingStatus) return;
        if (!"running".equals(prefs.getString("termux_server_state", ""))) return;
        final String port = prefs.getString("oc_port", "4096");
        checkingStatus = true;
        new Thread(() -> {
            final int code = GitHub.codeBasic("http://127.0.0.1:" + port + "/config",
                    prefs.getString("oc_user", "opencode"),
                    Secret.get(this, prefs, "oc_pass"));
            runOnUiThread(() -> {
                checkingStatus = false;
                if (code == 0) {
                    prefs.edit()
                            .putString("termux_server_state", "error")
                            .putString("termux_server_detail",
                                    "not responding on 127.0.0.1:" + port)
                            .apply();
                    render();
                } else if (!"running".equals(prefs.getString("termux_server_state", ""))) {
                    prefs.edit()
                            .putString("termux_server_state", "running")
                            .putString("termux_server_detail",
                                    "127.0.0.1:" + port + " \u00b7 HTTP " + code)
                            .apply();
                    render();
                }
            });
        }).start();
    }

    /**
     * A result bundle can arrive while this screen is paused (another screen
     * has the callback), so a stale busy lock is released on resume. The next
     * setup tap resumes at the first step whose flag is still missing.
     */
    private void clearStaleBusy() {
        if (!busy) return;
        String[] actions = {TermuxManager.PREP, TermuxManager.INSTALL,
                TermuxManager.VERIFY, TermuxManager.START, TermuxManager.STOP,
                TermuxManager.RESTART};
        for (String a : actions) {
            TermuxManager.Result r = TermuxManager.last(this, a);
            if (r != null && r.at >= sentAt) {
                busy = false;
                return;
            }
        }
    }

    private void startSetup() {
        if (busy) {
            toast("Setup is already running in Termux");
            return;
        }
        if (!TermuxManager.installed(this)) {
            toast("Install Termux first");
            return;
        }
        if (!TermuxManager.supportsResults(this)) {
            toast("Termux " + TermuxManager.versionName(this)
                    + " is too old; install 0.109 or newer");
            return;
        }
        if (!TermuxManager.permissionGranted(this)) {
            toast("Grant the RUN_COMMAND permission to Anti Gem first");
            openAppPermissions();
            return;
        }
        busy = true;
        render();
        logText = "";
        // Resume at the first incomplete step instead of repeating everything.
        if (prefs.getBoolean("termux_ready", false)) {
            runStep(TermuxManager.VERIFY, TermuxManager.verifyScript(this));
        } else if (prefs.getBoolean("termux_install_ok", false)) {
            runStep(TermuxManager.VERIFY, TermuxManager.verifyScript(this));
        } else if (prefs.getBoolean("termux_prep_ok", false)) {
            runStep(TermuxManager.INSTALL, TermuxManager.installScript(this));
        } else {
            runStep(TermuxManager.PREP, TermuxManager.prepScript(this));
        }
    }

    private void runStep(String action, String script) {
        prefs.edit().putString("termux_last_step", action).apply();
        sentAt = System.currentTimeMillis();
        appendLog("\u25b6 " + action + " started in Termux\u2026");
        try {
            TermuxManager.runScript(this, action, script, this);
        } catch (Exception e) {
            busy = false;
            prefs.edit()
                    .putString("termux_server_state", "error")
                    .putString("termux_server_detail", TermuxManager.friendly(e))
                    .apply();
            appendLog("\u2717 " + TermuxManager.friendly(e));
            render();
        }
    }

    private void runServer(String action) {
        String port = prefs.getString("oc_port", "4096");
        String pass = Secret.get(this, prefs, "oc_pass");
        String provider = prefs.getString("oc_provider", "");
        String key = Secret.get(this, prefs, "oc_key");
        busy = true;
        sentAt = System.currentTimeMillis();
        prefs.edit()
                .putString("termux_server_state", "starting")
                .putString("termux_server_detail", action + " \u00b7 port " + port)
                .apply();
        appendLog("\u25b6 " + action + " \u00b7 127.0.0.1:" + port);
        render();
        try {
            TermuxManager.runServerScript(this, action, port, pass, provider, key, this);
        } catch (Exception e) {
            busy = false;
            prefs.edit()
                    .putString("termux_server_state", "error")
                    .putString("termux_server_detail", TermuxManager.friendly(e))
                    .apply();
            appendLog("\u2717 " + TermuxManager.friendly(e));
            render();
        }
    }

    @Override
    public void onTermuxResult(TermuxManager.Result r) {
        appendLog((r.ok() ? "\u2713 " : "\u2717 ") + r.action + " exit=" + r.exit
                + "\n" + r.log());

        if (TermuxManager.PREP.equals(r.action)) {
            if (r.ok()) {
                prefs.edit().putBoolean("termux_prep_ok", true).apply();
                runStep(TermuxManager.INSTALL, TermuxManager.installScript(this));
            } else {
                failSetup(r);
            }
        } else if (TermuxManager.INSTALL.equals(r.action)) {
            if (r.ok()) {
                prefs.edit().putBoolean("termux_install_ok", true).apply();
                runStep(TermuxManager.VERIFY, TermuxManager.verifyScript(this));
            } else {
                failSetup(r);
            }
        } else if (TermuxManager.VERIFY.equals(r.action)) {
            if (r.ok()) {
                TermuxManager.persistReady(this, parseVersion(r.stdout));
                prefs.edit()
                        .putBoolean("termux_install_ok", true)
                        .putBoolean("termux_prep_ok", true)
                        .apply();
                busy = false;
                toast("OpenCode runtime ready");
            } else {
                failSetup(r);
            }
        } else if (TermuxManager.START.equals(r.action)
                || TermuxManager.RESTART.equals(r.action)) {
            busy = false;
            if (r.ok()) {
                prefs.edit()
                        .putString("termux_server_state", "running")
                        .putString("termux_server_detail", firstLine(r.stdout))
                        .putBoolean("oc_enabled", true)
                        .apply();
                toast("OpenCode server started");
            } else {
                prefs.edit()
                        .putString("termux_server_state", "error")
                        .putString("termux_server_detail", firstLine(r.log()))
                        .apply();
                toast("Server did not start");
            }
        } else if (TermuxManager.STOP.equals(r.action)) {
            busy = false;
            prefs.edit()
                    .putString("termux_server_state", r.ok() ? "stopped" : "error")
                    .putString("termux_server_detail",
                            firstLine(r.ok() ? r.stdout : r.log()))
                    .putBoolean("oc_enabled", false)
                    .remove("oc_session_id")
                    .apply();
            toast(r.ok() ? "OpenCode server stopped" : "Stop failed: " + firstLine(r.log()));
        }
        render();
    }

    private void failSetup(TermuxManager.Result r) {
        busy = false;
        prefs.edit()
                .putString("termux_server_state", "error")
                .putString("termux_server_detail", firstLine(r.log()))
                .apply();
        toast("Setup failed: " + firstLine(r.log()));
    }

    private String parseVersion(String out) {
        for (String line : out.split("\n")) {
            if (line.trim().startsWith("version:")) {
                return line.substring(line.indexOf(':') + 1).trim();
            }
        }
        return "";
    }

    /* ------------------------------------------------------------ server UI */

    private void saveConfig() {
        String port = portField.getText().toString().trim();
        int p;
        try {
            p = Integer.parseInt(port);
        } catch (Exception e) {
            toast("Port must be a number");
            return;
        }
        if (p < 1024 || p > 65535) {
            toast("Use a port between 1024 and 65535");
            return;
        }
        String oldPort = prefs.getString("oc_port", "4096");
        int idx = providerSpinner.getSelectedItemPosition();
        String provider = idx >= 0 && idx < PROVIDER_ENV.length ? PROVIDER_ENV[idx] : "";

        SharedPreferences.Editor e = prefs.edit()
                .putString("oc_port", String.valueOf(p))
                .putString("oc_url", "http://127.0.0.1:" + p)
                .putString("oc_provider", provider)
                .putBoolean("oc_termux", true)
                .putBoolean("oc_enabled", true);
        if (!String.valueOf(p).equals(oldPort)) {
            e.remove("oc_session_id").remove("oc_models").remove("oc_model");
        }
        e.apply();
        Secret.put(this, prefs, "oc_key", keyField.getText().toString().trim());
        Secret.put(this, prefs, "oc_pass", passField.getText().toString().trim());
        toast("Server config saved");
        render();
    }

    private void confirmStart() {
        if (busy) {
            toast("A Termux command is already running");
            return;
        }
        if (!requireReady() || !saveIfValid()) return;
        runServer(TermuxManager.START);
    }

    private void confirmStop() {
        if (busy) {
            toast("A Termux command is already running");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Stop the OpenCode server?")
                .setMessage("This stops only the OpenCode process Anti Gem started in Termux. "
                        + "The AI chat disconnects until you start it again.")
                .setPositiveButton("Stop", (d, w) -> runServer(TermuxManager.STOP))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmRestart() {
        if (busy) {
            toast("A Termux command is already running");
            return;
        }
        if (!requireReady() || !saveIfValid()) return;
        new AlertDialog.Builder(this)
                .setTitle("Restart the OpenCode server?")
                .setMessage("The managed server process is stopped and started again; "
                        + "any in-flight chat request will fail.")
                .setPositiveButton("Restart", (d, w) -> runServer(TermuxManager.RESTART))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private boolean saveIfValid() {
        String raw = portField.getText().toString().trim();
        if (raw.isEmpty()) raw = "4096";
        int p;
        try {
            p = Integer.parseInt(raw);
        } catch (Exception e) {
            toast("Port must be a number");
            return false;
        }
        if (p < 1024 || p > 65535) {
            toast("Use a port between 1024 and 65535");
            return false;
        }
        prefs.edit()
                .putString("oc_port", String.valueOf(p))
                .putString("oc_url", "http://127.0.0.1:" + p)
                .putString("oc_provider", PROVIDER_ENV[Math.max(0,
                        providerSpinner.getSelectedItemPosition())])
                .putBoolean("oc_termux", true)
                .putBoolean("oc_enabled", true)
                .apply();
        Secret.put(this, prefs, "oc_key", keyField.getText().toString().trim());
        Secret.put(this, prefs, "oc_pass", passField.getText().toString().trim());
        return true;
    }

    private boolean requireReady() {
        if (!TermuxManager.installed(this)) {
            toast("Termux is not installed");
            return false;
        }
        if (!TermuxManager.permissionGranted(this)) {
            toast("Grant the RUN_COMMAND permission first");
            return false;
        }
        if (!prefs.getBoolean("termux_ready", false)) {
            toast("Finish the runtime setup first");
            return false;
        }
        return true;
    }

    /* ------------------------------------------------------------------ log */

    private void appendLog(String s) {
        if (s == null) s = "";
        logText = (logText.isEmpty() ? s : logText + "\n\n" + s);
        if (logText.length() > 40000) logText = logText.substring(logText.length() - 40000);
    }

    private void showFullLog() {
        String s = logText;
        if (s.isEmpty()) {
            TermuxManager.Result r = TermuxManager.last(this,
                    prefs.getString("termux_last_step", TermuxManager.VERIFY));
            s = r == null ? "No setup output yet." : r.log();
        }
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(10);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextIsSelectable(true);
        tv.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));
        ScrollView sc = new ScrollView(this);
        sc.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle("Termux output")
                .setView(sc)
                .setPositiveButton("Close", null)
                .show();
    }

    private String firstLine(String s) {
        if (s == null) return "";
        for (String line : s.split("\n")) {
            if (!line.trim().isEmpty()) return line.trim();
        }
        return "";
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}
