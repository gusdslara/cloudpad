package pro.gustavolara.apps;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

/**
 * Tutorial de instalação fora da loja, em duas páginas: (1) a permissão "Instalar apps desconhecidos",
 * que vale só para este app, e (2) o aviso do Play Protect, com o botão de instalar escondido atrás da
 * setinha "Mais detalhes", e o motivo de o app não estar na Play Store.
 *
 * <p>Só aparece enquanto a permissão não foi dada ({@link AppUpdater#accept}). A página do Play Protect
 * volta sozinha apenas se ele barrar uma instalação ({@link #protectBlocked}).
 * As figuras são desenhadas aqui (sem recursos nem capturas de terceiros), no idioma do aparelho.
 */
final class InstallGuide {
    private InstallGuide() {}

    static final int PERMISSION = 0, PROTECT = 1;

    /** As duas páginas. {@code onSettings} abre os ajustes; {@code onCancel} em Cancelar/voltar na primeira. */
    static void show(Activity a, Runnable onSettings, Runnable onCancel) {
        GlDialog g = new GlDialog(a);
        permissionPage(g, onSettings, onCancel);
        g.show();
    }

    private static void permissionPage(GlDialog g, Runnable onSettings, Runnable onCancel) {
        Activity a = g.a;
        String app = AppUpdater.appLabel(a), plat = AppUpdater.platform(a);
        String where;
        if (plat.equals("wearos")) {
            where = AppUpdater.t(a, "Na tela que vai abrir, ligue \"Instalar apps desconhecidos\" e volte: o download começa sozinho.",
                    "On the next screen, turn on \"Install unknown apps\" and come back: the download starts by itself.",
                    "En la pantalla que se abre, activa \"Instalar apps desconocidas\" y vuelve: la descarga empieza sola.",
                    "Sur l'écran suivant, activez « Installer des applis inconnues » et revenez : le téléchargement démarre tout seul.");
        } else if (plat.equals("androidtv")) {
            where = AppUpdater.t(a, "Na lista que vai abrir, ligue a chave do " + app + " e volte: o download começa sozinho.",
                    "In the list that opens, turn on the switch for " + app + " and come back: the download starts by itself.",
                    "En la lista que se abre, activa el interruptor de " + app + " y vuelve: la descarga empieza sola.",
                    "Dans la liste qui s'ouvre, activez " + app + " et revenez : le téléchargement démarre tout seul.");
        } else {
            where = AppUpdater.t(a, "Na tela que vai abrir, ligue a chave \"Permitir desta fonte\" e volte: o download começa sozinho.",
                    "On the next screen, turn on \"Allow from this source\" and come back: the download starts by itself.",
                    "En la pantalla que se abre, activa \"Permitir desde esta fuente\" y vuelve: la descarga empieza sola.",
                    "Sur l'écran suivant, activez « Autoriser cette source » et revenez : le téléchargement démarre tout seul.");
        }
        LinearLayout body = body(g, PERMISSION, AppUpdater.t(a,
                "O Android pede esta permissão uma única vez, e ela vale só para o " + app + ". ",
                "Android asks for this permission only once, and it applies only to " + app + ". ",
                "Android pide este permiso una sola vez y vale solo para " + app + ". ",
                "Android demande cette autorisation une seule fois, et elle ne vaut que pour " + app + ". ") + where);
        g.cancel(onCancel).page(
                AppUpdater.t(a, "Passo 1 de 2", "Step 1 of 2", "Paso 1 de 2", "Étape 1 sur 2"),
                AppUpdater.t(a, "Permita que o " + app + " se atualize", "Let " + app + " update itself",
                        "Permite que " + app + " se actualice", "Autorisez " + app + " à se mettre à jour"),
                body,
                g.button(AppUpdater.t(a, "Continuar", "Continue", "Continuar", "Continuer"), true, false,
                        () -> protectPage(g, onSettings, onCancel)),
                g.button(AppUpdater.t(a, "Cancelar", "Cancel", "Cancelar", "Annuler"), false, onCancel));
    }

    private static void protectPage(GlDialog g, Runnable onSettings, Runnable onCancel) {
        Activity a = g.a;
        g.cancel(onCancel).page(
                AppUpdater.t(a, "Passo 2 de 2", "Step 2 of 2", "Paso 2 de 2", "Étape 2 sur 2"),
                AppUpdater.t(a, "Se o Play Protect avisar", "If Play Protect shows a warning", "Si Play Protect te avisa",
                        "Si Play Protect vous avertit"),
                protectBody(g),
                g.button(AppUpdater.t(a, "Abrir ajustes", "Open settings", "Abrir ajustes", "Ouvrir les réglages"), true, onSettings),
                g.button(AppUpdater.t(a, "Voltar", "Back", "Volver", "Retour"), false, false,
                        () -> permissionPage(g, onSettings, onCancel)));
    }

    /** O Play Protect barrou a instalação: mostra onde está o botão escondido e oferece tentar de novo. */
    static void protectBlocked(Activity a, Runnable onRetry) {
        GlDialog g = new GlDialog(a);
        g.cancel(() -> { }).page(null,
                AppUpdater.t(a, "O Play Protect barrou a instalação", "Play Protect stopped the installation",
                        "Play Protect detuvo la instalación", "Play Protect a bloqué l'installation"),
                protectBody(g),
                g.button(AppUpdater.t(a, "Tentar de novo", "Try again", "Intentar de nuevo", "Réessayer"), true, onRetry),
                g.button(AppUpdater.t(a, "Agora não", "Not now", "Ahora no", "Pas maintenant"), false, null));
        g.show();
    }

    private static View protectBody(GlDialog g) {
        Activity a = g.a;
        LinearLayout body = body(g, PROTECT, AppUpdater.t(a,
                "Na hora de instalar, o Google pode mostrar um aviso com o botão de instalar escondido. Toque na setinha ao lado de \"Mais detalhes\": a parte de baixo se abre e aparece \"Instalar sem verificar\" ou \"Instalar mesmo assim\".",
                "When installing, Google may show a warning with the install button hidden. Tap the arrow next to \"More details\": the section below opens and \"Install without scanning\" or \"Install anyway\" appears.",
                "Al instalar, Google puede mostrar un aviso con el botón de instalar escondido. Toca la flecha junto a \"Más detalles\": se abre la parte de abajo y aparece \"Instalar sin analizar\" o \"Instalar de todas formas\".",
                "À l'installation, Google peut afficher un avertissement où le bouton d'installation est caché. Touchez la flèche à côté de « Plus de détails » : la partie du bas s'ouvre et « Installer sans analyser » ou « Installer quand même » apparaît."));
        LinearLayout.LayoutParams lp = GlDialog.wide();
        lp.topMargin = g.dp(14);
        body.addView(g.note(
                AppUpdater.t(a, "Por que não estamos na Play Store?", "Why aren't we on the Play Store?",
                        "¿Por qué no estamos en Play Store?", "Pourquoi ne sommes-nous pas sur le Play Store ?"),
                AppUpdater.t(a,
                        "As taxas da loja são altas. Publicando por conta própria, conseguimos oferecer o melhor preço para você e manter nossa liberdade criativa e financeira. Por isso a instalação é manual. O app só aceita atualizações com a nossa assinatura digital.",
                        "The store's fees are high. By publishing on our own, we can offer you the best price and keep our creative and financial freedom. That's why installation is manual. The app only accepts updates carrying our digital signature.",
                        "Las comisiones de la tienda son altas. Al publicar por nuestra cuenta podemos ofrecerte el mejor precio y mantener nuestra libertad creativa y financiera. Por eso la instalación es manual. La app solo acepta actualizaciones con nuestra firma digital.",
                        "Les commissions de la boutique sont élevées. En publiant nous-mêmes, nous pouvons vous offrir le meilleur prix et garder notre liberté créative et financière. L'installation est donc manuelle. L'app n'accepte que les mises à jour portant notre signature numérique.")), lp);
        return body;
    }

    private static LinearLayout body(GlDialog g, int kind, String message) {
        LinearLayout box = g.column();
        // Relógio (tela pequena/redonda): só o texto; a figura cortaria os rótulos.
        if (!g.watch) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, g.dp(kind == PROTECT ? 196 : 164));
            lp.bottomMargin = g.dp(14);
            box.addView(new Figure(g.a, kind, g.p), lp);
        }
        box.addView(g.paragraph(message), GlDialog.wide());
        return box;
    }

    /** Esquema da tela do sistema, com os toques numerados. */
    static final class Figure extends View {
        private final int kind;
        private final GlDialog.Palette p;
        private final TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final Path path = new Path();
        private final Drawable icon;
        private final String app;

        Figure(Context c, int kind, GlDialog.Palette p) {
            super(c);
            this.kind = kind;
            this.p = p;
            app = AppUpdater.appLabel(c);
            Drawable i = null;
            try {
                i = c.getPackageManager().getApplicationIcon(c.getPackageName());
            } catch (Exception ignored) {
                // sem ícone: fica só o nome
            }
            icon = i;
            setContentDescription(kind == PROTECT
                    ? AppUpdater.t(c, "Ilustração do aviso: 1, toque na setinha de Mais detalhes; 2, toque em Instalar sem verificar",
                        "Illustration of the warning: 1, tap the More details arrow; 2, tap Install without scanning",
                        "Ilustración del aviso: 1, toca la flecha de Más detalles; 2, toca Instalar sin analizar",
                        "Illustration de l'avertissement : 1, touchez la flèche de Plus de détails ; 2, touchez Installer sans analyser")
                    : AppUpdater.t(c, "Ilustração: ligue a chave Permitir desta fonte", "Illustration: turn on Allow from this source",
                        "Ilustración: activa Permitir desde esta fuente", "Illustration : activez Autoriser cette source"));
        }

        private float dp(float v) { return v * getResources().getDisplayMetrics().density; }

        private String t(String pt, String en, String es, String fr) { return AppUpdater.t(getContext(), pt, en, es, fr); }

        private void label(Canvas cv, String s, float x, float centerY, float size, int color, boolean bold, float maxWidth) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(color);
            paint.setTextSize(dp(size));
            paint.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            cv.drawText(TextUtils.ellipsize(s, paint, maxWidth, TextUtils.TruncateAt.END).toString(), x,
                    centerY - (paint.ascent() + paint.descent()) / 2, paint);
        }

        private void fill(Canvas cv, float l, float t, float rt, float b, float radius, int color) {
            r.set(l, t, rt, b);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(color);
            cv.drawRoundRect(r, dp(radius), dp(radius), paint);
        }

        private void ring(Canvas cv, float l, float t, float rt, float b, float radius) {
            r.set(l, t, rt, b);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(2));
            paint.setColor(p.accent);
            cv.drawRoundRect(r, dp(radius), dp(radius), paint);
        }

        private void badge(Canvas cv, String n, float cx, float cy) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(p.accent);
            cv.drawCircle(cx, cy, dp(11), paint);
            paint.setTextAlign(Paint.Align.CENTER);
            label(cv, n, cx, cy, 12.5f, p.onAccent, true, dp(20));
            paint.setTextAlign(Paint.Align.LEFT);
        }

        @Override protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight();
            fill(cv, 0, 0, w, h, 14, p.surface2);
            float l = dp(14), right = w - dp(14), max = right - l;
            if (kind == PERMISSION) drawPermission(cv, l, right, max, h);
            else drawProtect(cv, l, right, max, h);
        }

        private void drawPermission(Canvas cv, float l, float right, float max, float h) {
            label(cv, t("Instalar apps desconhecidos", "Install unknown apps", "Instalar apps desconocidas", "Installer des applis inconnues"),
                    l, dp(22), 13, p.muted, true, max);
            // O app dono da permissão: é só para ele que ela vale.
            float text = l;
            if (icon != null) {
                icon.setBounds((int) l, (int) dp(40), (int) (l + dp(32)), (int) dp(72));
                icon.draw(cv);
                text += dp(42);
            }
            label(cv, app, text, dp(56), 15, p.text, true, right - text);
            float top = dp(88), bottom = h - dp(18), cy = (top + bottom) / 2;
            fill(cv, l, top, right, bottom, 12, p.surface);
            label(cv, t("Permitir desta fonte", "Allow from this source", "Permitir desde esta fuente", "Autoriser cette source"),
                    l + dp(14), cy, 14, p.text, false, max - dp(92));
            float tr = right - dp(18), tl = tr - dp(42);
            fill(cv, tl, cy - dp(12), tr, cy + dp(12), 12, p.accent);
            paint.setColor(Color.WHITE);
            cv.drawCircle(tr - dp(12), cy, dp(9), paint);
            ring(cv, tl - dp(5), cy - dp(17), tr + dp(5), cy + dp(17), 17);
        }

        private void drawProtect(Canvas cv, float l, float right, float max, float h) {
            // Escudo
            float sx = l + dp(9), sy = dp(12);
            path.reset();
            path.moveTo(sx, sy);
            path.lineTo(sx + dp(9), sy + dp(4));
            path.lineTo(sx + dp(8), sy + dp(13));
            path.lineTo(sx, sy + dp(19));
            path.lineTo(sx - dp(8), sy + dp(13));
            path.lineTo(sx - dp(9), sy + dp(4));
            path.close();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(p.muted);
            cv.drawPath(path, paint);
            label(cv, "Google Play Protect", l + dp(26), dp(22), 13, p.text, true, max - dp(26));
            label(cv, t("Recomendamos verificar este app", "We recommend scanning this app", "Recomendamos analizar esta app",
                    "Nous recommandons d'analyser cette appli"), l, dp(46), 12, p.muted, false, max);

            // 1: a linha que abre e fecha, com a setinha
            float top = dp(62), bottom = dp(100), cy = (top + bottom) / 2;
            fill(cv, l, top, right, bottom, 10, p.surface);
            label(cv, t("Mais detalhes", "More details", "Más detalles", "Plus de détails"), l + dp(14), cy, 14, p.text, true, max - dp(100));
            float ax = right - dp(24);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(2.5f));
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setColor(p.accentInk);
            path.reset();
            path.moveTo(ax - dp(6), cy - dp(3));
            path.lineTo(ax, cy + dp(3));
            path.lineTo(ax + dp(6), cy - dp(3));
            cv.drawPath(path, paint);
            ring(cv, ax - dp(15), cy - dp(15), ax + dp(15), cy + dp(15), 15);
            badge(cv, "1", ax - dp(32), cy);

            // 2: o que estava escondido, ligado à linha de cima
            float t2 = dp(114), b2 = h - dp(14), bt = b2 - dp(40), mid = (bt + b2) / 2 - dp(4);
            fill(cv, l + dp(10), bottom, l + dp(12), b2 - dp(4), 1, p.accent);
            label(cv, t("Aparece ao abrir:", "Shows up when opened:", "Aparece al abrir:", "Apparaît à l'ouverture :"),
                    l + dp(24), t2 + dp(6), 11.5f, p.muted, false, max - dp(24));
            fill(cv, l + dp(24), mid - dp(17), right, mid + dp(17), 10, p.surface);
            ring(cv, l + dp(24), mid - dp(17), right, mid + dp(17), 10);
            label(cv, t("Instalar sem verificar", "Install without scanning", "Instalar sin analizar", "Installer sans analyser"),
                    l + dp(38), mid, 14, p.accentInk, true, max - dp(80));
            badge(cv, "2", right - dp(24), mid);
        }
    }
}
