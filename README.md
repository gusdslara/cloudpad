# CloudPad (working name)

xCloud client built with Tauri 3 (alpha) on Chromium (CEF) and, on Android, the system WebView. Ships the
**official, unmodified** [Better xCloud](https://github.com/redphx/better-xcloud) (MIT, by redphx) plus the
[BX Gyro add-on](https://github.com/gusdslara/better-xcloud/tree/main/addon) built in, so there is no Tampermonkey,
no custom-script field and no manual opt-out of `play.xbox.com`. On Android it also provides what Better xCloud's own
Android app provides (`AppInterface`), so the app-only features of the script work here too.

## Run (desktop)

```bash
bun install
bun run app
```

`bun run app` downloads the pinned official Better xCloud release (checked against its SHA-256), builds the add-on
from `../better-xcloud/addon` (`BX_GYRO_DIR` or `BX_GYRO_USERSCRIPT` override it), builds and opens the window. The first build downloads CEF (about 1.4 GB on disk).

## Run (Android)

```bash
bun run android            # or: bun run android <adb-serial>
```

Builds the debug APK for arm64 (`tauri android build --debug --apk --target aarch64`), installs it on the phone
reached by adb, opens it and follows its log (page console, HID bridge, Rust output). It replaces `tauri android dev`,
which would also start the local Vite server this app does not use (it opens xbox.com directly).
Needs the Android SDK in `~/Android/Sdk`, NDK 28.2 and JDK 17 (paths can be overridden with `ANDROID_HOME`,
`NDK_HOME`, `JAVA_HOME`). The Android project lives in `src-tauri/gen/android`.

On Android the app runs on the system WebView (wry runtime) with a Chrome-for-Android user agent, landscape,
full screen, screen kept on. Sign-in is kept by the WebView's own cookie store.

## Gyro

Turn it on with the gyroscope button of the stream menu (long-press it to change the sensor), or in the settings under
Controller > Gyroscope, which also show the sensors in use.

**Sensor source**

- **Auto** (default): whichever is being moved, the controller or the phone. A controller clamped to the phone moves
  together with it, and the phone's sensor is used then.
- **Device:** the phone's own sensors (`devicemotion`; if the WebView stays silent, read natively).
- **Controller:** only the controller.

**How a controller's gyro is reached**

| System | Path | Controllers |
| --- | --- | --- |
| Android 12+ | `InputDevice` sensors (`HidPlugin.kt`, `motion*`), USB or Bluetooth | Any whose gyro Android exposes |
| Android, fallback | Raw USB reports, only with the source set to Controller | DualShock 4, DualSense, Switch Pro, Joy-Con |
| Linux | evdev sensors (`motion.rs`), USB or Bluetooth | Any whose gyro the kernel exposes |
| Linux | Raw HID reports (`hid.rs`), USB or Bluetooth | DualShock 4, DualSense, Switch Pro, Joy-Con |
| Browser (userscript alone) | WebHID in desktop Chromium, else `devicemotion` | Same list as raw HID |

Controllers without a gyro (Xbox ones) and controllers whose gyro the system does not expose use the phone's. Many
third-party controllers only send it in Switch or PlayStation mode. An Android app cannot read raw Bluetooth reports, so
on Android 11 and older a Bluetooth controller's gyro is out of reach.

On Linux the .deb and .rpm install `linux/70-cloudpad.rules`, which gives access to the sensors. With the AppImage copy
it to `/etc/udev/rules.d/` and reconnect the controller.

**Output**

- **Stick:** moves the right (aim) or left (steering) stick.
- **Touch:** drags on the screen, for games with their own touch UI (Fortnite), or rides on the finger that is aiming.
- **Auto** (default): Touch in those games while they are played by touch, Stick otherwise.

## Better xCloud integration

Better xCloud changes its behavior when its Android app's `window.AppInterface` is present. CloudPad defines it on
Android (`inject/prelude.js` → `device_call` → `DevicePlugin.kt`), with the same methods, so these work as in that app:

| Better xCloud feature | Without the app (browser) | CloudPad Android |
| --- | --- | --- |
| Device vibration (game rumble on the phone) | Not available | Phone vibrator, amplitude from the motors |
| Controller rumble | Gamepad API | Gamepad API, or Android's controller vibrators (12+) when the WebView has none |
| Mouse & keyboard | Pointer lock | Captured mouse (`requestPointerCapture`) over Better xCloud's pointer protocol v2 |
| Shortcuts: volume, mute, brightness | Not available | System volume, window brightness |
| Screenshot | Download | Saved to Pictures/CloudPad |
| Game page: Shortcut / Wallpaper buttons | Hidden | Home screen shortcut (deep link `cloudpad://PLAY/...`), store art to Pictures/CloudPad/<game> |
| Remote Play console shortcut | Hidden | Home screen shortcut (`cloudpad://REMOTE_PLAY/...`) |
| App settings button, Close app (guide menu) | Hidden | Android app settings, closes the app |
| Suggested settings for this device | Generic | By brand/board/model (`BX_FLAGS.DeviceInfo`) |
| Links that leave xCloud (TrueAchievements, help) | New tab | System browser |
| Stream start/end | | 60 Hz display mode while playing |

On desktop `AppInterface` is left undefined: Chromium does pointer lock, downloads and rumble itself, and Better
xCloud's Android path would replace pointer lock.

The add-on (gyro, touch output, toggle button) adds a section to Better xCloud's Controller tab and only uses
`BX_EXPOSED` and `BxEventBus`; it works the same in a browser, in Better xCloud's Android app (Custom script field)
and here, where the native sensors feed it through `window.BX_GYRO`.

## Stream quality

Settings > Server/Stream: target resolution (720p, 1080p, 1080p HQ), visual quality (H.264 profile) and maximum bitrate.
The app starts at 1080p HQ and High; changes apply to the next stream. The server has the last word.

## Tests

`bun run test` runs the real prelude and userscript in Chromium with fake sensors and a fake stream
(`CHROME_PATH` picks the browser).

## How it works

- `src-tauri/inject/prelude.js` runs at document-start on every xbox.com page, then the official Better xCloud script,
  then the add-on, each isolated so one failing cannot stop the other.
- `src-tauri/src/hid.rs` reads controller motion sensors natively and the prelude exposes them as
  `navigator.hid`, so the userscript's gyro code works without the WebHID chooser.
- Commands callable from xbox.com pages are listed in `src-tauri/build.rs` and `src-tauri/capabilities/default.json`.

## Why CEF

On Linux the default Tauri webview (WebKitGTK) is built without WebRTC, so xCloud cannot stream there.

## Status

Working: window, official Better xCloud + add-on, WebRTC/H264, gyro by touch and stick, stream quality settings,
Better xCloud's Android app features (`AppInterface`).
Not verified on hardware yet: controllers' own gyro (Android sensors, evdev, raw USB on Android), mouse capture.
Not started: the app's own UI.

## Download

Android (arm64, 7.0+): [apps.gustavolara.pro](https://apps.gustavolara.pro) and Releases; updates itself (gl-updater).
`bunx tauri android build --apk --target aarch64` builds the release APK, signed with `~/dev/keystores/cloudpad`.

Linux builds (AppImage, .deb, .rpm) are on [Releases](https://github.com/gusdslara/cloudpad/releases) and on
[apps.gustavolara.pro](https://apps.gustavolara.pro). The auto-updater installs AppImage updates. There is no Windows
build yet. Building the AppImage needs `patchelf` on the build machine.

Note: `tauri-plugin-dialog` must stay without its default `gtk3` feature (it uses `xdg-portal`): the Tauri 3 runtime
is GTK4, and linking GTK3 as well crashes the app on start.

Note: tauri-cli 3.0.0-alpha.6 still expects `libEGL.so`/`libGLESv2.so` in the CEF distribution, but CEF 154 links
ANGLE statically and no longer ships them. The build machine places empty stub libraries with those names in
`~/.cache/tauri-cef/<version>/cef_linux_x86_64/` so bundling succeeds; Chromium never loads them.

## Updates

On start (and every 6 h) the app checks `https://apps.gustavolara.pro/v1/cloudpad/tauri.json`
(`src-tauri/src/auto_update.rs`, official copy in `apps-hub/tauri/auto_update.rs`). When a newer signed build exists it
**asks first** (zenity, else kdialog; with neither it updates and shows progress in the title); "Not now" snoozes that version for 24 h. Accepting downloads it, installs it over the
current one (settings and the signed-in session are kept) and restarts. The updater signing key lives outside the repo.

## License

Better xCloud (the built-in official userscript) is MIT, by [redphx](https://github.com/redphx/better-xcloud); its notice is in
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and ships with every release.
