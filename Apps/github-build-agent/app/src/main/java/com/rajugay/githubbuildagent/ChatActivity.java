package com.rajugay.githubbuildagent;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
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
 * Chat screen with a side rail of shortcuts. Talks to GitHub Models using the
 * signed-in GitHub token (no extra API key needed).
 */
public class ChatActivity extends Activity {

    private static final int BG = 0xFFFFFFFF, TEXT = 0xFF1F2328, MUTED = 0xFF656D76,
            BORDER = 0xFFD0D7DE, ACCENT = 0xFF0969DA, SOFT = 0xFFF6F8FA,
            USER_BG = 0xFFDDF4FF, RED = 0xFFCF222E;
    private static final String MODELS_URL = "https://models.github.ai/inference/chat/completions";
    private static final String SYSTEM_PROMPT =
            "You are a concise coding assistant inside an Android app. "
                    + "Help with Android builds, GitHub, and general programming. "
                    + "Prefer short, actionable answers.";

    private SharedPreferences prefs;
    private String token;
    private final ExecutorService exec = Executors.newSingleThreadExecutor();

    private LinearLayout messages;
    private ScrollView scroll;
    private EditText input;
    private ProgressBar spinner;
    private Spinner modelSpinner;

    private final JSONArray history = new JSONArray();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("agent", MODE_PRIVATE);
        token = prefs.getString("token", "");

        Window w = getWindow();
        w.setStatusBarColor(BG);
        w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        root.addView(topBar());
        root.addView(divider());

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(body, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        body.addView(sideRail());

        LinearLayout chat = new LinearLayout(this);
        chat.setOrientation(LinearLayout.VERTICAL);
        body.addView(chat, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f));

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

        setContentView(root);

        addBubble("Assistant", "Hi! Main GitHub Models se connected hoon. "
                + "Android build, GitHub ya coding ka kuch bhi poocho.\n\n"
                + "Side ke buttons se Repos, Builder aur Terminal khul jaate hain.",
                false);

        if (token.isEmpty()) {
            addBubble("Assistant", "Pehle Builder tab me GitHub login karo, "
                    + "phir chat yahan kaam karega.", false);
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
        bar.setPadding(dp(8), dp(8), dp(8), dp(8));

        TextView back = text("‹", 30, ACCENT, false);
        back.setPadding(dp(10), 0, dp(12), dp(2));
        back.setOnClickListener(v -> finish());
        bar.addView(back);

        TextView title = text("Chat", 18, TEXT, true);
        bar.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        spinner = new ProgressBar(this);
        spinner.setIndeterminate(true);
        spinner.setVisibility(View.GONE);
        bar.addView(spinner, new LinearLayout.LayoutParams(dp(22), dp(22)));

        TextView clear = text("Clear", 13, ACCENT, true);
        clear.setPadding(dp(12), dp(6), dp(8), dp(6));
        clear.setOnClickListener(v -> {
            while (history.length() > 0) history.remove(0);
            messages.removeAllViews();
            addBubble("Assistant", "Chat cleared.", false);
        });
        bar.addView(clear);
        return bar;
    }

    private View sideRail() {
        LinearLayout rail = new LinearLayout(this);
        rail.setOrientation(LinearLayout.VERTICAL);
        rail.setBackgroundColor(SOFT);
        rail.setPadding(dp(4), dp(10), dp(4), dp(10));
        rail.setLayoutParams(new LinearLayout.LayoutParams(dp(76),
                ViewGroup.LayoutParams.MATCH_PARENT));

        rail.addView(railItem("Chat", true, () -> {}));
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
        t.setPadding(dp(4), dp(12), dp(4), dp(12));
        t.setOnClickListener(v -> r.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        t.setLayoutParams(lp);
        return t;
    }

    private View modelRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(6), dp(12), dp(6));

        row.addView(text("Model", 11, MUTED, false), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        modelSpinner = new Spinner(this);
        String[] models = {"openai/gpt-4o-mini", "openai/gpt-4.1-mini", "meta/Llama-3.3-70B-Instruct"};
        ArrayAdapter<String> ad = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, models);
        modelSpinner.setAdapter(ad);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(8);
        row.addView(modelSpinner, lp);
        return row;
    }

    private View inputRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8), dp(8), dp(8), dp(8));

        input = new EditText(this);
        input.setHint("Ask anything…");
        input.setTextSize(14);
        input.setTextColor(TEXT);
        input.setHintTextColor(MUTED);
        input.setBackground(inputBg());
        input.setPadding(dp(12), dp(8), dp(12), dp(8));
        input.setMaxLines(4);
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEND);
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
                send();
                return true;
            }
            return false;
        });
        row.addView(input, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView send = text("Send", 13, 0xFFFFFFFF, true);
        GradientDrawable g = new GradientDrawable();
        g.setColor(ACCENT);
        g.setCornerRadius(dp(8));
        send.setBackground(g);
        send.setPadding(dp(14), dp(10), dp(14), dp(10));
        send.setOnClickListener(v -> send());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(8);
        row.addView(send, lp);
        return row;
    }

    private void send() {
        String text = input.getText().toString().trim();
        if (text.isEmpty()) return;
        if (token.isEmpty()) {
            toast("Login on the Builder tab first");
            return;
        }
        input.setText("");

        if (text.startsWith("/")) {
            addBubble("You", text, true);
            handleCommand(text);
            return;
        }

        addBubble("You", text, true);
        spinner.setVisibility(View.VISIBLE);

        try {
            history.put(new JSONObject().put("role", "user").put("content", text));
        } catch (Exception ignored) {}

        final String model = String.valueOf(modelSpinner.getSelectedItem());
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

                GitHub.Resp r = GitHub.absolute(MODELS_URL, "POST", token, req.toString());
                String replyText;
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
                final String reply = replyText;
                runOnUiThread(() -> {
                    spinner.setVisibility(View.GONE);
                    addBubble("Assistant", reply, false);
                });
                if (r.ok() && !reply.isEmpty()) {
                    try {
                        history.put(new JSONObject().put("role", "assistant").put("content", reply));
                    } catch (Exception ignored) {}
                }
            } catch (Exception e) {
                runOnUiThread(() -> {
                    spinner.setVisibility(View.GONE);
                    addBubble("Assistant", "Network error: " + e.getMessage(), false);
                });
            }
        });
    }

    /* --------------------------------------------------- quick GitHub actions */

    private void handleCommand(String cmd) {
        String lower = cmd.trim().toLowerCase();
        if (lower.equals("/help")) {
            addBubble("Assistant", "Commands:\n"
                    + "/repo <name> [public]  create a repository\n"
                    + "/repos                  list latest repositories\n"
                    + "/runs <owner/repo>      recent workflow runs\n"
                    + "/help                   show this", false);
            return;
        }
        if (lower.startsWith("/repo ")) {
            String args = cmd.trim().substring(6).trim();
            boolean pub = args.toLowerCase().endsWith(" public");
            if (pub) args = args.substring(0, args.length() - 7).trim();
            if (args.isEmpty()) {
                addBubble("Assistant", "Usage: /repo <name> [public]", false);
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
        addBubble("Assistant", "Unknown command. Try /help", false);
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
        runOnUiThread(() -> addBubble("Assistant", text, false));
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
            hint = "\n\nTip: is token me GitHub Models access nahi hai. "
                    + "Naya fine-grained token banao with 'Models: read' permission.";
        } else if (r.code == 429) {
            hint = "\n\nRate limit — thodi der baad try karo.";
        }
        return "HTTP " + r.code + ": " + msg + hint;
    }

    private void addBubble(String who, String text, boolean mine) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(mine ? Gravity.END : Gravity.START);

        LinearLayout bubble = new LinearLayout(this);
        bubble.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable g = new GradientDrawable();
        g.setColor(mine ? USER_BG : SOFT);
        g.setCornerRadius(dp(12));
        if (!mine) g.setStroke(dp(1), BORDER);
        bubble.setBackground(g);
        int p = dp(10);
        bubble.setPadding(p, p, p, p);

        TextView label = text(who, 10, mine ? ACCENT : MUTED, true);
        bubble.addView(label);
        TextView body = text(text, 14, TEXT, false);
        body.setTextIsSelectable(true);
        body.setPadding(0, dp(4), 0, 0);
        bubble.addView(body);

        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.bottomMargin = dp(8);
        blp.leftMargin = dp(6);
        blp.rightMargin = dp(6);
        bubble.setLayoutParams(blp);
        row.addView(bubble, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        messages.addView(row);
        messages.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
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

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
