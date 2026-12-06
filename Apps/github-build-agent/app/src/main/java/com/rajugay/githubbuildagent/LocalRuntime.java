package com.rajugay.githubbuildagent;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.util.Map;

/**
 * The OpenCode runtime that ships inside the APK. There is no Termux and no
 * external app: {@code proot} + the aarch64 OpenCode binary are native
 * libraries of this app, started as a child process of the foreground
 * {@link RuntimeService} and reached over 127.0.0.1.
 */
public final class LocalRuntime {

    public static final String ACTION_START = "com.rajugay.githubbuildagent.runtime.START";
    public static final String ACTION_STOP = "com.rajugay.githubbuildagent.runtime.STOP";
    public static final String EXTRA_PORT = "port";

    public static final String STATE_KEY = "local_state";
    public static final String DETAIL_KEY = "local_detail";
    public static final String PID_KEY = "local_pid";
    public static final String DEFAULT_PORT = "4096";

    public interface Listener {
        void onRuntimeChanged(String state, String detail);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static Listener listener;

    private LocalRuntime() {}

    public static void setListener(Listener l) {
        listener = l;
    }

    public static void clearListener(Listener l) {
        if (listener == l) listener = null;
    }

    public static File nativeDir(Context c) {
        return new File(c.getApplicationInfo().nativeLibraryDir);
    }

    public static boolean available(Context c) {
        return new File(nativeDir(c), "libopencode_bin.so").isFile()
                && new File(nativeDir(c), "libproot.so").isFile()
                && new File(nativeDir(c), "libproot_loader.so").isFile()
                && new File(nativeDir(c), "libtagfix.so").isFile();
    }

    public static int port(Context c) {
        String p = prefs(c).getString("oc_port", DEFAULT_PORT).trim();
        try {
            int n = Integer.parseInt(p);
            return n > 0 && n < 65536 ? n : Integer.parseInt(DEFAULT_PORT);
        } catch (Exception e) {
            return Integer.parseInt(DEFAULT_PORT);
        }
    }

    public static String base(Context c) {
        return "http://127.0.0.1:" + port(c);
    }

    public static String state(Context c) {
        return prefs(c).getString(STATE_KEY, "stopped");
    }

    public static String detail(Context c) {
        return prefs(c).getString(DETAIL_KEY, "");
    }

    public static void start(Context c, int port) {
        Intent i = new Intent(c, RuntimeService.class);
        i.setAction(ACTION_START);
        i.putExtra(EXTRA_PORT, port);
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            c.startForegroundService(i);
        } else {
            c.startService(i);
        }
    }

    public static void stop(Context c) {
        Intent i = new Intent(c, RuntimeService.class);
        i.setAction(ACTION_STOP);
        c.startService(i);
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("agent", Context.MODE_PRIVATE);
    }

    static void setState(Context c, String state, String detail) {
        prefs(c).edit()
                .putString(STATE_KEY, state)
                .putString(DETAIL_KEY, detail == null ? "" : detail)
                .putLong("local_state_at", System.currentTimeMillis())
                .apply();
        notifyListener(state, detail == null ? "" : detail);
    }

    static void notifyListener(final String state, final String detail) {
        MAIN.post(() -> {
            Listener l = listener;
            if (l != null) l.onRuntimeChanged(state, detail);
        });
    }

    /** Adds the provider API key using the environment name OpenCode expects. */
    public static void providerEnv(Map<String, String> env, String provider, String key) {
        if (key == null || key.trim().isEmpty()) return;
        switch (provider == null ? "" : provider) {
            case "openai":
                env.put("OPENAI_API_KEY", key);
                break;
            case "anthropic":
                env.put("ANTHROPIC_API_KEY", key);
                break;
            case "google":
                env.put("GOOGLE_GENERATIVE_AI_API_KEY", key);
                env.put("GEMINI_API_KEY", key);
                break;
            case "groq":
                env.put("GROQ_API_KEY", key);
                break;
            case "openrouter":
                env.put("OPENROUTER_API_KEY", key);
                break;
            default:
                break;
        }
    }
}
