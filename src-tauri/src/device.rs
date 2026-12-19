//! Desktop: Better xCloud's `AppInterface` is an Android app thing (pointer lock and the rest work natively
//! in Chromium), so the page never calls these. Same commands as `device_android.rs`.

use serde_json::{json, Value};
use tauri::ipc::Channel;

#[tauri::command]
pub async fn device_call(method: String, _args: Option<Value>) -> Result<Value, String> {
    Err(format!("{method}: Android only"))
}

#[tauri::command]
pub async fn device_pointer_capture(_on_event: Channel<Value>) -> Result<Value, String> {
    Err("Android only".into())
}

pub fn device_info() -> Value {
    json!({ "deviceType": "unknown" })
}
