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
        }

        async open() {
            if (this.opened) {
                return;
            }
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
            this.opened = false;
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
    const refresh = async () => {
        const list = await invoke('hid_list');
        const seen = new Set(list.map(info => info.id));
        for (const [id, device] of devices) {
            if (!seen.has(id)) {
                devices.delete(id);
                device.opened = false;
                hidEvent('disconnect', device);
            }
        }
        for (const info of list) {
            if (!devices.has(info.id)) {
                const device = new NativeHidDevice(info);
                devices.set(info.id, device);
                hidEvent('connect', device);
            }
        }
        return [...devices.values()];
    };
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
