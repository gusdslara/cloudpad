//! Android side of the HID bridge: the same commands as `hid.rs`, forwarded to the Kotlin plugin
//! (`gen/android/app/src/main/java/dev/gusdslara/cloudpad/HidPlugin.kt`), which talks to the controller
//! over the USB Host API. The page sees the same `navigator.hid` look-alike as on desktop.

use serde::de::DeserializeOwned;
use serde_json::{json, Value};
use tauri::{
    ipc::Channel,
    plugin::{Builder, PluginHandle, TauriPlugin},
    Manager, State,
};

type Runtime = tauri::DynRuntime;

/// Kept so `lib.rs` can manage the same state type on every platform
#[derive(Default)]
pub struct HidState;

pub struct Hid(PluginHandle<Runtime>);

pub fn init() -> TauriPlugin<Runtime> {
    Builder::new("cloudpad-hid")
        .setup(|app, api| {
            let handle = api.register_android_plugin("dev.gusdslara.cloudpad", "HidPlugin")?;
            app.manage(Hid(handle));
            Ok(())
        })
        .build()
}

pub async fn run<T: DeserializeOwned>(hid: &Hid, command: &str, payload: Value) -> Result<T, String> {
    hid.0.run_mobile_plugin_async(command, payload).await.map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn hid_list(hid: State<'_, Hid>) -> Result<Value, String> {
    let list: Value = run(&hid, "list", json!({})).await?;
    // The plugin answers { devices: [...] }: commands must resolve with an object
    Ok(list.get("devices").cloned().unwrap_or_else(|| json!([])))
}

#[tauri::command]
pub async fn hid_open(id: String, on_report: Channel<Value>, hid: State<'_, Hid>) -> Result<(), String> {
    // The channel serializes as "__CHANNEL__:<id>" and the Kotlin side sends reports straight into it
    run::<Value>(&hid, "open", json!({ "id": id, "onReport": on_report })).await.map(|_| ())
}

#[tauri::command]
pub async fn hid_close(id: String, hid: State<'_, Hid>) -> Result<(), String> {
    run::<Value>(&hid, "close", json!({ "id": id })).await.map(|_| ())
}

#[tauri::command]
pub async fn hid_send_report(id: String, report_id: u8, data: Vec<u8>, hid: State<'_, Hid>) -> Result<(), String> {
    run::<Value>(&hid, "sendReport", json!({ "id": id, "reportId": report_id, "data": data })).await.map(|_| ())
}

#[tauri::command]
pub async fn hid_feature_report(id: String, report_id: u8, hid: State<'_, Hid>) -> Result<Vec<u8>, String> {
    let reply: Value = run(&hid, "featureReport", json!({ "id": id, "reportId": report_id })).await?;
    serde_json::from_value(reply.get("data").cloned().unwrap_or_else(|| json!([]))).map_err(|e| e.to_string())
}
