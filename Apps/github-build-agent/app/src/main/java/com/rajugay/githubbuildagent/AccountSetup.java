package com.rajugay.githubbuildagent;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONObject;

/**
 * Zero-setup account onboarding.
 *
 * The whole project now lives in ONE repo (compile-apps): the AntiGem
 * build-agent app ({@code Apps/github-build-agent}), the AntiGem IDE
 * source ({@code AntiGem-IDE/}), the universal CI workflow and Shared
 * scripts. A new user should not have to assemble any of that: after
 * GitHub login this class forks {@code rajugay/Compile-apps} into the
 * user's own account (once), so their account contains the entire
 * project — app source, IDE source and build system — ready to use.
 * The private {@code compile-apps-builds} workspace + workflow seeding
 * remains the Projects tab's existing flow on top of it.
 *
 * Idempotent and safe to call from every login/resume: it first checks
 * whether the fork already exists and does nothing then.
 */
public final class AccountSetup {

    private static final String TAG = "AntiGemSetup";
    /** The one unified repo (app + IDE + compiler), forked per user. */
    public static final String SOURCE_REPO = "rajugay/Compile-apps";
    public static final String PROJECT_NAME = "Compile-apps";
    public static final String PREF_KEY = "account_project";
    public static final String PREF_AT_KEY = "account_project_at";

    private static volatile boolean running;

    private AccountSetup() {}

    public interface Callback {
        void onDone(boolean ok, String message);
    }

    public static boolean isDone(Context c) {
        return !prefs(c).getString(PREF_KEY, "").isEmpty();
    }

    public static String project(Context c) {
        return prefs(c).getString(PREF_KEY, "");
    }

    /**
     * Ensures the unified project exists in the logged-in user's account.
     * Blocking — call from a background thread. {@code cb} may be null.
     */
    public static void ensure(Context c, Callback cb) {
        SharedPreferences p = prefs(c);
        String token = p.getString("token", "");
        String login = p.getString("login", "");
        if (token.isEmpty() || login.isEmpty()) {
            if (cb != null) cb.onDone(false, "GitHub login required first");
            return;
        }
        if (running) {
            if (cb != null) cb.onDone(false, "Account setup already running…");
            return;
        }
        running = true;
        try {
            run(c, token, login, cb);
        } finally {
            running = false;
        }
    }

    /** Fire-and-forget variant used at login/app-start (background thread). */
    public static void ensureAsync(final Context c) {
        if (isDone(c)) return;
        new Thread(() -> ensure(c.getApplicationContext(), null),
                "antigem-account-setup").start();
    }

    private static void run(Context c, String token, String login, Callback cb) {
        String target = login + "/" + PROJECT_NAME;
        // Maintainer's own account: the source repo itself is the project.
        String source = SOURCE_REPO;
        boolean isSourceOwner = source.startsWith(login + "/");

        try {
            if (!isSourceOwner) {
                GitHub.Resp mine = GitHub.get("/repos/" + target, token);
                if (!mine.ok() && mine.code == 404) {
                    Log.i(TAG, "Creating your project: forking " + source + " …");
                    JSONObject body = new JSONObject().put("name", PROJECT_NAME);
                    GitHub.Resp fork = GitHub.request("POST",
                            "/repos/" + source + "/forks", token, body.toString());
                    if (!fork.ok() && fork.code != 202) {
                        String msg = "Fork failed (HTTP " + fork.code + "): "
                                + shortBody(fork.body);
                        Log.e(TAG, msg);
                        if (cb != null) cb.onDone(false, msg);
                        return;
                    }
                    // Fork creation is asynchronous on GitHub's side: poll.
                    long deadline = System.currentTimeMillis() + 120000;
                    boolean ready = false;
                    while (System.currentTimeMillis() < deadline) {
                        Thread.sleep(5000);
                        GitHub.Resp check = GitHub.get("/repos/" + target, token);
                        if (check.ok()) {
                            ready = true;
                            break;
                        }
                    }
                    if (!ready) {
                        String msg = "Your project repo is being created — "
                                + "open Anti Gem again in a minute and it will finish automatically.";
                        Log.w(TAG, msg);
                        if (cb != null) cb.onDone(false, msg);
                        return;
                    }
                } else if (!mine.ok()) {
                    String msg = "Could not check your account project (HTTP "
                            + mine.code + ")";
                    Log.e(TAG, msg);
                    if (cb != null) cb.onDone(false, msg);
                    return;
                }
            }

            // Forks ship with Actions disabled until first use; ask GitHub to
            // enable the unified build workflow when possible (best effort —
            // a push to the fork enables it too).
            try {
                GitHub.request("PUT", "/repos/" + target
                        + "/actions/workflows/build-all-changed.yml/enable", token, null);
            } catch (Exception ignored) {}

            prefs(c).edit()
                    .putString(PREF_KEY, target)
                    .putLong(PREF_AT_KEY, System.currentTimeMillis())
                    .apply();
            String msg = "Your project is ready: " + target
                    + " (app + IDE + APK compiler, all in one repo)";
            Log.i(TAG, msg);
            if (cb != null) cb.onDone(true, msg);
        } catch (Exception e) {
            Log.e(TAG, "Account setup failed", e);
            if (cb != null) cb.onDone(false, "Account setup failed: " + e.getMessage());
        }
    }

    private static String shortBody(String b) {
        if (b == null) return "";
        b = b.trim();
        return b.length() > 140 ? b.substring(0, 140) + "…" : b;
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("agent", Context.MODE_PRIVATE);
    }
}
