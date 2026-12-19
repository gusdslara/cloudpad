fn main() {
    // Commands the xbox.com pages may call must be listed here and allowed in capabilities/default.json
    tauri_build::try_build(
        tauri_build::Attributes::new().app_manifest(tauri_build::AppManifest::new().commands(&["probe", "hid_list", "hid_open", "hid_close", "hid_send_report", "hid_feature_report", "motion_list", "motion_start", "motion_stop", "device_call", "device_pointer_capture"])),
    )
    .expect("failed to run tauri-build");
}
