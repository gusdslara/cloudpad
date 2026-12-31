package pro.gustavolara.apps;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Janela padrão do atualizador: a mesma em todos os apps e aparelhos. Não usa o tema do sistema nem o
 * do app (que mudariam a cor dos botões de um aparelho para outro); as cores são os tokens do hub
 * (web/hub.css), em claro e escuro.
 */
final class GlDialog {
    /** Tokens de cor. Trocar a cor do atualizador em todos os apps é trocar aqui. */
    static final class Palette {
        final int surface, surface2, text, muted, line, accent, accentPressed, accentInk, onAccent;

        private Palette(int surface, int surface2, int text, int muted, int line, int accentInk) {
            this.surface = surface;
            this.surface2 = surface2;
            this.text = text;
            this.muted = muted;
            this.line = line;
            this.accentInk = accentInk;
            this.accent = 0xFFDD206B;
            this.accentPressed = 0xFFC01252;
            this.onAccent = 0xFFFFFFFF;
        }

        static final Palette LIGHT = new Palette(0xFFFFFFFF, 0xFFEFEEE9, 0xFF1A1A19, 0xFF5F5E59, 0xFFCFCCC3, 0xFFB8124F);
        static final Palette DARK = new Palette(0xFF1C1C1A, 0xFF262623, 0xFFECEBE6, 0xFFA7A59E, 0xFF43413C, 0xFFF66BAB);
        /** Relógio: fundo preto, como as telas do Wear OS. */
        static final Palette WATCH = new Palette(0xFF000000, 0xFF262623, 0xFFECEBE6, 0xFFA7A59E, 0xFF43413C, 0xFFF66BAB);

        static Palette of(Context c) {
            if ("wearos".equals(AppUpdater.platform(c))) return WATCH;
            int night = c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
            return night == Configuration.UI_MODE_NIGHT_YES || "androidtv".equals(AppUpdater.platform(c)) ? DARK : LIGHT;
        }
    }

    final Activity a;
    final Palette p;
    final boolean watch;
    private final Dialog dialog;
    private final float d;
    private Runnable onCancel;

    GlDialog(Activity a) {
        this.a = a;
        p = Palette.of(a);
        watch = "wearos".equals(AppUpdater.platform(a));
        d = a.getResources().getDisplayMetrics().density;
        dialog = new Dialog(a, android.R.style.Theme_Material_Dialog_NoActionBar);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(false); // toque fora sem querer não conta como resposta
        dialog.setOnCancelListener(x -> { if (onCancel != null) onCancel.run(); });
    }

    int dp(float v) { return Math.round(v * d); }

    /** Voltar do aparelho; null = a janela não fecha sozinha. */
    GlDialog cancel(Runnable r) {
        onCancel = r;
        dialog.setCancelable(r != null);
        return this;
    }

    /** Troca o conteúdo. {@code step} é a linha pequena acima do título (ou null). */
    GlDialog page(String step, String title, View body, View primary, View secondary) {
        LinearLayout content = column();
        if (step != null) {
            TextView s = text(step, 12.5f, p.accentInk, true);
            s.setPadding(0, 0, 0, dp(4));
            content.addView(s, wide());
        }
        TextView t = text(title, watch ? 16 : 20, p.text, true);
        if (Build.VERSION.SDK_INT >= 28) t.setAccessibilityHeading(true);
        content.addView(t, wide());
        LinearLayout.LayoutParams gap = wide();
        gap.topMargin = dp(watch ? 8 : 12);
        content.addView(body, gap);

        ScrollView scroll = new ScrollView(a);
        LinearLayout root = column();
        if (watch) {
            // Tela redonda: tudo rola junto e o respiro em cima e embaixo tira o texto da curva.
            int w = a.getResources().getDisplayMetrics().widthPixels, h = a.getResources().getDisplayMetrics().heightPixels;
            content.setPadding(w * 11 / 100, h * 16 / 100, w * 11 / 100, h * 22 / 100);
            content.addView(buttons(primary, secondary, false), wide());
            scroll.addView(content);
            scroll.setFocusableInTouchMode(true); // a coroa rola o texto
            root.setBackgroundColor(p.surface);
            root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            content.setPadding(dp(24), dp(24), dp(24), dp(4));
            scroll.addView(content);
            scroll.setScrollbarFadingEnabled(false); // tela baixa: a barra fica à vista e mostra que há mais texto
            GradientDrawable card = rect(p.surface, 20);
            root.setBackground(card);
            root.setClipToOutline(true);
            // Peso com altura "wrap": numa tela baixa quem encolhe (e rola) é o texto; os botões ficam à vista.
            root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            View b = buttons(primary, secondary, row());
            b.setPadding(dp(24), dp(12), dp(24), dp(16));
            root.addView(b, wide());
        }
        dialog.setContentView(root);
        Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            win.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            win.setDimAmount(0.6f);
            int screen = a.getResources().getDisplayMetrics().widthPixels;
            win.setLayout(watch ? ViewGroup.LayoutParams.MATCH_PARENT : Math.min(screen - dp(32), dp(row() ? 520 : 420)),
                    watch ? ViewGroup.LayoutParams.MATCH_PARENT : ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        if (watch) scroll.requestFocus();
        else if (primary != null) primary.requestFocus(); // TV e controle: o foco começa no botão principal
        return this;
    }

    /** Celular deitado, tablet e TV: botões lado a lado. */
    private boolean row() { return a.getResources().getConfiguration().screenWidthDp >= 480; }

    void show() { dialog.show(); }

    boolean isShowing() { return dialog.isShowing(); }

    void dismiss() {
        try {
            if (dialog.isShowing()) dialog.dismiss();
        } catch (Exception ignored) {
            // Activity já foi embora
        }
    }

    // ------------------------------------------------------------------ peças

    LinearLayout column() {
        LinearLayout l = new LinearLayout(a);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    static LinearLayout.LayoutParams wide() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    TextView text(CharSequence s, float sp, int color, boolean bold) {
        TextView t = new TextView(a);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTypeface(bold ? Typeface.create("sans-serif-medium", Typeface.BOLD) : Typeface.create("sans-serif", Typeface.NORMAL));
        t.setLineSpacing(0, bold ? 1.05f : 1.2f);
        if (watch) t.setGravity(Gravity.CENTER_HORIZONTAL);
        return t;
    }

    TextView paragraph(CharSequence s) { return text(s, watch ? 13 : 15, watch ? p.text : p.muted, false); }

    /** Quadro discreto com título e texto. */
    View note(String title, String body) {
        LinearLayout l = column();
        l.setBackground(rect(p.surface2, 12));
        l.setPadding(dp(14), dp(12), dp(14), dp(12));
        l.addView(text(title, watch ? 13 : 14, p.text, true), wide());
        TextView t = text(body, watch ? 12.5f : 13.5f, p.muted, false);
        t.setPadding(0, dp(4), 0, 0);
        l.addView(t, wide());
        return l;
    }

    ProgressBar progress() {
        ProgressBar bar = new ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal);
        ColorStateList accent = ColorStateList.valueOf(p.accent);
        bar.setProgressTintList(accent);
        bar.setIndeterminateTintList(accent);
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(p.line));
        return bar;
    }

    /** Botão que fecha a janela e depois age. */
    View button(String label, boolean primary, Runnable action) {
        return button(label, primary, true, action);
    }

    /** {@code closes=false}: usado para andar entre páginas. */
    View button(String label, boolean primary, boolean closes, Runnable action) {
        Button b = new Button(a, null, 0);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(watch ? 14 : 15);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setTextColor(primary ? p.onAccent : p.text);
        b.setGravity(Gravity.CENTER);
        b.setMinHeight(dp(48));
        b.setPadding(dp(16), dp(8), dp(16), dp(8));
        b.setFocusable(true);
        b.setClickable(true);
        b.setBackground(buttonBackground(primary));
        b.setOnClickListener(v -> {
            if (closes) dismiss();
            if (action != null) action.run();
        });
        return b;
    }

    private Drawable buttonBackground(boolean primary) {
        float radius = watch ? 24 : 12;
        GradientDrawable normal = rect(primary ? p.accent : Color.TRANSPARENT, radius);
        if (!primary) normal.setStroke(dp(1), p.line);
        GradientDrawable focused = rect(primary ? p.accentPressed : p.surface2, radius);
        focused.setStroke(dp(3), p.text); // controle, teclado e TV
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, focused);
        s.addState(new int[]{}, normal);
        return new RippleDrawable(ColorStateList.valueOf(primary ? 0x40FFFFFF : 0x33DD206B), s, rect(Color.WHITE, radius));
    }

    GradientDrawable rect(int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radiusDp * d);
        return g;
    }

    private View buttons(View primary, View secondary, boolean row) {
        LinearLayout l = new LinearLayout(a);
        l.setOrientation(row ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        if (watch) l.setPadding(0, dp(14), 0, 0);
        View first = row ? secondary : primary, second = row ? primary : secondary;
        if (first != null) l.addView(first, row ? half() : wide());
        if (second != null) {
            LinearLayout.LayoutParams lp = row ? half() : wide();
            if (first != null) {
                if (row) lp.leftMargin = dp(12);
                else lp.topMargin = dp(8);
            }
            l.addView(second, lp);
        }
        return l;
    }

    private static LinearLayout.LayoutParams half() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1);
    }
}
