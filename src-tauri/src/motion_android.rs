//! Android side of the motion bridge: the sensors Android exposes for connected controllers (USB or Bluetooth)
//! and the phone's own, read by `HidPlugin.kt`.

use serde_json::{json, Value};
use tauri::{ipc::Channel, State};

use crate::hid::{run, Hid};

/// Kept so `lib.rs` can manage the same state type on every platform
#[derive(Default)]
pub struct MotionState;

#[tauri::command]
pub async fn motion_list(hid: State<'_, Hid>) -> Result<Value, String> {
    let list: Value = run(&hid, "motionList", json!({})).await?;
    Ok(list.get("controllers").cloned().unwrap_or_else(|| json!([])))
}

#[tauri::command]
pub async fn motion_start(phone: bool, on_sample: Channel<Value>, hid: State<'_, Hid>) -> Result<(), String> {
    run::<Value>(&hid, "motionStart", json!({ "phone": phone, "onSample": on_sample })).await.map(|_| ())
}

#[tauri::command]
pub async fn motion_stop(hid: State<'_, Hid>) -> Result<(), String> {
    run::<Value>(&hid, "motionStop", json!({})).await.map(|_| ())
}
