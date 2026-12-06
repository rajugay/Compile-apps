package com.rajugay.githubbuildagent;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;

/**
 * One design system for the whole app: palette (light/dark), cards, buttons,
 * section labels, the shared bottom navigation and the native animations used
 * by every screen.
 *
 * Every screen builds its views in code, so this class is the only place
 * colours, corner radii and nav items are defined.
 */
public final class Ui {

    public final Context ctx;
    public final boolean dark;

    public final int bg, surface, soft, text, muted, border, accent, accentSoft,
            onAccent, green, red, amber, userBg, inputBg;

    /** Main tab order; swipe direction and activity transitions follow it. */
    private static final String[] TAB_KEYS = {"home", "ai", "terminal", "projects", "github"};
    private static final Class<?>[] TAB_CLASSES = {
            HomeActivity.class, ChatActivity.class, TerminalActivity.class,
            MainActivity.class, GitHubActivity.class
    };

    public Ui(Context ctx) {
        this.ctx = ctx;
        SharedPreferences p = ctx.getSharedPreferences("agent", Context.MODE_PRIVATE);
        dark = p.getBoolean("dark", false);
        if (dark) {
            bg = 0xFF0D1117;
            surface = 0xFF161B22;
            soft = 0xFF1C2128;
            inputBg = 0xFF0D1117;
            text = 0xFFE6EDF3;
            muted = 0xFF9198A1;
            border = 0xFF30363D;
            accent = 0xFF58A6FF;
            accentSoft = 0xFF152843;
            onAccent = 0xFF04121F;
            green = 0xFF3FB950;
            red = 0xFFF85149;
            amber = 0xFFD29922;
            userBg = 0xFF17324D;
        } else {
            bg = 0xFFFFFFFF;
            surface = 0xFFFFFFFF;
            soft = 0xFFF6F8FA;
            inputBg = 0xFFFFFFFF;
            text = 0xFF1F2328;
            muted = 0xFF656D76;
            border = 0xFFD0D7DE;
            accent = 0xFF0969DA;
            accentSoft = 0xFFDDF4FF;
            onAccent = 0xFFFFFFFF;
            green = 0xFF1A7F37;
            red = 0xFFCF222E;
            amber = 0xFF9A6700;
            userBg = 0xFFDDF4FF;
        }
    }

    public static Ui of(Context c) {
        return new Ui(c);
    }

    public static boolean isDark(Context c) {
        return c.getSharedPreferences("agent", Context.MODE_PRIVATE).getBoolean("dark", false);
    }

    /** Status/navigation bar colours that match the palette. */
    public static void theme(Activity a) {
        Ui u = new Ui(a);
        Window w = a.getWindow();
        w.setStatusBarColor(u.bg);
        w.setNavigationBarColor(u.bg);
        // Paint the window itself: avoids a white flash when dark mode starts.
        w.setBackgroundDrawable(new ColorDrawable(u.bg));
        int flags = w.getDecorView().getSystemUiVisibility();
        if (u.dark) {
            flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        } else {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        }
        if (Build.VERSION.SDK_INT >= 26) {
            if (u.dark) {
                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            } else {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
        }
        w.getDecorView().setSystemUiVisibility(flags);
    }

    /* -------------------------------------------------------------- widgets */

    public TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(ctx);
        t.setText(s == null ? "" : s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    public TextView section(String label, int topMargin) {
        TextView t = text(label.toUpperCase(), 11, muted, true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(topMargin);
        lp.bottomMargin = dp(6);
        t.setLayoutParams(lp);
        t.setLetterSpacing(0.08f);
        return t;
    }

    public GradientDrawable pill(int color, int radiusDp, int strokeColor) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) g.setStroke(dp(1), strokeColor);
        return g;
    }

    /** Rounded primary/secondary button that behaves (and animates) like a real button. */
    public TextView button(String label, boolean primary, Runnable onClick) {
        TextView t = text(label, 14, primary ? onAccent : text, true);
        t.setGravity(Gravity.CENTER);
        t.setBackground(primary
                ? pill(accent, 12, 0)
                : pill(surface, 12, border));
        t.setPadding(dp(16), dp(12), dp(16), dp(12));
        t.setOnClickListener(v -> onClick.run());
        t.setClickable(true);
        t.setFocusable(true);
        pressable(t);
        return t;
    }

    public View divider() {
        View v = new View(ctx);
        v.setBackgroundColor(border);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        return v;
    }

    public LinearLayout card() {
        LinearLayout c = new LinearLayout(ctx);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(pill(surface, 16, border));
        int p = dp(16);
        c.setPadding(p, p, p, p);
        return c;
    }

    public GradientDrawable inputBg() {
        GradientDrawable g = new GradientDrawable();
        g.setColor(inputBg);
        g.setCornerRadius(dp(12));
        g.setStroke(dp(1), border);
        return g;
    }

    public int dp(int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    /* ----------------------------------------------------------- animations */

    /** Subtle press feedback (scale + fade) that never swallows the click. */
    public static void pressable(final View v) {
        v.setOnTouchListener((view, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    view.animate().scaleX(0.96f).scaleY(0.96f).alpha(0.86f)
                            .setDuration(80).start();
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    view.animate().scaleX(1f).scaleY(1f).alpha(1f)
                            .setDuration(170)
                            .setInterpolator(new DecelerateInterpolator())
                            .start();
                    break;
                default:
                    break;
            }
            return false;
        });
    }

    /** Fade + rise entrance. Keep delays short so scrolling never feels blocked. */
    public void animateIn(View v, int position) {
        v.setAlpha(0f);
        v.setTranslationY(dp(10));
        v.animate().alpha(1f).translationY(0f)
                .setStartDelay(Math.min(position, 6) * 30L)
                .setDuration(230)
                .setInterpolator(new DecelerateInterpolator())
                .start();
    }

    /* ---------------------------------------------------------- bottom nav */

    public static int tabIndex(String key) {
        for (int i = 0; i < TAB_KEYS.length; i++) {
            if (TAB_KEYS[i].equals(key)) return i;
        }
        return -1;
    }

    /** Opens a main tab with the Instagram-style horizontal slide in the right direction. */
    public static void startTab(Activity a, String key) {
        int i = tabIndex(key);
        if (i < 0) return;
        Class<?> target = TAB_CLASSES[i];
        if (a.getClass() == target) return;
        Intent in = new Intent(a, target);
        in.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (target == MainActivity.class) in.putExtra("no_auto_github", true);
        int current = -1;
        for (int j = 0; j < TAB_CLASSES.length; j++) {
            if (a.getClass() == TAB_CLASSES[j]) current = j;
        }
        a.startActivity(in);
        boolean forward = current < 0 || i > current;
        a.overridePendingTransition(
                forward ? R.anim.slide_in_right : R.anim.slide_in_left,
                forward ? R.anim.slide_out_left : R.anim.slide_out_right);
    }

    /** Four-tab navigation shared by every screen. */
    public View bottomNav(Activity a, String active) {
        LinearLayout bar = new LinearLayout(a);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(surface);
        bar.setPadding(dp(4), dp(6), dp(4), dp(6));
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setElevation(dp(8));

        bar.addView(tab(a, "Home", R.drawable.ic_home,
                "home".equals(active), "home"));
        bar.addView(tab(a, "AI", R.drawable.ic_ai,
                "ai".equals(active), "ai"));
        bar.addView(tab(a, "Terminal", R.drawable.ic_terminal,
                "terminal".equals(active), "terminal"));
        bar.addView(tab(a, "Projects", R.drawable.ic_projects,
                "projects".equals(active), "projects"));
        bar.addView(tab(a, "GitHub", R.drawable.ic_github,
                "github".equals(active), "github"));
        return bar;
    }

    /**
     * Kept for callers that still want keyboard-aware hiding; unused by the
     * current screens (the IME is only opened on an explicit input tap).
     */
    public void hideNavWithKeyboard(final View root, final View nav, final Runnable onImeChange) {
        final boolean[] wasOpen = {false};
        final int[] maxBottom = {0};
        root.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            Rect frame = new Rect();
            root.getWindowVisibleDisplayFrame(frame);
            int bottom = frame.bottom;
            if (bottom > maxBottom[0]) maxBottom[0] = bottom;
            boolean open = (maxBottom[0] - bottom) > dp(150);
            if (open == wasOpen[0]) return;
            wasOpen[0] = open;
            nav.setVisibility(open ? View.GONE : View.VISIBLE);
            if (onImeChange != null) onImeChange.run();
        });
    }

    private View tab(Activity a, String label, int icon, boolean active, String key) {
        LinearLayout col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER);
        col.setPadding(0, dp(2), 0, dp(2));
        col.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageView iv = new ImageView(a);
        iv.setImageResource(icon);
        iv.setColorFilter(active ? accent : muted);
        col.addView(iv, new LinearLayout.LayoutParams(dp(22), dp(22)));

        TextView t = text(label, 10, active ? accent : muted, active);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(2), 0, 0);
        col.addView(t);

        if (active) {
            iv.setScaleX(0.78f);
            iv.setScaleY(0.78f);
            iv.animate().scaleX(1f).scaleY(1f)
                    .setDuration(270)
                    .setInterpolator(new OvershootInterpolator(1.5f))
                    .start();
        }
        pressable(col);
        col.setOnClickListener(v -> startTab(a, key));
        return col;
    }

    /* ---------------------------------------------------------------- swipe */

    /**
     * Activity root that adds horizontal swipe between the four main tabs.
     * Every event is forwarded to the real children, so scrolling and typing
     * keep working; horizontal drags that start on a text field are ignored.
     */
    public static class SwipeRoot extends LinearLayout {
        private final GestureDetector detector;
        private boolean blockSwipe;

        public SwipeRoot(final Activity a, String active) {
            super(a);
            setOrientation(VERTICAL);
            final int index = tabIndex(active);
            detector = new GestureDetector(a, new GestureDetector.SimpleOnGestureListener() {
                @Override
                public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                    if (blockSwipe || e1 == null || e2 == null || index < 0) return false;
                    float dx = e2.getX() - e1.getX();
                    if (Math.abs(dx) < dp(a, 72)) return false;
                    if (Math.abs(vx) < Math.abs(vy) * 1.4f) return false;
                    int next = dx < 0 ? index + 1 : index - 1;
                    if (next < 0 || next >= TAB_KEYS.length) return true;
                    startTab(a, TAB_KEYS[next]);
                    return true;
                }
            });
            detector.setIsLongpressEnabled(false);
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent ev) {
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                blockSwipe = hitInput(this, ev.getRawX(), ev.getRawY()) != null;
            }
            detector.onTouchEvent(ev);
            return super.dispatchTouchEvent(ev);
        }

        private static int dp(Context c, int v) {
            return Math.round(v * c.getResources().getDisplayMetrics().density);
        }

        /** Finds an EditText/Spinner/horizontal scroller under the finger so swipes there are ignored. */
        private static View hitInput(View v, float rawX, float rawY) {
            if (v instanceof EditText || v instanceof Spinner || v instanceof HorizontalScrollView) {
                Rect r = new Rect();
                if (v.getGlobalVisibleRect(r) && r.contains((int) rawX, (int) rawY)) return v;
                return null;
            }
            if (!(v instanceof ViewGroup)) return null;
            ViewGroup g = (ViewGroup) v;
            for (int i = g.getChildCount() - 1; i >= 0; i--) {
                View found = hitInput(g.getChildAt(i), rawX, rawY);
                if (found != null) return found;
            }
            return null;
        }
    }
}
