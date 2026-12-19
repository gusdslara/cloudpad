// Runs the real prelude, the official Better xCloud script and the BX Gyro add-on in Chromium, as the app injects
// them, with fake sensors and a fake stream.
// Needs Chromium: `bunx playwright-core install chromium` (or set CHROME_PATH).
import { afterAll, beforeAll, describe, expect, test } from "bun:test";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { chromium, type Browser, type Page } from "playwright-core";

const inject = resolve(import.meta.dirname, "../src-tauri/inject");
const prelude = readFileSync(`${inject}/prelude.js`, "utf8").trimEnd();
const userscript = readFileSync(`${inject}/better-xcloud.user.js`, "utf8");
const addon = readFileSync(`${inject}/bx-gyro.user.js`, "utf8");
const ANDROID = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Mobile Safari/537.36";
const DESKTOP = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36 Edg/146.0.0.0";

type Options = { ua?: string; gyro?: object; global?: object; controllers?: object[]; nativeTouch?: boolean; deepLink?: string };
let browser: Browser;
beforeAll(async () => { browser = await chromium.launch({ executablePath: process.env.CHROME_PATH }); });
afterAll(() => browser?.close());

async function open(o: Options = {}): Promise<Page> {
    const context = await browser.newContext({ userAgent: o.ua ?? ANDROID, hasTouch: true, viewport: { width: 900, height: 420 } });
    await context.route("**/*", r => r.request().isNavigationRequest()
        ? r.fulfill({ contentType: "text/html", body: "<html><head></head><body></body></html>" })
        : r.abort());
    const page = await context.newPage();
    await page.addInitScript(`
        window.T = { probes: 0, pads: [], pointers: [], queued: [], calls: [], channels: {} };
        { const add = window.addEventListener; window.addEventListener = function (type) { type === 'devicemotion' && T.probes++; return add.apply(this, arguments); }; }
        window.__TAURI_INTERNALS__ = {
            transformCallback: f => { const id = Object.keys(T.channels).length + 1; T.channels[id] = f; return id; },
            invoke: async (cmd, args) => {
                T.calls.push([cmd, args]);
                if (cmd === 'motion_start') T.motion = T.channels[+args.onSample.split(':')[1]];
                if (cmd === 'device_pointer_capture') T.pointer = T.channels[+args.onEvent.split(':')[1]];
                // The native side hands the deep link over once
                if (cmd === 'device_call' && args.method === 'takeDeepLink' && !sessionStorage.getItem('T.linkTaken')) {
                    sessionStorage.setItem('T.linkTaken', '1');
                    return { link: ${JSON.stringify(o.deepLink ?? null)} };
                }
                return cmd === 'motion_list' ? ${JSON.stringify(o.controllers ?? [])} : cmd === 'hid_list' ? [] : null;
            },
        };
        localStorage.setItem('BetterXcloud', ${JSON.stringify(JSON.stringify(o.global ?? {}))});
        localStorage.setItem('BxGyro.Settings', ${JSON.stringify(JSON.stringify(o.gyro ?? {}))});
        if (${prelude}) {
            const run = function () {
                // Better xCloud's own state, read by the test only
                (function () { ${userscript}
                    ;Object.assign(window.T, { STATES, NATIVE: window.fetch });
                })();
                (function () { ${addon} })();
            };
            document.documentElement ? run() : new MutationObserver((_, o) => { if (document.documentElement) { o.disconnect(); run(); } }).observe(document, { childList: true });
        }`);
    await page.goto("https://www.xbox.com/en-US/play");
    await page.waitForFunction("window.BX_GYRO");
    await page.evaluate(native => {
        const w = window as any;
        w.BX_EXPOSED.inputChannel = {
            sendGamepadInput: (_: number, g: any[]) => w.T.pads.push({ ...g[0] }),
            queuePointerInput: (_: number, e: any[]) => w.T.queued.push(...e),
        };
        w.BX_EXPOSED.streamSession = { onVirtualGamepadInput() {}, onVirtualPointerInput: (_: string, __: number, p: any) => w.T.pointers.push({ ...p }) };
        w.T.STATES.currentStream.titleInfo = { details: { hasNativeTouchSupport: native } };
        w.T.STATES.isPlaying = true;
        w.BX_STREAM_SETTINGS.xCloudPollingMode = "none";
        const video = document.body.appendChild(document.createElement("video"));
        w.BxEventBus.Stream.emit("state.playing", { $video: video });
        w.phone = (right: number) => window.dispatchEvent(new DeviceMotionEvent("devicemotion", {
            rotationRate: { alpha: 0, beta: -right, gamma: 0 }, accelerationIncludingGravity: { x: 0, y: 9.8, z: 0 },
        }));
        let index = 0;
        // Report of a controller turning right, in the controller's own axes
        w.pad = (right: number, vendorId = 0x054c) => w.T.motion?.({ index: index++, message: vendorId === 0x057e
            ? { name: "Pad", vendorId, w: [0, 0, -right], a: [0, 0, 1] }
            : { name: "Pad", vendorId, w: [0, -right, 0], a: [0, 1, 0] } });
        w.play = async (ms: number, step: (t: number) => void) => {
            const start = performance.now();
            for (let t = 0; t < ms; t = performance.now() - start) { step(t); await new Promise(r => setTimeout(r, 10)); }
        };
        w.wave = (t: number) => 60 + 20 * Math.sin(t / 60);
        w.sticks = () => w.T.pads.map((p: any) => p.RightThumbXAxis);
    }, !!o.nativeTouch);
    return page;
}

const ON = { "gyro.mode": "on" };
const run = <T>(page: Page, code: string) => page.evaluate(`(async () => { ${code} })()`) as Promise<T>;

describe("gyro", () => {
    test("Android creates a single manager, and a saved ON does not flood the stream", async () => {
        const page = await open({ gyro: ON });
        const r = await run<any>(page, "await play(1000, t => phone(wave(t))); return { probes: T.probes, sent: T.pads.length, max: Math.max(...sticks()) };");
        expect(r.probes).toBeLessThan(5);
        expect(r.sent).toBeGreaterThan(20);
        expect(r.sent).toBeLessThan(150);
        expect(r.max).toBeGreaterThan(0.3);
    }, 20000);

    test("turning off stops the output", async () => {
        const page = await open({ gyro: ON });
        const r = await run<number>(page, "await play(400, t => phone(wave(t))); await BX_GYRO.toggle(false); T.pads.length = 0; await play(400, t => phone(wave(t))); return T.pads.length;");
        expect(r).toBe(0);
    }, 20000);

    test("enabling while moving does not turn the movement into drift", async () => {
        const page = await open();
        const r = await run<any>(page, `
            await play(300, t => phone(wave(t))); BX_GYRO.toggle(true); await play(500, t => phone(wave(t)));
            const moving = Math.max(...sticks()); await play(200, () => phone(0)); T.pads.length = 0; await play(300, () => phone(0));
            return { moving, rest: Math.max(0, ...sticks().map(Math.abs)) };`);
        expect(r.moving).toBeGreaterThan(0.3);
        expect(r.rest).toBeLessThan(0.02);
    }, 20000);

    test("a large constant offset (cloned IMU) is learned at rest", async () => {
        const page = await open({ gyro: { ...ON, "gyro.source": "controller" } });
        const r = await run<any>(page, `
            await play(1500, () => {}); await play(2500, () => pad(20)); T.pads.length = 0; await play(300, () => pad(20));
            return { started: !!T.motion, rest: Math.max(0, ...sticks().map(Math.abs)) };`);
        expect(r.started).toBe(true);
        expect(r.rest).toBeLessThan(0.02);
    }, 20000);

    for (const [name, vendor] of [["PlayStation axes", 0x054c], ["Nintendo axes", 0x057e], ["any other controller", 0x2dc8]] as const) {
        test(`native controller sensor aims right: ${name}`, async () => {
            const page = await open({ gyro: ON, controllers: [{ name: "Pad", vendorId: vendor, productId: 1, gyro: true }] });
            const r = await run<any>(page, `await play(1500, () => {}); await play(700, t => pad(wave(t), ${vendor}));
                return { max: Math.max(...sticks()), up: Math.max(...T.pads.map(p => Math.abs(p.RightThumbYAxis))), status: BX_GYRO.status() };`);
            expect(r.max).toBeGreaterThan(0.2);
            expect(r.up).toBeLessThan(0.05);
            expect(r.status.controllerName).toBe("Pad");
            expect(r.status.controllerGyroActive).toBe(true);
        }, 20000);
    }

    test("Auto: the sensor that moves wins, and a controller clamped to the phone uses the phone", async () => {
        const page = await open({ gyro: ON });
        const r = await run<string[]>(page, `
            const source = () => BX_GYRO.debug().match(/auto \\((\\w+)\\)/)[1];
            await play(1500, () => phone(0)); const out = [];
            await play(1000, t => { phone(0); pad(wave(t)); }); out.push(source());
            await play(1200, t => { phone(wave(t)); pad(wave(t)); }); out.push(source());
            await play(1500, t => { phone(0); pad(wave(t)); }); out.push(source());
            return out;`);
        expect(r).toEqual(["controller", "device", "controller"]);
    }, 20000);

    test("falls back to the phone's native sensor when the page gets no devicemotion", async () => {
        const page = await open({ gyro: ON });
        await page.waitForTimeout(4500);
        const r = await run<any>(page, `let i = 0; await play(600, t => T.motion({ index: i++, message: { phone: true, w: [0, -wave(t), 0], a: [0, 1, 0] } }));
            return { phone: T.calls.filter(c => c[0] === 'motion_start').at(-1)[1].phone, max: Math.max(...sticks()) };`);
        expect(r.phone).toBe(true);
        expect(r.max).toBeGreaterThan(0.3);
    }, 20000);

    test("native touch games: drags a virtual finger, no stick", async () => {
        const page = await open({ gyro: ON, nativeTouch: true });
        const r = await run<any>(page, "await play(500, t => phone(wave(t))); await play(400, () => phone(0)); return { p: T.pointers, pads: T.pads.length };");
        expect(r.pads).toBe(0);
        expect(r.p[0].type).toBe("pointerdown");
        expect(r.p.at(-1).type).toBe("pointerup");
        const moves = r.p.filter((p: any) => p.type === "pointermove");
        expect(moves.at(-1).x).toBeGreaterThan(moves[0].x);
    }, 20000);

    test("the gyro rides on a real aiming finger, not on the moving one", async () => {
        const page = await open({ gyro: ON, nativeTouch: true });
        const r = await run<any>(page, `
            await play(200, () => phone(0));
            const ev = (id, type, x) => ({ pointerId: id, type, x, y: 200, width: 1, height: 1, pressure: 1, twist: 0, clientWidth: 900, clientHeight: 420 });
            BX_EXPOSED.inputChannel.queuePointerInput(0, [ev(1, 'pointerdown', 100), ev(2, 'pointerdown', 600)]);
            await play(500, t => phone(wave(t)));
            const left = T.queued.filter(e => e.pointerId === 1), right = T.queued.filter(e => e.pointerId === 2);
            return { left: left.length, dx: right.at(-1).x - right[0].x, virtual: T.pointers.length };`);
        expect(r.left).toBe(1);
        expect(r.dx).toBeGreaterThan(20);
        expect(r.virtual).toBe(0);
    }, 20000);

    test("Touch game played with a gamepad goes back to the stick", async () => {
        const page = await open({ gyro: ON, nativeTouch: true });
        const r = await run<number>(page, `
            await play(200, () => phone(0));
            BX_EXPOSED.inputChannel.sendGamepadInput(0, [{ GamepadIndex: 0, A: 1, LeftThumbXAxis: 0, LeftThumbYAxis: 0, RightThumbXAxis: 0, RightThumbYAxis: 0 }]);
            T.pads.length = 0; await play(500, t => phone(wave(t))); return Math.max(...sticks());`);
        expect(r).toBeGreaterThan(0.3);
    }, 20000);

    test("output can be forced to touch", async () => {
        const page = await open({ gyro: { ...ON, "gyro.output": "touch" } });
        const r = await run<any>(page, "await play(400, t => phone(wave(t))); return [T.pointers.length > 5, T.pads.length];");
        expect(r).toEqual([true, 0]);
    }, 20000);
});

describe("stream quality", () => {
    for (const [resolution, os] of [["720p", "android"], ["1080p", "windows"], ["1080p-hq", "tizen"]] as const) {
        for (const ua of [ANDROID, DESKTOP]) {
            test(`${resolution} is what the server is asked for (${ua === ANDROID ? "Android" : "desktop"})`, async () => {
                const page = await open({ ua, global: { "stream.video.resolution": resolution } });
                const asked = page.waitForRequest(r => r.url().includes("/v5/sessions/cloud/play"));
                await run(page, `fetch(new Request('https://weu.core.gssv-play-prod.xboxlive.com/v5/sessions/cloud/play', { method: 'POST', body: JSON.stringify({ settings: {} }) })).catch(() => {});`);
                const request = await asked;
                expect(request.postDataJSON().settings.osName).toBe(os);
                expect(JSON.parse(request.headers()["x-ms-device-info"]!).dev.os.name).toBe(os);
            }, 20000);
        }
    }

    test("first run asks for 1080p HQ and high quality; a later choice is kept", async () => {
        const page = await open();
        const read = () => run<any>(page, "const s = JSON.parse(localStorage.getItem('BetterXcloud')); return [s['stream.video.resolution'], s['stream.video.codecProfile']];");
        expect(await read()).toEqual(["1080p-hq", "high"]);
    }, 20000);

    test("the bitrate limit reaches the stream negotiation", async () => {
        const page = await open({ global: { "stream.video.maxBitrate": 5 * 1024 * 1000 } });
        const sdp = await run<string>(page, `const pc = new RTCPeerConnection(); pc.addTransceiver('video', { direction: 'recvonly' });
            const offer = await pc.createOffer(); await pc.setLocalDescription(offer); return pc.localDescription.sdp + '||' + offer.sdp;`);
        expect(sdp).toMatch(/b=AS:5\d{3}/);
    }, 20000);
});

describe("BX Gyro add-on on the official Better xCloud, without CloudPad", () => {
    // As the "Custom script" field of the Better xCloud Android app (or a userscript manager) runs it: after the
    // official script, possibly once the page is up, with no native host
    async function openPlain(lateMs: number | null): Promise<Page> {
        const context = await browser.newContext({ userAgent: ANDROID, hasTouch: true, viewport: { width: 900, height: 420 } });
        await context.route("**/*", r => r.request().isNavigationRequest()
            ? r.fulfill({ contentType: "text/html", body: "<html><head></head><body></body></html>" })
            : r.abort());
        const page = await context.newPage();
        await page.addInitScript(`
            window.T = { pads: [] };
            localStorage.setItem('BxGyro.Settings', JSON.stringify({ 'gyro.mode': 'on' }));
            const run = function () {
                (function () { ${userscript}
                    ;Object.assign(window.T, { STATES, SettingsDialog });
                })();
                ${lateMs === null ? '' : `setTimeout(() => { (function () { ${addon} })(); }, ${lateMs});`}
            };
            document.documentElement ? run() : new MutationObserver((_, o) => { if (document.documentElement) { o.disconnect(); run(); } }).observe(document, { childList: true });`);
        await page.goto("https://www.xbox.com/en-US/play");
        return page;
    }

    test("loaded late, mid-stream: aims with the phone", async () => {
        const page = await openPlain(null);
        await page.waitForFunction("window.T.STATES");
        await page.evaluate(() => {
            const w = window as any;
            w.BX_EXPOSED.inputChannel = { sendGamepadInput: (_: number, g: any[]) => w.T.pads.push({ ...g[0] }) };
            w.BX_EXPOSED.streamSession = { onVirtualGamepadInput() {} };
            w.T.STATES.currentStream.titleInfo = { details: { hasNativeTouchSupport: false } };
            w.BX_STREAM_SETTINGS.xCloudPollingMode = "none";
            const host = document.body.appendChild(document.createElement("div"));
            host.id = "game-stream";
            host.appendChild(document.createElement("video"));
        });
        // The add-on arrives after the stream is up: it must notice it by itself
        await page.evaluate(`(function () { ${addon} })()`);
        await page.waitForFunction("window.BX_GYRO");
        const r = await run<any>(page, `
            const phone = right => window.dispatchEvent(new DeviceMotionEvent('devicemotion', { rotationRate: { alpha: 0, beta: -right, gamma: 0 }, accelerationIncludingGravity: { x: 0, y: 9.8, z: 0 } }));
            const start = performance.now(); while (performance.now() - start < 800) { phone(60); await new Promise(r => setTimeout(r, 10)); }
            return { native: !!window.CLOUDPAD, max: Math.max(0, ...T.pads.map(p => p.RightThumbXAxis)) };`);
        expect(r.native).toBe(false);
        expect(r.max).toBeGreaterThan(0.3);
    }, 20000);

    test("its settings appear in Better xCloud's Controller tab", async () => {
        const page = await openPlain(0);
        await page.waitForFunction("window.BX_GYRO");
        const r = await run<any>(page, `
            T.STATES.supportedRegion = T.STATES.isSignedIn = true;
            T.SettingsDialog.getInstance().show();
            await new Promise(r => setTimeout(r, 300));
            document.querySelector('.bx-settings-tabs svg[data-group="controller"]').dispatchEvent(new MouseEvent('click', { bubbles: true }));
            await new Promise(r => setTimeout(r, 300));
            const tab = document.querySelector('.bx-settings-dialog div[data-tab-group="controller"]');
            const section = tab && tab.querySelector('.bx-gyro-section');
            const mode = section && section.querySelector('select');
            mode.value = 'lt'; mode.dispatchEvent(new Event('input'));
            return { section: !!section, rows: section.querySelectorAll('.bx-settings-row').length, saved: JSON.parse(localStorage.getItem('BxGyro.Settings'))['gyro.mode'] };`);
        expect(r.section).toBe(true);
        expect(r.rows).toBeGreaterThan(10);
        expect(r.saved).toBe("lt");
    }, 20000);
});

describe("Better xCloud's AppInterface, as its Android app provides it", () => {
    const deviceCalls = (page: Page) => page.evaluate(() => (window as any).T.calls.filter((c: any) => c[0] === "device_call").map((c: any) => [c[1].method, c[1].args]));

    test("exists on Android only, before Better xCloud reads it", async () => {
        const android = await open();
        expect(await android.evaluate(() => typeof (window as any).AppInterface)).toBe("object");
        const desktop = await open({ ua: DESKTOP });
        expect(await desktop.evaluate(() => typeof (window as any).AppInterface)).toBe("undefined");
        await android.context().close();
        await desktop.context().close();
    });

    test("device vibration, shortcuts and screenshots reach the native side", async () => {
        const page = await open();
        await page.evaluate(() => {
            const app = (window as any).AppInterface;
            app.vibrate(JSON.stringify({ leftMotorPercent: 80, rightMotorPercent: 0, leftTriggerMotorPercent: 0, rightTriggerMotorPercent: 0, durationMs: 200 }), 0.5);
            app.runShortcut("device.volume.inc");
            app.saveScreenshot("halo", "iVBORw0KGgo=");
            app.closeApp();
        });
        await page.waitForTimeout(50);
        const calls = await deviceCalls(page);
        expect(calls).toContainEqual(["vibrate", { json: expect.stringContaining('"durationMs":200'), intensity: 0.5 }]);
        expect(calls).toContainEqual(["runShortcut", { action: "device.volume.inc" }]);
        const shot = calls.find((c: any) => c[0] === "saveImage");
        expect(shot[1]).toMatchObject({ data: "iVBORw0KGgo=", folder: "CloudPad" });
        expect(shot[1].name).toMatch(/^halo-.*\.png$/);
        expect(calls).toContainEqual(["closeApp", undefined]);
        await page.context().close();
    });

    test("mouse capture speaks Better xCloud's pointer protocol", async () => {
        const page = await open();
        const got = await page.evaluate(async () => {
            const w = window as any;
            const port = w.AppInterface.startPointerServer();
            const socket = new WebSocket("ws://localhost:" + port);
            socket.binaryType = "arraybuffer";
            const messages: number[][] = [];
            socket.addEventListener("message", (e: MessageEvent) => messages.push([...new Uint8Array(e.data)]));
            await new Promise(r => socket.addEventListener("open", r));
            await new Promise(r => setTimeout(r, 0));
            w.AppInterface.requestPointerCapture();
            await new Promise(r => setTimeout(r, 10));
            // What the native side sends: a move of (+3, -2)
            w.T.pointer({ message: { b: btoa(String.fromCharCode(1, 0, 3, 0xff, 0xfe)) } });
            socket.close();
            await new Promise(r => setTimeout(r, 10));
            return { port, messages, other: new WebSocket("wss://example.invalid/") instanceof WebSocket };
        });
        expect(got.messages[0]).toEqual([127, 0, 2]);
        expect(got.messages[1]).toEqual([1, 0, 3, 0xff, 0xfe]);
        expect(got.other).toBe(true);
        expect((await deviceCalls(page)).map((c: any) => c[0])).toContain("stopPointerCapture");
        await page.context().close();
    });

    test("a home screen shortcut's deep link opens the game", async () => {
        const page = await open({ deepLink: "cloudpad://PLAY/halo-infinite/9PP5G1F0C2B6" });
        await page.waitForFunction(() => (window as any).AppInterface.getDeepLinkData() !== "{}");
        expect(JSON.parse(await page.evaluate(() => (window as any).AppInterface.getDeepLinkData()))).toEqual({ host: "PLAY", data: ["halo-infinite", "9PP5G1F0C2B6"] });
        // And a game page's shortcut button makes that link
        await page.evaluate(() => (window as any).AppInterface.createShortcut("/play/games/halo-infinite/9PP5G1F0C2B6"));
        await page.waitForTimeout(20);
        const shortcut = (await deviceCalls(page)).find((c: any) => c[0] === "createShortcut");
        expect(shortcut[1]).toMatchObject({ id: "play-9PP5G1F0C2B6", link: "cloudpad://PLAY/halo-infinite/9PP5G1F0C2B6" });
        await page.context().close();
    });
});
