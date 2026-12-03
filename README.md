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

## How it works

- `src-tauri/inject/prelude.js` runs at document-start on every xbox.com page, then the userscript runs.
- `src-tauri/src/hid.rs` reads controller motion sensors natively and the prelude exposes them as
  `navigator.hid`, so the userscript's gyro code works without the WebHID chooser.
- Commands callable from xbox.com pages are listed in `src-tauri/build.rs` and `src-tauri/capabilities/default.json`.

## Why CEF

On Linux the default Tauri webview (WebKitGTK) is built without WebRTC, so xCloud cannot stream there.

## Status

Working: window, userscript injection, WebRTC/H264 available, native HID bridge (not yet tested with a controller).
Not started: Android target, keyboard/mouse input, the app's own UI.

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
