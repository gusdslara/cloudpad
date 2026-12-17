// Runs at document-start on every page of the main window, before the userscript.
// Returns true when the userscript should run on this page.
(() => {
    if (window.top !== window || !/(^|\.)xbox\.com$/.test(location.hostname)) {
        return false;
    }

    // Injected more than once into the same page
    if (window.CLOUDPAD) {
        return false;
    }

    // The userscript only supports www.xbox.com/play: leave the play.xbox.com preview
    if (location.hostname === 'play.xbox.com' && !location.pathname.startsWith('/migration/')) {
        window.stop();
        location.href = 'https://play.xbox.com/migration/clear?=returnUrl=https://www.xbox.com/play';
        return false;
    }

    // How far the page had got when we were injected: the userscript must run before the page's own scripts
    const injectedAt = (document.documentElement ? 'html' : 'no html') + ', ' + document.readyState + ', ' + document.scripts.length + ' scripts';

    // App defaults for Better xCloud, applied once: afterwards whatever the user picks in its settings wins
    if (location.hostname === 'www.xbox.com') {
        try {
            const DEFAULTS_VERSION = '2';
            if (localStorage.getItem('CloudPad.Defaults') !== DEFAULTS_VERSION) {
                const settings = JSON.parse(localStorage.getItem('BetterXcloud') || '{}');
                // key: [app default, Better xCloud's own default]. Better xCloud saves every setting, so a value
                // still at its own default means the user has not chosen anything
                const defaults = {
                    'stream.video.resolution': ['1080p-hq', 'auto'],        // Target resolution: 1080p (HQ)
                    'stream.video.codecProfile': ['high', 'default'],       // Visual quality: High
                };
                for (const key in defaults) {
                    const [ours, theirs] = defaults[key];
                    (settings[key] === undefined || settings[key] === theirs) && (settings[key] = ours);
                }
                localStorage.setItem('BetterXcloud', JSON.stringify(settings));
                localStorage.setItem('CloudPad.Defaults', DEFAULTS_VERSION);
            }
        } catch (e) {
            console.warn('[cloudpad] defaults', e);
        }
    }

    // Tauri first tries its IPC over a custom-protocol fetch, which this CEF alpha rejects on remote pages
    // ("Origin header is not a valid URL"). A failed fetch makes Tauri switch to its postMessage IPC for good,
    // so fail the first one on purpose, then get out of the way.
    const nativeFetch = window.fetch;
    const ipcGate = function (input) {
        const url = typeof input === 'string' ? input : ((input && input.url) || '');
        if (/^ipc:|^https?:\/\/ipc\.localhost/.test(url)) {
            window.fetch === ipcGate && (window.fetch = nativeFetch);
            return Promise.reject(new Error('cloudpad: use postMessage IPC'));
        }
        return nativeFetch.apply(this, arguments);
    };
    window.fetch = ipcGate;

    const invoke = (cmd, args) => {
        try {
            return window.__TAURI_INTERNALS__.invoke(cmd, args);
        } catch (e) {
            return Promise.reject(e);
        }
    };
    window.CLOUDPAD = { invoke };

    // navigator.hid backed by the native side: same API the userscript's gyro code uses, minus the chooser
    const devices = new Map();

    class NativeHidDevice extends EventTarget {
        constructor(info) {
            super();
            this.id = info.id;
            this.vendorId = info.vendorId;
            this.productId = info.productId;
            this.productName = info.productName;
            this.collections = [];
            this.opened = false;
            this.opening = null;
            // The native side detached the OS driver to read it (Android): the page has no gamepad for it
            this.exclusive = !!info.exclusive;
        }

        open() {
            // Several callers (the gyro code, the gamepad rebuild below) may open it at once: one native open
            this.opening = this.opening || this.openNative().catch(e => {
                this.opening = null;
                throw e;
            });
            return this.opening;
        }

        async openNative() {
            let last = -1;
            const callback = window.__TAURI_INTERNALS__.transformCallback(raw => {
                // Motion samples: a late one is worthless, drop it instead of reordering
                if (!raw || !raw.message || raw.index < last) {
                    return;
                }
                last = raw.index;
                const event = new Event('inputreport');
                event.device = this;
                event.reportId = raw.message.reportId;
                event.data = new DataView(Uint8Array.from(raw.message.data).buffer);
                this.dispatchEvent(event);
            });
            await invoke('hid_open', { id: this.id, onReport: '__CHANNEL__:' + callback });
            this.opened = true;
        }

        async close() {
            // Held exclusively (Android): the gamepad rebuilt from these reports needs it open
            if (this.exclusive) {
                return;
            }
            this.opened = false;
            this.opening = null;
            await invoke('hid_close', { id: this.id });
        }

        sendReport(reportId, data) {
            const bytes = ArrayBuffer.isView(data) ? new Uint8Array(data.buffer, data.byteOffset, data.byteLength) : new Uint8Array(data);
            return invoke('hid_send_report', { id: this.id, reportId, data: Array.from(bytes) });
        }

        async receiveFeatureReport(reportId) {
            const bytes = await invoke('hid_feature_report', { id: this.id, reportId });
            return new DataView(Uint8Array.from([reportId, ...bytes]).buffer);
        }
    }

    const hid = new EventTarget();
    const hidEvent = (type, device) => {
        const event = new Event(type);
        event.device = device;
        hid.dispatchEvent(event);
    };
    // Android: reading a controller's raw USB reports takes it away from the system (see rebuildGamepad below).
    // It is the last resort, for controllers whose sensors Android itself does not expose (the native side leaves
    // the others out of the list), and only when the user picks the controller as gyro source.
    const isAndroid = /Android/.test(navigator.userAgent);
    const wantsControllerGyro = () => {
        try {
            return window.BX_EXPOSED.gyroSource() === 'controller';
        } catch (e) {
            return false;
        }
    };
    const refresh = async () => {
        if (isAndroid && !wantsControllerGyro()) {
            // Keep what is already claimed (its rebuilt gamepad is the only way the page sees it now)
            return [...devices.values()];
        }
        const list = await invoke('hid_list');
        const seen = new Set(list.map(info => info.id));
        for (const [id, device] of devices) {
            if (!seen.has(id)) {
                devices.delete(id);
                device.opened = false;
                device.opening = null;
                hidEvent('disconnect', device);
            }
        }
        for (const info of list) {
            if (!devices.has(info.id)) {
                const device = new NativeHidDevice(info);
                devices.set(info.id, device);
                hidEvent('connect', device);
                device.exclusive && rebuildGamepad(device);
            }
        }
        return [...devices.values()];
    };

    // Android: reading a controller's raw reports detaches its OS driver, so the page loses it as a gamepad.
    // Rebuild a "standard" gamepad from the same reports and add it to navigator.getGamepads().
    const virtualPads = [];
    const nativeGetGamepads = Navigator.prototype.getGamepads;
    const button = (pressed, value) => ({ pressed: !!pressed, touched: !!pressed, value: value === undefined ? (pressed ? 1 : 0) : value });
    const byteAxis = v => Math.max(-1, Math.min(1, (v - 128) / 127));
    const hatDpad = hat => [hat === 7 || hat === 0 || hat === 1, hat >= 3 && hat <= 5, hat >= 5 && hat <= 7, hat >= 1 && hat <= 3];

    // Report -> { axes, buttons } in the standard layout, or null for reports without input
    const parsers = {
        nintendo(reportId, d, pad) {
            if (reportId !== 0x30 || d.length < 11) {
                return null;
            }
            const r = d[2], m = d[3], l = d[4];
            const stick = o => [d[o] | ((d[o + 1] & 0x0f) << 8), (d[o + 1] >> 4) | (d[o + 2] << 4)];
            const raw = [...stick(5), ...stick(8)];
            // Centre from the first report (sticks at rest); range is close enough to Nintendo's factory one
            pad.center = pad.center || raw.map(v => (Math.abs(v - 2048) < 400 ? v : 2048));
            const axes = raw.map((v, i) => Math.max(-1, Math.min(1, (v - pad.center[i]) / 1500 * (i % 2 ? -1 : 1))));
            // Positional, like an Xbox pad (what Chrome does for this controller): B A Y X
            return {
                axes,
                buttons: [
                    button(r & 0x04), button(r & 0x08), button(r & 0x01), button(r & 0x02),
                    button(l & 0x40), button(r & 0x40), button(l & 0x80), button(r & 0x80),
                    button(m & 0x01), button(m & 0x02), button(m & 0x08), button(m & 0x04),
                    button(l & 0x02), button(l & 0x01), button(l & 0x08), button(l & 0x04),
                    button(m & 0x10), button(m & 0x20),
                ],
            };
        },
        sony(reportId, d, pad, dualSense) {
            if (reportId !== 0x01 || d.length < 10) {
                return null;
            }
            // DualSense: sticks, L2, R2, counter, then buttons. DualShock 4: sticks, buttons, then L2, R2
            const [face, shoulder, system, l2, r2] = dualSense ? [d[7], d[8], d[9], d[4], d[5]] : [d[4], d[5], d[6], d[7], d[8]];
            const dpad = hatDpad(face & 0x0f);
            return {
                axes: [byteAxis(d[0]), byteAxis(d[1]), byteAxis(d[2]), byteAxis(d[3])],
                buttons: [
                    button(face & 0x20), button(face & 0x40), button(face & 0x10), button(face & 0x80),
                    button(shoulder & 0x01), button(shoulder & 0x02), button(l2 > 30, l2 / 255), button(r2 > 30, r2 / 255),
                    button(shoulder & 0x10), button(shoulder & 0x20), button(shoulder & 0x40), button(shoulder & 0x80),
                    ...dpad.map(p => button(p)),
                    button(system & 0x01), button(system & 0x02),
                ],
            };
        },
    };

    const rebuildGamepad = device => {
        const pad = { device, gamepad: null, center: null };
        const parse = device.vendorId === 0x057e
            ? (id, d) => parsers.nintendo(id, d, pad)
            : (id, d) => parsers.sony(id, d, pad, device.productId === 0x0ce6 || device.productId === 0x0df2);
        const onReport = e => {
            const state = parse(e.reportId, new Uint8Array(e.data.buffer));
            if (!state) {
                return;
            }
            if (!pad.gamepad) {
                // Take over the index of the system's gamepad for this controller (it goes away once claimed),
                // so the game keeps it as the same player
                const hex = n => n.toString(16).padStart(4, '0');
                const natives = Array.from(nativeGetGamepads.call(navigator) || []).filter(Boolean);
                const same = natives.find(g => g.id.toLowerCase().includes(hex(device.vendorId)) && g.id.toLowerCase().includes(hex(device.productId)));
                const taken = new Set(natives.filter(g => g !== same).map(g => g.index));
                virtualPads.forEach(p => p.gamepad && taken.add(p.gamepad.index));
                let index = 0;
                while (taken.has(index)) index++;
                pad.gamepad = {
                    id: device.productName + ' (Vendor: ' + device.vendorId.toString(16).padStart(4, '0') + ' Product: ' + device.productId.toString(16).padStart(4, '0') + ')',
                    index,
                    connected: true,
                    mapping: 'standard',
                    timestamp: performance.now(),
                    axes: state.axes,
                    buttons: state.buttons,
                    vibrationActuator: null,
                    hapticActuators: [],
                };
                virtualPads.push(pad);
                const event = new Event('gamepadconnected');
                event.gamepad = pad.gamepad;
                window.dispatchEvent(event);
                console.log('[cloudpad] gamepad rebuilt from HID: ' + pad.gamepad.id + ' #' + index);
                return;
            }
            // A new object each time, like a real snapshot: pages compare timestamps and keep old ones
            pad.gamepad = Object.assign({}, pad.gamepad, { timestamp: performance.now(), axes: state.axes, buttons: state.buttons });
        };
        device.addEventListener('inputreport', onReport);
        const onDisconnect = e => {
            if (e.device !== device) {
                return;
            }
            hid.removeEventListener('disconnect', onDisconnect);
            device.removeEventListener('inputreport', onReport);
            virtualPads.splice(virtualPads.indexOf(pad) >>> 0, 1);
            if (pad.gamepad) {
                const event = new Event('gamepaddisconnected');
                event.gamepad = Object.assign({}, pad.gamepad, { connected: false });
                window.dispatchEvent(event);
            }
        };
        hid.addEventListener('disconnect', onDisconnect);
        device.open().then(() => {
            // Full input reports (the gyro code asks for the same; asking twice is harmless)
            if (device.vendorId === 0x057e) {
                const sub = new Uint8Array([0, 0x00, 0x01, 0x40, 0x40, 0x00, 0x01, 0x40, 0x40, 0x03, 0x30]);
                return device.sendReport(0x01, sub);
            }
        }).catch(e => console.warn('[cloudpad] gamepad rebuild: ' + e));
    };

    Navigator.prototype.getGamepads = function () {
        const list = Array.from(nativeGetGamepads.call(this) || []);
        for (const pad of virtualPads) {
            if (pad.gamepad) {
                while (list.length <= pad.gamepad.index) list.push(null);
                list[pad.gamepad.index] = pad.gamepad;
            }
        }
        while (list.length < 4) list.push(null);
        return list;
    };

    // Motion sensors the operating system itself exposes, whatever the controller and its connection (USB or
    // Bluetooth): Android 12+ InputDevice sensors, Linux evdev. The controller stays a normal gamepad.
    // The phone's own sensor comes from the page (devicemotion); the native one takes over if that stays silent.
    const DEG = Math.PI / 180;
    let motionOn = false, motionPhone = false, motionActiveSince = 0, pageMotionAt = 0, motionBusy = false;
    window.addEventListener('devicemotion', e => {
        const r = e.rotationRate;
        r && (r.alpha != null || r.beta != null || r.gamma != null) && (pageMotionAt = performance.now());
    }, { passive: true });

    const onMotionSample = raw => {
        const m = raw && raw.message;
        if (!m || !m.w || !window.BX_EXPOSED) {
            return;
        }
        let [x, y, z] = m.w;
        let [ax, ay, az] = m.a || [];
        if (m.phone) {
            if (!motionPhone) {
                return;
            }
            // Device axes -> screen axes
            const angle = ((screen.orientation && screen.orientation.angle) || 0) * DEG;
            const c = Math.cos(angle), s = Math.sin(angle);
            [x, y] = [c * x - s * y, s * x + c * y];
            m.a && ([ax, ay] = [c * ax - s * ay, s * ax + c * ay]);
        } else if (m.vendorId === 0x057e) {
            // Nintendo: +X forward, +Y left, +Z up. Everyone else: +X right, +Y up, +Z to the player
            [x, y, z] = [-y, z, -x];
            m.a && ([ax, ay, az] = [-ay, az, -ax]);
        }
        const sample = { wx: x, wy: y, wz: z, source: m.phone ? 'device' : 'controller', name: m.name };
        m.a && Object.assign(sample, { gx: ax, gy: ay, gz: az });
        window.BX_EXPOSED.feedGyroData(sample);
    };

    let lastControllers = '';
    const updateMotion = async () => {
        if (motionBusy || !window.BX_EXPOSED || !window.BX_EXPOSED.isGyroActive) {
            return;
        }
        motionBusy = true;
        try {
            const controllers = await invoke('motion_list');
            const key = JSON.stringify(controllers);
            if (key !== lastControllers) {
                lastControllers = key;
                console.log('[cloudpad] controllers ' + key);
                window.BX_EXPOSED.setGyroControllers(controllers.map(c => ({ name: c.name, gyro: c.gyro })));
            }

            const now = performance.now();
            const active = window.BX_EXPOSED.isGyroActive() && !document.hidden;
            motionActiveSince = active ? (motionActiveSince || now) : 0;
            const phone = active && isAndroid && now - motionActiveSince > 1500 && now - pageMotionAt > 1500;
            if (active !== motionOn || phone !== motionPhone) {
                motionOn = active;
                motionPhone = phone;
                if (active) {
                    const callback = window.__TAURI_INTERNALS__.transformCallback(onMotionSample);
                    await invoke('motion_start', { phone, onSample: '__CHANNEL__:' + callback });
                } else {
                    await invoke('motion_stop');
                }
            }
        } catch (e) {
            motionOn = motionPhone = false;
            console.warn('[cloudpad] motion ' + e);
        } finally {
            motionBusy = false;
        }
    };
    setInterval(updateMotion, 1000);
    document.addEventListener('visibilitychange', updateMotion);

    hid.getDevices = refresh;
    hid.requestDevice = async options => {
        const filters = (options && options.filters) || [];
        const all = await refresh();
        return filters.length
            ? all.filter(d => filters.some(f => (f.vendorId == null || f.vendorId === d.vendorId) && (f.productId == null || f.productId === d.productId)))
            : all;
    };
    try {
        Object.defineProperty(Navigator.prototype, 'hid', { configurable: true, get: () => hid });
        // Controllers turned on later
        setInterval(() => refresh().catch(() => {}), 3000);
    } catch (e) {
        console.warn('[cloudpad] hid', e);
    }

    // One-time capability report, to know what this WebView can do
    window.addEventListener('DOMContentLoaded', () => {
        const codecs = kind => {
            try {
                return RTCRtpReceiver.getCapabilities(kind).codecs.map(c => c.mimeType + (c.sdpFmtpLine ? ' ' + c.sdpFmtpLine : ''));
            } catch (e) {
                return String(e);
            }
        };
        invoke('probe', {
            report: JSON.stringify({
                url: location.origin + location.pathname,
                injectedAt: injectedAt,
                ua: navigator.userAgent,
                rtc: typeof RTCPeerConnection,
                video: typeof RTCRtpReceiver === 'undefined' ? null : codecs('video'),
                audio: typeof RTCRtpReceiver === 'undefined' ? null : codecs('audio'),
                hid: 'hid' in navigator,
                nativeHid: navigator.hid === hid,
                gamepads: typeof navigator.getGamepads,
                pointerLock: 'requestPointerLock' in Element.prototype,
                webgl2: !!document.createElement('canvas').getContext('webgl2'),
                bx: typeof window.BX_EXPOSED,
            }),
        }).catch(e => { console.warn('[cloudpad] probe failed: ' + e); });
    }, { once: true });

    // Debug: what the page looks like a few seconds in (console output reaches the native log)
    setTimeout(() => {
        // Self-test of the native HID path: open the controller and count what arrives in 2 seconds
        hid.getDevices().then(async list => {
            console.log('[cloudpad] hid devices: ' + list.map(d => d.productName + ' ' + d.vendorId.toString(16) + ':' + d.productId.toString(16)).join(', '));
            const device = list[0];
            if (!device) {
                return;
            }
            let count = 0, sample = '';
            const ids = new Set();
            const onReport = e => {
                count++;
                ids.add(e.reportId);
                sample = sample || Array.from(new Uint8Array(e.data.buffer)).slice(0, 26).join(',');
            };
            device.addEventListener('inputreport', onReport);
            await device.open();
            setTimeout(() => {
                device.removeEventListener('inputreport', onReport);
                console.log('[cloudpad] hid self-test: ' + count + ' reports in 2s, ids ' + [...ids].join('/') + ', first ' + sample);
            }, 2000);
        }).catch(e => console.warn('[cloudpad] hid self-test failed: ' + e));
        console.log('[cloudpad] state ' + JSON.stringify({
            injectedAt,
            bx: typeof window.BX_EXPOSED,
            bxElements: document.querySelectorAll('[class*=bx-]').length,
            video: (() => { try { const b = JSON.parse(localStorage.getItem('BetterXcloud') || '{}'); return b['stream.video.resolution'] + ' / ' + b['stream.video.codecProfile']; } catch (e) { return String(e); } })(),
        }));
    }, 8000);

    // Debug: gyro pipeline state, every second while a stream is up and whenever it changes otherwise
    let lastGyro = '';
    setInterval(() => {
        try {
            const full = window.BX_EXPOSED.gyroDebug();
            const line = full.replace(/\d+ reports|sent \d+|\d+ms|[-\d.]+\/[-\d.]+ dps|stick [-\d.]+\/[-\d.]+/g, '~');
            if (line !== lastGyro || full.includes('hook yes')) {
                lastGyro = line;
                console.log('[cloudpad] gyro ' + full);
            }
        } catch (e) {}
    }, 1000);

    return true;
})()
