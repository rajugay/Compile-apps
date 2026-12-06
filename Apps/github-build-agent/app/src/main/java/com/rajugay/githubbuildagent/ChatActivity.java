package com.rajugay.githubbuildagent;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.ArrayAdapter;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Chat UI with sessions and a side rail. Default provider is GitHub Models
 * (the GitHub login token is enough); any OpenAI-compatible endpoint can be
 * configured in Settings.
 */
public class ChatActivity extends Activity {

    private int BG, TEXT, MUTED, BORDER, ACCENT, SOFT, USER_BG;
    private static final String MODELS_URL =
            "https://models.github.ai/inference/chat/completions";
    private static final String SYSTEM_PROMPT =
            "You are a concise coding assistant inside an Android app. "
                    + "Help with Android builds, GitHub, and general programming. "
                    + "Prefer short, actionable answers.";

    private SharedPreferences prefs;
    private String token;
    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private Ui ui;

    private LinearLayout messages;
    private ScrollView scroll;
    private EditText input;
    private ProgressBar spinner;
    private Spinner modelSpinner;
    private View navBar;
    private long lastScrollAt;
    private long lastDeltaAt;

    private final JSONArray history = new JSONArray();
    private JSONArray sessions = new JSONArray();
    private int sessionIndex = 0;
    private TextView titleView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("agent", MODE_PRIVATE);
        token = prefs.getString("token", "");
        Ui.theme(this);
        ui = Ui.of(this);
        BG = ui.bg; TEXT = ui.text; MUTED = ui.muted; BORDER = ui.border;
        ACCENT = ui.accent; SOFT = ui.soft; USER_BG = ui.userBg;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.addView(topBar());
        root.addView(divider());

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
        navBar = ui.bottomNav(this, "ai");
        root.addView(navBar);

        setContentView(root);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        root.setFocusableInTouchMode(true);
        root.requestFocus();
        input.clearFocus();
        input.setShowSoftInputOnFocus(false);

        loadSessions();
        renderCurrent();

        if (getIntent().getBooleanExtra("open_provider", false)) {
            messages.post(this::providerDialog);
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        exec.shutdownNow();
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
            s.put("model", prefs.getString("ai_model", modelList()[0]));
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
        while (history.length() > 0) history.remove(0);

        JSONObject s = currentSession();
        String title = GitHub.str(s, "title");
        titleView.setText(title.isEmpty() ? "New chat" : title);
        String model = GitHub.str(s, "model");
        if (!model.isEmpty()) selectModel(model);

        JSONArray saved = s.optJSONArray("messages");
        if (saved == null || saved.length() == 0) {
            addBubble("Assistant", "AI ready. Default provider GitHub Models hai; ⚙ me apna OpenCode server URL daalo to literal opencode chalta hai. "
                    + "Coding, GitHub ya Android build ka kuch bhi poocho.\n\n"
                    + "Slash commands: /repo <name> [public], /repos, /runs <owner/repo>, /help",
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
        bar.setPadding(dp(8), dp(8), dp(8), dp(8));

        TextView menu = text("☰", 20, ACCENT, false);
        menu.setPadding(dp(10), 0, dp(10), dp(2));
        menu.setOnClickListener(v -> openSessions());
        bar.addView(menu);

        titleView = text(prefs.getString("oc_url", "").trim().isEmpty() ? "AI chat" : "opencode",
                17, TEXT, true);
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        bar.addView(titleView, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        spinner = new ProgressBar(this);
        spinner.setIndeterminate(true);
        spinner.setVisibility(View.GONE);
        bar.addView(spinner, new LinearLayout.LayoutParams(dp(20), dp(20)));

        TextView plus = text("+", 21, MUTED, false);
        plus.setPadding(dp(10), 0, dp(4), dp(2));
        plus.setOnClickListener(v -> {
            persist();
            newSession(true);
            renderCurrent();
        });
        bar.addView(plus);

        TextView settings = text("⚙", 17, MUTED, false);
        settings.setPadding(dp(10), dp(4), dp(8), dp(4));
        settings.setOnClickListener(v -> providerDialog());
        bar.addView(settings);
        return bar;
    }

    private View sideRail() {
        LinearLayout rail = new LinearLayout(this);
        rail.setOrientation(LinearLayout.VERTICAL);
        rail.setBackgroundColor(SOFT);
        rail.setPadding(dp(4), dp(10), dp(4), dp(10));
        rail.setLayoutParams(new LinearLayout.LayoutParams(dp(76),
                ViewGroup.LayoutParams.MATCH_PARENT));

        rail.addView(railItem("New", false, () -> {
            persist();
            newSession(true);
            renderCurrent();
        }));
        rail.addView(railItem("+Repo", false, this::newRepoPrompt));
        rail.addView(railItem("Repos", false,
                () -> startActivity(new Intent(this, GitHubActivity.class))));
        rail.addView(railItem("Build", false, () -> {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            i.putExtra("no_auto_github", true);
            startActivity(i);
        }));
        rail.addView(railItem("Term", false,
                () -> startActivity(new Intent(this, TerminalActivity.class))));
        return rail;
    }

    private TextView railItem(String label, boolean active, Runnable r) {
        TextView t = text(label, 12, active ? 0xFFFFFFFF : TEXT, true);
        GradientDrawable g = new GradientDrawable();
        g.setColor(active ? ACCENT : 0x00000000);
        g.setCornerRadius(dp(8));
        t.setBackground(g);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(4), dp(11), dp(4), dp(11));
        t.setOnClickListener(v -> r.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(7);
        t.setLayoutParams(lp);
        return t;
    }

    private View modelRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(6), dp(12), dp(6));

        row.addView(text("Model", 11, MUTED, false));

        modelSpinner = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_dropdown_item, modelList()) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView v = (TextView) super.getView(position, convertView, parent);
                v.setTextColor(TEXT);
                v.setTextSize(13);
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
        modelSpinner.setAdapter(ad);
        modelSpinner.setPadding(0, 0, 0, 0);
        modelSpinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            public void onItemSelected(android.widget.AdapterView<?> parent, View view,
                                       int position, long id) {
                prefs.edit().putString("ai_model",
                        String.valueOf(parent.getItemAtPosition(position))).apply();
            }

            public void onNothingSelected(android.widget.AdapterView<?> parent) {}
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(8);
        row.addView(modelSpinner, lp);
        return row;
    }

    private String[] modelList() {
        return new String[]{"openai/gpt-4o-mini", "openai/gpt-4.1-mini",
                "meta/Llama-3.3-70B-Instruct"};
    }

    private void selectModel(String model) {
        if (modelSpinner == null) return;
        String[] list = modelList();
        for (int i = 0; i < list.length; i++) {
            if (list[i].equals(model)) {
                modelSpinner.setSelection(i);
                return;
            }
        }
    }

    private View inputRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8), dp(8), dp(8), dp(8));

        input = new EditText(this);
        input.setHint("Message opencode…");
        input.setTextSize(14);
        input.setTextColor(TEXT);
        input.setHintTextColor(MUTED);
        input.setBackground(inputBg());
        input.setPadding(dp(12), dp(8), dp(12), dp(8));
        input.setMaxLines(4);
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
        boolean ocMode = !prefs.getString("oc_url", "").trim().isEmpty();
        boolean hasKey = !token.isEmpty() || !prefs.getString("ai_key", "").trim().isEmpty();
        if (!text.startsWith("/") && !hasKey && !ocMode) {
            toast("Add a GitHub token or an API key in ⚙ first");
            return;
        }
        input.setText("");

        if (text.startsWith("/")) {
            addBubble("You", text, true, true);
            handleCommand(text);
            return;
        }

        addBubble("You", text, true, true);

        if (!prefs.getString("oc_url", "").trim().isEmpty()) {
            sendOpenCode(text);
            return;
        }

        spinner.setVisibility(View.VISIBLE);
        final TextView bubble = addBubble("Assistant", "…", false, false);

        final String model = prefs.getString("ai_model",
                String.valueOf(modelSpinner.getSelectedItem()));
        exec.execute(() -> {
            try {
                JSONArray msgs = new JSONArray();
                msgs.put(new JSONObject().put("role", "system").put("content", SYSTEM_PROMPT));
                int start = Math.max(0, history.length() - 16);
                for (int i = start; i < history.length(); i++) {
                    msgs.put(history.getJSONObject(i));
                }
                JSONObject req = new JSONObject();
                req.put("model", model);
                req.put("messages", msgs);
                req.put("max_tokens", 900);
                req.put("stream", true);

                String endpoint = prefs.getString("ai_url", MODELS_URL);
                String key = prefs.getString("ai_key", "");
                if (key.isEmpty()) key = token;

                String replyText = null;

                // 1) Streaming request (OpenAI-compatible SSE).
                GitHub.StreamResult sr = null;
                try {
                    sr = GitHub.streamPost(endpoint, key, req.toString(), full -> runOnUiThread(() -> {
                        long now = System.currentTimeMillis();
                        if (now - lastDeltaAt < 90) return;
                        lastDeltaAt = now;
                        bubble.setText(full);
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
                        String parsed;
                        try {
                            parsed = new JSONObject(r.body).getJSONArray("choices")
                                    .getJSONObject(0).getJSONObject("message")
                                    .getString("content");
                        } catch (Exception e) {
                            parsed = r.body.trim();
                        }
                        replyText = parsed;
                    } else {
                        replyText = errorText(r);
                    }
                }

                final String reply = replyText;
                runOnUiThread(() -> {
                    spinner.setVisibility(View.GONE);
                    bubble.setText(reply);
                    saveAssistant(reply);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    spinner.setVisibility(View.GONE);
                    bubble.setText("Network error: " + e.getMessage());
                    saveAssistant("Network error: " + e.getMessage());
                });
            }
        });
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

    /** Literal OpenCode: POST /session then /session/:id/message on the user's server. */
    private void sendOpenCode(final String text) {
        spinner.setVisibility(View.VISIBLE);
        exec.execute(() -> {
            try {
                String base = prefs.getString("oc_url", "").trim();
                while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
                String user = prefs.getString("oc_user", "opencode").trim();
                if (user.isEmpty()) user = "opencode";
                String pass = prefs.getString("oc_pass", "");

                JSONObject body = new JSONObject();
                JSONArray parts = new JSONArray();
                parts.put(new JSONObject().put("type", "text").put("text", text));
                body.put("parts", parts);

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
                if (!r.ok()) throw new RuntimeException(httpError(r));

                String reply = extractParts(r.body);
                if (reply.isEmpty()) reply = "(empty reply)";
                final String out = reply;
                runOnUiThread(() -> {
                    spinner.setVisibility(View.GONE);
                    addBubble("Assistant", out, false, true);
                });
            } catch (Exception e) {
                final String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                runOnUiThread(() -> {
                    spinner.setVisibility(View.GONE);
                    addBubble("Assistant", "OpenCode server error: " + msg, false, true);
                });
            }
        });
    }

    private String extractParts(String body) {
        try {
            JSONObject o = new JSONObject(body);
            JSONArray parts = o.optJSONArray("parts");
            if (parts == null) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.length(); i++) {
                JSONObject p = parts.getJSONObject(i);
                if ("text".equals(GitHub.str(p, "type"))) {
                    String t = GitHub.str(p, "text");
                    if (!t.isEmpty()) {
                        if (sb.length() > 0) sb.append("\n");
                        sb.append(t);
                    }
                }
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private String httpError(GitHub.Resp r) {
        String msg = "";
        try {
            msg = GitHub.str(new JSONObject(r.body), "message");
        } catch (Exception ignored) {}
        if (msg.isEmpty()) msg = r.body.trim();
        if (msg.length() > 200) msg = msg.substring(0, 200) + "…";
        String hint = r.code == 401
                ? " (password galat hai?)"
                : r.code == 404 ? " (URL/galat path?)" : "";
        return "HTTP " + r.code + hint + (msg.isEmpty() ? "" : " · " + msg);
    }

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

    private void providerDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = dp(16);
        box.setPadding(p, dp(8), p, dp(8));

        box.addView(section("GitHub Models / OpenAI-compatible"));

        EditText url = new EditText(this);
        url.setHint("Chat completions URL");
        url.setText(prefs.getString("ai_url", MODELS_URL));
        url.setTextSize(12);
        box.addView(url);

        EditText key = new EditText(this);
        key.setHint("API key (blank = GitHub token)");
        key.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        key.setText(prefs.getString("ai_key", ""));
        key.setTextSize(12);
        box.addView(key);

        EditText model = new EditText(this);
        model.setHint("Model id");
        model.setText(prefs.getString("ai_model", modelList()[0]));
        model.setTextSize(12);
        box.addView(model);

        box.addView(section("OpenCode server (literal opencode)"));

        EditText ocUrl = new EditText(this);
        ocUrl.setHint("http://192.168.1.5:4096");
        ocUrl.setText(prefs.getString("oc_url", ""));
        ocUrl.setTextSize(12);
        ocUrl.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        box.addView(ocUrl);

        EditText ocUser = new EditText(this);
        ocUser.setHint("username (default opencode)");
        ocUser.setText(prefs.getString("oc_user", "opencode"));
        ocUser.setTextSize(12);
        box.addView(ocUser);

        EditText ocPass = new EditText(this);
        ocPass.setHint("server password");
        ocPass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        ocPass.setText(prefs.getString("oc_pass", ""));
        ocPass.setTextSize(12);
        box.addView(ocPass);

        TextView help = text("PC pe chalao:  OPENCODE_SERVER_PASSWORD=pass opencode serve "
                + "--hostname 0.0.0.0 --port 4096\n"
                + "URL bharte hi chat seedha us server se baat karegi. Khali chhodo to "
                + "upar wala API use hoga.", 11, MUTED, false);
        help.setPadding(0, dp(6), 0, 0);
        box.addView(help);

        ScrollView sc = new ScrollView(this);
        sc.addView(box);

        new AlertDialog.Builder(this)
                .setTitle("AI provider")
                .setView(sc)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", (d, w) -> {
                    String oldOc = prefs.getString("oc_url", "");
                    String newOc = ocUrl.getText().toString().trim();
                    prefs.edit()
                            .putString("ai_url", url.getText().toString().trim())
                            .putString("ai_key", key.getText().toString().trim())
                            .putString("ai_model", model.getText().toString().trim())
                            .putString("oc_url", newOc)
                            .putString("oc_user", ocUser.getText().toString().trim())
                            .putString("oc_pass", ocPass.getText().toString().trim())
                            .apply();
                    if (!newOc.equals(oldOc)) {
                        prefs.edit().remove("oc_session_id").apply();
                    }
                    selectModel(model.getText().toString().trim());
                    toast(newOc.isEmpty() ? "Saved" : "OpenCode server saved");
                })
                .show();
    }

    private TextView section(String label) {
        TextView t = text(label, 12, ACCENT, true);
        t.setPadding(0, dp(12), 0, dp(2));
        return t;
    }

    /* -------------------------------------------------------------- bubbles */

    private TextView addBubble(String who, String text, boolean mine, boolean save) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(mine ? Gravity.END : Gravity.START);

        LinearLayout bubble = new LinearLayout(this);
        bubble.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable g = new GradientDrawable();
        g.setColor(mine ? USER_BG : ui.surface);
        g.setCornerRadius(dp(14));
        g.setStroke(dp(1), mine ? (ui.dark ? 0xFF1F6FEB : 0xFFB6E3FF) : BORDER);
        bubble.setBackground(g);
        int p = dp(10);
        bubble.setPadding(p, p, p, p);

        bubble.addView(text(who, 10, mine ? ACCENT : MUTED, true));
        TextView body = text(text, 14, TEXT, false);
        body.setTextIsSelectable(true);
        body.setPadding(0, dp(4), 0, 0);
        bubble.addView(body);

        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.bottomMargin = dp(8);
        blp.leftMargin = dp(4);
        blp.rightMargin = dp(4);
        bubble.setLayoutParams(blp);
        row.addView(bubble, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        messages.addView(row);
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
                s.put("model", prefs.getString("ai_model",
                        String.valueOf(modelSpinner.getSelectedItem())));
                persist();
            } catch (Exception ignored) {}
        }
        return body;
    }

    /** Scrolls only when the user is already near the bottom (or when forced). */
    private void scrollToBottom(boolean force) {
        if (scroll == null) return;
        long now = System.currentTimeMillis();
        if (!force && now - lastScrollAt < 220) return;
        lastScrollAt = now;
        scroll.post(() -> {
            View child = scroll.getChildAt(0);
            if (child == null) return;
            int distance = child.getBottom() - (scroll.getHeight() + scroll.getScrollY());
            if (force || distance < dp(160)) {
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
            hint = "\n\nTip: is token me Models access nahi hai. ⚙ me apna endpoint/key "
                    + "daal sakte ho, ya fine-grained token with 'Models: read' banao.";
        } else if (r.code == 429) {
            hint = "\n\nRate limit — thodi der baad try karo.";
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

    private GradientDrawable inputBg() {
        return ui.inputBg();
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
}
