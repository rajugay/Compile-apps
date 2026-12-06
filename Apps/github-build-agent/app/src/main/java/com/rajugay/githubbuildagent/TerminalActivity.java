package com.rajugay.githubbuildagent;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Real PTY terminal inside Anti Gem, replacing the old line-based shell.
 *
 * Uses the Termux terminal-emulator/terminal-view libraries (the same ones
 * antigem/antigem uses): `libtermux.so` forkptys the shell, the emulator
 * renders VT/xterm escape sequences, and full-screen apps — including bare
 * `opencode` (its OpenTUI TUI), vim, less — work like in a desktop terminal.
 * The shell is still Android's own /system/bin/sh (mksh) with toybox
 * commands, in this app's private storage, with the bundled OpenCode CLI
 * auto-set-up at start (see {@link LocalRuntime#ensureTerminalSetup}).
 */
public class TerminalActivity extends Activity
        implements TerminalSessionClient, TerminalViewClient {

    private static final String TAG = "AntiGemTerminal";

    private Ui ui;
    private TerminalView termView;
    private TextView status;
    private TextView dot;
    private TerminalSession session;
    private boolean ctrlToggle;
    private TextView ctrlBtn;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Ui.theme(this);
        ui = Ui.of(this);
        try {
            setContentView(buildShell());
        } catch (Throwable t) {
            TextView tv = new TextView(this);
            tv.setText("Terminal could not start.\n\n" + t);
            tv.setTextSize(13);
            tv.setPadding(40, 80, 40, 40);
            setContentView(tv);
            return;
        }
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        // Start after first layout so the emulator gets a real size; a
        // zero-size attach can leave the session stuck at 0 cols/rows.
        termView.post(() -> {
            if (termView.getWidth() > 0) {
                startSession();
            } else {
                termView.getViewTreeObserver().addOnGlobalLayoutListener(
                        new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                            @Override
                            public void onGlobalLayout() {
                                termView.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                                startSession();
                            }
                        });
            }
        });
        termView.requestFocus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (Ui.isDark(this) != ui.dark) {
            recreate();
        }
    }

    @Override
    protected void onDestroy() {
        if (session != null) {
            session.finishIfRunning();
            session = null;
        }
        super.onDestroy();
    }

    /* ------------------------------------------------------------- layout */

    private View buildShell() {
        Ui.SwipeRoot root = new Ui.SwipeRoot(this, "terminal");
        root.setBackgroundColor(ui.bg);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(ui.dp(18), ui.dp(16), ui.dp(12), ui.dp(6));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(ui.text("Terminal", 22, ui.text, true));
        titles.addView(ui.text("Full-screen Linux terminal · PTY inside Anti Gem",
                11, ui.muted, false));
        header.addView(titles, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout state = new LinearLayout(this);
        state.setOrientation(LinearLayout.HORIZONTAL);
        state.setGravity(Gravity.CENTER_VERTICAL);
        dot = new TextView(this);
        dot.setBackground(ui.pill(ui.amber, 10, 0));
        state.addView(dot, new LinearLayout.LayoutParams(ui.dp(8), ui.dp(8)));
        status = ui.text("starting", 10, ui.muted, true);
        status.setPadding(ui.dp(6), 0, 0, 0);
        state.addView(status);
        header.addView(state);
        root.addView(header);

        termView = new TerminalView(this, null);
        termView.setTerminalViewClient(this);
        termView.setTextSize(Math.round(13f * getResources().getDisplayMetrics().density));
        termView.setTypeface(Typeface.MONOSPACE);
        termView.setBackgroundColor(0xFF0B0F14);
        termView.setFocusable(true);
        termView.setFocusableInTouchMode(true);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        tp.setMargins(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(4));
        root.addView(termView, tp);

        root.addView(ui.divider());
        root.addView(extraKeysRow());
        root.addView(ui.divider());
        root.addView(ui.bottomNav(this, "terminal"));
        return root;
    }

    private View extraKeysRow() {
        HorizontalScrollView hscroll = new HorizontalScrollView(this);
        hscroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(ui.dp(8), ui.dp(4), ui.dp(8), ui.dp(4));

        addKey(row, "Esc", "\u001B");
        addKey(row, "Tab", "\t");
        addKey(row, "Ctrl+C", "");
        ctrlBtn = addKey(row, "Ctrl", null);
        addKey(row, "←", "[D");
        addKey(row, "↑", "[A");
        addKey(row, "↓", "[B");
        addKey(row, "→", "[C");
        addKey(row, "PgUp", "[5~");
        addKey(row, "PgDn", "[6~");
        addKey(row, "Home", "[H");
        addKey(row, "End", "[F");
        addKey(row, "Enter", "\r");
        addKey(row, "Ctrl+L", "\f");
        addKey(row, "Paste", null);
        addKey(row, "Restart", null);
        hscroll.addView(row);
        return hscroll;
    }

    private TextView addKey(LinearLayout row, String label, final String bytes) {
        TextView t = ui.text(label, 12, ui.accent, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = ui.dp(6);
        t.setBackground(ui.pill(ui.accentSoft, 9, 0));
        Ui.pressable(t);
        t.setOnClickListener(v -> {
            if ("Ctrl".equals(label)) {
                ctrlToggle = !ctrlToggle;
                t.setAlpha(ctrlToggle ? 1f : 0.85f);
                t.setBackground(ui.pill(ctrlToggle ? ui.accent : ui.accentSoft, 9, 0));
                t.setTextColor(ctrlToggle ? 0xFFFFFFFF : ui.accent);
                termView.requestFocus();
                return;
            }
            if ("Paste".equals(label)) {
                pasteFromClipboard();
                return;
            }
            if ("Restart".equals(label)) {
                startSession();
                return;
            }
            writeBytes(bytes);
            termView.requestFocus();
        });
        row.addView(t, lp);
        return t;
    }

    /* ------------------------------------------------------------ session */

    private void startSession() {
        if (session != null) {
            session.finishIfRunning();
            session = null;
        }
        ctrlToggle = false;
        setStatus("starting", ui.amber);

        File home = LocalRuntime.homeDir(this);
        File tmp = new File(getCacheDir(), "opencode-tmp");
        if (!home.isDirectory()) home.mkdirs();
        if (!tmp.isDirectory()) tmp.mkdirs();
        // Auto-setup on every new terminal (antigem/antigem pattern).
        LocalRuntime.ensureTerminalSetup(this);

        Map<String, String> env = new LinkedHashMap<>();
        env.put("HOME", home.getAbsolutePath());
        env.put("TMPDIR", tmp.getAbsolutePath());
        env.put("TEMP", tmp.getAbsolutePath());
        env.put("TERM", "xterm-256color");
        env.put("COLORTERM", "truecolor");
        env.put("LANG", "C.UTF-8");
        env.put("ANDROID_ROOT", "/system");
        env.put("PATH", home.getAbsolutePath() + "/bin:/system/bin:/system/xbin:/product/bin");
        env.put("AG_NATIVE", LocalRuntime.nativeDir(this).getAbsolutePath());
        env.put("ENV", new File(home, ".antigem/termrc").getAbsolutePath());
        if (LocalRuntime.available(this)) {
            env.put("OPENCODE_TMPDIR", tmp.getAbsolutePath());
            env.put("OPENTUI_LIB_PATH", new File(LocalRuntime.nativeDir(this),
                    "libopentui.so").getAbsolutePath());
            env.put("OPENCODE_DISABLE_TUI_AUDIO", "1");
            env.put("OPENCODE_EXPERIMENTAL_DISABLE_FILEWATCHER", "true");
        }
        // Exactly env.size() entries: trailing nulls crash the JNI
        // createSubProcess conversion (this was the "terminal won't open" bug).
        String[] envArray = new String[env.size()];
        int i = 0;
        for (Map.Entry<String, String> e : env.entrySet()) {
            envArray[i++] = e.getKey() + "=" + e.getValue();
        }

        try {
            session = new TerminalSession(
                    "/system/bin/sh",
                    home.getAbsolutePath(),
                    new String[]{"-i"},
                    envArray,
                    2000,
                    this);
        } catch (Throwable t) {
            // Never crash the whole app for a terminal failure: show why.
            Log.e(TAG, "TerminalSession start failed", t);
            setStatus("error", ui.red);
            android.widget.Toast.makeText(this,
                    "Terminal start failed: " + t.getMessage(),
                    android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        if (!termView.attachSession(session)) {
            setStatus("error", ui.red);
            return;
        }
        setStatus("ready", ui.green);
        termView.requestFocus();
        showKeyboard(true);
    }

    private void writeBytes(String s) {
        if (session == null || s == null) return;
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        session.write(b, 0, b.length);
    }

    private void pasteFromClipboard() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip()) return;
        ClipDescription desc = cm.getPrimaryClipDescription();
        if (desc != null && desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN)) {
            CharSequence text = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
            // Bracketed paste so shells/TUIs treat it as one paste.
            writeBytes("[200~" + text + "[201~");
        }
    }

    private void showKeyboard(boolean show) {
        InputMethodManager imm = (InputMethodManager) getSystemService(
                Context.INPUT_METHOD_SERVICE);
        if (imm == null || termView == null) return;
        if (show) {
            imm.showSoftInput(termView, InputMethodManager.SHOW_IMPLICIT);
        } else {
            imm.hideSoftInputFromWindow(termView.getWindowToken(), 0);
        }
    }

    private void setStatus(String text, int color) {
        if (status != null) {
            status.setText(text);
            status.setTextColor(color);
        }
        if (dot != null) dot.setBackground(ui.pill(color, 10, 0));
    }

    /* ---------------------------------------------- TerminalSessionClient */

    @Override
    public void onTextChanged(TerminalSession s) {
        if (termView != null) termView.onScreenUpdated();
    }

    @Override
    public void onTitleChanged(TerminalSession s) {
        // Title lives in the emulator; header stays static.
    }

    @Override
    public void onSessionFinished(TerminalSession s) {
        setStatus("ended · tap Restart", ui.amber);
    }

    @Override
    public void onCopyTextToClipboard(TerminalSession s, String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Anti Gem terminal", text));
        }
    }

    @Override
    public void onPasteTextFromClipboard(TerminalSession s) {
        pasteFromClipboard();
    }

    @Override
    public void onBell(TerminalSession s) {
        // No sound: a bell in chat/terminal would just annoy.
    }

    @Override
    public void onColorsChanged(TerminalSession s) {
    }

    @Override
    public void onTerminalCursorStateChange(boolean showCursor) {
    }

    @Override
    public Integer getTerminalCursorStyle() {
        return null; // emulator default
    }

    @Override public void logError(String t, String m) { Log.e(t, m); }
    @Override public void logWarn(String t, String m) { Log.w(t, m); }
    @Override public void logInfo(String t, String m) { Log.i(t, m); }
    @Override public void logDebug(String t, String m) { Log.d(t, m); }
    @Override public void logVerbose(String t, String m) { Log.v(t, m); }
    @Override public void logStackTraceWithMessage(String t, String m, Exception e) {
        Log.e(t, m, e);
    }
    @Override public void logStackTrace(String t, Exception e) { Log.e(t, "", e); }

    /* ------------------------------------------------ TerminalViewClient */

    @Override
    public float onScale(float scale) {
        return scale;
    }

    @Override
    public void onSingleTapUp(MotionEvent e) {
        termView.requestFocus();
        showKeyboard(true);
    }

    @Override
    public boolean shouldBackButtonBeMappedToEscape() {
        return false;
    }

    @Override
    public boolean shouldEnforceCharBasedInput() {
        return true;
    }

    @Override
    public boolean shouldUseCtrlSpaceWorkaround() {
        return false;
    }

    @Override
    public boolean isTerminalViewSelected() {
        return termView != null && termView.hasFocus();
    }

    @Override
    public void copyModeChanged(boolean copyMode) {
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent e, TerminalSession s) {
        return false;
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent e) {
        return false;
    }

    @Override
    public boolean onLongPress(MotionEvent e) {
        return false; // view handles text selection
    }

    @Override
    public boolean readControlKey() {
        return ctrlToggle;
    }

    @Override
    public boolean readAltKey() {
        return false;
    }

    @Override
    public boolean readShiftKey() {
        return false;
    }

    @Override
    public boolean readFnKey() {
        return false;
    }

    @Override
    public boolean onCodePoint(int codePoint, boolean ctrlDown, TerminalSession s) {
        // Sticky Ctrl applies to one character.
        if (ctrlToggle) {
            ctrlToggle = false;
            runOnUiThread(() -> {
                if (ctrlBtn != null) {
                    ctrlBtn.setBackground(ui.pill(ui.accentSoft, 9, 0));
                    ctrlBtn.setTextColor(ui.accent);
                }
            });
        }
        return false;
    }

    @Override
    public void onEmulatorSet() {
    }
}
