#[cfg(desktop)]
mod auto_update;
// Same commands on both: hidapi on desktop, the Kotlin USB plugin on Android
#[cfg_attr(target_os = "android", path = "hid_android.rs")]
mod hid;
// Motion sensors exposed by the system itself: evdev on Linux, InputDevice sensors on Android
#[cfg_attr(target_os = "android", path = "motion_android.rs")]
mod motion;
// Better xCloud's AppInterface (the official Android app's): vibration, shortcuts, screenshots, mouse capture...
#[cfg_attr(target_os = "android", path = "device_android.rs")]
mod device;

use tauri::{WebviewUrl, WebviewWindowBuilder};

const START_URL: &str = "https://www.xbox.com/play";
// xCloud only streams to browsers it knows: present ourselves as Edge
const USER_AGENT: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36 Edg/146.0.0.0";

#[cfg(target_os = "android")]
const ANDROID_USER_AGENT: &str = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Mobile Safari/537.36";

const PRELUDE: &str = include_str!("../inject/prelude.js");
// The official Better xCloud release, unmodified, then the BX Gyro add-on (scripts/sync-userscript.ts)
const USERSCRIPT: &str = include_str!("../inject/better-xcloud.user.js");
const ADDON: &str = include_str!("../inject/bx-gyro.user.js");

fn injected_script() -> String {
    // The runtime may run this before the <html> element exists, and the userscript needs it
    // (a userscript manager's document-start guarantees it). Wait for the element: the observer
    // fires before the page's first script runs.
    // What Better xCloud's Android app sets before the script: no update check (CloudPad pins the version and
    // ships it), and the device, which picks the recommended settings for this model
    let flags = serde_json::json!({ "CheckForUpdate": false, "DeviceInfo": device::device_info() });
    format!(
        r#"if ({prelude}) {{
    const run = function () {{
        window.BX_FLAGS = Object.assign(window.BX_FLAGS || {{}}, {flags});
        // One failing must not stop the other
        try {{
            (function () {{
{userscript}
            }})();
        }} catch (e) {{
            console.error('[cloudpad] better-xcloud', e);
        }}
        try {{
            (function () {{
{addon}
            }})();
        }} catch (e) {{
            console.error('[cloudpad] bx-gyro', e);
        }}
    }};
    if (document.documentElement) {{
        run();
    }} else {{
        new MutationObserver((_, observer) => {{
            if (document.documentElement) {{
                observer.disconnect();
                run();
            }}
        }}).observe(document, {{ childList: true }});
    }}
}}"#,
        prelude = PRELUDE.trim_end(),
        userscript = USERSCRIPT,
        addon = ADDON,
        flags = flags
    )
}

#[tauri::command]
fn probe(report: String) {
    println!("[probe] {report}");
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let builder = tauri::Builder::default();

    #[cfg(desktop)]
    let builder = {
        let cef = tauri_runtime_cef::Cef::default().persist_session_cookies(true);
        builder
            .runtime(cef)
            .plugin(tauri_plugin_dialog::init())
            .plugin(tauri_plugin_updater::Builder::new().build())
    };

    #[cfg(target_os = "android")]
    let builder = builder.runtime(tauri_runtime_wry::Wry::default()).plugin(hid::init()).plugin(device::init());

    builder
        .invoke_handler(tauri::generate_handler![
            probe,
            hid::hid_list,
            hid::hid_open,
            hid::hid_close,
            hid::hid_send_report,
            hid::hid_feature_report,
            motion::motion_list,
            motion::motion_start,
            motion::motion_stop,
            device::device_call,
            device::device_pointer_capture
        ])
        .manage(hid::HidState::default())
        .manage(motion::MotionState::default())
        .setup(|app| {
            let builder = WebviewWindowBuilder::new(app, "main", WebviewUrl::External(START_URL.parse().unwrap()))
                // Test builds (--features inspect): chrome://inspect can attach
                .devtools(cfg!(feature = "inspect"))
                .initialization_script(injected_script())
                // Never log query strings or fragments: sign-in URLs carry the account and one-time codes
                .on_page_load(|_, payload| {
                    let url = payload.url();
                    println!("[page] {:?} {}{}", payload.event(), url.host_str().unwrap_or(""), url.path());
                });

            #[cfg(desktop)]
            let builder = {
                use tauri_runtime_cef::WebviewWindowBuilderCefExt;
                builder.on_console_message(|m| {
                    if cfg!(debug_assertions) {
                        println!("[console] {:?} {}", m.level, m.message.chars().take(400).collect::<String>());
                    }
                })
            };

            #[cfg(desktop)]
            let builder = builder
                .title("CloudPad")
                .inner_size(1280.0, 720.0)
                .user_agent(USER_AGENT);

            // The WebView's own UA carries "; wv", which xCloud treats as an unsupported browser
            #[cfg(target_os = "android")]
            let builder = builder.user_agent(ANDROID_USER_AGENT);

            builder.build()?;

            #[cfg(desktop)]
            auto_update::start(app.handle().clone());

            Ok(())
        })
        .run(tauri::generate_context!())
        .expect("error while running tauri application");
}
