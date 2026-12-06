package com.rajugay.githubbuildagent;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Keeps the bundled OpenCode server alive while the user wants it running.
 *
 * The server is a child process of this app (proot + libopencode_bin.so). A
 * foreground service is what stops Android from freezing or killing that
 * process when Anti Gem is in the background. The service never claims
 * success from a flag: it only reports "running" after a real HTTP probe.
 */
public class RuntimeService extends Service {

    private static final String CHANNEL = "opencode_runtime";
    private static final int NOTIF_ID = 41;
    private static final long HEALTH_WAIT_MS = 60000;

    private volatile Process process;
    private volatile int activePort;
    private volatile boolean stopping;
    private volatile boolean working;
    private Thread worker;

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (LocalRuntime.ACTION_STOP.equals(action)) {
            stopEverything("stopped", "Stopped by you");
            return START_NOT_STICKY;
        }

        int port = intent == null
                ? LocalRuntime.port(this)
                : intent.getIntExtra(LocalRuntime.EXTRA_PORT, LocalRuntime.port(this));
        activePort = port;
        // A START intent means the user (or app-start auto-setup) wants it on.
        LocalRuntime.prefs(this).edit().putBoolean("oc_enabled", true).apply();
        goForeground("Starting", "127.0.0.1:" + port);
        start(port);
        return START_NOT_STICKY;
    }

    /* --------------------------------------------------------------- start */

    private synchronized void start(final int port) {
        if (working) return;
        if (!LocalRuntime.available(this)) {
            LocalRuntime.setState(this, "unavailable",
                    "Bundled runtime files are missing from this APK");
            stopSelf();
            return;
        }
        if (process != null && process.isAlive() && activePort == port) {
            LocalRuntime.setState(this, "running", "127.0.0.1:" + port);
            goForeground("Running", "127.0.0.1:" + port);
            return;
        }
        working = true;
        stopping = false;
        worker = new Thread(() -> runStart(port), "opencode-start");
        worker.start();
    }

    private void runStart(int port) {
        SharedPreferences prefs = LocalRuntime.prefs(this);
        String password = Secret.get(this, prefs, "oc_pass");
        // antigem/antigem ensures the terminal OpenCode launcher on every
        // server start; same here (idempotent, rewrites only on change).
        LocalRuntime.ensureTerminalSetup(this);

        stopProcess();
        File home = new File(getFilesDir(), "home");
        File tmp = new File(getCacheDir(), "opencode-tmp");
        if (!home.isDirectory() && !home.mkdirs()) {
            fail("Cannot create the runtime home directory");
            return;
        }
        if (!tmp.isDirectory() && !tmp.mkdirs()) {
            fail("Cannot create the runtime temp directory");
            return;
        }
        File log = new File(getFilesDir(), "runtime.log");
        try {
            // Start from a clean log so the error shown to the user is current.
            new FileOutputStream(log, false).close();
        } catch (Exception ignored) {}

        File nd = LocalRuntime.nativeDir(this);
        String opencode = new File(nd, "libopencode_bin.so").getAbsolutePath();
        String proot = new File(nd, "libproot.so").getAbsolutePath();
        String tagfix = new File(nd, "libtagfix.so").getAbsolutePath();

        ProcessBuilder pb = new ProcessBuilder(
                proot,
                "-b", tmp.getAbsolutePath() + ":/tmp",
                opencode,
                "serve",
                "--hostname", "127.0.0.1",
                "--port", String.valueOf(port));
        pb.directory(home);
        pb.redirectErrorStream(true);

        Map<String, String> env = pb.environment();
        env.put("HOME", home.getAbsolutePath());
        env.put("TMPDIR", tmp.getAbsolutePath());
        env.put("TEMP", tmp.getAbsolutePath());
        env.put("TMP", tmp.getAbsolutePath());
        env.put("OPENCODE_TMPDIR", tmp.getAbsolutePath());
        env.put("ANDROID_ROOT", "/system");
        env.put("LD_LIBRARY_PATH", nd.getAbsolutePath());
        // proot NEEDs libtalloc.so.2, but the bundled file is libtalloc.so:
        // preloading it satisfies the dependency by SONAME. tagfix fixes
        // OpenCode's /tmp handling. proot also needs its loader helper and
        // a writable temp dir; both compiled-in defaults point at a
        // Termux prefix that does not exist on this phone.
        env.put("LD_PRELOAD", new File(nd, "libtalloc.so").getAbsolutePath()
                + ":" + tagfix);
        env.put("PROOT_LOADER", new File(nd, "libproot_loader.so").getAbsolutePath());
        env.put("PROOT_TMP_DIR", tmp.getAbsolutePath());
        env.put("OPENCODE_EXPERIMENTAL_DISABLE_FILEWATCHER", "true");
        env.put("OPENTUI_LIB_PATH", new File(nd, "libopentui.so").getAbsolutePath());
        env.put("OPENCODE_DISABLE_TUI_AUDIO", "1");
        LocalRuntime.providerEnv(env, prefs.getString("oc_provider", ""),
                Secret.get(this, prefs, "oc_key"));
        if (password != null && !password.isEmpty()) {
            env.put("OPENCODE_SERVER_PASSWORD", password);
        }

        Process p;
        try {
            p = pb.start();
        } catch (Exception e) {
            fail("Could not start the bundled runtime: " + e);
            return;
        }
        process = p;
        activePort = port;
        long startedAt = System.currentTimeMillis();
        prefs.edit()
                .putLong("local_started_at", startedAt)
                .apply();
        LocalRuntime.setState(this, "starting", "127.0.0.1:" + port + " · booting");

        Thread pump = new Thread(() -> pumpLog(p, log), "opencode-log");
        pump.setDaemon(true);
        pump.start();
        Thread watch = new Thread(() -> watchExit(p), "opencode-watch");
        watch.setDaemon(true);
        watch.start();

        String user = prefs.getString("oc_user", "opencode");
        long deadline = System.currentTimeMillis() + HEALTH_WAIT_MS;
        int attempt = 0;
        while (!stopping && System.currentTimeMillis() < deadline) {
            if (!p.isAlive()) break;
            attempt++;
            int code = GitHub.codeBasic("http://127.0.0.1:" + port + "/config", user, password);
            if (code > 0 && code != 404 && p.isAlive()) {
                LocalRuntime.setState(this, "running",
                        "127.0.0.1:" + port + " · HTTP " + code);
                if (!stopping) goForeground("Running", "127.0.0.1:" + port);
                working = false;
                return;
            }
            if (attempt % 6 == 0) {
                LocalRuntime.setState(this, "starting",
                        "127.0.0.1:" + port + " · waiting for the server");
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        if (stopping) {
            working = false;
            return;
        }
        String why = p.isAlive()
                ? "Server did not answer on 127.0.0.1:" + port + " within 60s"
                : "Server exited" + (readTail(log).isEmpty() ? "" : " · " + tailLine(log));
        stopProcess();
        fail(why);
    }

    private void fail(String why) {
        LocalRuntime.setState(this, "error", why);
        working = false;
        stopForegroundCompat();
        stopSelf();
    }

    private void pumpLog(Process p, File log) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                p.getInputStream(), StandardCharsets.UTF_8));
             FileOutputStream out = new FileOutputStream(log, true)) {
            String line;
            while ((line = r.readLine()) != null) {
                out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (Exception ignored) {
        }
    }

    private void watchExit(Process p) {
        try {
            int code = p.waitFor();
            if (!stopping && process == p) {
                // The user did not ask for this: surface it instead of lying.
                LocalRuntime.setState(this, "error",
                        "Server stopped unexpectedly (exit " + code + ")"
                                + (tailLine(new File(getFilesDir(), "runtime.log")).isEmpty()
                                ? "" : " · " + tailLine(new File(getFilesDir(), "runtime.log"))));
                stopForegroundCompat();
                stopSelf();
            }
        } catch (InterruptedException ignored) {
        }
    }

    private String readTail(File f) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            long skip = Math.max(0, f.length() - 4096);
            if (skip > 0) in.skip(skip);
            byte[] all = new byte[(int) Math.min(f.length(), 4096)];
            int off = 0;
            while (off < all.length) {
                int n = in.read(all, off, all.length - off);
                if (n <= 0) break;
                off += n;
            }
            return new String(all, 0, off, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private String tailLine(File f) {
        String tail = readTail(f).trim();
        if (tail.isEmpty()) return "";
        String[] lines = tail.split("\n");
        return lines[lines.length - 1].trim();
    }

    /* ---------------------------------------------------------------- stop */

    private synchronized void stopEverything(String state, String detail) {
        // Remember the user stopped it, so app-start auto-setup stays off.
        LocalRuntime.prefs(this).edit().putBoolean("oc_enabled", false).apply();
        stopping = true;
        working = false;
        stopProcess();
        LocalRuntime.setState(this, state, detail);
        stopForegroundCompat();
        stopSelf();
    }

    private void stopProcess() {
        Process p = process;
        process = null;
        if (p != null && p.isAlive()) {
            p.destroy();
            try {
                p.waitFor();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            if (p.isAlive()) p.destroyForcibly();
        }
        killOrphans();
    }

    /**
     * proot runs the server as its child; killing proot is not always enough.
     * Only processes whose command line contains this app's own runtime path
     * are touched, so nothing else on the phone can be hit.
     */
    private void killOrphans() {
        String marker = new File(LocalRuntime.nativeDir(this),
                "libopencode_bin.so").getAbsolutePath();
        File[] pids = new File("/proc").listFiles();
        if (pids == null) return;
        for (File dir : pids) {
            String name = dir.getName();
            if (name.isEmpty() || !Character.isDigit(name.charAt(0))) continue;
            int pid;
            try {
                pid = Integer.parseInt(name);
            } catch (Exception e) {
                continue;
            }
            if (pid == android.os.Process.myPid()) continue;
            String cmdline = readCmdline(pid);
            if (cmdline.contains(marker)) {
                android.os.Process.killProcess(pid);
            }
        }
    }

    private static String readCmdline(int pid) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(
                new File("/proc/" + pid + "/cmdline"))) {
            byte[] b = new byte[4096];
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n <= 0) break;
                off += n;
            }
            return new String(b, 0, off, StandardCharsets.UTF_8).replace('\0', ' ');
        } catch (Exception e) {
            return "";
        }
    }

    @Override
    public void onDestroy() {
        stopping = true;
        stopProcess();
        super.onDestroy();
    }

    /* -------------------------------------------------------- notification */

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL,
                "OpenCode runtime", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Keeps the built-in OpenCode server running");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private void goForeground(String title, String text) {
        Notification n = notification(title, text);
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private Notification notification(String title, String text) {
        Intent open = new Intent(this, ChatActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 1, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stop = new Intent(this, RuntimeService.class);
        stop.setAction(LocalRuntime.ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 2, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_ai)
                .setContentTitle("Anti Gem · " + title)
                .setContentText(text)
                .setContentIntent(openPi)
                .setOngoing(true)
                .setShowWhen(false)
                .addAction(new Notification.Action.Builder(
                        android.graphics.drawable.Icon.createWithResource(
                                this, R.drawable.ic_ai),
                        "Stop", stopPi).build());
        return b.build();
    }

    private void stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
    }
}
