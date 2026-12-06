package com.rajugay.githubbuildagent;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * One design system for the whole app: palette (light/dark), cards, buttons,
 * section labels and the shared bottom navigation.
 *
 * Every screen builds its views in code, so this class is the only place
 * colours, corner radii and nav items are defined.
 */
public final class Ui {

    public final Context ctx;
    public final boolean dark;

    public final int bg, surface, soft, text, muted, border, accent, accentSoft,
            onAccent, green, red, amber, userBg, inputBg;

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

    /** Rounded primary/secondary button that behaves like a real button. */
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

    /* ---------------------------------------------------------- bottom nav */

    /** Five-tab navigation shared by every screen. */
    public View bottomNav(Activity a, String active) {
        LinearLayout bar = new LinearLayout(a);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(surface);
        bar.setPadding(dp(4), dp(6), dp(4), dp(6));
        bar.setGravity(Gravity.CENTER_VERTICAL);

        bar.addView(tab(a, "Home", R.drawable.ic_home,
                "home".equals(active), HomeActivity.class));
        bar.addView(tab(a, "AI", R.drawable.ic_ai,
                "ai".equals(active), ChatActivity.class));
        bar.addView(tab(a, "Terminal", R.drawable.ic_terminal,
                "terminal".equals(active), TerminalActivity.class));
        bar.addView(tab(a, "Projects", R.drawable.ic_projects,
                "projects".equals(active), MainActivity.class));
        bar.addView(tab(a, "GitHub", R.drawable.ic_github,
                "github".equals(active), GitHubActivity.class));
        return bar;
    }

    /**
     * Hides the bottom bar while the soft keyboard is open so the content does
     * not jump twice (IME resize + nav bar). Restores it when the IME closes.
     */
    public void hideNavWithKeyboard(final View root, final View nav, final Runnable onImeChange) {
        final boolean[] wasOpen = {false};
        final int[] maxBottom = {0};
        root.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            Rect frame = new Rect();
            root.getWindowVisibleDisplayFrame(frame);
            int bottom = frame.bottom;
            if (bottom > maxBottom[0]) maxBottom[0] = bottom;
            // Compare against the largest visible bottom seen: this ignores the
            // system navigation bar and only reacts to a real IME overlay.
            boolean open = (maxBottom[0] - bottom) > dp(150);
            if (open == wasOpen[0]) return;
            wasOpen[0] = open;
            nav.setVisibility(open ? View.GONE : View.VISIBLE);
            if (onImeChange != null) onImeChange.run();
        });
    }

    private View tab(Activity a, String label, int icon, boolean active, Class<?> target) {        LinearLayout col = new LinearLayout(a);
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

        col.setOnClickListener(v -> {
            if (a.getClass() == target) return;
            Intent i = new Intent(a, target);
            i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            if (target == MainActivity.class) i.putExtra("no_auto_github", true);
            a.startActivity(i);
        });
        return col;
    }
}
