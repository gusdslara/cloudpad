//! Atualização de apps Tauri (desktop) por apps.gustavolara.pro, feita no lado Rust.
//! Para apps cuja janela mostra uma página que não é do app (servidor embutido, site externo), onde o
//! frontend não pode chamar o updater. Endpoint e pubkey ficam em tauri.conf.json (plugins.updater).
//!
//! Ao abrir e a cada 6 h: havendo versão nova, PERGUNTA num diálogo nativo (tauri-plugin-dialog) se quer
//! atualizar; "Agora não" adia aquela versão por 24 h. Aceitando, baixa (progresso no título da janela),
//! instala por cima (dados do app ficam) e reinicia.
//!
//! Cargo (só desktop): tauri-plugin-updater = "2", tauri-plugin-dialog = "2", sys-locale = "0.3".
//! lib.rs: `.plugin(tauri_plugin_dialog::init())`, `.plugin(tauri_plugin_updater::Builder::new().build())` e,
//! no setup, `auto_update::start(app.handle().clone());`.
//! Cópia oficial: apps-hub/tauri/auto_update.rs.
//!
//! CloudPad (Tauri 3 alpha, runtime CEF com GTK4): o tauri-plugin-dialog vai SEM a feature gtk3 (ligar libgtk-3
//! junto do GTK4 crasha na abertura) e com "xdg-portal", que no Linux mostra a pergunta pelo zenity. Sem zenity,
//! `ask` tenta o kdialog; sem nenhum dos dois, segue atualizando com o progresso no título (igual ao gl-update.sh).

use std::time::{Duration, SystemTime, UNIX_EPOCH};

use tauri::{AppHandle, Manager, Runtime};
use tauri_plugin_dialog::{DialogExt, MessageDialogButtons, MessageDialogKind};
use tauri_plugin_updater::UpdaterExt;

const EVERY: Duration = Duration::from_secs(6 * 60 * 60);
const SNOOZE_SECS: u64 = 24 * 60 * 60;

pub fn start<R: Runtime>(app: AppHandle<R>) {
    std::thread::spawn(move || loop {
        if let Err(e) = tauri::async_runtime::block_on(check(&app)) {
            eprintln!("[update] {e}");
            set_title(&app, app_name(&app));
        }
        std::thread::sleep(EVERY);
    });
}

fn app_name<R: Runtime>(app: &AppHandle<R>) -> String {
    app.config().product_name.clone().unwrap_or_else(|| app.package_info().name.clone())
}

fn set_title<R: Runtime>(app: &AppHandle<R>, title: String) {
    if let Some(window) = app.webview_windows().values().next() {
        let _ = window.set_title(&title);
    }
}

fn now() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0)
}

fn snooze_file<R: Runtime>(app: &AppHandle<R>) -> Option<std::path::PathBuf> {
    app.path().app_cache_dir().ok().map(|d| d.join("gl-updater-snooze"))
}

fn snoozed<R: Runtime>(app: &AppHandle<R>, version: &str) -> bool {
    let Some(f) = snooze_file(app) else { return false };
    let Ok(s) = std::fs::read_to_string(f) else { return false };
    let mut it = s.split_whitespace();
    it.next() == Some(version) && it.next().and_then(|t| t.parse::<u64>().ok()).is_some_and(|until| now() < until)
}

fn snooze<R: Runtime>(app: &AppHandle<R>, version: &str) {
    if let Some(f) = snooze_file(app) {
        if let Some(dir) = f.parent() {
            let _ = std::fs::create_dir_all(dir);
        }
        let _ = std::fs::write(f, format!("{version} {}", now() + SNOOZE_SECS));
    }
}

/// pt / es / en pelo idioma do sistema.
fn texts(name: &str, version: &str) -> (String, String, String, String) {
    let lang = system_lang().to_lowercase();
    if lang.starts_with("pt") {
        ("Atualização disponível".into(), format!("{name} {version} está disponível. Atualizar agora? Seus dados são mantidos e o app reinicia."), "Atualizar".into(), "Agora não".into())
    } else if lang.starts_with("es") {
        ("Actualización disponible".into(), format!("{name} {version} está disponible. ¿Actualizar ahora? Tus datos se mantienen y la app se reinicia."), "Actualizar".into(), "Ahora no".into())
    } else {
        ("Update available".into(), format!("{name} {version} is available. Update now? Your data is kept and the app restarts."), "Update".into(), "Not now".into())
    }
}

fn system_lang() -> String {
    sys_locale::get_locale().unwrap_or_else(|| "en".into())
}

/// Pergunta "Atualizar / Agora não". `false` só quando a pessoa respondeu "Agora não".
fn ask<R: Runtime>(app: &AppHandle<R>, title: String, msg: String, yes: String, no: String) -> bool {
    #[cfg(target_os = "linux")]
    if !in_path("zenity") {
        if in_path("kdialog") {
            return match std::process::Command::new("kdialog")
                .args(["--title", &title, "--yes-label", &yes, "--no-label", &no, "--yesno", &msg])
                .status()
            {
                Ok(status) => status.success(),
                Err(e) => {
                    eprintln!("[update] kdialog: {e}");
                    true
                }
            };
        }
        eprintln!("[update] sem zenity nem kdialog: atualizando sem perguntar");
        return true;
    }
    // blocking_show roda fora da main thread (estamos na thread do updater).
    app.dialog()
        .message(msg)
        .title(title)
        .kind(MessageDialogKind::Info)
        .buttons(MessageDialogButtons::OkCancelCustom(yes, no))
        .blocking_show()
}

#[cfg(target_os = "linux")]
fn in_path(cmd: &str) -> bool {
    std::env::var_os("PATH")
        .is_some_and(|paths| std::env::split_paths(&paths).any(|dir| dir.join(cmd).is_file()))
}

async fn check<R: Runtime>(app: &AppHandle<R>) -> tauri_plugin_updater::Result<()> {
    let Some(update) = app.updater()?.check().await? else {
        return Ok(());
    };
    let version = update.version.clone();
    if snoozed(app, &version) {
        return Ok(());
    }
    let name = app_name(app);
    let (title, mut msg, yes, no) = texts(&name, &version);
    if let Some(body) = update.body.as_ref().filter(|b| !b.trim().is_empty()) {
        msg.push_str("\n\n");
        msg.extend(body.chars().take(400));
    }
    if !ask(app, title, msg, yes, no) {
        snooze(app, &version);
        return Ok(());
    }
    set_title(app, format!("{name} - v{version}..."));
    let (mut got, mut shown) = (0u64, u64::MAX);
    update
        .download_and_install(
            |chunk, total| {
                got += chunk as u64;
                if let Some(total) = total.filter(|t| *t > 0) {
                    let pct = (got * 100 / total).min(100);
                    if pct != shown {
                        shown = pct;
                        set_title(app, format!("{name} - v{version}... {pct}%"));
                    }
                }
            },
            || {},
        )
        .await?;
    app.restart();
}
