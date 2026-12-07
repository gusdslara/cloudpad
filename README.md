# CloudPad (working name)

xCloud client built with Tauri 3 (alpha) on Chromium (CEF). Ships the
[better-xcloud fork](https://github.com/gusdslara/better-xcloud) userscript (MIT, original by redphx) built in,
so there is no Tampermonkey, no custom-script field and no manual opt-out of `play.xbox.com`.

## Run (desktop)

```bash
bun install
bun run app
```

`bun run app` copies the userscript from `../better-xcloud/dist` (set `BX_USERSCRIPT` to use another file),
builds and opens the window. The first build downloads CEF (about 1.4 GB on disk).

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

### Gyro on Android

- **Default (gyro source Auto or Device):** the controller is left alone, so Android keeps it as a normal gamepad, and
  the gyro comes from the phone's own sensors, added on top of the real right stick. This is the tested setup
  (GameSir X3 Pro clamped to the phone).
- **Gyro source Controller:** the app reads the controller's raw USB reports (`HidPlugin.kt`, USB Host API) and feeds
  them to the same `navigator.hid` look-alike as on desktop. Claiming the USB interface detaches Android's driver, so
  `prelude.js` rebuilds a standard gamepad from the same reports. Android does not give the controller back until it
  is unplugged and plugged in again. Plugging a supported controller offers to open CloudPad; ticking "always"
  keeps the USB permission.
- Switch the source from the stream HUD: long-press the gyroscope button (Auto -> Controller -> Device), or in
  settings under Controller > Gyroscope. The choice is saved.

Not verified on hardware yet: the Controller source with a real Switch Pro / DualSense / DS4 over USB (handshake,
button and stick mapping of the rebuilt gamepad). The GameSir X3 Pro reports as a DualSense (054c:0ce6) with an IMU
whose scale and bias differ from a DualSense, so its Controller source drifts; use the phone gyro with it.

## How it works

- `src-tauri/inject/prelude.js` runs at document-start on every xbox.com page, then the userscript runs.
- `src-tauri/src/hid.rs` reads controller motion sensors natively and the prelude exposes them as
  `navigator.hid`, so the userscript's gyro code works without the WebHID chooser.
- Commands callable from xbox.com pages are listed in `src-tauri/build.rs` and `src-tauri/capabilities/default.json`.

## Why CEF

On Linux the default Tauri webview (WebKitGTK) is built without WebRTC, so xCloud cannot stream there.

## Status

Working: window, userscript injection, WebRTC/H264 available, native HID bridge (not yet tested with a controller).
Android: runs on the phone, phone gyro with the controller verified; controller-gyro over USB written but not
verified (see above).
Not started: keyboard/mouse input, the app's own UI.

## Download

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

Better xCloud (the built-in userscript) is MIT, by [redphx](https://github.com/redphx/better-xcloud); its notice is in
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and ships with every release.
