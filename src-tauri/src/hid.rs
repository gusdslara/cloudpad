//! Raw HID access to motion-capable controllers, exposed to the page as a WebHID look-alike
//! (see `inject/prelude.js`). Unlike WebHID there is no device chooser: supported controllers
//! are opened as soon as the page asks for them.

use std::{
    collections::HashMap,
    ffi::CString,
    sync::{mpsc, Mutex},
    thread,
};

use hidapi::{HidApi, HidDevice};
use serde::Serialize;
use tauri::{ipc::Channel, State};

/// (vendor, product) of the controllers whose motion reports the userscript can parse
const SUPPORTED: &[(u16, u16)] = &[
    // Sony DualSense / DualSense Edge / DualShock 4
    (0x054c, 0x0ce6),
    (0x054c, 0x0df2),
    (0x054c, 0x05c4),
    (0x054c, 0x09cc),
    (0x054c, 0x0ba0),
    // Nintendo Switch Pro Controller / Joy-Con
    (0x057e, 0x2009),
    (0x057e, 0x2006),
    (0x057e, 0x2007),
    (0x057e, 0x200e),
];

const READ_TIMEOUT_MS: i32 = 16;

#[derive(Serialize, Clone)]
#[serde(rename_all = "camelCase")]
pub struct HidInfo {
    id: String,
    vendor_id: u16,
    product_id: u16,
    product_name: String,
}

#[derive(Serialize, Clone)]
#[serde(rename_all = "camelCase")]
pub struct HidReport {
    report_id: u8,
    data: Vec<u8>,
}

enum Cmd {
    Write(Vec<u8>),
    Feature(u8, mpsc::Sender<Result<Vec<u8>, String>>),
}

#[derive(Default)]
pub struct HidState {
    /// Device path -> command queue of its reader thread. Dropping the sender stops the thread.
    open: Mutex<HashMap<String, mpsc::Sender<Cmd>>>,
}

fn api() -> Result<HidApi, String> {
    HidApi::new().map_err(|e| e.to_string())
}

#[tauri::command(async)]
pub fn hid_list() -> Result<Vec<HidInfo>, String> {
    let api = api()?;
    let mut devices: Vec<HidInfo> = Vec::new();
    for info in api.device_list() {
        if !SUPPORTED.contains(&(info.vendor_id(), info.product_id())) {
            continue;
        }
        let id = info.path().to_string_lossy().into_owned();
        if devices.iter().any(|d| d.id == id) {
            continue;
        }
        devices.push(HidInfo {
            id,
            vendor_id: info.vendor_id(),
            product_id: info.product_id(),
            product_name: info.product_string().unwrap_or("Controller").to_string(),
        });
    }
    Ok(devices)
}

fn reader(device: HidDevice, commands: mpsc::Receiver<Cmd>, on_report: Channel<HidReport>) {
    let mut buf = [0u8; 256];
    loop {
        loop {
            match commands.try_recv() {
                Ok(Cmd::Write(bytes)) => {
                    let _ = device.write(&bytes);
                }
                Ok(Cmd::Feature(report_id, reply)) => {
                    let mut feature = [0u8; 256];
                    feature[0] = report_id;
                    let result = device
                        .get_feature_report(&mut feature)
                        .map(|n| feature[1..n.max(1)].to_vec())
                        .map_err(|e| e.to_string());
                    let _ = reply.send(result);
                }
                Err(mpsc::TryRecvError::Empty) => break,
                // Closed, or reopened by a new page
                Err(mpsc::TryRecvError::Disconnected) => return,
            }
        }

        match device.read_timeout(&mut buf, READ_TIMEOUT_MS) {
            Ok(0) => {}
            // All supported controllers use numbered reports: the first byte is the report id
            Ok(n) => {
                let report = HidReport { report_id: buf[0], data: buf[1..n].to_vec() };
                if on_report.send(report).is_err() {
                    return;
                }
            }
            // Unplugged / powered off
            Err(_) => return,
        }
    }
}

#[tauri::command(async)]
pub fn hid_open(id: String, on_report: Channel<HidReport>, state: State<'_, HidState>) -> Result<(), String> {
    let path = CString::new(id.clone()).map_err(|e| e.to_string())?;
    let device = api()?.open_path(&path).map_err(|e| e.to_string())?;

    let (tx, rx) = mpsc::channel();
    // Replacing the previous sender stops the reader of an earlier page
    state.open.lock().unwrap().insert(id, tx);
    thread::Builder::new()
        .name("hid-reader".into())
        .spawn(move || reader(device, rx, on_report))
        .map_err(|e| e.to_string())?;
    Ok(())
}

#[tauri::command(async)]
pub fn hid_close(id: String, state: State<'_, HidState>) {
    state.open.lock().unwrap().remove(&id);
}

fn send(state: &HidState, id: &str, cmd: Cmd) -> Result<(), String> {
    let open = state.open.lock().unwrap();
    let tx = open.get(id).ok_or("device is not open")?;
    tx.send(cmd).map_err(|_| "device is gone".to_string())
}

#[tauri::command(async)]
pub fn hid_send_report(id: String, report_id: u8, data: Vec<u8>, state: State<'_, HidState>) -> Result<(), String> {
    let mut bytes = Vec::with_capacity(data.len() + 1);
    bytes.push(report_id);
    bytes.extend(data);
    send(&state, &id, Cmd::Write(bytes))
}

#[tauri::command(async)]
pub fn hid_feature_report(id: String, report_id: u8, state: State<'_, HidState>) -> Result<Vec<u8>, String> {
    let (tx, rx) = mpsc::channel();
    send(&state, &id, Cmd::Feature(report_id, tx))?;
    rx.recv_timeout(std::time::Duration::from_secs(2)).map_err(|e| e.to_string())?
}
