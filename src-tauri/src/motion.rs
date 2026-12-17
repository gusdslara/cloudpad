//! Motion sensors of any controller the Linux kernel has a driver for (PlayStation, Switch, Steam...), USB or
//! Bluetooth: the driver exposes them as a separate evdev device. Needs read access to /dev/input (the udev
//! rule in `linux/70-cloudpad.rules`). Other systems have no equivalent: the HID bridge covers them.

use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc, Mutex,
};

use serde::Serialize;
use tauri::{ipc::Channel, State};

#[derive(Serialize, Clone)]
#[serde(rename_all = "camelCase")]
pub struct Controller {
    name: String,
    vendor_id: u16,
    product_id: u16,
    gyro: bool,
}

#[derive(Serialize, Clone)]
#[serde(rename_all = "camelCase")]
pub struct Sample {
    name: String,
    vendor_id: u16,
    product_id: u16,
    /// Angular velocity, deg/s
    w: [f32; 3],
    /// Acceleration, g
    a: [f32; 3],
}

#[derive(Default)]
pub struct MotionState {
    /// Set to false to end the reader threads of the previous `motion_start`
    running: Mutex<Option<Arc<AtomicBool>>>,
}

fn stop(state: &MotionState) {
    if let Some(running) = state.running.lock().unwrap().take() {
        running.store(false, Ordering::Relaxed);
    }
}

#[tauri::command(async)]
pub fn motion_list() -> Vec<Controller> {
    #[cfg(target_os = "linux")]
    return linux::sensors()
        .iter()
        .map(|(_, d)| Controller {
            name: linux::name(d),
            vendor_id: d.input_id().vendor(),
            product_id: d.input_id().product(),
            gyro: true,
        })
        .collect();
    #[cfg(not(target_os = "linux"))]
    Vec::new()
}

#[tauri::command(async)]
pub fn motion_start(phone: bool, on_sample: Channel<Sample>, state: State<'_, MotionState>) {
    // A PC has no sensor of its own to aim with
    let _ = phone;
    stop(&state);
    let running = Arc::new(AtomicBool::new(true));
    *state.running.lock().unwrap() = Some(running.clone());

    #[cfg(target_os = "linux")]
    std::thread::spawn(move || linux::watch(running, on_sample));
    #[cfg(not(target_os = "linux"))]
    drop((running, on_sample));
}

#[tauri::command(async)]
pub fn motion_stop(state: State<'_, MotionState>) {
    stop(&state);
}

#[cfg(target_os = "linux")]
mod linux {
    use std::{
        collections::HashSet,
        path::PathBuf,
        sync::{
            atomic::{AtomicBool, Ordering},
            Arc, Mutex,
        },
        thread,
        time::Duration,
    };

    use evdev::{AbsoluteAxisCode, Device, EventSummary, PropType, SynchronizationCode};
    use tauri::ipc::Channel;

    use super::Sample;

    const ACCEL: [AbsoluteAxisCode; 3] = [AbsoluteAxisCode::ABS_X, AbsoluteAxisCode::ABS_Y, AbsoluteAxisCode::ABS_Z];
    const GYRO: [AbsoluteAxisCode; 3] = [AbsoluteAxisCode::ABS_RX, AbsoluteAxisCode::ABS_RY, AbsoluteAxisCode::ABS_RZ];

    /// Motion sensor devices with a gyroscope that we can read
    pub fn sensors() -> Vec<(PathBuf, Device)> {
        evdev::enumerate()
            .filter(|(_, d)| {
                d.properties().contains(PropType::ACCELEROMETER)
                    && d.supported_absolute_axes().is_some_and(|axes| GYRO.iter().all(|a| axes.contains(*a)))
            })
            .collect()
    }

    pub fn name(d: &Device) -> String {
        let name = d.name().unwrap_or("Controller");
        name.trim_end_matches(" Motion Sensors").trim_end_matches(" IMU").to_string()
    }

    /// Reads every sensor device, including the ones connected later
    pub fn watch(running: Arc<AtomicBool>, channel: Channel<Sample>) {
        let open = Arc::new(Mutex::new(HashSet::new()));
        while running.load(Ordering::Relaxed) {
            for (path, device) in sensors() {
                if !open.lock().unwrap().insert(path.clone()) {
                    continue;
                }
                let (running, channel, open) = (running.clone(), channel.clone(), open.clone());
                thread::spawn(move || {
                    read(device, &running, &channel);
                    open.lock().unwrap().remove(&path);
                });
            }
            thread::sleep(Duration::from_secs(2));
        }
    }

    fn read(mut device: Device, running: &AtomicBool, channel: &Channel<Sample>) {
        // Units per deg/s and per g, as the driver declares them
        let mut resolution = [1f32; 6];
        if let Ok(axes) = device.get_absinfo() {
            for (axis, info) in axes {
                if let Some(i) = ACCEL.iter().chain(&GYRO).position(|a| *a == axis) {
                    resolution[i] = info.resolution().max(1) as f32;
                }
            }
        }
        let mut sample = Sample {
            name: name(&device),
            vendor_id: device.input_id().vendor(),
            product_id: device.input_id().product(),
            w: [0.0; 3],
            a: [0.0; 3],
        };
        if device.set_nonblocking(true).is_err() {
            return;
        }
        while running.load(Ordering::Relaxed) {
            let events = match device.fetch_events() {
                Ok(events) => events,
                Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                    thread::sleep(Duration::from_millis(4));
                    continue;
                }
                // Disconnected
                Err(_) => return,
            };
            // Only the newest state matters: one message per batch
            let mut complete = false;
            for event in events {
                match event.destructure() {
                    EventSummary::AbsoluteAxis(_, axis, value) => {
                        if let Some(i) = ACCEL.iter().position(|a| *a == axis) {
                            sample.a[i] = value as f32 / resolution[i];
                        } else if let Some(i) = GYRO.iter().position(|a| *a == axis) {
                            sample.w[i] = value as f32 / resolution[i + 3];
                        }
                    }
                    EventSummary::Synchronization(_, SynchronizationCode::SYN_REPORT, _) => complete = true,
                    _ => {}
                }
            }
            if complete && channel.send(sample.clone()).is_err() {
                return;
            }
        }
    }
}
