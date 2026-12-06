package com.rajugay.githubbuildagent;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Tiny Markdown renderer for chat replies: paragraphs, headings, bullets,
 * **bold**, inline code and fenced code blocks with a Copy button. It is
 * deliberately dependency-free and safe on the UI thread.
 */
final class Markdown {

    private static final Set<String> KEYWORDS = new HashSet<>(Arrays.asList(
            "abstract", "as", "async", "await", "boolean", "break", "byte", "case",
            "catch", "char", "class", "const", "continue", "def", "default", "do",
            "double", "elif", "else", "enum", "extends", "false", "final", "finally",
            "float", "for", "fun", "function", "if", "implements", "import", "in",
            "instanceof", "int", "interface", "let", "long", "namespace", "new",
            "null", "of", "package", "private", "protected", "public", "record",
            "return", "sealed", "short", "static", "struct", "super", "switch",
            "this", "throw", "throws", "true", "try", "typeof", "undefined", "val",
            "var", "void", "when", "while", "with"
    ));

    private Markdown() {}

    static void render(Context ctx, Ui ui, String src, LinearLayout host) {
        host.removeAllViews();
        if (src == null || src.isEmpty()) return;

        String[] lines = src.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        StringBuilder paragraph = new StringBuilder();
        StringBuilder code = new StringBuilder();
        String codeLang = "";
        boolean inCode = false;

        for (String raw : lines) {
            String line = raw == null ? "" : raw;
            String trimmed = line.trim();

            if (trimmed.startsWith("```")) {
                if (inCode) {
                    addCodeBlock(ctx, ui, code.toString(), codeLang, host);
                    code.setLength(0);
                    codeLang = "";
                    inCode = false;
                } else {
                    if (paragraph.length() > 0) {
                        addParagraph(ctx, ui, paragraph.toString(), host);
                        paragraph.setLength(0);
                    }
                    inCode = true;
                    codeLang = trimmed.substring(3).trim();
                }
                continue;
            }

            if (inCode) {
                code.append(line).append('\n');
                continue;
            }

            if (trimmed.isEmpty()) {
                if (paragraph.length() > 0) {
                    addParagraph(ctx, ui, paragraph.toString(), host);
                    paragraph.setLength(0);
                }
                addSpacer(ctx, ui, host, 5);
                continue;
            }

            if (trimmed.startsWith("#")) {
                if (paragraph.length() > 0) {
                    addParagraph(ctx, ui, paragraph.toString(), host);
                    paragraph.setLength(0);
                }
                int level = 0;
                while (level < trimmed.length() && trimmed.charAt(level) == '#') level++;
                addHeading(ctx, ui, trimmed.substring(level).trim(), host, level <= 2);
                continue;
            }

            if (trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("• ")) {
                if (paragraph.length() > 0) {
                    addParagraph(ctx, ui, paragraph.toString(), host);
                    paragraph.setLength(0);
                }
                addBullet(ctx, ui, trimmed.substring(2), host);
                continue;
            }

            if (trimmed.startsWith("> ")) {
                if (paragraph.length() > 0) {
                    addParagraph(ctx, ui, paragraph.toString(), host);
                    paragraph.setLength(0);
                }
                addQuote(ctx, ui, trimmed.substring(2), host);
                continue;
            }

            if (!paragraph.toString().isEmpty()) paragraph.append('\n');
            paragraph.append(line);
        }

        if (inCode && code.length() > 0) addCodeBlock(ctx, ui, code.toString(), codeLang, host);
        if (paragraph.length() > 0) addParagraph(ctx, ui, paragraph.toString(), host);
    }

    private static void addParagraph(Context ctx, Ui ui, String text, LinearLayout host) {
        TextView tv = new TextView(ctx);
        tv.setText(inline(ui, text, ui.text));
        tv.setTextSize(14);
        tv.setTextColor(ui.text);
        tv.setLineSpacing(dp(ctx, 2), 1f);
        tv.setTextIsSelectable(true);
        tv.setPadding(0, dp(ctx, 2), 0, dp(ctx, 2));
        host.addView(tv);
    }

    private static void addHeading(Context ctx, Ui ui, String text, LinearLayout host, boolean big) {
        TextView tv = new TextView(ctx);
        tv.setText(inline(ui, text, ui.text));
        tv.setTextSize(big ? 16 : 15);
        tv.setTextColor(ui.text);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, dp(ctx, 8), 0, dp(ctx, 3));
        host.addView(tv);
    }

    private static void addBullet(Context ctx, Ui ui, String text, LinearLayout host) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(ctx, 2), 0, dp(ctx, 2));

        TextView dot = new TextView(ctx);
        dot.setText("•");
        dot.setTextSize(14);
        dot.setTextColor(ui.accent);
        dot.setPadding(0, 0, dp(ctx, 7), 0);
        row.addView(dot);

        TextView tv = new TextView(ctx);
        tv.setText(inline(ui, text, ui.text));
        tv.setTextSize(14);
        tv.setTextColor(ui.text);
        tv.setLineSpacing(dp(ctx, 2), 1f);
        tv.setTextIsSelectable(true);
        row.addView(tv, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        host.addView(row);
    }

    private static void addQuote(Context ctx, Ui ui, String text, LinearLayout host) {
        TextView tv = new TextView(ctx);
        tv.setText(inline(ui, text, ui.muted));
        tv.setTextSize(13);
        tv.setTextColor(ui.muted);
        tv.setLineSpacing(dp(ctx, 2), 1f);
        tv.setPadding(dp(ctx, 10), dp(ctx, 6), dp(ctx, 10), dp(ctx, 6));
        tv.setBackground(ui.pill(ui.soft, 8, 0));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(ctx, 2);
        lp.bottomMargin = dp(ctx, 2);
        host.addView(tv, lp);
    }

    private static void addCodeBlock(Context ctx, Ui ui, String code, String lang,
                                     LinearLayout host) {
        LinearLayout block = new LinearLayout(ctx);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setBackground(ui.pill(ui.soft, 10, ui.border));
        int p = dp(ctx, 10);
        block.setPadding(p, dp(ctx, 8), p, p);

        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        TextView label = new TextView(ctx);
        label.setText(lang == null || lang.isEmpty() ? "code" : lang);
        label.setTextSize(10);
        label.setTextColor(ui.muted);
        label.setTypeface(Typeface.MONOSPACE);
        head.addView(label, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView copy = new TextView(ctx);
        copy.setText("Copy");
        copy.setTextSize(11);
        copy.setTextColor(ui.accent);
        copy.setTypeface(Typeface.DEFAULT_BOLD);
        copy.setPadding(dp(ctx, 8), dp(ctx, 2), dp(ctx, 2), dp(ctx, 4));
        final String clip = code;
        copy.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager)
                    ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("code", clip));
                Toast.makeText(ctx, "Code copied", Toast.LENGTH_SHORT).show();
            }
        });
        head.addView(copy);
        block.addView(head);

        TextView tv = new TextView(ctx);
        String body = code.endsWith("\n") ? code.substring(0, code.length() - 1) : code;
        tv.setText(highlight(ui, body));
        tv.setTextSize(12);
        tv.setTextColor(ui.text);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextIsSelectable(true);
        tv.setHorizontallyScrolling(true);

        HorizontalScrollView h = new HorizontalScrollView(ctx);
        h.setHorizontalScrollBarEnabled(false);
        h.addView(tv);
        block.addView(h);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(ctx, 6);
        lp.bottomMargin = dp(ctx, 6);
        host.addView(block, lp);
    }

    private static void addSpacer(Context ctx, Ui ui, LinearLayout host, int dp) {
        View v = new View(ctx);
        host.addView(v, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, dp)));
    }

    /** Renders **bold** and `inline code`. Nested spans are supported. */
    private static CharSequence inline(Ui ui, String s, int baseColor) {
        SpannableStringBuilder out = new SpannableStringBuilder();
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);

            if (c == '`') {
                int j = s.indexOf('`', i + 1);
                if (j > i) {
                    int start = out.length();
                    out.append(s, i + 1, j);
                    int end = out.length();
                    if (end > start) {
                        out.setSpan(new TypefaceSpan("monospace"), start, end,
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        out.setSpan(new ForegroundColorSpan(ui.accent), start, end,
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        out.setSpan(new BackgroundColorSpan(ui.soft), start, end,
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    }
                    i = j + 1;
                    continue;
                }
            }

            if (c == '*' && i + 1 < s.length() && s.charAt(i + 1) == '*') {
                int j = s.indexOf("**", i + 2);
                if (j > i) {
                    int start = out.length();
                    out.append(inline(ui, s.substring(i + 2, j), baseColor));
                    int end = out.length();
                    if (end > start) {
                        out.setSpan(new StyleSpan(Typeface.BOLD), start, end,
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    }
                    i = j + 2;
                    continue;
                }
            }

            // Markdown links: keep the label, show the URL in parentheses.
            if (c == '[') {
                int close = s.indexOf(']', i + 1);
                int open = close > 0 ? s.indexOf('(', close) : -1;
                int end = open > 0 ? s.indexOf(')', open) : -1;
                if (close > i && open == close + 1 && end > open) {
                    out.append(inline(ui, s.substring(i + 1, close), baseColor));
                    out.append(" (").append(s, open + 1, end).append(')');
                    i = end + 1;
                    continue;
                }
            }

            out.append(c);
            i++;
        }
        return out;
    }

    /** Lightweight syntax highlight: strings, numbers, comments, keywords. */
    private static CharSequence highlight(Ui ui, String code) {
        SpannableStringBuilder out = new SpannableStringBuilder(code);
        int n = code.length();
        int i = 0;
        while (i < n) {
            char c = code.charAt(i);

            if (c == '/' && i + 1 < n && code.charAt(i + 1) == '/') {
                int end = code.indexOf('\n', i);
                if (end < 0) end = n;
                out.setSpan(new ForegroundColorSpan(ui.muted), i, end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                i = end;
                continue;
            }
            if (c == '#' && (i == 0 || code.charAt(i - 1) == '\n')) {
                int end = code.indexOf('\n', i);
                if (end < 0) end = n;
                out.setSpan(new ForegroundColorSpan(ui.muted), i, end,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                i = end;
                continue;
            }

            if (c == '"' || c == '\'' || c == '`') {
                int j = i + 1;
                while (j < n) {
                    char d = code.charAt(j);
                    if (d == '\\' && j + 1 < n) {
                        j += 2;
                        continue;
                    }
                    if (d == c) {
                        j++;
                        break;
                    }
                    if (d == '\n') break;
                    j++;
                }
                out.setSpan(new ForegroundColorSpan(ui.green), i, j,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                i = j;
                continue;
            }

            if (Character.isDigit(c)) {
                int j = i + 1;
                while (j < n && (Character.isLetterOrDigit(code.charAt(j))
                        || "._xX".indexOf(code.charAt(j)) >= 0)) {
                    j++;
                }
                out.setSpan(new ForegroundColorSpan(ui.amber), i, j,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                i = j;
                continue;
            }

            if (Character.isJavaIdentifierStart(c)) {
                int j = i + 1;
                while (j < n && Character.isJavaIdentifierPart(code.charAt(j))) j++;
                String word = code.substring(i, j);
                if (KEYWORDS.contains(word)) {
                    out.setSpan(new ForegroundColorSpan(ui.accent), i, j,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    out.setSpan(new StyleSpan(Typeface.BOLD), i, j,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                i = j;
                continue;
            }

            i++;
        }
        return out;
    }

    private static int dp(Context c, int v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }
}