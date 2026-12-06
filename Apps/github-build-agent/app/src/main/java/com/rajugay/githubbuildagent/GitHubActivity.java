package com.rajugay.githubbuildagent;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Light-theme GitHub browser: profile, repositories, code, Actions, issues,
 * pull requests and commits. Uses only the Android framework + org.json.
 */
public class GitHubActivity extends Activity {

    private int BG, TEXT, MUTED, BORDER, ACCENT, GREEN, RED, AMBER, SOFT;
    private Ui ui;

    private SharedPreferences prefs;
    private String token;
    private String login;

    private final ExecutorService exec = Executors.newFixedThreadPool(3);

    private LinearLayout content;
    private ScrollView scroll;
    private TextView titleView;
    private TextView backView;
    private ProgressBar spinner;
    private Runnable backAction;

    private final List<Repo> allRepos = new ArrayList<>();
    private LinearLayout repoListHost;
    private EditText search;

    /* ------------------------------------------------------------ lifecycle */

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("agent", MODE_PRIVATE);
        token = prefs.getString("token", "");
        login = prefs.getString("login", "");
        Ui.theme(this);
        ui = Ui.of(this);
        BG = ui.bg; TEXT = ui.text; MUTED = ui.muted; BORDER = ui.border;
        ACCENT = ui.accent; GREEN = ui.green; RED = ui.red; AMBER = ui.amber;
        SOFT = ui.soft;

        LinearLayout root = new Ui.SwipeRoot(this, "github");
        root.setBackgroundColor(BG);
        root.setFitsSystemWindows(true);

        root.addView(buildTopBar());
        root.addView(buildDivider());

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BG);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int p = dp(16);
        content.setPadding(p, p, p, dp(28));
        scroll.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(buildDivider());
        root.addView(ui.bottomNav(this, "github"));

        setContentView(root);

        if (token.isEmpty()) {
            showLoginNeeded();
        } else {
            showHome();
        }
    }

    @Override
    public void onBackPressed() {
        if (backAction != null) {
            backAction.run();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        String t = prefs.getString("token", "");
        if (!t.equals(token)) {
            token = t;
            login = prefs.getString("login", "");
            if (token.isEmpty()) showLoginNeeded(); else showHome();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        exec.shutdownNow();
    }

    /* ---------------------------------------------------------------- shell */

    private View buildTopBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(BG);
        bar.setPadding(dp(8), dp(8), dp(12), dp(8));

        backView = text("‹", 30, ACCENT, false);
        backView.setPadding(dp(10), 0, dp(12), dp(2));
        backView.setVisibility(View.GONE);
        backView.setOnClickListener(v -> {
            if (backAction != null) backAction.run();
        });
        bar.addView(backView);

        titleView = text("GitHub", 18, TEXT, true);
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        bar.addView(titleView, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        spinner = new ProgressBar(this);
        spinner.setIndeterminate(true);
        spinner.setVisibility(View.GONE);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(dp(22), dp(22));
        bar.addView(spinner, sp);

        return bar;
    }

    private View buildDivider() {
        View v = new View(this);
        v.setBackgroundColor(BORDER);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        return v;
    }

    private void setScreen(String title, Runnable back) {
        titleView.setText(title);
        backAction = back;
        backView.setVisibility(back == null ? View.GONE : View.VISIBLE);
        content.removeAllViews();
        scroll.scrollTo(0, 0);
    }

    private void busy(final boolean on) {
        runOnUiThread(() -> spinner.setVisibility(on ? View.VISIBLE : View.GONE));
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    /* ---------------------------------------------------------------- login */

    private void showLoginNeeded() {
        setScreen("GitHub", null);
        LinearLayout c = card();
        c.addView(text("Not signed in", 17, TEXT, true));
        TextView p = text("Sign in on the Projects tab first. Your token stays on this phone.",
                13, MUTED, false);
        p.setPadding(0, dp(6), 0, dp(12));
        c.addView(p);
        c.addView(action("Open Projects", true, () -> {
            Intent i = new Intent(this, MainActivity.class);
            i.putExtra("no_auto_github", true);
            startActivity(i);
        }));
        content.addView(c);
    }

    private void newRepoDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = dp(16);
        box.setPadding(p, dp(8), p, 0);

        EditText name = new EditText(this);
        name.setHint("repository-name");
        name.setSingleLine(true);
        box.addView(name);

        EditText desc = new EditText(this);
        desc.setHint("description (optional)");
        box.addView(desc);

        android.widget.CheckBox priv = new android.widget.CheckBox(this);
        priv.setText("Private");
        priv.setChecked(true);
        box.addView(priv);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("New repository")
                .setView(box)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Create", null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String repoName = name.getText().toString().trim();
                    if (repoName.isEmpty()) {
                        toast("Repository name is required");
                        return;
                    }
                    try {
                        JSONObject body = new JSONObject();
                        body.put("name", repoName);
                        body.put("private", priv.isChecked());
                        body.put("auto_init", true);
                        String description = desc.getText().toString().trim();
                        if (!description.isEmpty()) body.put("description", description);
                        callMethod("POST", "/user/repos", body.toString(), b -> {
                            dialog.dismiss();
                            toast("Repository created ✅");
                            showHome();
                        });
                    } catch (Exception e) {
                        toast("Could not build request: " + e.getMessage());
                    }
                }));
        dialog.show();
    }

    private void confirmSignOut() {
        new AlertDialog.Builder(this)
                .setTitle("Sign out?")
                .setMessage("The token and login will be removed from this phone.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Sign out", (d, w) -> {
                    prefs.edit().clear().apply();
                    token = "";
                    login = "";
                    Intent i = new Intent(this, MainActivity.class);
                    i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    startActivity(i);
                    finish();
                })
                .show();
    }

    /* ---------------------------------------------------------------- home */

    private void showHome() {
        if (token.isEmpty()) {
            showLoginNeeded();
            return;
        }
        setScreen("GitHub", null);
        allRepos.clear();

        LinearLayout profileHost = new LinearLayout(this);
        profileHost.setOrientation(LinearLayout.VERTICAL);
        content.addView(profileHost);

        LinearLayout loading = card();
        loading.addView(text("Loading your profile…", 13, MUTED, false));
        profileHost.addView(loading);

        call("/user", body -> {
            JSONObject u = new JSONObject(body);
            profileHost.removeAllViews();
            profileHost.addView(profileCard(u));
        });

        search = new EditText(this);
        search.setHint("Search your repositories");
        search.setSingleLine(true);
        search.setTextSize(14);
        search.setTextColor(TEXT);
        search.setHintTextColor(MUTED);
        search.setBackground(inputBg());
        search.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.bottomMargin = dp(12);
        content.addView(search, slp);
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {
                renderRepos(s.toString().trim().toLowerCase());
            }
            public void afterTextChanged(Editable s) {}
        });

        TextView newRepo = action("+ New repository", false, this::newRepoDialog);
        content.addView(newRepo);

        repoListHost = new LinearLayout(this);
        repoListHost.setOrientation(LinearLayout.VERTICAL);
        content.addView(repoListHost);

        LinearLayout loading2 = card();
        loading2.addView(text("Loading repositories…", 13, MUTED, false));
        repoListHost.addView(loading2);

        call("/user/repos?per_page=100&sort=updated&affiliation=owner,collaborator,organization_member",
                body -> {
                    JSONArray arr = new JSONArray(body);
                    allRepos.clear();
                    for (int i = 0; i < arr.length(); i++) {
                        allRepos.add(Repo.from(arr.getJSONObject(i)));
                    }
                    renderRepos(search.getText().toString().trim().toLowerCase());
                    if (allRepos.isEmpty()) {
                        repoListHost.addView(text("No repositories found.", 13, MUTED, false));
                    }
                });
    }

    private View profileCard(JSONObject u) {
        LinearLayout c = card();
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        ImageView avatar = new ImageView(this);
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(dp(56), dp(56));
        ap.rightMargin = dp(12);
        avatar.setLayoutParams(ap);
        avatar.setBackground(inputBg());
        row.addView(avatar);
        loadAvatar(GitHub.str(u, "avatar_url"), avatar);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        String name = GitHub.str(u, "name");
        col.addView(text(name.isEmpty() ? login : name, 18, TEXT, true));
        col.addView(text("@" + GitHub.str(u, "login"), 13, MUTED, false));
        String stats = GitHub.str(u, "public_repos") + " public repos · "
                + GitHub.str(u, "followers") + " followers";
        TextView st = text(stats, 12, MUTED, false);
        st.setPadding(0, dp(4), 0, 0);
        col.addView(st);
        row.addView(col);
        c.addView(row);

        TextView signOut = text("Sign out", 12, ACCENT, false);
        signOut.setPadding(0, dp(8), 0, 0);
        signOut.setOnClickListener(v -> confirmSignOut());
        c.addView(signOut);
        return c;
    }

    private void renderRepos(String query) {
        if (repoListHost == null) return;
        repoListHost.removeAllViews();
        int shown = 0;
        for (Repo r : allRepos) {
            if (!query.isEmpty()
                    && !r.full.toLowerCase().contains(query)
                    && !r.desc.toLowerCase().contains(query)
                    && !r.language.toLowerCase().contains(query)) {
                continue;
            }
            repoListHost.addView(repoRow(r));
            shown++;
        }
        if (shown == 0) {
            TextView t = text(allRepos.isEmpty() ? "No repositories found."
                    : "No match for \"" + query + "\".", 13, MUTED, false);
            t.setPadding(dp(4), dp(8), dp(4), dp(8));
            repoListHost.addView(t);
        }
    }

    private View repoRow(Repo r) {
        LinearLayout c = card();
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView name = text(r.full, 15, ACCENT, true);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        top.addView(name, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        boolean isAiRepo = r.full.equals(prefs.getString("ai_repo", ""));
        TextView badge = text(isAiRepo ? "AI repo" : (r.priv ? "Private" : "Public"),
                10, isAiRepo ? ACCENT : MUTED, false);
        badge.setPadding(dp(8), dp(3), dp(8), dp(3));
        badge.setBackground(chipBg());
        top.addView(badge);
        c.addView(top);

        if (!r.desc.isEmpty()) {
            TextView d = text(r.desc, 12, MUTED, false);
            d.setMaxLines(2);
            d.setEllipsize(android.text.TextUtils.TruncateAt.END);
            d.setPadding(0, dp(5), 0, 0);
            c.addView(d);
        }

        String meta = r.language.isEmpty() ? "" : r.language + " · ";
        meta += "updated " + shortDate(r.updated);
        TextView m = text(meta, 11, MUTED, false);
        m.setPadding(0, dp(6), 0, 0);
        c.addView(m);

        c.setOnClickListener(v -> showRepo(r, "code", ""));
        return c;
    }

    /* ---------------------------------------------------------------- repo */

    private void showRepo(Repo r, String mode, String path) {
        Runnable toHome = this::showHome;
        Runnable back;
        if (!path.isEmpty()) {
            final String parent = parentOf(path);
            back = () -> showRepo(r, "code", parent);
        } else {
            back = toHome;
        }
        setScreen(r.full, back);

        String desc = r.desc;
        if (!desc.isEmpty()) {
            TextView d = text(desc, 13, MUTED, false);
            d.setPadding(0, 0, 0, dp(10));
            content.addView(d);
        }

        // AI integration: this repo becomes the chat's working repo, then
        // /edit, /newfile and /delete in the AI tab operate on it.
        LinearLayout aiRow = new LinearLayout(this);
        aiRow.setOrientation(LinearLayout.HORIZONTAL);
        aiRow.setPadding(0, 0, 0, dp(12));
        TextView setAi = action(r.full.equals(prefs.getString("ai_repo", ""))
                ? "✓ AI repo" : "Set as AI repo", false, () -> {
            prefs.edit().putString("ai_repo", r.full)
                    .putString("ai_branch", r.branch.isEmpty() ? "main" : r.branch)
                    .apply();
            toast("AI repo: " + r.full);
            showRepo(r, mode, path);
        });
        LinearLayout.LayoutParams setAiLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        setAiLp.rightMargin = dp(8);
        setAi.setLayoutParams(setAiLp);
        aiRow.addView(setAi);
        TextView openAi = action("Open AI chat", true,
                () -> startActivity(new Intent(this, ChatActivity.class)));
        LinearLayout.LayoutParams openAiLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        openAi.setLayoutParams(openAiLp);
        aiRow.addView(openAi);
        content.addView(aiRow);

        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setPadding(0, 0, 0, dp(12));
        tabs.addView(tab("Code", mode.equals("code"), () -> showRepo(r, "code", "")));
        tabs.addView(tab("Actions", mode.equals("actions"), () -> showRepo(r, "actions", "")));
        tabs.addView(tab("Issues", mode.equals("issues"), () -> showRepo(r, "issues", "")));
        tabs.addView(tab("PRs", mode.equals("pulls"), () -> showRepo(r, "pulls", "")));
        tabs.addView(tab("Commits", mode.equals("commits"), () -> showRepo(r, "commits", "")));
        ScrollView tabScroll = new ScrollView(this);
        tabScroll.setHorizontalScrollBarEnabled(false);
        tabScroll.addView(tabs);
        content.addView(tabScroll);

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        content.addView(body);

        if (mode.equals("code")) {
            loadCode(r, path, body);
        } else if (mode.equals("actions")) {
            loadRuns(r, body);
        } else if (mode.equals("issues")) {
            loadIssues(r, body);
        } else if (mode.equals("pulls")) {
            loadPulls(r, body);
        } else {
            loadCommits(r, body);
        }
    }

    private void loadCode(Repo r, String path, LinearLayout body) {
        if (!path.isEmpty()) {
            body.addView(row("📁", "..", () -> showRepo(r, "code", parentOf(path))));
        }
        body.addView(action("+ New file here", false, () -> newFileDialog(r, path)));
        body.addView(text("Loading files…", 13, MUTED, false));
        String api = GitHub.contentsApi(r.full, path);
        call(api, json -> {
            body.removeAllViews();
            if (!path.isEmpty()) {
                body.addView(row("📁", "..", () -> showRepo(r, "code", parentOf(path))));
            }
            body.addView(action("+ New file here", false, () -> newFileDialog(r, path)));
            Object parsed = new org.json.JSONTokener(json).nextValue();
            if (parsed instanceof JSONArray) {
                JSONArray arr = (JSONArray) parsed;
                List<JSONObject> dirs = new ArrayList<>();
                List<JSONObject> files = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    if ("dir".equals(GitHub.str(o, "type"))) dirs.add(o);
                    else files.add(o);
                }
                for (JSONObject o : dirs) {
                    String name = GitHub.str(o, "name");
                    String next = path.isEmpty() ? name : path + "/" + name;
                    body.addView(row("📁", name, () -> showRepo(r, "code", next)));
                }
                for (JSONObject o : files) {
                    String name = GitHub.str(o, "name");
                    String next = path.isEmpty() ? name : path + "/" + name;
                    body.addView(row("📄", name, () -> showFile(r, next)));
                }
                if (arr.length() == 0) {
                    body.addView(text("This folder is empty.", 13, MUTED, false));
                }
            } else {
                // A single file object came back (path pointed at a file).
                showFile(r, path);
            }
        });
    }

    private View row(String icon, String name, Runnable onClick) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.HORIZONTAL);
        c.setGravity(Gravity.CENTER_VERTICAL);
        c.setPadding(dp(12), dp(12), dp(12), dp(12));
        c.setBackground(listRowBg());
        c.addView(text(icon, 14, MUTED, false));
        TextView n = text(name, 14, TEXT, false);
        n.setPadding(dp(10), 0, 0, 0);
        n.setSingleLine(true);
        n.setEllipsize(android.text.TextUtils.TruncateAt.END);
        c.addView(n, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        c.addView(text("›", 18, MUTED, false));
        c.setOnClickListener(v -> onClick.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(2);
        c.setLayoutParams(lp);
        return c;
    }

    private void showFile(Repo r, String path) {
        final String parent = parentOf(path);
        setScreen(nameOf(path), () -> showRepo(r, "code", parent));
        LinearLayout host = new LinearLayout(this);
        host.setOrientation(LinearLayout.VERTICAL);
        content.addView(host);
        host.addView(text("Loading file…", 13, MUTED, false));

        call(GitHub.contentsApi(r.full, path), json -> {
            host.removeAllViews();
            JSONObject o = new JSONObject(json);
            String size = GitHub.str(o, "size");
            final String sha = GitHub.str(o, "sha");
            String raw;
            if (!GitHub.str(o, "content").isEmpty()) {
                raw = new String(Base64.decode(
                        GitHub.str(o, "content").replaceAll("\\s", ""), Base64.DEFAULT),
                        StandardCharsets.UTF_8);
            } else {
                raw = null;
            }
            if (raw == null) {
                host.addView(text("This file is too large or binary to preview (" + size + " bytes).",
                        13, MUTED, false));
                host.addView(action("Open on GitHub ↗", true,
                        () -> openUrl(GitHub.str(o, "html_url"))));
                return;
            }
            final String fullRaw = raw;
            if (raw.length() > 20000) raw = raw.substring(0, 20000) + "\n\n… preview truncated …";
            TextView code = text(raw, 11, TEXT, false);
            code.setTypeface(Typeface.MONOSPACE);
            code.setTextIsSelectable(true);
            code.setPadding(dp(12), dp(12), dp(12), dp(12));
            code.setBackground(inputBg());
            host.addView(code);
            host.addView(action("✎ Edit file", true, () -> editFileDialog(r, path, fullRaw, sha)));
            host.addView(action("🗑 Delete file", false, () -> confirmAction(
                    "Delete " + path + " from " + r.full + "? This commits the deletion.",
                    () -> deleteFile(r, path, sha))));
            host.addView(action("Open on GitHub ↗", false,
                    () -> openUrl(GitHub.str(o, "html_url"))));
        });
    }

    /* ---------------------------------------------------------- file edits */

    /** Editor dialog: commit-message field + monospace content field. */
    private View editorView(EditText msg, EditText content) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = dp(16);
        box.setPadding(p, dp(8), p, dp(4));
        msg.setHint("Commit message");
        msg.setSingleLine(true);
        box.addView(msg);
        content.setHint("File content");
        content.setTypeface(Typeface.MONOSPACE);
        content.setTextSize(12);
        content.setGravity(android.view.Gravity.TOP);
        content.setMinLines(12);
        content.setHorizontallyScrolling(false);
        ScrollView sc = new ScrollView(this);
        sc.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return box;
    }

    private EditText plainField() {
        EditText e = new EditText(this);
        e.setBackground(inputBg());
        e.setPadding(dp(10), dp(8), dp(10), dp(8));
        return e;
    }

    private void commitContent(Repo r, String path, String content, String sha, String message) {
        busy(true);
        exec.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("message", message);
                body.put("content", GitHub.b64Text(content));
                body.put("branch", r.branch.isEmpty() ? "main" : r.branch);
                if (sha != null && !sha.isEmpty()) body.put("sha", sha);
                GitHub.Resp resp = GitHub.request("PUT",
                        GitHub.contentsApi(r.full, path), token, body.toString());
                if (!resp.ok()) throw new RuntimeException(httpError(resp));
                runOnUiThread(() -> {
                    busy(false);
                    toast("Committed " + path);
                    showFile(r, path);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    busy(false);
                    toast("Commit failed: " + e.getMessage());
                });
            }
        });
    }

    private void editFileDialog(Repo r, String path, String current, String sha) {
        EditText msg = plainField();
        msg.setText("Edit " + nameOf(path) + " via AntiGem");
        EditText content = plainField();
        content.setText(current);
        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle("Edit " + path)
                .setView(editorView(msg, content))
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Commit", null)
                .create();
        d.setOnShowListener(x -> d.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String m = msg.getText().toString().trim();
                    if (m.isEmpty()) m = "Edit " + nameOf(path) + " via AntiGem";
                    d.dismiss();
                    commitContent(r, path, content.getText().toString(), sha, m);
                }));
        d.show();
    }

    private void newFileDialog(Repo r, String dir) {
        EditText name = plainField();
        name.setHint("filename.txt");
        name.setSingleLine(true);
        EditText msg = plainField();
        msg.setHint("Commit message");
        msg.setSingleLine(true);
        EditText content = plainField();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = dp(16);
        box.setPadding(p, dp(8), p, dp(4));
        box.addView(name);
        LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mp.topMargin = dp(8);
        box.addView(msg, mp);
        ScrollView sc = new ScrollView(this);
        content.setHint("File content");
        content.setTypeface(Typeface.MONOSPACE);
        content.setTextSize(12);
        content.setGravity(android.view.Gravity.TOP);
        content.setMinLines(10);
        sc.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        cp.topMargin = dp(8);
        box.addView(sc, cp);
        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle("New file" + (dir.isEmpty() ? "" : " in " + dir))
                .setView(box)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Create", null)
                .create();
        d.setOnShowListener(x -> d.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String n = name.getText().toString().trim();
                    if (n.isEmpty() || n.contains("/")) {
                        toast("Enter a plain file name");
                        return;
                    }
                    String full = dir.isEmpty() ? n : dir + "/" + n;
                    String m = msg.getText().toString().trim();
                    if (m.isEmpty()) m = "Add " + full + " via AntiGem";
                    d.dismiss();
                    commitContent(r, full, content.getText().toString(), "", m);
                }));
        d.show();
    }

    private void deleteFile(Repo r, String path, String sha) {
        busy(true);
        exec.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("message", "Delete " + path + " via AntiGem");
                body.put("sha", sha);
                body.put("branch", r.branch.isEmpty() ? "main" : r.branch);
                GitHub.Resp resp = GitHub.request("DELETE",
                        GitHub.contentsApi(r.full, path), token, body.toString());
                if (!resp.ok()) throw new RuntimeException(httpError(resp));
                runOnUiThread(() -> {
                    busy(false);
                    toast("Deleted " + path);
                    showRepo(r, "code", parentOf(path));
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    busy(false);
                    toast("Delete failed: " + e.getMessage());
                });
            }
        });
    }

    /* -------------------------------------------------------------- actions */

    private void loadRuns(Repo r, LinearLayout body) {
        body.addView(text("Loading workflow runs…", 13, MUTED, false));
        call("/repos/" + r.full + "/actions/runs?per_page=30", json -> {
            body.removeAllViews();
            JSONArray arr = new JSONObject(json).optJSONArray("workflow_runs");
            if (arr == null || arr.length() == 0) {
                body.addView(text("No workflow runs yet.", 13, MUTED, false));
                return;
            }
            for (int i = 0; i < arr.length(); i++) {
                JSONObject run = arr.getJSONObject(i);
                body.addView(runRow(r, run));
            }
        });
    }

    private View runRow(Repo r, JSONObject run) {
        LinearLayout c = card();
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        String title = GitHub.str(run, "display_title");
        if (title.isEmpty()) title = GitHub.str(run, "name");
        if (title.isEmpty()) title = "Run #" + GitHub.str(run, "run_number");
        TextView t = text(title, 14, TEXT, true);
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        top.addView(t, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        c.addView(top);

        String status = GitHub.str(run, "conclusion");
        if (status.isEmpty()) status = GitHub.str(run, "status");
        TextView s = text(statusLabel(status), 12, statusColor(status), true);
        s.setPadding(0, dp(5), 0, 0);
        c.addView(s);

        String meta = GitHub.str(run, "name") + " · " + GitHub.str(run, "head_branch")
                + " · " + shortDate(GitHub.str(run, "created_at"));
        TextView m = text(meta, 11, MUTED, false);
        m.setPadding(0, dp(4), 0, 0);
        c.addView(m);

        c.setOnClickListener(v -> showRun(r, GitHub.str(run, "id")));
        return c;
    }

    private void showRun(Repo r, String runId) {
        setScreen("Workflow run", () -> showRepo(r, "actions", ""));
        LinearLayout host = new LinearLayout(this);
        host.setOrientation(LinearLayout.VERTICAL);
        content.addView(host);
        host.addView(text("Loading run…", 13, MUTED, false));

        call("/repos/" + r.full + "/actions/runs/" + runId, json -> {
            host.removeAllViews();
            JSONObject run = new JSONObject(json);

            LinearLayout info = card();
            String title = GitHub.str(run, "display_title");
            if (title.isEmpty()) title = GitHub.str(run, "name");
            info.addView(text(title, 16, TEXT, true));
            String status = GitHub.str(run, "conclusion");
            if (status.isEmpty()) status = GitHub.str(run, "status");
            TextView s = text(statusLabel(status), 13, statusColor(status), true);
            s.setPadding(0, dp(6), 0, 0);
            info.addView(s);
            info.addView(text("Workflow: " + GitHub.str(run, "name"), 12, MUTED, false));
            info.addView(text("Branch: " + GitHub.str(run, "head_branch")
                    + " · Event: " + GitHub.str(run, "event"), 12, MUTED, false));
            info.addView(text("Started: " + shortDate(GitHub.str(run, "created_at")),
                    12, MUTED, false));
            info.addView(text("Run #" + GitHub.str(run, "run_number")
                    + " · attempt " + GitHub.str(run, "run_attempt"), 12, MUTED, false));
            host.addView(info);

            LinearLayout jobsHost = new LinearLayout(this);
            jobsHost.setOrientation(LinearLayout.VERTICAL);
            host.addView(jobsHost);

            host.addView(action("Open on GitHub ↗", false,
                    () -> openUrl(GitHub.str(run, "html_url"))));

            LinearLayout actions = new LinearLayout(this);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            actions.setPadding(0, dp(10), 0, 0);
            TextView rerun = action("Re-run", true, () -> confirmAction(
                    "Re-run this workflow?",
                    () -> callMethod("POST", "/repos/" + r.full + "/actions/runs/" + runId + "/rerun",
                            null, b -> {
                                toast("Re-run requested");
                                showRun(r, runId);
                            })));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.rightMargin = dp(8);
            actions.addView(rerun, lp);

            String st = GitHub.str(run, "status");
            if (st.equals("in_progress") || st.equals("queued")) {
                TextView cancel = action("Cancel", false, () -> confirmAction(
                        "Cancel this run?",
                        () -> callMethod("POST",
                                "/repos/" + r.full + "/actions/runs/" + runId + "/cancel",
                                null, b -> {
                                    toast("Cancel requested");
                                    showRun(r, runId);
                                })));
                actions.addView(cancel, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            }
            host.addView(actions);

            call("/repos/" + r.full + "/actions/runs/" + runId + "/jobs", jobsJson -> {
                JSONArray jobs = new JSONObject(jobsJson).optJSONArray("jobs");
                if (jobs == null) return;
                for (int i = 0; i < jobs.length(); i++) {
                    JSONObject j = jobs.getJSONObject(i);
                    LinearLayout jc = card();
                    jc.addView(text(GitHub.str(j, "name"), 13, TEXT, true));
                    String js = GitHub.str(j, "conclusion");
                    if (js.isEmpty()) js = GitHub.str(j, "status");
                    jc.addView(text(statusLabel(js), 12, statusColor(js), false));
                    jobsHost.addView(jc);
                }
            });
        });
    }

    /* ------------------------------------------------------- issues / pulls */

    private void loadIssues(Repo r, LinearLayout body) {
        body.addView(text("Loading issues…", 13, MUTED, false));
        call("/repos/" + r.full + "/issues?state=open&per_page=30", json -> {
            body.removeAllViews();
            JSONArray arr = new JSONArray(json);
            int shown = 0;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject issue = arr.getJSONObject(i);
                if (issue.has("pull_request")) continue;
                body.addView(issueRow(r, issue));
                shown++;
            }
            if (shown == 0) body.addView(text("No open issues.", 13, MUTED, false));
        });
    }

    private View issueRow(Repo r, JSONObject issue) {
        LinearLayout c = card();
        c.addView(text("#" + GitHub.str(issue, "number") + "  "
                + GitHub.str(issue, "title"), 14, TEXT, true));
        JSONObject user = issue.optJSONObject("user");
        String meta = "opened by " + (user == null ? "" : GitHub.str(user, "login"))
                + " · " + shortDate(GitHub.str(issue, "created_at"));
        TextView m = text(meta, 11, MUTED, false);
        m.setPadding(0, dp(5), 0, 0);
        c.addView(m);
        c.setOnClickListener(v -> showIssue(r, GitHub.str(issue, "number")));
        return c;
    }

    private void showIssue(Repo r, String number) {
        setScreen("Issue #" + number, () -> showRepo(r, "issues", ""));
        LinearLayout host = new LinearLayout(this);
        host.setOrientation(LinearLayout.VERTICAL);
        content.addView(host);
        host.addView(text("Loading issue…", 13, MUTED, false));

        call("/repos/" + r.full + "/issues/" + number, json -> {
            host.removeAllViews();
            JSONObject issue = new JSONObject(json);
            LinearLayout c = card();
            c.addView(text(GitHub.str(issue, "title"), 17, TEXT, true));
            c.addView(text(GitHub.str(issue, "state") + " · #" + number
                    + " · " + shortDate(GitHub.str(issue, "created_at")), 12, MUTED, false));
            TextView body = text(GitHub.str(issue, "body"), 13, TEXT, false);
            body.setTextIsSelectable(true);
            body.setPadding(0, dp(10), 0, 0);
            c.addView(body);
            host.addView(c);
            host.addView(action("Open on GitHub ↗", true,
                    () -> openUrl(GitHub.str(issue, "html_url"))));
        });
    }

    private void loadPulls(Repo r, LinearLayout body) {
        body.addView(text("Loading pull requests…", 13, MUTED, false));
        call("/repos/" + r.full + "/pulls?state=open&per_page=30", json -> {
            body.removeAllViews();
            JSONArray arr = new JSONArray(json);
            if (arr.length() == 0) {
                body.addView(text("No open pull requests.", 13, MUTED, false));
                return;
            }
            for (int i = 0; i < arr.length(); i++) {
                JSONObject pr = arr.getJSONObject(i);
                LinearLayout c = card();
                c.addView(text("#" + GitHub.str(pr, "number") + "  "
                        + GitHub.str(pr, "title"), 14, TEXT, true));
                JSONObject head = pr.optJSONObject("head");
                JSONObject base = pr.optJSONObject("base");
                String meta = GitHub.str(pr.getJSONObject("user"), "login")
                        + " wants to merge "
                        + (head == null ? "" : GitHub.str(head, "ref"))
                        + " into " + (base == null ? r.branch : GitHub.str(base, "ref"));
                TextView m = text(meta, 11, MUTED, false);
                m.setPadding(0, dp(5), 0, 0);
                c.addView(m);
                c.setOnClickListener(v -> showPull(r, GitHub.str(pr, "number")));
                body.addView(c);
            }
        });
    }

    private void showPull(Repo r, String number) {
        setScreen("PR #" + number, () -> showRepo(r, "pulls", ""));
        LinearLayout host = new LinearLayout(this);
        host.setOrientation(LinearLayout.VERTICAL);
        content.addView(host);
        host.addView(text("Loading pull request…", 13, MUTED, false));

        call("/repos/" + r.full + "/pulls/" + number, json -> {
            host.removeAllViews();
            JSONObject pr = new JSONObject(json);
            LinearLayout c = card();
            c.addView(text(GitHub.str(pr, "title"), 17, TEXT, true));
            c.addView(text("#" + number + " · " + GitHub.str(pr, "state")
                    + " · by " + GitHub.str(pr.getJSONObject("user"), "login"), 12, MUTED, false));
            c.addView(text("+" + GitHub.str(pr, "additions") + " −"
                    + GitHub.str(pr, "deletions") + " · "
                    + GitHub.str(pr, "changed_files") + " files", 12, MUTED, false));
            TextView body = text(GitHub.str(pr, "body"), 13, TEXT, false);
            body.setTextIsSelectable(true);
            body.setPadding(0, dp(10), 0, 0);
            c.addView(body);
            host.addView(c);

            host.addView(action("Open on GitHub ↗", false,
                    () -> openUrl(GitHub.str(pr, "html_url"))));

            String state = GitHub.str(pr, "state");
            if ("open".equals(state) && !pr.optBoolean("draft", false)) {
                host.addView(action("Merge pull request", true, () -> confirmAction(
                        "Merge #" + number + " into " + r.branch + "?",
                        () -> callMethod("PUT", "/repos/" + r.full + "/pulls/" + number + "/merge",
                                "{\"merge_method\":\"merge\"}", b -> {
                                    toast("Merged ✅");
                                    showRepo(r, "pulls", "");
                                }))));
            }
        });
    }

    /* -------------------------------------------------------------- commits */

    private void loadCommits(Repo r, LinearLayout body) {
        body.addView(text("Loading commits…", 13, MUTED, false));
        call("/repos/" + r.full + "/commits?per_page=30", json -> {
            body.removeAllViews();
            JSONArray arr = new JSONArray(json);
            if (arr.length() == 0) {
                body.addView(text("No commits yet.", 13, MUTED, false));
                return;
            }
            for (int i = 0; i < arr.length(); i++) {
                JSONObject cm = arr.getJSONObject(i);
                JSONObject commit = cm.getJSONObject("commit");
                LinearLayout c = card();
                String msg = GitHub.str(commit, "message");
                int nl = msg.indexOf('\n');
                if (nl > 0) msg = msg.substring(0, nl);
                c.addView(text(msg, 14, TEXT, true));
                String author = GitHub.str(commit.getJSONObject("author"), "name");
                c.addView(text(GitHub.str(cm, "sha").substring(0, 7) + " · " + author
                        + " · " + shortDate(GitHub.str(commit.getJSONObject("author"), "date")),
                        11, MUTED, false));
                c.setOnClickListener(v -> openUrl(GitHub.str(cm, "html_url")));
                body.addView(c);
            }
        });
    }

    /* --------------------------------------------------------------- helpers */

    private interface OkCallback {
        void run(String body) throws Exception;
    }

    private void call(String path, OkCallback cb) {
        callMethod("GET", path, null, cb);
    }

    private void callMethod(String method, String path, String body, OkCallback cb) {
        if (token.isEmpty()) {
            showLoginNeeded();
            return;
        }
        busy(true);
        exec.execute(() -> {
            try {
                GitHub.Resp r = GitHub.request(method, path, token, body);
                if (!r.ok()) throw new RuntimeException(httpError(r));
                runOnUiThread(() -> {
                    busy(false);
                    try {
                        cb.run(r.body);
                    } catch (Exception e) {
                        toast("Parse error: " + e.getMessage());
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    busy(false);
                    toast(e.getMessage() == null ? "Request failed" : e.getMessage());
                });
            }
        });
    }

    private String httpError(GitHub.Resp r) {
        String msg = "";
        try {
            msg = GitHub.str(new JSONObject(r.body), "message");
        } catch (Exception ignored) {}
        if (msg.isEmpty()) msg = r.body.trim();
        if (msg.length() > 140) msg = msg.substring(0, 140) + "…";
        return "HTTP " + r.code + (msg.isEmpty() ? "" : " · " + msg);
    }

    private void confirmAction(String message, Runnable yes) {
        new AlertDialog.Builder(this)
                .setMessage(message)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("OK", (d, w) -> yes.run())
                .show();
    }

    private void loadAvatar(String url, ImageView iv) {
        if (url.isEmpty()) return;
        exec.execute(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(20000);
                c.setRequestProperty("User-Agent", "compile-apps-build-agent");
                InputStream in = c.getInputStream();
                final Bitmap b = BitmapFactory.decodeStream(in);
                in.close();
                c.disconnect();
                if (b != null) runOnUiThread(() -> iv.setImageBitmap(b));
            } catch (Exception ignored) {}
        });
    }

    private void openUrl(String url) {
        if (url == null || url.isEmpty()) {
            toast("No link available");
            return;
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            toast("No browser found");
        }
    }

    private String parentOf(String path) {
        int i = path.lastIndexOf('/');
        return i < 0 ? "" : path.substring(0, i);
    }

    private String nameOf(String path) {
        int i = path.lastIndexOf('/');
        return i < 0 ? path : path.substring(i + 1);
    }

    private String shortDate(String iso) {
        if (iso.length() >= 10) return iso.substring(0, 10);
        return iso;
    }

    private String statusLabel(String s) {
        if (s.equals("success") || s.equals("completed")) return "✓ " + s;
        if (s.equals("failure") || s.equals("failed")) return "✗ " + s;
        if (s.equals("in_progress")) return "● running";
        if (s.equals("queued") || s.equals("requested") || s.equals("waiting")) return "◔ " + s;
        if (s.equals("cancelled")) return "⊘ cancelled";
        if (s.equals("skipped")) return "– skipped";
        return s;
    }

    private int statusColor(String s) {
        if (s.startsWith("success") || s.startsWith("✓") || s.startsWith("completed")) return GREEN;
        if (s.startsWith("failure") || s.startsWith("✗") || s.startsWith("failed")
                || s.startsWith("cancelled")) return RED;
        if (s.startsWith("in_progress") || s.startsWith("●")) return ACCENT;
        if (s.startsWith("queued") || s.startsWith("◔")) return AMBER;
        return MUTED;
    }

    private TextView tab(String label, boolean selected, Runnable r) {
        TextView t = text(label, 13, selected ? ui.onAccent : TEXT, selected);
        GradientDrawable g = new GradientDrawable();
        g.setColor(selected ? ACCENT : SOFT);
        g.setCornerRadius(dp(16));
        if (!selected) g.setStroke(dp(1), BORDER);
        t.setBackground(g);
        t.setPadding(dp(14), dp(7), dp(14), dp(7));
        t.setOnClickListener(v -> r.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(6);
        t.setLayoutParams(lp);
        return t;
    }

    private TextView action(String label, boolean primary, Runnable r) {
        TextView t = text(label, 13, primary ? ui.onAccent : (label.contains("Merge") ? RED : ACCENT), true);
        GradientDrawable g = new GradientDrawable();
        g.setColor(primary ? (label.contains("Merge") ? RED : ACCENT) : ui.surface);
        g.setCornerRadius(dp(8));
        g.setStroke(dp(1), primary ? (label.contains("Merge") ? RED : ACCENT) : BORDER);
        t.setBackground(g);
        t.setPadding(dp(14), dp(10), dp(14), dp(10));
        t.setGravity(Gravity.CENTER);
        t.setOnClickListener(v -> r.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        t.setLayoutParams(lp);
        return t;
    }

    private LinearLayout card() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable g = new GradientDrawable();
        g.setColor(ui.surface);
        g.setCornerRadius(dp(14));
        g.setStroke(dp(1), BORDER);
        l.setBackground(g);
        int p = dp(14);
        l.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        l.setLayoutParams(lp);
        return l;
    }

    private GradientDrawable inputBg() {
        return ui.inputBg();
    }

    private GradientDrawable listRowBg() {
        GradientDrawable g = new GradientDrawable();
        g.setColor(SOFT);
        g.setCornerRadius(dp(6));
        return g;
    }

    private GradientDrawable chipBg() {
        GradientDrawable g = new GradientDrawable();
        g.setColor(SOFT);
        g.setCornerRadius(dp(10));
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

    /* ----------------------------------------------------------------- model */

    private static final class Repo {
        String full, name, desc, branch, html, language, updated;
        boolean priv;

        static Repo from(JSONObject o) {
            Repo r = new Repo();
            r.full = GitHub.str(o, "full_name");
            r.name = GitHub.str(o, "name");
            r.desc = GitHub.str(o, "description");
            r.branch = GitHub.str(o, "default_branch");
            r.html = GitHub.str(o, "html_url");
            r.language = GitHub.str(o, "language");
            r.updated = GitHub.str(o, "updated_at");
            r.priv = o.optBoolean("private", false);
            return r;
        }
    }
}
