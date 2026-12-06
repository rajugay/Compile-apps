package com.rajugay.githubbuildagent;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * One app, whole flow:
 * login -> private repo in the user's account -> pick ZIP/folder -> upload ->
 * GitHub Actions build -> live progress -> APK auto-saved to Downloads.
 */
public class MainActivity extends Activity {

    private static final int REQ_FILE = 1001;
    private static final int REQ_TREE = 1002;

    /** Template repo that holds the universal CI workflow + detection scripts. */
    private static final String SRC_REPO = "rajugay/Compile-apps";
    private static final String SRC_BRANCH = "master";
    /** Private repo created inside the logged-in user's account. */
    private static final String TARGET_NAME = "compile-apps-builds";

    private static final long MAX_ZIP_BYTES = 60L * 1024 * 1024;

    private SharedPreferences prefs;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    private EditText patEdit;
    private EditText clientIdEdit;
    private LinearLayout loginBox;
    private Button loginTokenBtn;
    private Button loginDeviceBtn;
    private Button pickZipBtn;
    private Button pickFolderBtn;
    private Button buildBtn;
    private ProgressBar progress;
    private TextView statusView;
    private TextView logView;
    private ScrollView scroll;

    private String token = "";
    private String login = "";
    private String repoFull = "";
    private String branch = "master";
    private boolean busy = false;

    private byte[] zipBytes;
    private String zipName = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("agent", Context.MODE_PRIVATE);
        token = prefs.getString("token", "");
        login = prefs.getString("login", "");
        repoFull = prefs.getString("repo", "");
        branch = prefs.getString("branch", "master");

        setContentView(buildUi());
        askStoragePermission();
        updateUi();

        if (!token.isEmpty()) {
            log("Found saved login" + (login.isEmpty() ? "" : " (" + login + ")") + ".");
            // A saved login goes straight to the GitHub screen; Builder is one tap away.
            if (!getIntent().getBooleanExtra("no_auto_github", false)) {
                main.post(() -> startActivity(new Intent(this, GitHubActivity.class)));
            }
            runAsync(this::resumeSetup);
        } else {
            log("1) Login with a GitHub token  (or with an OAuth Client ID).");
            log("2) Select a ZIP or folder with your Android project.");
            log("3) Tap Upload + Build. The APK lands in Downloads automatically.");
        }
    }

    /* ------------------------------------------------------------------ UI */

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(14);
        root.setPadding(pad, pad, pad, pad);
        root.setBackgroundColor(0xffffffff);

        TextView title = new TextView(this);
        title.setText("GitHub + Build");
        title.setTextSize(22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(0xff1f2328);
        root.addView(title);

        TextView hint = new TextView(this);
        hint.setText("GitHub, chat, terminal and one-click APK builds — all in one app.");
        hint.setTextSize(12);
        hint.setTextColor(0xff57606a);
        hint.setPadding(0, dp(2), 0, dp(12));
        root.addView(hint);

        Button gitHubBtn = new Button(this);
        gitHubBtn.setText("Open GitHub →");
        styleButton(gitHubBtn, false);
        gitHubBtn.setOnClickListener(v -> {
            if (token.isEmpty()) {
                toast("Login first — then GitHub opens here.");
                return;
            }
            startActivity(new Intent(this, GitHubActivity.class));
        });
        root.addView(full(gitHubBtn));

        LinearLayout shortcuts = new LinearLayout(this);
        shortcuts.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams shortLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        shortLp.topMargin = dp(6);

        Button chatBtn = new Button(this);
        chatBtn.setText("Chat");
        styleButton(chatBtn, false);
        chatBtn.setOnClickListener(v -> startActivity(new Intent(this, ChatActivity.class)));
        LinearLayout.LayoutParams chatLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        chatLp.rightMargin = dp(4);
        shortcuts.addView(chatBtn, chatLp);

        Button termBtn = new Button(this);
        termBtn.setText("Terminal");
        styleButton(termBtn, false);
        termBtn.setOnClickListener(v -> startActivity(new Intent(this, TerminalActivity.class)));
        shortcuts.addView(termBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(shortcuts, shortLp);

        loginBox = new LinearLayout(this);
        loginBox.setOrientation(LinearLayout.VERTICAL);
        loginBox.setBackground(cardBg());
        int loginPad = dp(14);
        loginBox.setPadding(loginPad, loginPad, loginPad, loginPad);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.topMargin = dp(10);
        llp.bottomMargin = dp(4);
        root.addView(loginBox, llp);

        TextView step1 = new TextView(this);
        step1.setText("STEP 1 · LOGIN");
        step1.setTextSize(11);
        step1.setTypeface(Typeface.DEFAULT_BOLD);
        step1.setTextColor(0xff57606a);
        step1.setPadding(0, 0, 0, dp(6));
        loginBox.addView(step1);

        patEdit = new EditText(this);
        patEdit.setHint("GitHub token (starts with ghp_ / github_pat_)");
        patEdit.setSingleLine(true);
        patEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        loginBox.addView(patEdit);

        Button tokenPageBtn = new Button(this);
        tokenPageBtn.setText("Create a token (opens GitHub) ↗");
        styleButton(tokenPageBtn, false);
        tokenPageBtn.setOnClickListener(v -> openUrl(
                "https://github.com/settings/tokens/new?scopes=repo,workflow&description=Compile%20Apps%20Build%20Agent"));
        loginBox.addView(full(tokenPageBtn));

        loginTokenBtn = new Button(this);
        loginTokenBtn.setText("Login with token");
        styleButton(loginTokenBtn, true);
        loginTokenBtn.setOnClickListener(v -> {
            String t = patEdit.getText().toString().trim();
            if (t.isEmpty()) {
                toast("Paste a GitHub token first");
                return;
            }
            runAsync(() -> validateTokenAndSetup(t));
        });
        loginBox.addView(full(loginTokenBtn));

        TextView or = new TextView(this);
        or.setText("— or device login (needs a one-time OAuth Client ID) —");
        or.setTextSize(11);
        or.setTextColor(0xff6b7280);
        or.setPadding(0, dp(8), 0, dp(2));
        loginBox.addView(or);

        clientIdEdit = new EditText(this);
        clientIdEdit.setHint("OAuth Client ID (optional)");
        clientIdEdit.setSingleLine(true);
        clientIdEdit.setText(prefs.getString("client_id", ""));
        loginBox.addView(clientIdEdit);

        loginDeviceBtn = new Button(this);
        loginDeviceBtn.setText("Login with GitHub (device code)");
        styleButton(loginDeviceBtn, false);
        loginDeviceBtn.setOnClickListener(v -> {
            String c = clientIdEdit.getText().toString().trim();
            if (c.isEmpty()) {
                toast("Paste an OAuth Client ID first");
                return;
            }
            prefs.edit().putString("client_id", c).apply();
            runAsync(() -> deviceLogin(c));
        });
        loginBox.addView(full(loginDeviceBtn));

        TextView step2 = new TextView(this);
        step2.setText("STEP 2 · PROJECT SOURCE");
        step2.setTextSize(11);
        step2.setTypeface(Typeface.DEFAULT_BOLD);
        step2.setTextColor(0xff57606a);
        step2.setPadding(0, dp(14), 0, dp(6));
        root.addView(step2);

        pickZipBtn = new Button(this);
        pickZipBtn.setText("Select ZIP");
        styleButton(pickZipBtn, false);
        pickZipBtn.setOnClickListener(v -> choose(false));
        root.addView(full(pickZipBtn));

        pickFolderBtn = new Button(this);
        pickFolderBtn.setText("Select folder");
        styleButton(pickFolderBtn, false);
        pickFolderBtn.setOnClickListener(v -> choose(true));
        root.addView(full(pickFolderBtn));

        buildBtn = new Button(this);
        buildBtn.setText("Upload + Build + Download APK");
        styleButton(buildBtn, true);
        buildBtn.setOnClickListener(v -> runAsync(this::uploadAndBuild));
        root.addView(full(buildBtn));

        TextView step3 = new TextView(this);
        step3.setText("STEP 3 · PROGRESS");
        step3.setTextSize(11);
        step3.setTypeface(Typeface.DEFAULT_BOLD);
        step3.setTextColor(0xff57606a);
        step3.setPadding(0, dp(14), 0, dp(6));
        root.addView(step3);

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(android.view.Gravity.CENTER_VERTICAL);

        progress = new ProgressBar(this);
        progress.setIndeterminate(true);
        progress.setVisibility(View.GONE);
        statusRow.addView(progress);

        statusView = new TextView(this);
        statusView.setTextSize(13);
        statusView.setTextColor(0xff1f2937);
        statusView.setText("Status: not logged in");
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        slp.leftMargin = dp(8);
        statusRow.addView(statusView, slp);
        root.addView(statusRow);

        logView = new TextView(this);
        logView.setTextSize(11);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextColor(0xff1f2328);
        logView.setTextIsSelectable(true);
        logView.setBackground(cardBg());
        int logPad = dp(10);
        logView.setPadding(logPad, logPad, logPad, logPad);
        scroll = new ScrollView(this);
        scroll.addView(logView);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        scroll.setLayoutParams(lp);
        root.addView(scroll);

        return root;
    }

    private Button full(Button b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        b.setLayoutParams(lp);
        return b;
    }

    private void styleButton(Button b, boolean primary) {
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setTextColor(primary ? 0xffffffff : 0xff0969da);
        GradientDrawable g = new GradientDrawable();
        g.setColor(primary ? 0xff1f883d : 0xffffffff);
        g.setCornerRadius(dp(8));
        g.setStroke(dp(1), primary ? 0xff1f883d : 0xffd0d7de);
        b.setBackground(g);
        b.setPadding(dp(12), dp(10), dp(12), dp(10));
        b.setStateListAnimator(null);
    }

    private GradientDrawable cardBg() {
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xffffffff);
        g.setCornerRadius(dp(10));
        g.setStroke(dp(1), 0xffd0d7de);
        return g;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void updateUi() {
        loginTokenBtn.setEnabled(!busy);
        loginDeviceBtn.setEnabled(!busy);
        pickZipBtn.setEnabled(!busy);
        pickFolderBtn.setEnabled(!busy);
        buildBtn.setEnabled(!busy && !token.isEmpty());
        progress.setVisibility(busy ? View.VISIBLE : View.GONE);
    }

    private void setStatus(final String s) {
        main.post(() -> statusView.setText("Status: " + s));
    }

    private void log(final String s) {
        main.post(() -> {
            logView.append(s + "\n");
            scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    private void toast(String s) {
        runOnUiThread(() -> Toast.makeText(this, s, Toast.LENGTH_SHORT).show());
    }

    private interface Task {
        void run() throws Exception;
    }

    private void runAsync(final Task r) {
        if (busy) {
            toast("Please wait — something is already running");
            return;
        }
        busy = true;
        updateUi();
        executor.execute(() -> {
            try {
                r.run();
            } catch (Throwable t) {
                log("ERROR: " + (t.getMessage() == null ? t.toString() : t.getMessage()));
                setStatus("error");
            } finally {
                busy = false;
                main.post(this::updateUi);
            }
        });
    }

    /* --------------------------------------------------------------- login */

    private void validateTokenAndSetup(String t) throws Exception {
        String prevToken = prefs.getString("token", "");
        token = t;
        setStatus("checking token…");
        GitHub.Resp u = GitHub.get("/user", token);
        if (!u.ok()) {
            log("Login failed (HTTP " + u.code + "). " + shortBody(u.body));
            log("Create a fresh token with the 'repo' and 'workflow' scopes.");
            return;
        }
        login = GitHub.str(new JSONObject(u.body), "login");
        prefs.edit().putString("token", token).putString("login", login).apply();
        log("Logged in as " + login + " ✅");
        setStatus("logged in as " + login);
        main.post(() -> {
            patEdit.setText("");
            loginBox.setVisibility(View.GONE);
        });
        if (prevToken.isEmpty()) {
            // First sign-in: land in the GitHub browser, build tools stay one tap away.
            main.post(() -> startActivity(new Intent(this, GitHubActivity.class)));
        }
        ensureRepo();
    }

    private void resumeSetup() {
        try {
            validateTokenAndSetup(token);
        } catch (Exception e) {
            log("Resume failed: " + e.getMessage());
        }
    }

    private void deviceLogin(String clientId) throws Exception {
        setStatus("requesting device code…");
        String form = "client_id=" + enc(clientId) + "&scope=" + enc("repo workflow");
        GitHub.Resp r = GitHub.formPost(GitHub.DEVICE_CODE_URL, form);
        JSONObject o;
        try {
            o = new JSONObject(r.body);
        } catch (Exception e) {
            log("Device code failed (HTTP " + r.code + "): " + shortBody(r.body));
            return;
        }
        if (!r.ok() || GitHub.str(o, "device_code").isEmpty()) {
            log("Device code failed (HTTP " + r.code + "): " + shortBody(r.body));
            log("Enable 'Device Flow' on your OAuth App first.");
            return;
        }

        final String userCode = GitHub.str(o, "user_code");
        final String uri = GitHub.str(o, "verification_uri");
        String deviceCode = GitHub.str(o, "device_code");
        int interval = o.optInt("interval", 5);
        long deadline = System.currentTimeMillis() + o.optInt("expires_in", 900) * 1000L;

        log("Open " + uri + " and enter code: " + userCode);
        main.post(() -> {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("GitHub code", userCode));
                }
                openUrl(uri);
            } catch (Exception ignored) {
                toast("Open https://github.com/login/device and enter " + userCode);
            }
        });

        setStatus("waiting for GitHub authorization…");
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(interval * 1000L);
            String poll = "client_id=" + enc(clientId)
                    + "&device_code=" + enc(deviceCode)
                    + "&grant_type=" + enc("urn:ietf:params:oauth:grant-type:device_code");
            GitHub.Resp pr = GitHub.formPost(GitHub.TOKEN_URL, poll);
            JSONObject po;
            try {
                po = new JSONObject(pr.body);
            } catch (Exception e) {
                continue;
            }
            String t = GitHub.str(po, "access_token");
            if (!t.isEmpty()) {
                validateTokenAndSetup(t);
                return;
            }
            String err = GitHub.str(po, "error");
            if ("expired_token".equals(err) || "access_denied".equals(err)) {
                log("Login failed: " + err);
                setStatus("login failed");
                return;
            }
            if ("slow_down".equals(err)) interval += 5;
        }
        log("Login timed out. Try again.");
        setStatus("login timed out");
    }

    /* ----------------------------------------------------------- repo setup */

    private void ensureRepo() throws Exception {
        setStatus("preparing your private repo…");
        String target = login + "/" + TARGET_NAME;
        GitHub.Resp r = GitHub.get("/repos/" + target, token);

        if (r.code == 404) {
            log("Creating private repo " + target + " …");
            JSONObject body = new JSONObject();
            body.put("name", TARGET_NAME);
            body.put("private", true);
            body.put("auto_init", true);
            body.put("description", "Private build workspace for Compile Apps");
            GitHub.Resp c = GitHub.request("POST", "/user/repos", token, body.toString());
            if (!c.ok() && c.code != 422) {
                log("Could not create repo (HTTP " + c.code + "): " + shortBody(c.body));
                log("The token needs the 'repo' scope.");
                return;
            }
            for (int i = 0; i < 20; i++) {
                Thread.sleep(1500);
                r = GitHub.get("/repos/" + target, token);
                if (r.ok()) break;
            }
        }
        if (!r.ok()) {
            log("Repo check failed (HTTP " + r.code + "): " + shortBody(r.body));
            return;
        }

        JSONObject repo = new JSONObject(r.body);
        repoFull = GitHub.str(repo, "full_name");
        String b = GitHub.str(repo, "default_branch");
        if (!b.isEmpty()) branch = b;
        if (!repo.optBoolean("private", false)) {
            log("WARNING: " + repoFull + " is public. Make it private in repo Settings.");
        }
        prefs.edit().putString("repo", repoFull).putString("branch", branch).apply();
        log("Repo ready: " + repoFull + " (branch " + branch + ")");

        seedRepo();
    }

    private void seedRepo() throws Exception {
        String[][] files = {
                {"Shared/scripts/detect_android_project.sh", "Sync detection script"},
                {"Shared/scripts/resolve_android_env.sh", "Sync environment resolver"},
                {"Shared/scripts/ci-init.gradle", "Sync repository mirrors"},
                {".github/workflows/build-project.yml", "Sync manual build workflow"},
                {".github/workflows/import-incoming-zip.yml", "Sync ZIP import workflow"},
        };
        int changed = 0;
        for (String[] f : files) {
            String path = f[0];

            String existingSha = "";
            String existingB64 = "";
            GitHub.Resp existing = GitHub.get(
                    "/repos/" + repoFull + "/contents/" + path + "?ref=" + branch, token);
            if (existing.ok()) {
                JSONObject eo = new JSONObject(existing.body);
                existingSha = GitHub.str(eo, "sha");
                existingB64 = GitHub.str(eo, "content").replaceAll("\\s", "");
            } else if (existing.code != 404) {
                log("Setup check failed for " + path + " (HTTP " + existing.code + ")");
                return;
            }

            setStatus("syncing repo (" + (changed + 1) + "/" + files.length + ")");
            GitHub.Resp src = GitHub.get(
                    "/repos/" + SRC_REPO + "/contents/" + path + "?ref=" + SRC_BRANCH, token);
            if (!src.ok()) {
                log("Cannot read template " + path + " (HTTP " + src.code + ")");
                return;
            }
            String b64 = new JSONObject(src.body).getString("content").replaceAll("\\s", "");
            if (path.endsWith("import-incoming-zip.yml")
                    && !"master".equals(branch) && !"main".equals(branch)) {
                // The seeded importer must listen on this repo's actual default branch.
                String yaml = new String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT),
                        java.nio.charset.StandardCharsets.UTF_8);
                yaml = yaml.replace("branches: [ master, main ]",
                        "branches: [ " + branch + " ]");
                b64 = android.util.Base64.encodeToString(
                        yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        android.util.Base64.NO_WRAP);
            }

            if (b64.equals(existingB64)) {
                continue;
            }

            JSONObject body = new JSONObject();
            body.put("message", f[1] + ": " + path);
            body.put("content", b64);
            body.put("branch", branch);
            if (!existingSha.isEmpty()) {
                body.put("sha", existingSha);
            }
            GitHub.Resp put = GitHub.request("PUT",
                    "/repos/" + repoFull + "/contents/" + path, token, body.toString());
            if (!put.ok()) {
                log("Sync failed for " + path + " (HTTP " + put.code + "): " + shortBody(put.body));
                log("The token also needs the 'workflow' scope.");
                return;
            }
            log("Synced " + path);
            changed++;
        }
        if (changed == 0) {
            log("Repo is up to date ✅  Select your source next.");
        } else {
            log("Repo synced ✅  Select your source next.");
        }
        setStatus("ready — select your source");
    }

    /* ------------------------------------------------------- pick source */

    private void choose(boolean folder) {
        Intent i;
        if (folder) {
            i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        } else {
            i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
        }
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(i, folder ? REQ_TREE : REQ_FILE);
        } catch (Exception e) {
            toast("No file picker available");
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        runAsync(() -> {
            try {
                if (req == REQ_FILE) {
                    InputStream in = getContentResolver().openInputStream(uri);
                    zipBytes = readAll(in);
                    zipName = displayName(uri);
                } else {
                    getContentResolver().takePersistableUriPermission(
                            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    zipBytes = zipTree(uri);
                    zipName = "folder-source.zip";
                }
                if (zipBytes == null || zipBytes.length == 0) {
                    log("Could not read the selection.");
                    return;
                }
                if (zipBytes.length > MAX_ZIP_BYTES) {
                    log("Source is " + (zipBytes.length / (1024 * 1024)) + " MB — limit is "
                            + (MAX_ZIP_BYTES / (1024 * 1024)) + " MB.");
                    zipBytes = null;
                    return;
                }
                log("Selected " + zipName + " (" + (zipBytes.length / 1024) + " KB)");
                setStatus("source ready: " + zipName);
            } catch (Exception e) {
                log("Read failed: " + e.getMessage());
            }
        });
    }

    private String displayName(Uri uri) {
        Cursor c = getContentResolver().query(uri, null, null, null, null);
        try {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String n = c.getString(idx);
                    if (n != null) return n;
                }
            }
        } finally {
            if (c != null) c.close();
        }
        String s = uri.getLastPathSegment();
        return s == null ? "source.zip" : s;
    }

    private byte[] zipTree(Uri treeUri) throws Exception {
        String rootId = DocumentsContract.getTreeDocumentId(treeUri);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ZipOutputStream zos = new ZipOutputStream(bos);
        zipDoc(zos, bos, treeUri, rootId, "");
        zos.close();
        return bos.toByteArray();
    }

    private void zipDoc(ZipOutputStream zos, ByteArrayOutputStream bos,
                        Uri treeUri, String docId, String prefix) throws Exception {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId);
        Cursor c = getContentResolver().query(children, new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null);
        if (c == null) return;
        try {
            while (c.moveToNext()) {
                String id = c.getString(0);
                String name = c.getString(1);
                String mime = c.getString(2);
                if (name == null) continue;
                if (name.equals(".git") || name.equals("build") || name.equals(".gradle")
                        || name.equals(".idea") || name.equals("node_modules")
                        || name.equals(".dart_tool") || name.equals("ios")
                        || name.equals("Pods") || name.equals(".cxx")) {
                    continue;
                }
                String path = prefix.isEmpty() ? name : prefix + "/" + name;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    zipDoc(zos, bos, treeUri, id, path);
                } else {
                    zos.putNextEntry(new ZipEntry(path));
                    InputStream in = getContentResolver().openInputStream(
                            DocumentsContract.buildDocumentUriUsingTree(treeUri, id));
                    if (in != null) {
                        copy(in, zos);
                        in.close();
                    }
                    zos.closeEntry();
                }
                if (bos.size() > MAX_ZIP_BYTES) {
                    throw new Exception("Source is over the "
                            + (MAX_ZIP_BYTES / (1024 * 1024)) + " MB limit");
                }
            }
        } finally {
            c.close();
        }
    }

    /* ------------------------------------------------- upload + build + get */

    private void uploadAndBuild() throws Exception {
        if (token.isEmpty()) {
            log("Login first.");
            return;
        }
        if (repoFull.isEmpty()) {
            ensureRepo();
            if (repoFull.isEmpty()) return;
        }
        if (zipBytes == null) {
            log("Select a ZIP or folder first.");
            return;
        }

        String base = zipName;
        if (base.toLowerCase(Locale.US).endsWith(".zip")) {
            base = base.substring(0, base.length() - 4);
        }
        base = base.replaceAll("[^A-Za-z0-9._-]", "-");
        if (base.isEmpty()) base = "project";
        if (base.length() > 40) base = base.substring(0, 40);
        String name = base + "-" + System.currentTimeMillis();
        String uploadPath = "Incoming/Apps--" + name + ".zip";

        setStatus("uploading source…");
        log("Uploading " + (zipBytes.length / 1024) + " KB to " + uploadPath + " …");
        JSONObject body = new JSONObject();
        body.put("message", "Upload source from Build Agent");
        body.put("content", android.util.Base64.encodeToString(zipBytes, android.util.Base64.NO_WRAP));
        body.put("branch", branch);
        GitHub.Resp up = GitHub.request("PUT",
                "/repos/" + repoFull + "/contents/" + uploadPath, token, body.toString());
        if (!up.ok()) {
            log("Upload failed (HTTP " + up.code + "): " + shortBody(up.body));
            setStatus("upload failed");
            return;
        }
        log("Uploaded ✅  Waiting for the importer to extract your project…");
        setStatus("extracting project…");

        String projectPath = "Apps/" + name;
        long importStart = System.currentTimeMillis();
        long importDeadline = importStart + 10L * 60 * 1000;
        boolean extracted = false;
        while (System.currentTimeMillis() < importDeadline) {
            GitHub.Resp chk = GitHub.get(
                    "/repos/" + repoFull + "/contents/" + projectPath + "?ref=" + branch, token);
            if (chk.ok()) {
                extracted = true;
                break;
            }
            GitHub.Resp rr = GitHub.get(
                    "/repos/" + repoFull + "/actions/runs?per_page=5", token);
            if (rr.ok()) {
                JSONArray arr = new JSONObject(rr.body).getJSONArray("workflow_runs");
                for (int j = 0; j < arr.length(); j++) {
                    JSONObject run = arr.getJSONObject(j);
                    String nm = GitHub.str(run, "name");
                    long ct = parseTime(GitHub.str(run, "created_at"));
                    if (!nm.contains("Import Incoming ZIP") || ct < importStart - 120000) continue;
                    if ("completed".equals(GitHub.str(run, "status"))
                            && !"success".equals(GitHub.str(run, "conclusion"))) {
                        log("ZIP import failed. Open " + GitHub.str(run, "html_url"));
                        setStatus("import failed");
                        return;
                    }
                }
            }
            Thread.sleep(5000);
            log("… still extracting");
        }
        if (!extracted) {
            log("Import did not finish in time. Check Actions in " + repoFull + ".");
            setStatus("import timed out");
            return;
        }
        log("Source is in the repo: " + projectPath);
        setStatus("triggering build…");

        long before = System.currentTimeMillis();
        JSONObject inputs = new JSONObject();
        inputs.put("project_path", projectPath);
        inputs.put("build_type", "debug");
        inputs.put("module", "");
        inputs.put("build_task", "");
        JSONObject dispatch = new JSONObject();
        dispatch.put("ref", branch);
        dispatch.put("inputs", inputs);
        GitHub.Resp d = GitHub.request("POST",
                "/repos/" + repoFull + "/actions/workflows/build-project.yml/dispatches",
                token, dispatch.toString());
        if (!d.ok() && d.code != 204) {
            log("Build trigger failed (HTTP " + d.code + "): " + shortBody(d.body));
            log("If this says 403/404, enable Actions in repo Settings → Actions.");
            setStatus("trigger failed");
            return;
        }
        log("Build triggered ✅  This usually takes 5–15 minutes.");
        setStatus("build queued…");

        long deadline = before + 70L * 60 * 1000;
        String last = "";
        int logs = 0;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(6000);
            GitHub.Resp rr = GitHub.get("/repos/" + repoFull
                    + "/actions/runs?event=workflow_dispatch&per_page=20", token);
            if (!rr.ok()) continue;
            JSONArray arr = new JSONObject(rr.body).getJSONArray("workflow_runs");
            JSONObject match = null;
            for (int j = 0; j < arr.length(); j++) {
                JSONObject run = arr.getJSONObject(j);
                String nm = GitHub.str(run, "name");
                long ct = parseTime(GitHub.str(run, "created_at"));
                if (nm.contains("Build Android Project") && ct >= before - 120000) {
                    match = run;
                    break;
                }
            }
            if (match == null) {
                if (++logs % 5 == 0) log("… waiting for the runner");
                continue;
            }
            String st = GitHub.str(match, "status");
            String conc = GitHub.str(match, "conclusion");
            if (!st.equals(last)) {
                last = st;
                log("Build: " + st + (conc.isEmpty() ? "" : " / " + conc));
                setStatus("build " + st + (conc.isEmpty() ? "" : " (" + conc + ")"));
            }
            if ("completed".equals(st)) {
                if (!"success".equals(conc)) {
                    log("Build failed (" + conc + "). Logs: " + GitHub.str(match, "html_url"));
                    setStatus("build failed");
                    return;
                }
                log("Build success ✅  Downloading the APK…");
                setStatus("downloading APK…");
                downloadArtifact(match.optLong("id", 0));
                return;
            }
        }
        log("Build did not finish in time. Check " + repoFull + " → Actions.");
        setStatus("build timed out");
    }

    private void downloadArtifact(long runId) throws Exception {
        GitHub.Resp ar = GitHub.get(
                "/repos/" + repoFull + "/actions/runs/" + runId + "/artifacts", token);
        if (!ar.ok()) {
            log("Artifact list failed (HTTP " + ar.code + ")");
            return;
        }
        JSONArray aa = new JSONObject(ar.body).getJSONArray("artifacts");
        if (aa.length() == 0) {
            log("No artifact found for this run.");
            return;
        }
        JSONObject pick = aa.getJSONObject(0);
        for (int i = 0; i < aa.length(); i++) {
            JSONObject a = aa.getJSONObject(i);
            if (GitHub.str(a, "name").startsWith("apk-")) {
                pick = a;
                break;
            }
        }
        long aid = pick.optLong("id", 0);
        String an = GitHub.str(pick, "name");
        log("Artifact: " + an + " (" + (pick.optLong("size_in_bytes", 0) / 1024) + " KB)");

        File tmp = new File(getCacheDir(), "artifact-" + aid + ".zip");
        GitHub.downloadArtifactZip(
                "/repos/" + repoFull + "/actions/artifacts/" + aid + "/zip", token, tmp);
        log("Downloaded " + (tmp.length() / 1024) + " KB — extracting the APK…");
        int saved = saveApksFromZip(tmp);
        //noinspection ResultOfMethodCallIgnored
        tmp.delete();
        if (saved == 0) {
            log("The artifact had no .apk inside.");
            setStatus("no APK found");
            return;
        }
        log("APK saved to Downloads ✅  Open Files → Downloads to install it.");
        setStatus("done ✅ APK in Downloads");
        toast("APK saved to Downloads");
    }

    private int saveApksFromZip(File zip) throws Exception {
        int saved = 0;
        try (ZipInputStream zis = new ZipInputStream(
                new BufferedInputStream(new FileInputStream(zip)))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                String entryName = e.getName();
                if (e.isDirectory()) continue;
                if (!entryName.toLowerCase(Locale.US).endsWith(".apk")) continue;
                String fileName = entryName.substring(entryName.lastIndexOf('/') + 1);
                File tmp = new File(getCacheDir(), "apk-" + saved + ".tmp");
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    copy(zis, fos);
                }
                String where = saveFileToDownloads(tmp, fileName,
                        "application/vnd.android.package-archive");
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                log("Saved " + where);
                saved++;
            }
        }
        return saved;
    }

    /** Tries public Downloads, then falls back to app-specific storage. */
    private String saveFileToDownloads(File src, String name, String mime) throws Exception {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                cv.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
                Uri uri = getContentResolver().insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) throw new Exception("insert returned null");
                OutputStream os = getContentResolver().openOutputStream(uri);
                if (os == null) throw new Exception("openOutputStream returned null");
                try {
                    copyFile(src, os);
                } finally {
                    os.close();
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                getContentResolver().update(uri, done, null, null);
                return "Downloads/" + name;
            } catch (Exception e) {
                log("MediaStore save failed (" + e.getMessage() + "), using app storage.");
            }
        } else {
            try {
                File dir = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS);
                if (!dir.exists()) //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                File out = new File(dir, name);
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    copyFile(src, fos);
                }
                return "Downloads/" + name;
            } catch (Exception e) {
                log("Public Downloads save failed (" + e.getMessage() + "), using app storage.");
            }
        }

        File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (dir == null) dir = new File(getFilesDir(), "downloads");
        if (!dir.exists()) //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        File out = new File(dir, name);
        try (FileOutputStream fos = new FileOutputStream(out)) {
            copyFile(src, fos);
        }
        return out.getAbsolutePath();
    }

    private static void copyFile(File src, OutputStream out) throws Exception {
        try (InputStream in = new FileInputStream(src)) {
            copy(in, out);
        }
    }

    /* -------------------------------------------------------------- helpers */

    private void askStoragePermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 42);
        }
    }

    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            toast("Open in a browser: " + url);
        }
    }

    private String enc(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private String shortBody(String body) {
        if (body == null) return "";
        body = body.replace('\n', ' ').trim();
        return body.length() > 200 ? body.substring(0, 200) : body;
    }

    private long parseTime(String s) {
        if (s == null || s.isEmpty()) return 0;
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("UTC"));
            return f.parse(s).getTime();
        } catch (ParseException e) {
            return 0;
        }
    }

    private static void copy(InputStream in, OutputStream out) throws Exception {
        byte[] buf = new byte[32768];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (in != null) {
            copy(in, out);
            in.close();
        }
        return out.toByteArray();
    }
}
