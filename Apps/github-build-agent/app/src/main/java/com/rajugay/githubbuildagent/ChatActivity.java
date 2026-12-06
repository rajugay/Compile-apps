package com.rajugay.githubbuildagent;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * AI chat. Two real backends, both configurable:
 *  - an OpenAI-compatible chat-completions endpoint (GitHub Models by default),
 *  - a literal OpenCode server (POST /session + /session/:id/message) with
 *    START / STOP / RESTART controls and a health check before "ONLINE".
 * Models are discovered from the backend, never invented.
 */
public class ChatActivity extends Activity {

    private static final String MODELS_URL =
            "https://models.github.ai/inference/chat/completions";
    private static final String DEFAULT_MODEL = "openai/gpt-4o-mini";
    private static final String SYSTEM_PROMPT =
            "You are a concise coding assistant inside an Android app. "
                    + "Help with Android builds, GitHub, and general programming. "
                    + "Prefer short, actionable answers. Use Markdown for code.";

    private static final String ST_UNCONFIGURED = "unconfigured";
    private static final String ST_CHECKING = "checking";
    private static final String ST_ONLINE = "online";
    private static final String ST_OFFLINE = "offline";
    private static final String ST_STOPPED = "stopped";

    private int BG, TEXT, MUTED, BORDER, ACCENT, SOFT, USER_BG, SURFACE;

    private SharedPreferences prefs;
    private String token;
    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private Ui ui;

    private LinearLayout messages;
    private ScrollView scroll;
    private EditText input;
    private ProgressBar spinner;
    private Spinner modelSpinner;
    private ArrayAdapter<String> modelAdapter;
    private TextView titleView;
    private TextView providerBadge;

    private TextView serverStatus, serverDetail;
    private View serverDot;
    private LinearLayout serverStrip;
    private String serverState = ST_UNCONFIGURED;
    private String serverInfo = "";
    private long serverMs = 0;

    private long lastScrollAt;
    private long lastDeltaAt;
    private boolean rebuildingModels;
    private String lastUserText = "";

    private JSONArray history = new JSONArray();
    private JSONArray sessions = new JSONArray();
    private int sessionIndex = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("agent", MODE_PRIVATE);
        token = prefs.getString("token", "");
        Ui.theme(this);
        ui = Ui.of(this);
        BG = ui.bg; TEXT = ui.text; MUTED = ui.muted; BORDER = ui.border;
        ACCENT = ui.accent; SOFT = ui.soft; USER_BG = ui.userBg; SURFACE = ui.surface;

        serverState = prefs.getString("oc_state", ST_UNCONFIGURED);
        serverInfo = prefs.getString("oc_detail", "");
        serverMs = prefs.getLong("oc_ms", 0);

        Ui.SwipeRoot root = new Ui.SwipeRoot(this, "ai");
        root.setBackgroundColor(BG);
        root.addView(topBar());
        root.addView(divider());
        root.addView(serverStrip());

        LinearLayout chat = new LinearLayout(this);
        chat.setOrientation(LinearLayout.VERTICAL);
        root.addView(chat, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        chat.addView(modelRow());
        chat.addView(divider());

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        messages = new LinearLayout(this);
        messages.setOrientation(LinearLayout.VERTICAL);
        int p = dp(12);
        messages.setPadding(p, p, p, p);
        scroll.addView(messages, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        chat.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        chat.addView(divider());
        chat.addView(inputRow());

        root.addView(divider());
        root.addView(ui.bottomNav(this, "ai"));

        setContentView(root);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        root.setFocusableInTouchMode(true);
        root.requestFocus();
        input.clearFocus();
        input.setShowSoftInputOnFocus(false);

        loadSessions();
        renderCurrent();
        renderServer();

        if (!ocBase().isEmpty() && ocActive()) checkServer(false);
        if (!token.isEmpty() || !Secret.get(this, prefs, "ai_key").trim().isEmpty()
                || ocActive()) {
            refreshModels(false);
        }

        if (getIntent().getBooleanExtra("open_provider", false)) {
            messages.post(this::providerDialog);
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        exec.shutdownNow();
        uiHandler.removeCallbacksAndMessages(null);
    }

    /* -------------------------------------------------------------- sessions */

    private void loadSessions() {
        try {
            sessions = new JSONArray(prefs.getString("chat_sessions", "[]"));
        } catch (Exception e) {
            sessions = new JSONArray();
        }
        sessionIndex = prefs.getInt("chat_session_index", 0);
        if (sessions.length() == 0) {
            newSession(true);
        } else if (sessionIndex < 0 || sessionIndex >= sessions.length()) {
            sessionIndex = 0;
        }
    }

    private void newSession(boolean save) {
        try {
            JSONObject s = new JSONObject();
            s.put("title", "New chat");
            s.put("model", requestModel());
            s.put("messages", new JSONArray());
            sessions.put(s);
            sessionIndex = sessions.length() - 1;
            if (save) persist();
        } catch (Exception ignored) {}
    }

    private JSONObject currentSession() {
        try {
            return sessions.getJSONObject(sessionIndex);
        } catch (Exception e) {
            newSession(false);
            try {
                return sessions.getJSONObject(sessionIndex);
            } catch (Exception e2) {
                return new JSONObject();
            }
        }
    }

    private void persist() {
        try {
            currentSession().put("messages", history);
            prefs.edit()
                    .putString("chat_sessions", sessions.toString())
                    .putInt("chat_session_index", sessionIndex)
                    .apply();
        } catch (Exception ignored) {}
    }

    private void renderCurrent() {
        // Render off-screen, jump to the last message, then reveal: opening a
        // long conversation must not visibly scroll from top to bottom.
        scroll.setAlpha(0f);
        messages.removeAllViews();
        history = new JSONArray();

        JSONObject s = currentSession();
        String title = GitHub.str(s, "title");
        titleView.setText(title.isEmpty() ? "New chat" : title);
        String model = GitHub.str(s, "model");
        if (!model.isEmpty()) selectModel(model);

        JSONArray saved = s.optJSONArray("messages");
        if (saved == null || saved.length() == 0) {
            addBubble("Assistant",
                    "AI ready.\n\n"
                            + "Backend: " + (ocActive() ? "OpenCode server" : "GitHub Models / "
                            + "OpenAI-compatible API") + ". Models load from the backend (⟳).\n\n"
                            + "Slash commands: `/repo <name> [public]`, `/repos`, "
                            + "`/runs <owner/repo>`, `/help`",
                    false, false);
            revealAtBottom();
            return;
        }
        for (int i = 0; i < saved.length(); i++) {
            try {
                JSONObject m = saved.getJSONObject(i);
                String role = GitHub.str(m, "role");
                if ("system".equals(role)) continue;
                addBubble("user".equals(role) ? "You" : "Assistant",
                        GitHub.str(m, "content"), "user".equals(role), false);
                history.put(m);
            } catch (Exception ignored) {}
        }
        revealAtBottom();
    }

    private void revealAtBottom() {
        scroll.post(() -> {
            scroll.fullScroll(View.FOCUS_DOWN);
            scroll.setAlpha(1f);
        });
    }

    private void openSessions() {
        final String[] titles = new String[sessions.length()];
        for (int i = 0; i < sessions.length(); i++) {
            try {
                titles[i] = GitHub.str(sessions.getJSONObject(i), "title");
                if (titles[i].isEmpty()) titles[i] = "Chat " + (i + 1);
            } catch (Exception e) {
                titles[i] = "Chat " + (i + 1);
            }
        }
        new AlertDialog.Builder(this)
                .setTitle("Sessions")
                .setItems(titles, (d, which) -> {
                    persist();
                    sessionIndex = which;
                    prefs.edit().putInt("chat_session_index", which).apply();
                    renderCurrent();
                })
                .setNeutralButton("+ New chat", (d, w) -> {
                    persist();
                    newSession(true);
                    renderCurrent();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    /* ------------------------------------------------------------------- UI */

    private View topBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(6), dp(8), dp(6), dp(8));

        TextView menu = text("☰", 20, ACCENT, false);
        menu.setPadding(dp(12), 0, dp(12), dp(2));
        menu.setOnClickListener(v -> openSessions());
        Ui.pressable(menu);
        bar.addView(menu);

        titleView = text(ocActive() ? "opencode" : "AI chat", 17, TEXT, true);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        bar.addView(titleView, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        spinner = new ProgressBar(this);
        spinner.setIndeterminate(true);
        spinner.setVisibility(View.GONE);
        bar.addView(spinner, new LinearLayout.LayoutParams(dp(20), dp(20)));

        TextView plus = text("+", 22, MUTED, false);
        plus.setPadding(dp(12), 0, dp(6), dp(2));
        plus.setOnClickListener(v -> {
            persist();
            newSession(true);
            renderCurrent();
        });
        Ui.pressable(plus);
        bar.addView(plus);

        TextView settings = text("⚙", 17, MUTED, false);
        settings.setPadding(dp(10), dp(4), dp(10), dp(4));
        settings.setOnClickListener(v -> providerDialog());
        Ui.pressable(settings);
        bar.addView(settings);
        return bar;
    }

    private View serverStrip() {
        serverStrip = new LinearLayout(this);
        serverStrip.setOrientation(LinearLayout.VERTICAL);
        serverStrip.setBackgroundColor(SOFT);
        serverStrip.setPadding(dp(12), dp(8), dp(12), dp(8));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        serverDot = new View(this);
        row.addView(serverDot, new LinearLayout.LayoutParams(dp(9), dp(9)));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        serverStatus = text("", 12, TEXT, true);
        serverDetail = text("", 10, MUTED, false);
        serverDetail.setSingleLine(true);
        serverDetail.setEllipsize(TextUtils.TruncateAt.END);
        View.OnClickListener info = v -> showServerInfo();
        serverStatus.setOnClickListener(info);
        serverDetail.setOnClickListener(info);
        col.addView(serverStatus);
        col.addView(serverDetail);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        clp.leftMargin = dp(9);
        row.addView(col, clp);
        serverStrip.addView(row);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(7);

        buttons.addView(miniButton("START", true, this::onStartServer), weight(1f, 0));
        buttons.addView(miniButton("STOP", false, this::onStopServer), weight(1f, dp(6)));
        buttons.addView(miniButton("RESTART", false, this::onRestartServer), weight(1f, dp(6)));
        serverStrip.addView(buttons, blp);
        return serverStrip;
    }

    private View miniButton(String label, boolean primary, Runnable r) {
        TextView t = text(label, 10, primary ? ui.onAccent : TEXT, true);
        t.setGravity(Gravity.CENTER);
        t.setLetterSpacing(0.05f);
        t.setBackground(primary ? ui.pill(ACCENT, 9, 0) : ui.pill(SURFACE, 9, BORDER));
        t.setPadding(dp(8), dp(7), dp(8), dp(7));
        t.setOnClickListener(v -> r.run());
        Ui.pressable(t);
        return t;
    }

    private void onStartServer() {
        if (ocBase().isEmpty()) {
            providerDialog();
            return;
        }
        prefs.edit().putBoolean("oc_enabled", true).apply();
        checkServer(true);
    }

    private void onStopServer() {
        prefs.edit().putBoolean("oc_enabled", false).remove("oc_session_id").apply();
        setServerState(ST_STOPPED, ocBase(), 0);
        toast("OpenCode server disconnected");
    }

    private void onRestartServer() {
        if (ocBase().isEmpty()) {
            providerDialog();
            return;
        }
        prefs.edit().putBoolean("oc_enabled", true).remove("oc_session_id").apply();
        setServerState(ST_CHECKING, ocBase(), 0);
        checkServer(true);
    }

    private void renderServer() {
        if (providerBadge != null) providerBadge.setText(ocActive() ? "OPENCODE" : "API");
        if (input != null) {
            input.setHint(ocActive() ? "Message opencode…" : "Message AI…");
        }
        if (serverStrip == null || serverStatus == null) return;
        if (ocBase().isEmpty()) {
            serverState = ST_UNCONFIGURED;
            serverStatus.setText("OpenCode server not configured");
            serverDetail.setText("Using API fallback · " + hostOf(aiUrl()));
            serverDot.setBackground(ui.pill(MUTED, 10, 0));
            return;
        }
        switch (serverState) {
            case ST_ONLINE:
                serverStatus.setText(ocActive() ? "ONLINE · OpenCode server" : "ONLINE · integration stopped");
                serverDetail.setText(serverInfo + (serverMs > 0 ? " · " + serverMs + " ms" : ""));
                serverDot.setBackground(ui.pill(ui.green, 10, 0));
                break;
            case ST_CHECKING:
                serverStatus.setText("Checking server…");
                serverDetail.setText(serverInfo);
                serverDot.setBackground(ui.pill(ui.amber, 10, 0));
                break;
            case ST_OFFLINE:
                serverStatus.setText("OFFLINE · OpenCode server");
                serverDetail.setText(serverInfo);
                serverDot.setBackground(ui.pill(ui.red, 10, 0));
                break;
            case ST_STOPPED:
                serverStatus.setText("Stopped");
                serverDetail.setText(serverInfo);
                serverDot.setBackground(ui.pill(MUTED, 10, 0));
                break;
            default:
                serverStatus.setText("OpenCode server");
                serverDetail.setText("Tap START to connect");
                serverDot.setBackground(ui.pill(MUTED, 10, 0));
                break;
        }
    }

    private void setServerState(String state, String detail, long ms) {        serverState = state;
        serverInfo = detail == null ? "" : detail;
        serverMs = ms;
        prefs.edit()
                .putString("oc_state", state)
                .putString("oc_detail", serverInfo)
                .putLong("oc_ms", ms)
                .putLong("oc_state_at", System.currentTimeMillis())
                .apply();
        renderServer();
    }

    /** Tapping the status shows the full URL and the exact error, unclipped. */
    private void showServerInfo() {
        String base = ocBase();
        StringBuilder sb = new StringBuilder();
        sb.append("URL: ").append(base.isEmpty() ? "not configured" : base).append('\n');
        sb.append("State: ").append(serverState.toUpperCase(Locale.US)).append('\n');
        if (!serverInfo.isEmpty()) sb.append("Detail: ").append(serverInfo).append('\n');
        if (serverMs > 0) sb.append("Latency: ").append(serverMs).append(" ms\n");
        sb.append('\n').append("START connects and health-checks the server.\n")
                .append("STOP disconnects and falls back to the API endpoint.\n")
                .append("RESTART clears the OpenCode session and reconnects.");
        new AlertDialog.Builder(this)
                .setTitle("OpenCode server")
                .setMessage(sb.toString())
                .setPositiveButton("Configure", (d, w) -> providerDialog())
                .setNegativeButton("Close", null)
                .show();
    }

    private View modelRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(4), dp(8), dp(4));

        TextView provider = text(ocActive() ? "OPENCODE" : "API", 9, ACCENT, true);
        providerBadge = provider;
        provider.setLetterSpacing(0.06f);
        provider.setBackground(ui.pill(ui.accentSoft, 7, 0));
        provider.setPadding(dp(7), dp(5), dp(7), dp(5));
        provider.setOnClickListener(v -> providerDialog());
        Ui.pressable(provider);
        row.addView(provider);

        modelSpinner = new Spinner(this);
        modelAdapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_dropdown_item, modelChoices()) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView v = (TextView) super.getView(position, convertView, parent);
                v.setTextColor(TEXT);
                v.setTextSize(13);
                v.setSingleLine(true);
                v.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                return v;
            }

            @Override
            public View getDropDownView(int position, View convertView, ViewGroup parent) {
                TextView v = (TextView) super.getDropDownView(position, convertView, parent);
                v.setTextColor(TEXT);
                v.setBackgroundColor(SOFT);
                v.setPadding(dp(12), dp(10), dp(12), dp(10));
                return v;
            }
        };
        modelSpinner.setAdapter(modelAdapter);
        modelSpinner.setPadding(0, 0, 0, 0);
        modelSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (rebuildingModels) return;
                String model = String.valueOf(parent.getItemAtPosition(position));
                if (model.startsWith("Tap ⟳") || model.startsWith("No models")) return;
                prefs.edit().putString(modelPrefKey(), model).apply();
            }

            public void onNothingSelected(AdapterView<?> parent) {}
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(8);
        row.addView(modelSpinner, lp);
        TextView refresh = text("⟳", 18, ACCENT, false);
        refresh.setPadding(dp(10), dp(4), dp(10), dp(4));
        refresh.setOnClickListener(v -> refreshModels(true));
        Ui.pressable(refresh);
        row.addView(refresh);
        return row;
    }

    /* ------------------------------------------------------------- config */

    private String aiUrl() {
        String u = prefs.getString("ai_url", MODELS_URL).trim();
        return u.isEmpty() ? MODELS_URL : u;
    }

    private String ocBase() {
        String u = prefs.getString("oc_url", "").trim();
        if (u.isEmpty()) return "";
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://" + u;
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    private boolean ocActive() {
        return !ocBase().isEmpty() && prefs.getBoolean("oc_enabled", true);
    }

    private String ocUser() {
        String u = prefs.getString("oc_user", "opencode").trim();
        return u.isEmpty() ? "opencode" : u;
    }

    private String ocPass() {
        return Secret.get(this, prefs, "oc_pass");
    }

    private boolean isDefaultEndpoint() {
        return aiUrl().equals(MODELS_URL);
    }

    private String apiKey() {
        String k = Secret.get(this, prefs, "ai_key").trim();
        return k.isEmpty() ? token : k;
    }

    /** Model ids are remembered per backend so switching does not send a bad id. */
    private String modelPrefKey() {
        return ocActive() ? "oc_model" : "ai_model";
    }

    private String storedModel() {
        return prefs.getString(modelPrefKey(), "").trim();
    }

    private JSONArray storedModels() {
        try {
            return new JSONArray(prefs.getString(ocActive() ? "oc_models" : "ai_models", "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private String[] modelChoices() {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        JSONArray arr = storedModels();
        for (int i = 0; i < arr.length(); i++) {
            String s = arr.optString(i, "").trim();
            if (!s.isEmpty()) set.add(s);
        }
        String current = storedModel();
        if (!current.isEmpty()) set.add(current);
        if (set.isEmpty() && !ocActive() && isDefaultEndpoint()) set.add(DEFAULT_MODEL);
        if (set.isEmpty()) set.add("Tap ⟳ to load models");
        return set.toArray(new String[0]);
    }

    private String requestModel() {
        if (modelSpinner != null) {
            Object o = modelSpinner.getSelectedItem();
            String s = o == null ? "" : String.valueOf(o);
            if (!s.startsWith("Tap ⟳") && !s.startsWith("No models") && !s.isEmpty()) return s;
        }
        String saved = storedModel();
        if (!saved.isEmpty()) return saved;
        if (!ocActive() && isDefaultEndpoint()) return DEFAULT_MODEL;
        return "";
    }

    private void setModelChoices(String select) {
        if (modelSpinner == null) return;
        rebuildingModels = true;
        modelAdapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_dropdown_item, modelChoices()) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView v = (TextView) super.getView(position, convertView, parent);
                v.setTextColor(TEXT);
                v.setTextSize(13);
                v.setSingleLine(true);
                v.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                return v;
            }

            @Override
            public View getDropDownView(int position, View convertView, ViewGroup parent) {
                TextView v = (TextView) super.getDropDownView(position, convertView, parent);
                v.setTextColor(TEXT);
                v.setBackgroundColor(SOFT);
                v.setPadding(dp(12), dp(10), dp(12), dp(10));
                return v;
            }
        };
        modelSpinner.setAdapter(modelAdapter);
        if (select != null && !select.isEmpty()) selectModel(select);
        modelSpinner.post(() -> rebuildingModels = false);
    }

    private void selectModel(String model) {
        if (modelSpinner == null || model == null || model.isEmpty()) return;
        String[] list = modelChoices();
        for (int i = 0; i < list.length; i++) {
            if (list[i].equals(model)) {
                modelSpinner.setSelection(i);
                return;
            }
        }
    }

    /**
     * Loads the real model list: /config/providers for OpenCode, /models for
     * OpenAI-compatible APIs. Nothing is hard-coded except the documented
     * fallback id for the default GitHub Models endpoint.
     */
    private void refreshModels(final boolean announce) {
        if (announce) toast(ocActive() ? "Loading OpenCode models…" : "Loading models…");
        final boolean ocBackend = ocActive();
        exec.execute(() -> {
            List<String> found = new ArrayList<>();
            String error = null;
            try {
                found = ocBackend ? fetchOpenCodeModels() : fetchOpenAiModels();
            } catch (Exception e) {
                error = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final List<String> result = found;
            final String err = error;
            runOnUiThread(() -> {
                if (ocBackend != ocActive()) return; // backend switched meanwhile
                if (!result.isEmpty()) {
                    String current = storedModel();
                    String choose = result.contains(current) ? current : result.get(0);
                    try {
                        prefs.edit()
                                .putString(ocBackend ? "oc_models" : "ai_models",
                                        new JSONArray(result).toString())
                                .putString(ocBackend ? "oc_model" : "ai_model", choose)
                                .apply();
                    } catch (Exception ignored) {}
                    setModelChoices(choose);
                    if (announce) toast("Loaded " + result.size() + " models");
                } else if (announce) {
                    toast(err != null ? err : "No models returned by the backend");
                }
            });
        });
    }

    private List<String> fetchOpenCodeModels() throws Exception {
        String base = ocBase();
        GitHub.Resp last = null;
        String[] paths = {"/config/providers", "/provider", "/config"};
        for (String path : paths) {
            GitHub.Resp r = GitHub.absoluteBasic(base + path, "GET", ocUser(), ocPass(), null);
            last = r;
            if (r.ok()) {
                List<String> parsed = parseProviders(r.body);
                if (!parsed.isEmpty()) return parsed;
            }
            if (r.code == 401 || r.code == 403) break;
        }
        throw new RuntimeException("Model discovery failed: "
                + (last == null ? "no response" : httpError(last)));
    }

    private List<String> parseProviders(String body) {
        List<String> out = new ArrayList<>();
        try {
            JSONObject root = new JSONObject(body);
            JSONArray providers = root.optJSONArray("providers");
            if (providers == null) providers = root.optJSONArray("all");
            if (providers == null && root.has("models")) {
                collectModelObject(root.opt("models"), "", out);
                return out;
            }
            if (providers == null) return out;
            for (int i = 0; i < providers.length(); i++) {
                JSONObject p = providers.optJSONObject(i);
                if (p == null) continue;
                String pid = GitHub.str(p, "id");
                if (pid.isEmpty()) pid = GitHub.str(p, "providerID");
                Object models = p.opt("models");
                if (models instanceof JSONObject) {
                    JSONArray keys = ((JSONObject) models).names();
                    if (keys == null) continue;
                    for (int k = 0; k < keys.length(); k++) {
                        String mid = keys.optString(k, "");
                        if (!mid.isEmpty()) {
                            out.add(pid.isEmpty() ? mid : pid + "/" + mid);
                        }
                    }
                } else if (models instanceof JSONArray) {
                    JSONArray arr = (JSONArray) models;
                    for (int k = 0; k < arr.length(); k++) {
                        Object m = arr.opt(k);
                        if (m instanceof JSONObject) {
                            String mid = GitHub.str((JSONObject) m, "id");
                            if (mid.isEmpty()) mid = GitHub.str((JSONObject) m, "name");
                            if (!mid.isEmpty()) out.add(pid.isEmpty() ? mid : pid + "/" + mid);
                        } else if (m != null) {
                            String mid = String.valueOf(m);
                            if (!mid.isEmpty()) out.add(pid.isEmpty() ? mid : pid + "/" + mid);
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return dedupe(out);
    }

    private void collectModelObject(Object models, String pid, List<String> out) {
        if (!(models instanceof JSONObject)) return;
        JSONArray keys = ((JSONObject) models).names();
        if (keys == null) return;
        for (int i = 0; i < keys.length(); i++) {
            String mid = keys.optString(i, "");
            if (!mid.isEmpty()) out.add(pid.isEmpty() ? mid : pid + "/" + mid);
        }
    }

    private List<String> fetchOpenAiModels() throws Exception {
        String key = apiKey();
        String url = modelsEndpoint(aiUrl());
        GitHub.Resp r = GitHub.absolute(url, "GET", key, null);
        if (!r.ok() && aiUrl().contains("models.github.ai")) {
            r = GitHub.absolute("https://models.github.ai/catalog/models", "GET", key, null);
        }
        if (!r.ok()) throw new RuntimeException("Model discovery failed: " + errorText(r));
        return parseOpenAiModels(r.body);
    }

    private String modelsEndpoint(String chatUrl) {
        String u = chatUrl.trim();
        if (u.endsWith("/chat/completions")) {
            return u.substring(0, u.length() - "/chat/completions".length()) + "/models";
        }
        if (u.endsWith("/v1")) return u + "/models";
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u + "/models";
    }

    private List<String> parseOpenAiModels(String body) {
        List<String> out = new ArrayList<>();
        try {
            JSONArray arr;
            String trimmed = body.trim();
            if (trimmed.startsWith("[")) {
                arr = new JSONArray(trimmed);
            } else {
                JSONObject root = new JSONObject(trimmed);
                arr = root.optJSONArray("data");
                if (arr == null) arr = root.optJSONArray("models");
                if (arr == null && root.has("models")) {
                    collectModelObject(root.opt("models"), "", out);
                    return dedupe(out);
                }
            }
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                Object o = arr.opt(i);
                if (o instanceof JSONObject) {
                    String id = GitHub.str((JSONObject) o, "id");
                    if (id.isEmpty()) id = GitHub.str((JSONObject) o, "name");
                    if (!id.isEmpty()) out.add(id);
                } else if (o != null) {
                    String id = String.valueOf(o);
                    if (!id.isEmpty()) out.add(id);
                }
            }
        } catch (Exception ignored) {}
        return dedupe(out);
    }

    private List<String> dedupe(List<String> in) {
        return new ArrayList<>(new LinkedHashSet<>(in));
    }

    /* ----------------------------------------------------------------- input */

    private View inputRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8), dp(8), dp(8), dp(8));

        input = new EditText(this);
        input.setHint(ocActive() ? "Message opencode…" : "Message AI…");
        input.setTextSize(14);
        input.setTextColor(TEXT);
        input.setHintTextColor(MUTED);
        input.setBackground(ui.inputBg());
        input.setPadding(dp(12), dp(8), dp(12), dp(8));
        input.setMaxLines(4);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setOnClickListener(v -> {
            input.setShowSoftInputOnFocus(true);
            input.requestFocus();
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(input, 0);
        });
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                send();
                return true;
            }
            return false;
        });
        row.addView(input, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView send = text("↑", 18, 0xFFFFFFFF, true);
        GradientDrawable g = new GradientDrawable();
        g.setColor(ACCENT);
        g.setCornerRadius(dp(20));
        send.setBackground(g);
        send.setGravity(Gravity.CENTER);
        send.setPadding(dp(14), dp(6), dp(14), dp(6));
        send.setOnClickListener(v -> send());
        Ui.pressable(send);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(8);
        row.addView(send, lp);
        return row;
    }

    /* --------------------------------------------------------------- actions */

    private void send() {
        String text = input.getText().toString().trim();
        if (text.isEmpty()) return;
        boolean hasKey = !token.isEmpty() || !apiKey().isEmpty();
        if (!text.startsWith("/") && !hasKey && !ocActive()) {
            toast("Add a GitHub token, an API key, or an OpenCode server in ⚙");
            return;
        }
        input.setText("");

        if (text.startsWith("/")) {
            addBubble("You", text, true, true);
            handleCommand(text);
            return;
        }

        lastUserText = text;
        addBubble("You", text, true, true);
        sendToModel(text);
    }

    private void sendToModel(final String text) {
        if (!ocActive()) {
            String model = requestModel();
            if (model.isEmpty()) {
                toast("Pick a model (⟳ loads the real list) or set one in ⚙");
                return;
            }
        }
        spinner.setVisibility(View.VISIBLE);
        Bubble b = addBubble("Assistant", "", false, false);
        b.startTyping();
        scrollToBottom(true);
        if (ocActive()) {
            sendOpenCode(text, b);
        } else {
            sendOpenAi(text, b);
        }
    }

    private void sendOpenAi(final String text, final Bubble bubble) {
        final String model = requestModel();
        final String endpoint = aiUrl();
        final String key = apiKey();
        exec.execute(() -> {
            try {
                JSONArray msgs = new JSONArray();
                msgs.put(new JSONObject().put("role", "system").put("content", SYSTEM_PROMPT));
                int start = Math.max(0, history.length() - 16);
                for (int i = start; i < history.length(); i++) {
                    JSONObject m = history.optJSONObject(i);
                    if (m != null) msgs.put(m);
                }
                JSONObject req = new JSONObject();
                req.put("model", model);
                req.put("messages", msgs);
                req.put("max_tokens", 1200);
                req.put("stream", true);

                String replyText = null;

                // 1) Streaming request (OpenAI-compatible SSE).
                GitHub.StreamResult sr = null;
                try {
                    sr = GitHub.streamPost(endpoint, key, req.toString(), full -> runOnUiThread(() -> {
                        long now = System.currentTimeMillis();
                        if (now - lastDeltaAt < 80) return;
                        lastDeltaAt = now;
                        bubble.stream(full);
                        scrollToBottom(false);
                    }));
                } catch (Exception ignored) {}

                if (sr != null && sr.code >= 200 && sr.code < 300 && !sr.text.isEmpty()) {
                    replyText = sr.text;
                } else if (sr != null && sr.code >= 400 && !sr.text.isEmpty()) {
                    replyText = errorText(new GitHub.Resp(sr.code, sr.text));
                } else {
                    // 2) Fallback: provider ignored streaming.
                    GitHub.Resp r = GitHub.absolute(endpoint, "POST", key, req.toString());
                    if (r.ok()) {
                        try {
                            replyText = new JSONObject(r.body).getJSONArray("choices")
                                    .getJSONObject(0).getJSONObject("message")
                                    .getString("content");
                        } catch (Exception e) {
                            replyText = r.body.trim();
                        }
                    } else {
                        replyText = errorText(r);
                    }
                }
                finishReply(bubble, replyText);
            } catch (Exception e) {
                failReply(bubble, "Network error: " + e.getMessage());
            }
        });
    }

    /** Literal OpenCode: POST /session then /session/:id/message on the user's server. */
    private void sendOpenCode(final String text, final Bubble bubble) {
        exec.execute(() -> {
            try {
                String base = ocBase();
                String user = ocUser();
                String pass = ocPass();

                JSONObject body = new JSONObject();
                JSONArray parts = new JSONArray();
                parts.put(new JSONObject().put("type", "text").put("text", text));
                body.put("parts", parts);

                String chosen = requestModel();
                if (!chosen.isEmpty() && chosen.contains("/")) {
                    int slash = chosen.indexOf('/');
                    JSONObject model = new JSONObject();
                    model.put("providerID", chosen.substring(0, slash));
                    model.put("modelID", chosen.substring(slash + 1));
                    body.put("model", model);
                }

                String session = prefs.getString("oc_session_id", "");
                GitHub.Resp r = null;

                if (!session.isEmpty()) {
                    r = GitHub.absoluteBasic(base + "/session/" + session + "/message",
                            "POST", user, pass, body.toString());
                }
                if (session.isEmpty() || r == null || r.code == 404) {
                    GitHub.Resp s = GitHub.absoluteBasic(base + "/session", "POST",
                            user, pass, "{\"title\":\"Phone chat\"}");
                    if (!s.ok()) throw new RuntimeException(httpError(s));
                    session = GitHub.str(new JSONObject(s.body), "id");
                    prefs.edit().putString("oc_session_id", session).apply();
                    r = GitHub.absoluteBasic(base + "/session/" + session + "/message",
                            "POST", user, pass, body.toString());
                }
                if (r == null || !r.ok()) {
                    throw new RuntimeException(httpError(r));
                }

                String reply = extractParts(r.body);
                if (reply.isEmpty()) reply = "(empty reply)";
                finishReply(bubble, reply);
            } catch (Exception e) {
                final String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                failReply(bubble, "OpenCode server error: " + msg);
            }
        });
    }

    private void finishReply(final Bubble bubble, final String reply) {
        runOnUiThread(() -> {
            spinner.setVisibility(View.GONE);
            bubble.setMarkdown(reply);
            scrollToBottom(true);
            saveAssistant(reply);
        });
    }

    private void failReply(final Bubble bubble, final String message) {
        runOnUiThread(() -> {
            spinner.setVisibility(View.GONE);
            bubble.setError(message, this::retryLast);
            scrollToBottom(true);
        });
    }

    private void retryLast() {
        if (lastUserText == null || lastUserText.isEmpty()) {
            toast("Nothing to retry");
            return;
        }
        sendToModel(lastUserText);
    }

    /** Stores an assistant message appended outside addBubble (streaming). */
    private void saveAssistant(String text) {
        try {
            JSONObject m = new JSONObject();
            m.put("role", "assistant");
            m.put("content", text);
            history.put(m);
            persist();
        } catch (Exception ignored) {}
    }

    private String extractParts(String body) {
        try {
            Object parsed = new JSONObject(body).opt("parts");
            if (parsed instanceof JSONArray) {
                JSONArray parts = (JSONArray) parsed;
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < parts.length(); i++) {
                    JSONObject p = parts.optJSONObject(i);
                    if (p == null) continue;
                    if ("text".equals(GitHub.str(p, "type"))) {
                        String t = GitHub.str(p, "text");
                        if (!t.isEmpty()) {
                            if (sb.length() > 0) sb.append("\n");
                            sb.append(t);
                        }
                    }
                }
                return sb.toString();
            }
        } catch (Exception ignored) {}
        return "";
    }

    private String httpError(GitHub.Resp r) {
        if (r == null) return "no response";
        String msg = "";
        try {
            msg = GitHub.str(new JSONObject(r.body), "message");
        } catch (Exception ignored) {}
        if (msg.isEmpty()) msg = r.body.trim();
        if (msg.length() > 200) msg = msg.substring(0, 200) + "…";
        String hint = r.code == 401 || r.code == 403
                ? " (check password/auth)"
                : r.code == 404 ? " (check URL/path)" : "";
        return "HTTP " + r.code + hint + (msg.isEmpty() ? "" : " · " + msg);
    }

    /* ------------------------------------------------------------ server */

    private void checkServer(final boolean announce) {
        final String base = ocBase();
        if (base.isEmpty()) {
            setServerState(ST_UNCONFIGURED, "", 0);
            if (announce) providerDialog();
            return;
        }
        final String user = ocUser();
        final String pass = ocPass();
        setServerState(ST_CHECKING, base, 0);
        if (announce) toast("Checking " + base + "…");

        exec.execute(() -> {
            long started = System.currentTimeMillis();
            String[] paths = {"/config", "/app", "/session"};
            GitHub.Resp best = null;
            Exception lastError = null;
            for (String path : paths) {
                try {
                    GitHub.Resp r = GitHub.absoluteBasic(base + path, "GET", user, pass, null);
                    best = r;
                    if (r.ok()) break;
                    if (r.code == 401 || r.code == 403) break;
                } catch (Exception e) {
                    lastError = e;
                }
            }
            final long ms = System.currentTimeMillis() - started;
            final GitHub.Resp result = best;
            final Exception error = lastError;
            runOnUiThread(() -> {
                if (result != null && result.ok()) {
                    setServerState(ST_ONLINE, base, ms);
                    if (announce) toast("OpenCode server ONLINE");
                    refreshModels(false);
                } else if (result != null) {
                    setServerState(ST_OFFLINE, base + " · " + httpError(result), ms);
                    if (announce) toast("Server OFFLINE · " + httpError(result));
                } else {
                    String msg = error == null ? "Cannot reach server" : error.getMessage();
                    setServerState(ST_OFFLINE, base + " · " + msg, ms);
                    if (announce) toast("OFFLINE · " + msg);
                }
            });
        });
    }

    private String hostOf(String url) {
        try {
            java.net.URL u = new java.net.URL(url);
            return u.getHost();
        } catch (Exception e) {
            return url;
        }
    }

    /* ------------------------------------------------------------- commands */

    private void handleCommand(String cmd) {
        String lower = cmd.trim().toLowerCase();
        if (lower.equals("/help")) {
            addBubble("Assistant", "Commands:\n"
                    + "/repo <name> [public]  create a repository\n"
                    + "/repos                  list latest repositories\n"
                    + "/runs <owner/repo>      recent workflow runs\n"
                    + "/help                   show this", false, true);
            return;
        }
        if (lower.startsWith("/repo ")) {
            String args = cmd.trim().substring(6).trim();
            boolean pub = args.toLowerCase().endsWith(" public");
            if (pub) args = args.substring(0, args.length() - 7).trim();
            if (args.isEmpty()) {
                addBubble("Assistant", "Usage: /repo <name> [public]", false, true);
                return;
            }
            createRepo(args, pub);
            return;
        }
        if (lower.equals("/repos")) {
            listRepos();
            return;
        }
        if (lower.startsWith("/runs ")) {
            listRuns(cmd.trim().substring(6).trim());
            return;
        }
        addBubble("Assistant", "Unknown command. Try /help", false, true);
    }

    private void newRepoPrompt() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = dp(16);
        box.setPadding(p, dp(8), p, 0);

        EditText name = new EditText(this);
        name.setHint("repository-name");
        name.setSingleLine(true);
        box.addView(name);

        android.widget.CheckBox priv = new android.widget.CheckBox(this);
        priv.setText("Private");
        priv.setChecked(true);
        box.addView(priv);

        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle("New repository")
                .setView(box)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Create", null)
                .create();
        d.setOnShowListener(x -> d.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String n = name.getText().toString().trim();
                    if (n.isEmpty()) {
                        toast("Name required");
                        return;
                    }
                    d.dismiss();
                    createRepo(n, !priv.isChecked());
                }));
        d.show();
    }

    private void createRepo(final String name, final boolean pub) {
        respond("Creating " + name + "…");
        exec.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("name", name);
                body.put("private", !pub);
                body.put("auto_init", true);
                GitHub.Resp r = GitHub.request("POST", "/user/repos", token, body.toString());
                if (r.ok()) {
                    respond("Created ✅ " + GitHub.str(new JSONObject(r.body), "html_url"));
                } else {
                    respond("Could not create: " + errorText(r));
                }
            } catch (Exception e) {
                respond("Error: " + e.getMessage());
            }
        });
    }

    private void listRepos() {
        respond("Loading repositories…");
        exec.execute(() -> {
            try {
                GitHub.Resp r = GitHub.get("/user/repos?per_page=10&sort=updated", token);
                if (!r.ok()) {
                    respond(errorText(r));
                    return;
                }
                JSONArray arr = new JSONArray(r.body);
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    sb.append(o.optBoolean("private") ? "🔒 " : "🌐 ")
                            .append(GitHub.str(o, "full_name")).append("\n");
                }
                respond(sb.toString().trim());
            } catch (Exception e) {
                respond("Error: " + e.getMessage());
            }
        });
    }

    private void listRuns(final String repo) {
        respond("Loading runs for " + repo + "…");
        exec.execute(() -> {
            try {
                GitHub.Resp r = GitHub.get("/repos/" + repo + "/actions/runs?per_page=5", token);
                if (!r.ok()) {
                    respond(errorText(r));
                    return;
                }
                JSONArray arr = new JSONObject(r.body).optJSONArray("workflow_runs");
                if (arr == null || arr.length() == 0) {
                    respond("No workflow runs.");
                    return;
                }
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    String status = GitHub.str(o, "conclusion");
                    if (status.isEmpty()) status = GitHub.str(o, "status");
                    sb.append("• ").append(GitHub.str(o, "display_title"))
                            .append(" — ").append(status).append("\n");
                }
                respond(sb.toString().trim());
            } catch (Exception e) {
                respond("Error: " + e.getMessage());
            }
        });
    }

    private void respond(final String text) {
        runOnUiThread(() -> addBubble("Assistant", text, false, true));
    }

    /* ------------------------------------------------------------- provider */

    private void providerDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = dp(16);
        box.setPadding(p, dp(8), p, dp(4));

        box.addView(section("OpenAI-compatible API"));
        box.addView(hint("GitHub Models by default; any compatible endpoint works."));

        EditText url = field("Chat completions URL", prefs.getString("ai_url", MODELS_URL), false);
        box.addView(url);
        box.addView(presets(url));

        EditText key = field("API key (blank = GitHub token)",
                Secret.get(this, prefs, "ai_key"), true);
        box.addView(key);

        EditText model = field("Model id", storedModel(), false);
        box.addView(model);

        box.addView(section("OpenCode server (PC / LAN)"));
        box.addView(hint("Real `opencode serve` over HTTP. The Android APK cannot run "
                + "the Node CLI itself, so the app connects to your server."));

        EditText ocUrl = field("http://192.168.1.5:4096", prefs.getString("oc_url", ""), false);
        ocUrl.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        box.addView(ocUrl);

        EditText ocUser = field("Username (default opencode)",
                prefs.getString("oc_user", "opencode"), false);
        box.addView(ocUser);

        EditText ocPass = field("Server password", Secret.get(this, prefs, "oc_pass"), true);
        box.addView(ocPass);

        TextView reset = text("↻ Reset server session", 11, ACCENT, true);
        reset.setPadding(0, dp(8), 0, dp(2));
        reset.setOnClickListener(v -> {
            prefs.edit().remove("oc_session_id").apply();
            toast("Next message starts a new OpenCode session");
        });
        box.addView(reset);

        TextView help = text("Start it with:\nOPENCODE_SERVER_PASSWORD=pass opencode serve "
                + "--hostname 0.0.0.0 --port 4096\n"
                + "Leave the URL empty to use the API above.", 11, MUTED, false);
        help.setPadding(0, dp(8), 0, dp(4));
        box.addView(help);

        ScrollView sc = new ScrollView(this);
        sc.addView(box);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("AI provider")
                .setView(sc)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", null)
                .setNeutralButton("Save + load models", null)
                .create();
        dialog.setOnShowListener(d -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                saveProvider(url, key, model, ocUrl, ocUser, ocPass, false);
                dialog.dismiss();
            });
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                saveProvider(url, key, model, ocUrl, ocUser, ocPass, true);
                dialog.dismiss();
            });
        });
        dialog.show();
    }

    private EditText field(String hint, String value, boolean secret) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(value);
        e.setTextSize(12);
        e.setSingleLine(true);
        if (secret) {
            e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(5);
        e.setLayoutParams(lp);
        return e;
    }

    private TextView hint(String s) {
        TextView t = text(s, 11, MUTED, false);
        t.setPadding(0, dp(2), 0, dp(2));
        return t;
    }

    /** One-tap real endpoints; the URL field stays fully editable. */
    private View presets(final EditText url) {
        HorizontalScrollView h = new HorizontalScrollView(this);
        h.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        String[][] list = {
                {"GitHub Models", MODELS_URL},
                {"OpenAI", "https://api.openai.com/v1/chat/completions"},
                {"OpenRouter", "https://openrouter.ai/api/v1/chat/completions"},
                {"Groq", "https://api.groq.com/openai/v1/chat/completions"},
                {"Ollama LAN", "http://192.168.1.5:11434/v1/chat/completions"}
        };
        for (String[] p : list) {
            TextView chip = text(p[0], 11, ACCENT, true);
            chip.setBackground(ui.pill(ui.accentSoft, 9, 0));
            chip.setPadding(dp(10), dp(6), dp(10), dp(6));
            chip.setOnClickListener(v -> url.setText(p[1]));
            Ui.pressable(chip);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(6);
            row.addView(chip, lp);
        }
        h.addView(row);
        return h;
    }

    private void saveProvider(EditText url, EditText key, EditText model,
                              EditText ocUrl, EditText ocUser, EditText ocPass,
                              boolean loadModels) {
        String oldOc = prefs.getString("oc_url", "");
        String newOc = ocUrl.getText().toString().trim();
        String oldAiUrl = prefs.getString("ai_url", MODELS_URL);
        String newAiUrl = url.getText().toString().trim();
        String newModel = model.getText().toString().trim();

        boolean oldOcActive = !oldOc.trim().isEmpty();
        boolean newOcActive = !newOc.isEmpty();
        String oldBackendModel = oldOcActive
                ? prefs.getString("oc_model", "") : prefs.getString("ai_model", "");
        if (oldOcActive != newOcActive && newModel.equals(oldBackendModel)) {
            newModel = ""; // do not carry a model id across backends
        }

        SharedPreferences.Editor e = prefs.edit()
                .putString("ai_url", newAiUrl)
                .putString("oc_url", newOc)
                .putString("oc_user", ocUser.getText().toString().trim());
        if (newOcActive) e.putBoolean("oc_enabled", true);
        if (!newAiUrl.equals(oldAiUrl)) {
            e.remove("ai_models");
        }
        if (!newOc.equals(oldOc)) {
            e.remove("oc_session_id").remove("oc_models");
        }
        if (newOcActive) e.putString("oc_model", newModel);
        else e.putString("ai_model", newModel);
        e.apply();
        Secret.put(this, prefs, "ai_key", key.getText().toString().trim());
        Secret.put(this, prefs, "oc_pass", ocPass.getText().toString().trim());

        if (newOc.isEmpty()) {
            setServerState(ST_UNCONFIGURED, "", 0);
        } else {
            setServerState(ST_CHECKING, newOc, 0);
            if (!newOc.equals(oldOc)) checkServer(false);
        }
        setModelChoices(newModel);
        toast(newOc.isEmpty()
                ? "Saved · API mode"
                : "Saved · OpenCode " + (loadModels ? "models loading…" : "configured"));
        if (loadModels) refreshModels(true);
    }

    private TextView section(String label) {
        TextView t = text(label, 12, ACCENT, true);
        t.setPadding(0, dp(12), 0, dp(2));
        return t;
    }

    /* -------------------------------------------------------------- bubbles */

    private final class Bubble {
        final LinearLayout content;
        TextView streamView;
        TextView typingView;
        Runnable typingTask;

        Bubble(LinearLayout content) {
            this.content = content;
        }

        void startTyping() {
            typingView = text("●", 12, MUTED, false);
            typingView.setLetterSpacing(0.25f);
            typingView.setPadding(0, dp(2), 0, dp(2));
            content.addView(typingView);
            typingTask = new Runnable() {
                int step = 1;

                @Override
                public void run() {
                    if (typingView == null) return;
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < step; i++) sb.append('●');
                    typingView.setText(sb.toString());
                    step = step % 3 + 1;
                    uiHandler.postDelayed(this, 380);
                }
            };
            uiHandler.post(typingTask);
        }

        void stopTyping() {
            if (typingTask != null) {
                uiHandler.removeCallbacks(typingTask);
                typingTask = null;
            }
            if (typingView != null) {
                content.removeView(typingView);
                typingView = null;
            }
        }

        void stream(String full) {
            if (streamView == null) {
                stopTyping();
                streamView = text("", 14, TEXT, false);
                streamView.setTextIsSelectable(true);
                streamView.setLineSpacing(dp(2), 1f);
                content.addView(streamView);
            }
            streamView.setText(full);
        }

        void setMarkdown(String md) {
            stopTyping();
            content.removeAllViews();
            streamView = null;
            Markdown.render(ChatActivity.this, ui, md, content);
        }

        void setError(String message, Runnable retry) {
            stopTyping();
            content.removeAllViews();
            streamView = null;
            TextView err = text(message, 13, ui.red, false);
            err.setTextIsSelectable(true);
            content.addView(err);
            TextView again = text("Retry", 12, ACCENT, true);
            again.setPadding(0, dp(10), 0, dp(2));
            again.setOnClickListener(v -> retry.run());
            Ui.pressable(again);
            content.addView(again);
        }
    }

    private Bubble addBubble(String who, String text, boolean mine, boolean save) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(mine ? Gravity.END : Gravity.START);

        LinearLayout bubble = new LinearLayout(this);
        bubble.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable g = new GradientDrawable();
        g.setColor(mine ? USER_BG : SURFACE);
        g.setCornerRadius(dp(16));
        g.setStroke(dp(1), mine ? (ui.dark ? 0xFF1F6FEB : 0xFFB6E3FF) : BORDER);
        bubble.setBackground(g);
        int p = dp(11);
        bubble.setPadding(p, dp(9), p, p);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = text(who, 10, mine ? ACCENT : MUTED, true);
        head.addView(name, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView time = text(new SimpleDateFormat("HH:mm", Locale.getDefault())
                .format(new Date()), 9, MUTED, false);
        head.addView(time);
        bubble.addView(head);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(3);
        bubble.addView(content, clp);

        Bubble b = new Bubble(content);
        if (mine) {
            TextView body = text(text, 14, TEXT, false);
            body.setTextIsSelectable(true);
            body.setLineSpacing(dp(2), 1f);
            content.addView(body);
        } else if (text != null && !text.isEmpty()) {
            Markdown.render(this, ui, text, content);
        }

        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.bottomMargin = dp(9);
        blp.leftMargin = dp(4);
        blp.rightMargin = dp(4);
        row.addView(bubble, blp);

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        messages.addView(row, rowLp);

        row.setAlpha(0f);
        row.setTranslationY(dp(10));
        row.animate().alpha(1f).translationY(0f)
                .setDuration(210)
                .setInterpolator(new android.view.animation.DecelerateInterpolator())
                .start();
        scrollToBottom(false);

        if (save) {
            try {
                JSONObject m = new JSONObject();
                m.put("role", mine ? "user" : "assistant");
                m.put("content", text);
                history.put(m);
                JSONObject s = currentSession();
                String title = GitHub.str(s, "title");
                if (mine && (title.isEmpty() || title.equals("New chat"))) {
                    String shortTitle = text.length() > 42 ? text.substring(0, 42) + "…" : text;
                    s.put("title", shortTitle);
                    titleView.setText(shortTitle);
                }
                if (mine) s.put("model", requestModel());
                persist();
            } catch (Exception ignored) {}
        }
        return b;
    }

    /** Scrolls only when the user is already near the bottom (or when forced). */
    private void scrollToBottom(boolean force) {
        if (scroll == null) return;
        long now = System.currentTimeMillis();
        if (!force && now - lastScrollAt < 200) return;
        lastScrollAt = now;
        scroll.post(() -> {
            View child = scroll.getChildAt(0);
            if (child == null) return;
            int distance = child.getBottom() - (scroll.getHeight() + scroll.getScrollY());
            if (force || distance < dp(180)) {
                scroll.fullScroll(View.FOCUS_DOWN);
            }
        });
    }

    private String errorText(GitHub.Resp r) {
        String msg = "";
        try {
            JSONObject o = new JSONObject(r.body);
            msg = GitHub.str(o, "message");
            if (msg.isEmpty() && o.has("error")) {
                Object e = o.opt("error");
                if (e instanceof JSONObject) msg = GitHub.str((JSONObject) e, "message");
                else if (e != null) msg = String.valueOf(e);
            }
        } catch (Exception ignored) {
            msg = r.body.trim();
        }
        if (msg.isEmpty()) msg = "request failed";
        if (msg.length() > 300) msg = msg.substring(0, 300) + "…";
        String hint = "";
        if (r.code == 401 || r.code == 403) {
            hint = "\n\nTip: this token may not have Models access. Add your own "
                    + "endpoint/key in ⚙ or use a token with Models: read.";
        } else if (r.code == 429) {
            hint = "\n\nRate limit — try again in a moment.";
        }
        return "HTTP " + r.code + ": " + msg + hint;
    }

    /* -------------------------------------------------------------- helpers */

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(BORDER);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        return v;
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s == null ? "" : s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private LinearLayout.LayoutParams weight(float w, int leftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, w);
        lp.leftMargin = leftMargin;
        return lp;
    }
}
