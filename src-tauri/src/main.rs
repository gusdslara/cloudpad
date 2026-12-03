// Prevents additional console window on Windows in release, DO NOT REMOVE!!
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

// Chromium starts this same binary again for its renderer / GPU processes: the macro routes those
#[tauri_runtime_cef::cef_entry_point]
fn main() {
    cloudpad_lib::run()
}
