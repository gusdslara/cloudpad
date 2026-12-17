package pro.gustavolara.apps;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Atualizador automático dos apps do Gustavo, servido por https://apps.gustavolara.pro.
 *
 * <p>Ao abrir o app consulta {@code /v1/<appId>/<canal>.json}; se houver versionCode maior,
 * <b>pergunta</b> se o usuário quer atualizar. Aceitando, baixa o APK (com progresso), confere
 * SHA-256, pacote e certificado de assinatura e instala por cima pelo PackageInstaller: os dados
 * do app ficam. "Agora não" adia aquela versão por 24 h. Em segundo plano (~1 h, JobScheduler)
 * só avisa por notificação; tocar nela abre o app e faz a pergunta. Nada é baixado sem o "sim".
 *
 * <p>Também faz "push" por polling: lê um feed JSON e notifica itens novos (jogos novos,
 * novidades). Funciona com o app fechado, sem Firebase.
 *
 * <p>Configuração (meta-data no AndroidManifest do app, todas opcionais):
 * <ul>
 *   <li>{@code pro.gustavolara.apps.APP_ID}: id no servidor (padrão: applicationId).</li>
 *   <li>{@code pro.gustavolara.apps.BASE_URL}: padrão https://apps.gustavolara.pro.</li>
 *   <li>{@code pro.gustavolara.apps.FEED_URL}: feed de avisos (padrão {@code /v1/<appId>/feed.json});
 *       "none" desliga.</li>
 *   <li>{@code pro.gustavolara.apps.NOTIFICATION_ICON}: drawable monocromático para as notificações.</li>
 *   <li>{@code pro.gustavolara.apps.ENABLED}: false desliga tudo.</li>
 *   <li>{@code pro.gustavolara.apps.DEBUG_BUILDS}: false desliga em builds debuggable (padrão: ligado).</li>
 *   <li>{@code pro.gustavolara.apps.HEADERS_PROVIDER}: nome de uma classe do app que implementa
 *       {@link HeadersProvider} (construtor sem argumentos), para downloads protegidos (ex.: token de licença).</li>
 * </ul>
 */
public final class AppUpdater {
    static final String TAG = "gl-updater";
    public static final String DEFAULT_BASE = "https://apps.gustavolara.pro";
    static final String PREFS = "gl_updater";
    static final String CH_UPDATES = "gl_updates";
    static final String CH_NEWS = "gl_news";
    static final int JOB_ID = 0x61707073; // "apps"
    static final int NOTIF_UPDATE = 0x6170;
    static final int NOTIF_NEWS = 0x6171;
    static final long OPEN_THROTTLE_MS = 10 * 60 * 1000L;
    static final long SNOOZE_MS = 24 * 60 * 60 * 1000L;
    /** Extra do Intent que abre o app pela notificação de atualização: pergunta na hora, sem adiamento. */
    public static final String EXTRA_ASK = "pro.gustavolara.apps.ASK_UPDATE";

    /** Origem da verificação. */
    static final int MODE_BACKGROUND = 0, MODE_OPEN = 1, MODE_MANUAL = 2;

    private static final AtomicBoolean busy = new AtomicBoolean(false);
    private static volatile boolean initialized;
    private static WeakReference<Activity> foreground = new WeakReference<>(null);
    /** Activity em primeiro plano de fato (onResume..onPause); a pergunta só aparece nela. */
    private static WeakReference<Activity> resumed = new WeakReference<>(null);
    /** Pergunta que não pôde aparecer (ex.: diálogo de permissão por cima): mostra no próximo onResume. */
    private static volatile Update pendingAsk;
    private static int started;
    private static final Handler main = new Handler(Looper.getMainLooper());
    /** Atualização aceita que espera o usuário liberar "instalar apps desconhecidos". */
    private static volatile Update accepted;
    /** Uma pergunta/download por vez; liberada se a Activity dona da janela sumir. */
    private static final AtomicBoolean prompting = new AtomicBoolean(false);
    private static WeakReference<Activity> promptOwner = new WeakReference<>(null);
    /** Download/instalação em andamento (sobrevive à janela de progresso). */
    private static final AtomicBoolean downloading = new AtomicBoolean(false);

    /** Reserva a vez de mostrar uma janela nesta Activity. */
    static boolean claimPrompt(Activity a) {
        Activity owner = promptOwner.get();
        if (prompting.get() && owner != null && owner != a && !owner.isFinishing()) return false;
        if (prompting.get() && owner == a) return false;
        prompting.set(true);
        promptOwner = new WeakReference<>(a);
        return true;
    }

    private AppUpdater() {}

    /**
     * Cabeçalhos extras para as requisições ao servidor de apps (manifesto, feed e APK), ex.:
     * {@code Authorization: Bearer <token>} quando o download do app é protegido. Só são enviados para o
     * mesmo host de {@code BASE_URL}: nunca vazam para outro servidor. Devolver null ou vazio = nenhum.
     * Registre por meta-data {@code pro.gustavolara.apps.HEADERS_PROVIDER} ou {@link #setHeadersProvider}.
     * É chamado fora da main thread.
     */
    public interface HeadersProvider {
        Map<String, String> headers(Context context, String url);
    }

    private static volatile HeadersProvider headersProvider;
    private static volatile boolean headersProviderLoaded;
    private static volatile Context appContext;

    /** Registra (ou remove, com null) o provedor de cabeçalhos por código; vale mais que o meta-data. */
    public static void setHeadersProvider(HeadersProvider p) {
        headersProvider = p;
        headersProviderLoaded = true;
    }

    static HeadersProvider headersProvider(Context c) {
        if (headersProviderLoaded || c == null) return headersProvider;
        synchronized (AppUpdater.class) {
            if (!headersProviderLoaded) {
                String cls = meta(c).getString("pro.gustavolara.apps.HEADERS_PROVIDER");
                if (cls != null && !cls.trim().isEmpty()) {
                    try {
                        headersProvider = (HeadersProvider) Class.forName(cls.trim()).getDeclaredConstructor().newInstance();
                    } catch (Exception e) {
                        Log.w(TAG, "HEADERS_PROVIDER " + cls, e);
                    }
                }
                headersProviderLoaded = true;
            }
        }
        return headersProvider;
    }

    /** Cabeçalhos do provedor para a URL, só quando ela é do mesmo host (e esquema) do servidor de apps. */
    static Map<String, String> extraHeaders(HeadersProvider p, Context c, String base, String url) {
        if (p == null || url == null || base == null) return Collections.emptyMap();
        try {
            URL u = new URL(url), b = new URL(base);
            if (!u.getProtocol().equalsIgnoreCase(b.getProtocol()) || !u.getHost().equalsIgnoreCase(b.getHost())
                    || u.getPort() != b.getPort()) return Collections.emptyMap();
            Map<String, String> h = p.headers(c, url);
            return h != null ? h : Collections.<String, String>emptyMap();
        } catch (Exception e) {
            Log.w(TAG, "headers", e);
            return Collections.emptyMap();
        }
    }

    /** Chamado pelo UpdaterInitProvider. Pode ser chamado de novo sem efeito. */
    public static synchronized void init(Context context) {
        if (initialized) return;
        final Context app = context.getApplicationContext();
        if (!isEnabled(app)) return;
        initialized = true;
        appContext = app;
        createChannels(app);
        schedule(app);
        if (app instanceof Application) {
            ((Application) app).registerActivityLifecycleCallbacks(new Lifecycle());
        }
    }

    /** Força uma verificação agora (ex.: botão "Procurar atualização"); pergunta mesmo se adiada. */
    public static void checkNow(Context context) {
        if (context instanceof Activity) foreground = new WeakReference<>((Activity) context);
        check(context, MODE_MANUAL);
    }

    /**
     * Estado para a interface do app (ex.: botão "Verificar atualizações" que vira "Instalar X").
     * Bloqueia (rede): chame fora da main thread. JSON: current, currentCode, available, versionName,
     * versionCode, size, notes; sem rede devolve o último resultado conhecido com "offline": true.
     */
    public static String status(Context context) {
        Context c = context.getApplicationContext();
        JSONObject out = new JSONObject();
        try {
            out.put("current", installedVersionName(c)).put("currentCode", installedVersionCode(c));
            try {
                Update u = fetchUpdate(c);
                out.put("available", u != null);
                if (u != null) out.put("versionName", u.versionName).put("versionCode", u.versionCode)
                        .put("size", u.size).put("notes", u.notes);
            } catch (Exception e) {
                SharedPreferences p = prefs(c);
                long vc = p.getLong("avail_vc", -1);
                out.put("offline", true).put("available", vc > installedVersionCode(c));
                if (vc > installedVersionCode(c)) out.put("versionName", p.getString("avail_name", ""))
                        .put("versionCode", vc).put("size", p.getLong("avail_size", 0));
            }
        } catch (Exception ignored) {
            // JSONException não acontece com esses tipos
        }
        return out.toString();
    }

    static void toast(Context c, String text) {
        try {
            android.widget.Toast.makeText(c, text, android.widget.Toast.LENGTH_LONG).show();
        } catch (Exception ignored) {
            // sem looper/janela
        }
    }

    @SuppressWarnings("deprecation")
    static String installedVersionName(Context c) {
        try {
            String n = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
            return n == null ? "" : n;
        } catch (Exception e) {
            return "";
        }
    }

    static void check(Context context, final int mode) {
        final Context app = context.getApplicationContext();
        appContext = app;
        new Thread(() -> runCheck(app, mode), "gl-updater").start();
    }

    // ------------------------------------------------------------------ config

    static Bundle meta(Context c) {
        try {
            ApplicationInfo ai = c.getPackageManager().getApplicationInfo(c.getPackageName(), PackageManager.GET_META_DATA);
            return ai.metaData != null ? ai.metaData : new Bundle();
        } catch (Exception e) {
            return new Bundle();
        }
    }

    static boolean isEnabled(Context c) {
        Bundle m = meta(c);
        if (!m.getBoolean("pro.gustavolara.apps.ENABLED", true)) return false;
        // Ligado também em builds debug (vários apps são distribuídos assim). Uma build de desenvolvimento
        // com outra assinatura ou sufixo (.debug/.staging) nunca é trocada: pacote e certificado são conferidos.
        boolean debuggable = (c.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        return !debuggable || m.getBoolean("pro.gustavolara.apps.DEBUG_BUILDS", true);
    }

    static String appId(Context c) {
        String id = meta(c).getString("pro.gustavolara.apps.APP_ID");
        return id != null && !id.trim().isEmpty() ? id.trim() : c.getPackageName();
    }

    static String baseUrl(Context c) {
        String b = meta(c).getString("pro.gustavolara.apps.BASE_URL");
        b = b != null && !b.trim().isEmpty() ? b.trim() : DEFAULT_BASE;
        return b.endsWith("/") ? b.substring(0, b.length() - 1) : b;
    }

    static String feedUrl(Context c) {
        String f = meta(c).getString("pro.gustavolara.apps.FEED_URL");
        if (f != null && f.trim().equalsIgnoreCase("none")) return null;
        if (f != null && !f.trim().isEmpty()) return f.trim();
        return baseUrl(c) + "/v1/" + appId(c) + "/feed.json";
    }

    /** Plataforma do aparelho, para o canal e para filtrar o feed. */
    static String platform(Context c) {
        PackageManager pm = c.getPackageManager();
        if (pm.hasSystemFeature(PackageManager.FEATURE_WATCH)) return "wearos";
        if (Build.VERSION.SDK_INT >= 21 && pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)) return "androidtv";
        return "android";
    }

    static int smallIcon(Context c, boolean update) {
        int res = meta(c).getInt("pro.gustavolara.apps.NOTIFICATION_ICON", 0);
        if (res != 0) return res;
        return update ? android.R.drawable.stat_sys_download_done : android.R.drawable.ic_dialog_info;
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String appLabel(Context c) {
        try {
            return c.getPackageManager().getApplicationLabel(c.getApplicationInfo()).toString();
        } catch (Exception e) {
            return "App";
        }
    }

    @SuppressWarnings("deprecation")
    static long installedVersionCode(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
        } catch (Exception e) {
            return Long.MAX_VALUE;
        }
    }

    // ------------------------------------------------------------------ agenda

    static void schedule(Context c) {
        try {
            JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            for (JobInfo j : js.getAllPendingJobs()) if (j.getId() == JOB_ID) return;
            JobInfo.Builder b = new JobInfo.Builder(JOB_ID, new ComponentName(c, UpdateJobService.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true);
            if (Build.VERSION.SDK_INT >= 24) b.setPeriodic(60 * 60 * 1000L, 20 * 60 * 1000L);
            else b.setPeriodic(60 * 60 * 1000L);
            js.schedule(b.build());
        } catch (Exception e) {
            Log.w(TAG, "schedule failed", e);
        }
    }

    // ------------------------------------------------------------------ verificação

    /** Versão nova encontrada no manifesto. */
    static final class Update {
        long versionCode;
        String versionName, notes, url, sha;
        long size;
    }

    /** Faz o ciclo completo (feed + atualização). Roda fora da main thread. */
    static void runCheck(Context c, int mode) {
        if (!busy.compareAndSet(false, true)) return;
        try {
            try {
                checkFeed(c);
            } catch (Exception e) {
                Log.i(TAG, "feed: " + e.getMessage());
            }
            try {
                checkUpdate(c, mode);
            } catch (Exception e) {
                Log.i(TAG, "update: " + e.getMessage());
            }
        } finally {
            busy.set(false);
        }
    }

    /** Lê o manifesto do canal; devolve a versão nova aplicável ou null. */
    static Update fetchUpdate(Context c) throws Exception {
        String base = baseUrl(c) + "/v1/" + appId(c) + "/";
        String plat = platform(c);
        JSONObject m = null;
        if (!plat.equals("android")) m = getJson(base + plat + ".json");
        if (m == null) m = getJson(base + "android.json");
        if (m == null) return null;

        long remote = m.optLong("versionCode", 0);
        if (remote <= installedVersionCode(c)) {
            cleanup(c);
            prefs(c).edit().remove("avail_vc").remove("avail_name").remove("avail_size").apply();
            return null;
        }
        if (prefs(c).getLong("bad_vc", -1) == remote) return null; // APK incompatível (outra assinatura/pacote): não insiste
        if (m.optInt("minSdk", 0) > Build.VERSION.SDK_INT) return null;
        String pkg = m.optString("package", "");
        if (!pkg.isEmpty() && !pkg.equals(c.getPackageName())) return null; // ex.: build .debug/.staging de outro pacote
        JSONObject apk = pickApk(m);
        if (apk == null) return null;

        Update u = new Update();
        u.versionCode = remote;
        u.versionName = m.optString("versionName", String.valueOf(remote));
        u.notes = m.optString("notes", "");
        if (u.notes.equals("null")) u.notes = "";
        u.url = resolve(baseUrl(c), apk.optString("url"));
        u.sha = apk.optString("sha256", "").toLowerCase(Locale.ROOT);
        u.size = apk.optLong("size", 0);
        prefs(c).edit().putLong("avail_vc", u.versionCode).putString("avail_name", u.versionName)
                .putLong("avail_size", u.size).apply();
        return u;
    }

    static void checkUpdate(Context c, int mode) throws Exception {
        if (downloading.get()) return;
        Update u = fetchUpdate(c);
        if (u == null) {
            if (mode == MODE_MANUAL) main.post(() -> toast(c, t(c,
                    "Você já está na versão mais recente.", "You already have the latest version.",
                    "Ya tienes la versión más reciente.")));
            return;
        }
        SharedPreferences p = prefs(c);
        if (mode == MODE_BACKGROUND) {
            notifyAvailable(c, u);
            return;
        }
        if (mode == MODE_OPEN && p.getLong("snooze_vc", -1) == u.versionCode
                && System.currentTimeMillis() < p.getLong("snooze_until", 0)) return;
        Activity a = resumed.get();
        if (a == null || a.isFinishing()) {
            // App aberto mas coberto (ex.: pedido de permissão): pergunta quando voltar ao primeiro plano.
            if (foreground.get() != null) pendingAsk = u;
            else notifyAvailable(c, u);
            return;
        }
        main.post(() -> ask(a, u));
    }

    /** "Versão X disponível. Atualizar agora?" na Activity aberta. */
    static void ask(final Activity a, final Update u) {
        if (a.isFinishing() || !claimPrompt(a)) return;
        final Context c = a.getApplicationContext();
        cancelNotification(c, NOTIF_UPDATE);
        String label = appLabel(c);
        StringBuilder msg = new StringBuilder(t(c,
                label + " " + u.versionName + " está disponível.",
                label + " " + u.versionName + " is available.",
                label + " " + u.versionName + " está disponible."));
        if (u.size > 0) msg.append(" (").append(fmtSize(u.size)).append(")");
        if (!u.notes.isEmpty()) msg.append("\n\n").append(u.notes.length() > 400 ? u.notes.substring(0, 400) + "…" : u.notes);
        msg.append("\n\n").append(t(c,
                "Atualizar agora? Seus dados e ajustes continuam no aparelho.",
                "Update now? Your data and settings stay on the device.",
                "¿Actualizar ahora? Tus datos y ajustes se mantienen."));
        try {
            new AlertDialog.Builder(a, dialogTheme(a))
                    .setTitle(t(c, "Atualização disponível", "Update available", "Actualización disponible"))
                    .setMessage(msg.toString())
                    .setPositiveButton(t(c, "Atualizar", "Update", "Actualizar"), (d, w) -> {
                        prompting.set(false);
                        accept(a, u);
                    })
                    .setNegativeButton(t(c, "Agora não", "Not now", "Ahora no"), (d, w) -> {
                        prompting.set(false);
                        snooze(c, u);
                    })
                    .setOnCancelListener(d -> {
                        prompting.set(false);
                        snooze(c, u);
                    })
                    .show();
        } catch (Exception e) {
            prompting.set(false);
            Log.w(TAG, "dialog", e);
            pendingAsk = u; // tenta de novo no próximo onResume
        }
    }

    static void snooze(Context c, Update u) {
        prefs(c).edit().putLong("snooze_vc", u.versionCode)
                .putLong("snooze_until", System.currentTimeMillis() + SNOOZE_MS).apply();
    }

    /** O usuário disse sim: garante a permissão de instalar e baixa. */
    static void accept(final Activity a, final Update u) {
        Context c = a.getApplicationContext();
        if (Build.VERSION.SDK_INT >= 26 && !c.getPackageManager().canRequestPackageInstalls()) {
            accepted = u;
            final Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + c.getPackageName()));
            try {
                InstallGuide.show(a, InstallGuide.PERMISSION,
                        t(c, "Permitir atualizações", "Allow updates", "Permitir actualizaciones"),
                        "wearos".equals(platform(c))
                                // Wear OS: a tela é uma lista com a chave "Instalar apps desconhecidos".
                                ? t(c,
                                "Permita uma vez que " + appLabel(c) + " instale a versão nova: na tela seguinte, ative \"Instalar apps desconhecidos\" e volte. O download começa sozinho.",
                                "Allow " + appLabel(c) + " once to install the new version: on the next screen, turn on \"Install unknown apps\" and come back. The download starts by itself.",
                                "Permite una vez que " + appLabel(c) + " instale la nueva versión: en la siguiente pantalla activa \"Instalar apps desconocidas\" y vuelve. La descarga empieza sola.")
                                : t(c,
                                "O Android pede uma vez que você permita que " + appLabel(c) + " instale a versão nova. Na tela que vai abrir, ative \"Permitir desta fonte\" e volte para o app: o download começa sozinho.",
                                "Android asks you once to allow " + appLabel(c) + " to install the new version. On the next screen, turn on \"Allow from this source\" and come back: the download starts by itself.",
                                "Android te pide una vez que permitas que " + appLabel(c) + " instale la nueva versión. En la siguiente pantalla activa \"Permitir de esta fuente\" y vuelve: la descarga empieza sola."),
                        t(c, "Abrir ajustes", "Open settings", "Abrir ajustes"),
                        t(c, "Cancelar", "Cancel", "Cancelar"),
                        () -> {
                            try {
                                a.startActivity(settings);
                            } catch (Exception e) {
                                // aparelho sem essa tela (alguns Wear OS): tenta instalar e deixa o Android pedir
                                accepted = null;
                                download(a, u);
                            }
                        },
                        () -> accepted = null);
            } catch (Exception e) {
                Log.w(TAG, "dialog", e);
            }
            return;
        }
        download(a, u);
    }

    /** Baixa com barra de progresso, confere e instala por cima. */
    static void download(final Activity a, final Update u) {
        final Context c = a.getApplicationContext();
        if (downloading.get() || !claimPrompt(a)) return;
        downloading.set(true);
        final android.widget.ProgressBar bar = new android.widget.ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setIndeterminate(u.size <= 0);
        final android.widget.TextView text = new android.widget.TextView(a);
        text.setText(t(c, "Baixando…", "Downloading…", "Descargando…"));
        android.widget.LinearLayout box = new android.widget.LinearLayout(a);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (20 * a.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(bar);
        box.addView(text);
        AlertDialog dlg = null;
        try {
            dlg = new AlertDialog.Builder(a, dialogTheme(a))
                    .setTitle(t(c, "Atualizando para ", "Updating to ", "Actualizando a ") + u.versionName)
                    .setView(box)
                    .setCancelable(false)
                    .setNegativeButton(t(c, "Em segundo plano", "In background", "En segundo plano"), null)
                    .show();
        } catch (Exception e) {
            Log.w(TAG, "dialog", e);
        }
        final AlertDialog dialog = dlg;
        new Thread(() -> {
            String error = null;
            try {
                File apk = fetchApk(c, u, (got, total) -> main.post(() -> {
                    if (total > 0) {
                        bar.setIndeterminate(false);
                        bar.setProgress((int) (got * 100 / total));
                        text.setText(fmtSize(got) + " / " + fmtSize(total));
                    }
                }));
                prefs(c).edit().putString("pending_name", u.versionName).putString("pending_notes", u.notes).apply();
                // Antes de instalar, mostra como passar pelo aviso do Play Protect (APK fora da loja).
                main.post(() -> {
                    try {
                        if (dialog != null && dialog.isShowing()) dialog.dismiss();
                    } catch (Exception ignored) {
                        // Activity já foi embora
                    }
                    Activity now = resumed.get() != null ? resumed.get() : a;
                    Runnable go = () -> new Thread(() -> {
                        try {
                            install(c, apk, u.versionName);
                        } catch (Exception e) {
                            Log.w(TAG, "install", e);
                            main.post(() -> showError(c, e.getMessage()));
                        }
                    }, "gl-updater-install").start();
                    try {
                        InstallGuide.show(now, InstallGuide.PROTECT,
                                t(c, "Pronto para instalar " + u.versionName, "Ready to install " + u.versionName, "Lista para instalar " + u.versionName),
                                t(c,
                                        "Como o app vem do nosso site e não da Play Store, o Google Play Protect pode avisar que ele não foi verificado. É esperado: toque em \"Mais detalhes\" e depois em \"Instalar mesmo assim\" (ou \"Instalar sem verificar\"). Seus dados continuam no aparelho e o app reinicia sozinho.",
                                        "Because the app comes from our site and not from the Play Store, Google Play Protect may say it isn't verified. That's expected: tap \"More details\" and then \"Install anyway\" (or \"Install without scanning\"). Your data stays on the device and the app restarts by itself.",
                                        "Como la app viene de nuestro sitio y no de Play Store, Google Play Protect puede avisar que no fue verificada. Es normal: toca \"Más detalles\" y luego \"Instalar de todas formas\" (o \"Instalar sin analizar\"). Tus datos se mantienen y la app se reinicia sola."),
                                t(c, "Instalar", "Install", "Instalar"),
                                t(c, "Agora não", "Not now", "Ahora no"),
                                go, null);
                    } catch (Exception e) {
                        go.run(); // sem janela: instala direto (o Android mostra a confirmação dele)
                    }
                });
            } catch (Exception e) {
                error = e.getMessage();
                Log.w(TAG, "update", e);
            }
            final String err = error;
            downloading.set(false);
            main.postDelayed(() -> {
                prompting.set(false);
                try {
                    if (dialog != null && dialog.isShowing() && (err != null || !a.isFinishing())) dialog.dismiss();
                } catch (Exception ignored) {
                    // Activity já foi embora
                }
                if (err != null) showError(c, err);
            }, err != null ? 0 : 1500);
        }, "gl-updater-dl").start();
    }

    interface Progress { void on(long got, long total); }

    /** Baixa (ou reaproveita) o APK da versão e confere SHA-256, pacote e assinatura. */
    static File fetchApk(Context c, Update u, Progress progress) throws IOException {
        File dir = new File(c.getCacheDir(), "gl-updater");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cache");
        File done = new File(dir, u.versionCode + ".apk");
        if (!done.isFile() || (!u.sha.isEmpty() && !u.sha.equals(sha256(done)))) {
            File part = new File(dir, u.versionCode + ".apk.part");
            download(u.url, part, u.size, progress);
            if (!u.sha.isEmpty() && !u.sha.equals(sha256(part))) {
                part.delete();
                throw new IOException(t(c, "arquivo corrompido no download; tente de novo", "download corrupted; try again", "descarga dañada; inténtalo de nuevo"));
            }
            if (!part.renameTo(done)) throw new IOException("rename");
        }
        if (!sameApp(c, done)) {
            prefs(c).edit().putLong("bad_vc", u.versionCode).apply();
            done.delete();
            throw new IOException(t(c, "a versão publicada não é compatível com este app (outra assinatura)",
                    "the published version doesn't match this app (different signature)",
                    "la versión publicada no coincide con esta app (otra firma)"));
        }
        return done;
    }

    static void showError(Context c, String err) {
        Activity a = foreground.get();
        String title = t(c, "Não foi possível atualizar", "Couldn't update", "No se pudo actualizar");
        if (a == null || a.isFinishing()) {
            Log.w(TAG, title + ": " + err);
            return;
        }
        try {
            new AlertDialog.Builder(a, dialogTheme(a)).setTitle(title).setMessage(err)
                    .setPositiveButton("OK", null).show();
        } catch (Exception ignored) {
            // sem janela: fica só no log
        }
    }

    /** Em segundo plano: avisa uma vez por versão; tocar abre o app e pergunta. */
    static void notifyAvailable(Context c, Update u) {
        SharedPreferences p = prefs(c);
        if (p.getLong("notified_vc", -1) == u.versionCode) return;
        Intent open = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
        if (open == null) return;
        open.putExtra(EXTRA_ASK, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        p.edit().putLong("notified_vc", u.versionCode).apply();
        notify(c, NOTIF_UPDATE, CH_UPDATES, true,
                t(c, appLabel(c) + " " + u.versionName + " disponível", appLabel(c) + " " + u.versionName + " available", appLabel(c) + " " + u.versionName + " disponible"),
                t(c, "Toque para atualizar. Seus dados continuam no aparelho.", "Tap to update. Your data stays on the device.", "Toca para actualizar. Tus datos se mantienen."),
                PendingIntent.getActivity(c, 1, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
    }

    static JSONObject pickApk(JSONObject m) {
        JSONArray apks = m.optJSONArray("apks");
        if (apks != null && apks.length() > 0) {
            List<String> abis = Build.VERSION.SDK_INT >= 21 ? Arrays.asList(Build.SUPPORTED_ABIS) : new ArrayList<String>();
            JSONObject universal = null;
            for (String abi : abis) {
                for (int i = 0; i < apks.length(); i++) {
                    JSONObject a = apks.optJSONObject(i);
                    if (a == null) continue;
                    String x = a.optString("abi", "universal");
                    if (x.equals(abi)) return a;
                    if (x.equals("universal") || x.isEmpty()) universal = a;
                }
            }
            if (universal != null) return universal;
            return apks.optJSONObject(0);
        }
        return m.has("url") ? m : null;
    }

    static String resolve(String base, String url) {
        if (url.startsWith("http://") || url.startsWith("https://")) return url;
        return base + (url.startsWith("/") ? "" : "/") + url;
    }

    /** Mesmo pacote e mesma assinatura do app instalado. */
    @SuppressWarnings("deprecation")
    static boolean sameApp(Context c, File apk) {
        try {
            PackageManager pm = c.getPackageManager();
            int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
            PackageInfo archive = pm.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
            PackageInfo installed = pm.getPackageInfo(c.getPackageName(), flags);
            if (archive == null || !c.getPackageName().equals(archive.packageName)) return false;
            return signers(archive).equals(signers(installed)) || signers(archive).isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    static Set<String> signers(PackageInfo pi) throws Exception {
        Signature[] sigs;
        if (Build.VERSION.SDK_INT >= 28 && pi.signingInfo != null) {
            sigs = pi.signingInfo.hasMultipleSigners() ? pi.signingInfo.getApkContentsSigners() : pi.signingInfo.getSigningCertificateHistory();
            if (!pi.signingInfo.hasMultipleSigners() && sigs != null && sigs.length > 0) sigs = new Signature[]{sigs[sigs.length - 1]};
        } else {
            sigs = pi.signatures;
        }
        Set<String> out = new HashSet<>();
        if (sigs != null) for (Signature s : sigs) out.add(hex(MessageDigest.getInstance("SHA-256").digest(s.toByteArray())));
        return out;
    }

    static void cleanup(Context c) {
        File dir = new File(c.getCacheDir(), "gl-updater");
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) f.delete();
    }

    // ------------------------------------------------------------------ instalação

    /** Instala por cima (MODE_FULL_INSTALL do mesmo pacote): os dados do app são mantidos. */
    static void install(Context c, File apk, String versionName) throws IOException {
        PackageInstaller pi = c.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(c.getPackageName());
        params.setSize(apk.length());
        // O usuário já disse "Atualizar": sem segunda confirmação quando o Android permite.
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        if (Build.VERSION.SDK_INT >= 33) params.setPackageSource(PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE);
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                params.setRequestUpdateOwnership(true);
            } catch (Throwable ignored) {
                // sem a permissão: segue sem pedir a posse da atualização
            }
        }
        // Sessões antigas deste app (ex.: app fechou antes do resultado) contam no limite do sistema: descarta.
        try {
            for (PackageInstaller.SessionInfo old : pi.getMySessions()) {
                try {
                    pi.abandonSession(old.getSessionId());
                } catch (Exception ignored) {
                    // já finalizada
                }
            }
        } catch (Exception ignored) {
            // sem acesso às sessões: segue
        }
        int id = pi.createSession(params);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            try (InputStream in = new FileInputStream(apk); OutputStream out = s.openWrite("base.apk", 0, apk.length())) {
                copy(in, out);
                s.fsync(out);
            }
            Intent i = new Intent(c, UpdateReceiver.class).setAction(UpdateReceiver.ACTION_STATUS).putExtra("version", versionName);
            int fl = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent pend = PendingIntent.getBroadcast(c, id, i, fl);
            s.commit(pend.getIntentSender());
            Log.i(TAG, "instalando " + versionName);
        }
    }

    /** Volta do PackageInstaller quando o Android exige confirmação do usuário. */
    static void onPendingUserAction(Context c, Intent confirm, String versionName) {
        if (confirm == null) return;
        Activity a = foreground.get();
        if (a != null && !a.isFinishing()) {
            try {
                a.startActivity(confirm);
                return;
            } catch (Exception ignored) {
                // cai para a notificação
            }
        }
        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        notify(c, NOTIF_UPDATE, CH_UPDATES, true,
                appLabel(c) + " " + versionName,
                t(c, "Toque para concluir a atualização.", "Tap to finish the update.", "Toca para terminar la actualización."),
                PendingIntent.getActivity(c, 2, confirm, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
    }

    static void onInstallFailed(Context c, String message) {
        main.post(() -> showError(c, message == null || message.isEmpty() ? "?" : message));
    }

    // ------------------------------------------------------------------ textos

    /** pt / en / es pelo idioma do aparelho. */
    static String t(Context c, String pt, String en, String es) {
        String lang = Locale.getDefault().getLanguage();
        if (lang.equals("pt")) return pt;
        if (lang.equals("es")) return es;
        return en;
    }

    static String fmtSize(long n) {
        if (n >= 1024L * 1024 * 1024) return String.format(Locale.ROOT, "%.1f GB", n / 1073741824.0);
        if (n >= 1024L * 1024) return String.format(Locale.ROOT, "%.1f MB", n / 1048576.0);
        return Math.max(1, n / 1024) + " KB";
    }

    static int dialogTheme(Activity a) {
        return android.R.style.Theme_DeviceDefault_Dialog_Alert;
    }

    // ------------------------------------------------------------------ feed (push por polling)

    static void checkFeed(Context c) throws Exception {
        String url = feedUrl(c);
        if (url == null) return;
        JSONObject j = getJson(url);
        if (j == null) return;
        JSONArray items = j.optJSONArray("items");
        if (items == null) return;
        String plat = platform(c);
        SharedPreferences p = prefs(c);
        String key = "feed_last_" + Integer.toHexString(url.hashCode());
        long last = p.getLong(key, -1);
        long max = Math.max(j.optLong("latestId", 0), last);
        List<JSONObject> fresh = new ArrayList<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it == null) continue;
            long id = it.optLong("id", 0);
            max = Math.max(max, id);
            if (last < 0 || id <= last) continue;
            if (!forPlatform(it, plat)) continue;
            fresh.add(it);
        }
        p.edit().putLong(key, max).apply();
        if (last < 0 || fresh.isEmpty()) return; // primeira execução começa "em dia"

        String label = appLabel(c);
        String title;
        String body;
        String link = null;
        if (fresh.size() == 1) {
            JSONObject it = fresh.get(0);
            title = itemTitle(it, label);
            body = itemBody(it);
            link = it.optString("url", null);
        } else {
            title = fresh.size() + " novidades no " + label;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < fresh.size() && i < 4; i++) {
                if (i > 0) sb.append(", ");
                JSONObject it = fresh.get(i);
                sb.append(firstNonEmpty(it, "game", "name", "title"));
            }
            if (fresh.size() > 4) sb.append(" e mais ").append(fresh.size() - 4);
            body = sb.toString();
        }
        Intent open;
        if (link != null && !link.isEmpty() && !link.equals("null")) {
            open = new Intent(Intent.ACTION_VIEW, Uri.parse(resolve(baseUrl(c), link)));
        } else {
            open = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
            if (open == null) open = new Intent();
        }
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        notify(c, NOTIF_NEWS + (int) (max % 1000), CH_NEWS, false, title, body,
                PendingIntent.getActivity(c, 3, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
    }

    static boolean forPlatform(JSONObject it, String plat) {
        JSONArray ps = it.optJSONArray("platforms");
        if (ps == null || ps.length() == 0) return true;
        for (int i = 0; i < ps.length(); i++) {
            String x = ps.optString(i);
            if (x.equals(plat) || x.equals("all")) return true;
            if (x.equals("android") && !plat.equals("wearos")) return true; // TV usa os builds Android
        }
        return false;
    }

    static String firstNonEmpty(JSONObject o, String... keys) {
        for (String k : keys) {
            String v = o.optString(k, "");
            if (!v.isEmpty() && !v.equals("null")) return v;
        }
        return "";
    }

    static String itemTitle(JSONObject it, String label) {
        String t = firstNonEmpty(it, "title");
        if (!t.isEmpty()) return t;
        String game = firstNonEmpty(it, "game", "name");
        return game.isEmpty() ? "Novidade no " + label : "Jogo novo: " + game;
    }

    static String itemBody(JSONObject it) {
        String b = firstNonEmpty(it, "body", "description", "summary");
        if (!b.isEmpty()) return b;
        String console = firstNonEmpty(it, "console");
        return console.isEmpty() || console.equals("Outros") ? "Toque para ver." : "Port de " + console + ". Toque para ver.";
    }

    // ------------------------------------------------------------------ notificações

    static void createChannels(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        nm.createNotificationChannel(new NotificationChannel(CH_UPDATES, "Atualizações do app", NotificationManager.IMPORTANCE_LOW));
        nm.createNotificationChannel(new NotificationChannel(CH_NEWS, "Novidades", NotificationManager.IMPORTANCE_DEFAULT));
    }

    static void cancelNotification(Context c, int id) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(id);
        } catch (Exception ignored) {
            // nada a cancelar
        }
    }

    @SuppressWarnings("deprecation")
    static void notify(Context c, int id, String channel, boolean update, String title, String text, PendingIntent tap) {
        try {
            if (Build.VERSION.SDK_INT >= 33 && c.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) return;
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            createChannels(c);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, channel) : new Notification.Builder(c);
            b.setSmallIcon(smallIcon(c, update))
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setAutoCancel(true)
                    .setContentIntent(tap);
            nm.notify(id, b.build());
        } catch (Exception e) {
            Log.w(TAG, "notify", e);
        }
    }

    // ------------------------------------------------------------------ rede

    static JSONObject getJson(String url) throws IOException {
        HttpURLConnection h = open(url);
        try {
            int code = h.getResponseCode();
            if (code == 404 || code == 204) return null;
            if (code != 200) throw new IOException("HTTP " + code + " em " + url);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (InputStream in = h.getInputStream()) {
                copy(in, bo);
            }
            return new JSONObject(bo.toString("UTF-8"));
        } catch (org.json.JSONException e) {
            throw new IOException("JSON inválido em " + url);
        } finally {
            h.disconnect();
        }
    }

    /** Baixa retomando um .part anterior; informa o progresso (bytes já baixados / total). */
    static void download(String url, File part, long expected, Progress progress) throws IOException {
        long have = part.isFile() ? part.length() : 0;
        HttpURLConnection h = open(url);
        if (have > 0) h.setRequestProperty("Range", "bytes=" + have + "-");
        h.setReadTimeout(60_000);
        try {
            int code = h.getResponseCode();
            boolean append = code == 206 && have > 0;
            if (code == 401 || code == 403) throw new IOException("HTTP " + code + ": download protegido, sem autorização");
            if (code != 200 && code != 206) throw new IOException("HTTP " + code);
            long got = append ? have : 0;
            long len = h.getContentLength();
            long total = expected > 0 ? expected : (len > 0 ? got + len : 0);
            byte[] buf = new byte[64 * 1024];
            long last = 0;
            try (InputStream in = h.getInputStream(); OutputStream out = new FileOutputStream(part, append)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    got += n;
                    long now = System.currentTimeMillis();
                    if (progress != null && now - last > 200) {
                        last = now;
                        progress.on(got, total);
                    }
                }
            }
            if (progress != null) progress.on(got, total);
        } finally {
            h.disconnect();
        }
    }

    static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(15_000);
        h.setReadTimeout(20_000);
        h.setInstanceFollowRedirects(true);
        h.setUseCaches(false);
        h.setRequestProperty("Cache-Control", "no-cache");
        h.setRequestProperty("User-Agent", "gl-updater/1 (Android " + Build.VERSION.RELEASE + ")");
        Context c = appContext;
        if (c != null) {
            for (Map.Entry<String, String> e : extraHeaders(headersProvider(c), c, baseUrl(c), url).entrySet()) {
                if (e.getKey() != null && e.getValue() != null) h.setRequestProperty(e.getKey(), e.getValue());
            }
        }
        return h;
    }

    static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    static String sha256(File f) {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            return hex(md.digest());
        } catch (Exception e) {
            return "";
        }
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x));
        return sb.toString();
    }

    // ------------------------------------------------------------------ ciclo de vida

    /** Checa ao abrir o app (primeira Activity visível), no máximo a cada 10 min. */
    static final class Lifecycle implements Application.ActivityLifecycleCallbacks {
        private long lastOpenCheck;

        @Override public void onActivityStarted(Activity a) {
            foreground = new WeakReference<>(a);
            Intent in = a.getIntent();
            if (in != null && in.getBooleanExtra(EXTRA_ASK, false)) {
                in.removeExtra(EXTRA_ASK); // veio da notificação: pergunta já
                lastOpenCheck = System.currentTimeMillis();
                started++;
                check(a, MODE_MANUAL);
                return;
            }
            if (started++ == 0) {
                long now = System.currentTimeMillis();
                if (now - lastOpenCheck > OPEN_THROTTLE_MS) {
                    lastOpenCheck = now;
                    askNotificationPermission(a);
                    check(a, MODE_OPEN);
                }
            }
        }

        @Override public void onActivityResumed(Activity a) {
            foreground = new WeakReference<>(a);
            resumed = new WeakReference<>(a);
            Update ask = pendingAsk;
            if (ask != null) {
                pendingAsk = null;
                main.postDelayed(() -> {
                    if (resumed.get() == a && !a.isFinishing()) ask(a, ask);
                    else pendingAsk = ask;
                }, 400);
            }
            // Voltou dos ajustes depois de aceitar a atualização: segue com o download.
            Update u = accepted;
            if (u != null && (Build.VERSION.SDK_INT < 26 || a.getPackageManager().canRequestPackageInstalls())) {
                accepted = null;
                download(a, u);
            }
        }

        @Override public void onActivityStopped(Activity a) {
            if (started > 0) started--;
            if (foreground.get() == a && started == 0) foreground = new WeakReference<>(null);
        }

        @Override public void onActivityDestroyed(Activity a) {
            if (foreground.get() == a) foreground = new WeakReference<>(null);
            // Janela da pergunta morreu junto: libera para perguntar de novo na próxima Activity.
            if (promptOwner.get() == a) prompting.set(false);
        }

        @Override public void onActivityCreated(Activity a, Bundle b) {}
        @Override public void onActivityPaused(Activity a) {
            if (resumed.get() == a) resumed = new WeakReference<>(null);
        }
        @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
    }

    /** Android 13+: pede POST_NOTIFICATIONS uma vez, se o app ainda não pediu. */
    static void askNotificationPermission(Activity a) {
        if (Build.VERSION.SDK_INT < 33) return;
        if (a.checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED) return;
        SharedPreferences p = prefs(a);
        if (p.getBoolean("notif_asked", false)) return;
        p.edit().putBoolean("notif_asked", true).apply();
        try {
            a.requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 0x6170);
        } catch (Exception ignored) {
            // Activity sem suporte: o app pede por conta própria
        }
    }
}
