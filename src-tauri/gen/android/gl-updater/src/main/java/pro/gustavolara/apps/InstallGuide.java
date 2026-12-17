package pro.gustavolara.apps;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Guias ilustrados do caminho de instalação de um APK fora da loja: a permissão "Instalar apps
 * desconhecidos" e o aviso do Play Protect ("Instalar mesmo assim" / "Instalar sem verificar").
 * As figuras são desenhadas aqui (sem recursos, sem capturas de terceiros): um esquema da tela com o
 * toque destacado, no idioma do aparelho.
 */
final class InstallGuide {
    private InstallGuide() {}

    static final int PERMISSION = 0, PROTECT = 1;

    /** Diálogo com figura + texto. {@code onOk} roda no "positivo"; {@code onCancel} no negativo/cancelar. */
    static void show(Activity a, int kind, String title, String message, String ok, String cancel,
                     Runnable onOk, Runnable onCancel) {
        float d = a.getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * d);
        box.setPadding(pad, (int) (8 * d), pad, 0);
        // Relógio (tela pequena/redonda): só o texto; a figura cortaria os rótulos.
        boolean watch = "wearos".equals(AppUpdater.platform(a));
        if (!watch) {
            Figure figure = new Figure(a, kind);
            box.addView(figure, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (int) (190 * d)));
        }
        TextView text = new TextView(a);
        text.setText(message);
        text.setTextSize(watch ? 13f : 14.5f);
        text.setPadding(0, (int) (12 * d), 0, 0);
        box.addView(text);
        AlertDialog.Builder b = new AlertDialog.Builder(a, AppUpdater.dialogTheme(a))
                .setTitle(title).setView(box)
                .setPositiveButton(ok, (dlg, w) -> { if (onOk != null) onOk.run(); })
                .setOnCancelListener(dlg -> { if (onCancel != null) onCancel.run(); });
        if (cancel != null) b.setNegativeButton(cancel, (dlg, w) -> { if (onCancel != null) onCancel.run(); });
        b.show();
    }

    /** Esquema da tela do sistema, com o ponto a tocar destacado. */
    static final class Figure extends View {
        private final int kind;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Context c;

        Figure(Context c, int kind) {
            super(c);
            this.c = c;
            this.kind = kind;
            setContentDescription(kind == PROTECT
                    ? AppUpdater.t(c, "Ilustração: toque em Mais detalhes e depois em Instalar mesmo assim",
                        "Illustration: tap More details, then Install anyway",
                        "Ilustración: toca Más detalles y luego Instalar de todas formas")
                    : AppUpdater.t(c, "Ilustração: ative Permitir desta fonte",
                        "Illustration: turn on Allow from this source",
                        "Ilustración: activa Permitir de esta fuente"));
        }

        private float dp(float v) { return v * getResources().getDisplayMetrics().density; }

        private void label(Canvas cv, String s, float x, float y, float size, int color, boolean bold, float maxWidth) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(color);
            paint.setTextSize(dp(size));
            paint.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            android.text.TextPaint tp = new android.text.TextPaint(paint);
            cv.drawText(TextUtils.ellipsize(s, tp, maxWidth, TextUtils.TruncateAt.END).toString(), x, y, paint);
        }

        /** Anel pulsante estático + "dedo" (círculo) indicando o toque. */
        private void tap(Canvas cv, RectF target, int accent) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(2.5f));
            paint.setColor(accent);
            RectF ring = new RectF(target);
            ring.inset(-dp(4), -dp(4));
            cv.drawRoundRect(ring, dp(10), dp(10), paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.argb(150, Color.red(accent), Color.green(accent), Color.blue(accent)));
            cv.drawCircle(target.right - dp(14), target.bottom - dp(2), dp(9), paint);
        }

        @Override protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight();
            int card = Color.rgb(250, 250, 252), ink = Color.rgb(32, 33, 36), muted = Color.rgb(95, 99, 104);
            int accent = Color.rgb(26, 115, 232), highlight = Color.rgb(16, 185, 129);
            // "Tela" do aparelho
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.rgb(60, 64, 67));
            RectF screen = new RectF(dp(4), dp(4), w - dp(4), h - dp(4));
            cv.drawRoundRect(screen, dp(14), dp(14), paint);
            RectF sheet = new RectF(screen.left + dp(12), screen.top + dp(12), screen.right - dp(12), screen.bottom - dp(12));
            paint.setColor(card);
            cv.drawRoundRect(sheet, dp(12), dp(12), paint);
            float x = sheet.left + dp(14), max = sheet.width() - dp(28);

            if (kind == PROTECT) {
                // Escudo
                Path shield = new Path();
                float sx = x + dp(10), sy = sheet.top + dp(14);
                shield.moveTo(sx, sy);
                shield.lineTo(sx + dp(10), sy + dp(4));
                shield.lineTo(sx + dp(9), sy + dp(14));
                shield.lineTo(sx, sy + dp(20));
                shield.lineTo(sx - dp(9), sy + dp(14));
                shield.lineTo(sx - dp(10), sy + dp(4));
                shield.close();
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(accent);
                cv.drawPath(shield, paint);
                label(cv, AppUpdater.t(c, "App não verificado", "Unverified app", "App no verificada"),
                        x + dp(26), sheet.top + dp(30), 14, ink, true, max - dp(26));
                label(cv, AppUpdater.t(c, "O Play Protect não conhece este app…", "Play Protect doesn't recognize this app…",
                        "Play Protect no reconoce esta app…"), x, sheet.top + dp(54), 11.5f, muted, false, max);
                // "Mais detalhes" (passo 1)
                RectF more = new RectF(x, sheet.top + dp(64), x + Math.min(max, dp(130)), sheet.top + dp(88));
                label(cv, "1  " + AppUpdater.t(c, "Mais detalhes ▾", "More details ▾", "Más detalles ▾"),
                        more.left + dp(4), more.bottom - dp(7), 12.5f, accent, true, more.width());
                tap(cv, more, highlight);
                // "Instalar mesmo assim" (passo 2)
                RectF install = new RectF(x, sheet.bottom - dp(44), sheet.right - dp(14), sheet.bottom - dp(14));
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Color.rgb(232, 240, 254));
                cv.drawRoundRect(install, dp(15), dp(15), paint);
                label(cv, "2  " + AppUpdater.t(c, "Instalar mesmo assim / sem verificar", "Install anyway / without scanning",
                        "Instalar de todas formas / sin analizar"), install.left + dp(12), install.bottom - dp(10), 12.5f, accent, true,
                        install.width() - dp(24));
                tap(cv, install, highlight);
            } else {
                label(cv, AppUpdater.t(c, "Instalar apps desconhecidos", "Install unknown apps", "Instalar apps desconocidas"),
                        x, sheet.top + dp(28), 14, ink, true, max);
                label(cv, AppLabel.of(c), x, sheet.top + dp(52), 12.5f, muted, false, max);
                RectF row = new RectF(x - dp(6), sheet.top + dp(66), sheet.right - dp(8), sheet.top + dp(110));
                label(cv, AppUpdater.t(c, "Permitir desta fonte", "Allow from this source", "Permitir de esta fuente"),
                        row.left + dp(6), row.centerY() + dp(5), 13.5f, ink, false, row.width() - dp(70));
                // Chave ligada
                RectF track = new RectF(row.right - dp(52), row.centerY() - dp(10), row.right - dp(12), row.centerY() + dp(10));
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(accent);
                cv.drawRoundRect(track, dp(10), dp(10), paint);
                paint.setColor(Color.WHITE);
                cv.drawCircle(track.right - dp(10), track.centerY(), dp(7.5f), paint);
                tap(cv, track, highlight);
                label(cv, AppUpdater.t(c, "Depois volte (←) para o app", "Then go back (←) to the app", "Luego vuelve (←) a la app"),
                        x, sheet.bottom - dp(16), 12, muted, false, max);
            }
        }
    }

    /** Nome do app, isolado para a figura não depender do resto do AppUpdater. */
    static final class AppLabel {
        static String of(Context c) { return AppUpdater.appLabel(c); }
    }
}
