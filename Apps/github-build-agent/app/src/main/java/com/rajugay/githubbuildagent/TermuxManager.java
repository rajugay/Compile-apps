package com.rajugay.githubbuildagent;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.app.PendingIntent;
import android.os.Build;
import android.os.Bundle;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Real Termux integration through the supported RUN_COMMAND intent.
 *
 * Anti Gem never bundles or silently installs Termux, never bypasses the
 * RUN_COMMAND permission or Termux's allow-external-apps setting, and never
 * shows a terminal. It sends fixed, versioned setup/server scripts and reads
 * back stdout, stderr and the exit code through a PendingIntent.
 */
final class TermuxManager {

    static final String PKG = "com.termux";
    static final String SERVICE = "com.termux.app.RunCommandService";
    static final String ACTION = "com.termux.RUN_COMMAND";
    static final String PERMISSION = "com.termux.permission.RUN_COMMAND";

    static final String HOME = "/data/data/com.termux/files/home";
    static final String PREFIX = "/data/data/com.termux/files/usr";
    static final String BASH = PREFIX + "/bin/bash";
    static final String DIR = HOME + "/.antigem";
    static final String SERVER_SCRIPT = DIR + "/antigem-server.sh";

    static final String PREP = "prep";
    static final String INSTALL = "install";
    static final String VERIFY = "verify";
    static final String START = "start";
    static final String STOP = "stop";
    static final String RESTART = "restart";

    private static final String EXTRA_PATH = "com.termux.RUN_COMMAND_PATH";
    private static final String EXTRA_ARGS = "com.termux.RUN_COMMAND_ARGUMENTS";
    private static final String EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR";
    private static final String EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND";
    private static final String EXTRA_LABEL = "com.termux.RUN_COMMAND_COMMAND_LABEL";
    private static final String EXTRA_DESC = "com.termux.RUN_COMMAND_COMMAND_DESCRIPTION";
    private static final String EXTRA_PENDING = "com.termux.RUN_COMMAND_PENDING_INTENT";
    private static final String EXTRA_STDIN = "com.termux.RUN_COMMAND_STDIN";

    private static final AtomicInteger NEXT_ID = new AtomicInteger(4100);
    private static Callback callback;

    private TermuxManager() {}

    interface Callback {
        void onTermuxResult(Result result);
    }

    static final class Result {
        final String action;
        final int exit;
        final String stdout;
        final String stderr;
        final String error;
        final long at;

        Result(String action, int exit, String stdout, String stderr, String error) {
            this.action = action;
            this.exit = exit;
            this.stdout = stdout == null ? "" : stdout;
            this.stderr = stderr == null ? "" : stderr;
            this.error = error == null ? "" : error;
            this.at = System.currentTimeMillis();
        }

        boolean ok() {
            return error.isEmpty() && exit == 0;
        }

        String log() {
            StringBuilder sb = new StringBuilder();
            if (!error.isEmpty()) sb.append(error).append('\n');
            if (!stdout.trim().isEmpty()) sb.append(stdout.trim());
            if (!stderr.trim().isEmpty()) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(stderr.trim());
            }
            String s = sb.toString().trim();
            if (s.isEmpty()) s = "exit code " + exit;
            return s;
        }
    }

    /* ------------------------------------------------------------- detection */

    static PackageInfo info(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(PKG, 0);
        } catch (Exception e) {
            return null;
        }
    }

    static boolean installed(Context c) {
        return info(c) != null;
    }

    static String versionName(Context c) {
        PackageInfo i = info(c);
        if (i == null) return "";
        return i.versionName == null ? "" : i.versionName;
    }

    /**
     * RUN_COMMAND results need Termux >= 0.109; older versions can run the
     * command but cannot report progress back, so setup requires 0.109+.
     */
    static boolean supportsResults(Context c) {
        return compareVersions(versionName(c), "0.109") >= 0;
    }

    static boolean permissionGranted(Context c) {
        try {
            return c.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED;
        } catch (Exception e) {
            return false;
        }
    }

    static boolean ready(Context c) {
        return prefs(c).getBoolean("termux_ready", false)
                && prefs(c).getBoolean("termux_ext_ok", false);
    }

    static boolean resultsVerified(Context c) {
        return prefs(c).getBoolean("termux_ext_ok", false);
    }

    static void setCallback(Callback cb) {
        callback = cb;
    }

    static void clearCallback(Callback cb) {
        if (callback == cb) callback = null;
    }

    static Result last(Context c, String action) {
        try {
            String raw = prefs(c).getString("termux_last_" + action, "");
            if (raw == null || raw.isEmpty()) return null;
            JSONObject o = new JSONObject(raw);
            return new Result(o.optString("action", action), o.optInt("exit", 0),
                    o.optString("stdout", ""), o.optString("stderr", ""),
                    o.optString("error", ""));
        } catch (Exception e) {
            return null;
        }
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("agent", Context.MODE_PRIVATE);
    }

    static int compareVersions(String a, String b) {
        if (a == null || a.trim().isEmpty()) return -1;
        String[] pa = a.trim().split("[^0-9]+");
        String[] pb = b.trim().split("[^0-9]+");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int x = part(pa, i);
            int y = part(pb, i);
            if (x != y) return x < y ? -1 : 1;
        }
        return 0;
    }

    private static int part(String[] p, int i) {
        if (i >= p.length || p[i].isEmpty()) return 0;
        try {
            return Integer.parseInt(p[i]);
        } catch (Exception e) {
            return 0;
        }
    }

    /* --------------------------------------------------------------- execute */

    /** Runs a bash script through RUN_COMMAND and returns immediately. */
    static void runScript(Context c, String action, String script, Callback cb)
            throws Exception {
        Intent i = baseIntent(c, action);
        i.putExtra(EXTRA_ARGS, new String[]{"-c", script});
        send(c, i, action, cb);
    }

    /** Runs the managed server script in Termux home with plain arguments. */
    static void runServerScript(Context c, String action, String port, String pass,
                                String provider, String key, Callback cb) throws Exception {
        Intent i = baseIntent(c, action);
        i.putExtra(EXTRA_ARGS, new String[]{
                SERVER_SCRIPT, action, port,
                provider == null ? "" : provider
        });
        i.putExtra(EXTRA_STDIN,
                (pass == null ? "" : pass) + "\n" + (key == null ? "" : key) + "\n");
        send(c, i, action, cb);
    }

    private static Intent baseIntent(Context c, String action) {
        Intent i = new Intent();
        i.setClassName(PKG, SERVICE);
        i.setAction(ACTION);
        i.putExtra(EXTRA_PATH, BASH);
        i.putExtra(EXTRA_WORKDIR, HOME);
        i.putExtra(EXTRA_BACKGROUND, true);
        i.putExtra(EXTRA_LABEL, "Anti Gem \u00b7 " + action);
        i.putExtra(EXTRA_DESC, "Controlled Anti Gem " + action + " step for the OpenCode runtime.");
        return i;
    }

    private static void send(Context c, Intent i, String action, Callback cb) throws Exception {
        if (!installed(c)) throw new IllegalStateException("Termux is not installed");
        if (!permissionGranted(c)) {
            throw new SecurityException("RUN_COMMAND permission is not granted to Anti Gem");
        }
        int id = NEXT_ID.incrementAndGet();
        Intent result = new Intent(c, TermuxResultReceiver.class);
        result.setAction(TermuxResultReceiver.ACTION);
        result.putExtra("job_id", id);
        result.putExtra("job_action", action);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(c, id, result, flags);
        i.putExtra(EXTRA_PENDING, pi);
        if (cb != null) callback = cb;
        try {
            c.startService(i);
        } catch (Exception e) {
            throw new Exception(friendly(e), e);
        }
    }

    static String friendly(Exception e) {
        String m = e.getMessage() == null ? e.toString() : e.getMessage();
        if (e instanceof SecurityException) {
            return "Termux rejected the command: grant \"Run commands in Termux environment\" "
                    + "to Anti Gem in Android Settings";
        }
        if (m.contains("allow-external-apps")) {
            return "Termux blocked the command: set allow-external-apps=true in "
                    + "~/.termux/termux.properties and restart Termux";
        }
        if (m.contains("not found") || m.contains("Unable to start service")) {
            return "Termux is installed but its RUN_COMMAND service did not start. "
                    + "Open Termux once, then retry. (" + m + ")";
        }
        return m;
    }

    /* ------------------------------------------------------------- callbacks */

    /** Called by TermuxResultReceiver; also persists the result for reconnects. */
    static void deliver(Context c, String action, int exit, String out, String err,
                        int errCode, String errMsg) {
        String error = "";
        if (errCode != 0 && errCode != -1) {
            error = errMsg == null || errMsg.trim().isEmpty()
                    ? "Termux execution error " + errCode : errMsg.trim();
        } else if (errMsg != null && !errMsg.trim().isEmpty()
                && !"null".equals(errMsg.trim()) && exit != 0) {
            error = errMsg.trim();
        }
        if (error.contains("allow-external-apps")) error = friendlyAllow(error);

        Result r = new Result(action, exit, out, err, error);
        try {
            JSONObject o = new JSONObject();
            o.put("action", action);
            o.put("exit", exit);
            o.put("stdout", cap(r.stdout));
            o.put("stderr", cap(r.stderr));
            o.put("error", cap(r.error));
            o.put("at", r.at);
            SharedPreferences.Editor e = prefs(c).edit()
                    .putString("termux_last_" + action, o.toString());
            // A result bundle proves Termux accepted the external command.
            if (errCode == 0 || errCode == -1) e.putBoolean("termux_ext_ok", true);
            e.apply();
        } catch (Exception ignored) {}

        Callback cb = callback;
        if (cb != null) cb.onTermuxResult(r);
    }

    private static String friendlyAllow(String msg) {
        return "Termux blocked external commands. Enable allow-external-apps=true in "
                + "~/.termux/termux.properties, restart Termux, then retry. (" + msg + ")";
    }

    private static String cap(String s) {
        if (s == null) return "";
        return s.length() > 20000 ? s.substring(s.length() - 20000) : s;
    }

    /* --------------------------------------------------------------- scripts */

    static String raw(Context c, int res) {
        try (InputStream in = c.getResources().openRawResource(res)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    static String prepScript(Context c) {
        return raw(c, R.raw.antigem_prep);
    }

    static String installScript(Context c) {
        return raw(c, R.raw.antigem_install);
    }

    /**
     * Installs the managed server launcher in Termux home, then verifies the
     * executable and its serve flags. The launcher is written first so a
     * successful verify always leaves a startable server script behind.
     */
    static String verifyScript(Context c) {
        String server = raw(c, R.raw.antigem_server);
        String verify = raw(c, R.raw.antigem_verify);
        return "mkdir -p " + DIR + "\n"
                + "cat > \"" + SERVER_SCRIPT + "\" <<'ANTIGEM_SERVER_SCRIPT'\n"
                + server
                + (server.endsWith("\n") ? "" : "\n")
                + "ANTIGEM_SERVER_SCRIPT\n"
                + "chmod 700 \"" + SERVER_SCRIPT + "\"\n"
                + "echo \"server script: " + SERVER_SCRIPT + "\"\n"
                + verify;
    }

    /* ----------------------------------------------------------------- misc */

    static void persistReady(Context c, String version) {
        prefs(c).edit()
                .putBoolean("termux_ready", true)
                .putString("termux_version", version == null ? "" : version)
                .putLong("termux_ready_at", System.currentTimeMillis())
                .apply();
    }

    static String status(Context c) {
        if (!installed(c)) return "Termux not installed";
        if (!permissionGranted(c)) return "Termux " + versionName(c) + " \u00b7 permission needed";
        if (!ready(c)) return "Termux " + versionName(c) + " \u00b7 setup incomplete";
        return "Termux " + versionName(c) + " \u00b7 ready";
    }
}
