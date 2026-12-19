//! Android side of Better xCloud's `AppInterface` (see `inject/prelude.js`): forwarded to `DevicePlugin.kt`.

use serde_json::{json, Value};
use tauri::{
    ipc::Channel,
    plugin::{Builder, PluginHandle, TauriPlugin},
    Manager, State,
};

type Runtime = tauri::DynRuntime;

pub struct Device(PluginHandle<Runtime>);

pub fn init() -> TauriPlugin<Runtime> {
    Builder::new("cloudpad-device")
        .setup(|app, api| {
            let handle = api.register_android_plugin("dev.gusdslara.cloudpad", "DevicePlugin")?;
            // Test builds (--features inspect): chrome://inspect can attach to the WebView
            if cfg!(feature = "inspect") {
                let _ = handle.run_mobile_plugin::<Value>("enableInspect", json!({}));
            }
            app.manage(Device(handle));
            Ok(())
        })
        .build()
}

/// What the page may ask the device for
const METHODS: &[&str] = &[
    "vibrate", "rumble", "rumbleInfo", "runShortcut", "saveImage", "toast", "closeApp", "openAppSettings", "openUrl",
    "createShortcut", "takeDeepLink", "setPlaying", "stopPointerCapture",
];

#[tauri::command]
pub async fn device_call(method: String, args: Option<Value>, device: State<'_, Device>) -> Result<Value, String> {
    if !METHODS.contains(&method.as_str()) {
        return Err(format!("unknown device method: {method}"));
    }
    device.0.run_mobile_plugin_async(&method, args.unwrap_or_else(|| json!({}))).await.map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn device_pointer_capture(on_event: Channel<Value>, device: State<'_, Device>) -> Result<Value, String> {
    device.0.run_mobile_plugin_async("startPointerCapture", json!({ "onEvent": on_event })).await.map_err(|e| e.to_string())
}

/// Better xCloud's BX_FLAGS.DeviceInfo, as its Android app fills it: picks the recommended settings for this model
pub fn device_info() -> Value {
    fn prop(name: &str) -> String {
        let key = std::ffi::CString::new(name).unwrap();
        let mut buf = [0u8; 92]; // PROP_VALUE_MAX
        let len = unsafe { __system_property_get(key.as_ptr(), buf.as_mut_ptr() as *mut std::ffi::c_char) };
        String::from_utf8_lossy(&buf[..len.max(0) as usize]).into_owned()
    }
    unsafe extern "C" {
        fn __system_property_get(name: *const std::ffi::c_char, value: *mut std::ffi::c_char) -> std::ffi::c_int;
    }
    let tv = prop("ro.build.characteristics").contains("tv");
    json!({
        "deviceType": if tv { "android-tv" } else { "android" },
        "androidInfo": {
            "brand": prop("ro.product.brand"),
            "board": prop("ro.product.board"),
            "model": prop("ro.product.model"),
            "sdk": prop("ro.build.version.sdk").parse::<u32>().unwrap_or(0),
        },
    })
}
