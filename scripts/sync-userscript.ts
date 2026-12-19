// Puts the two scripts CloudPad injects into src-tauri/inject:
//  - better-xcloud.user.js: the official Better xCloud release, byte for byte (pinned version + SHA-256)
//  - bx-gyro.user.js: the BX Gyro add-on (gyro and touch aiming), built from ../../better-xcloud/addon
import { copyFileSync, existsSync, readFileSync, writeFileSync } from "node:fs";
import { createHash } from "node:crypto";
import { resolve } from "node:path";
import { spawnSync } from "node:child_process";

const BX_VERSION = "6.7.13";
const BX_SHA256 = "2293b470bae29cd099162e5a28d77fbd532bf75bea9930e7eb5417ff5714db94";
const BX_URL = `https://github.com/redphx/better-xcloud/releases/download/v${BX_VERSION}/better-xcloud.user.js`;

const inject = resolve(import.meta.dirname, "../src-tauri/inject");
const sha256 = (data: Uint8Array) => createHash("sha256").update(data).digest("hex");

// Official script: download only when the pinned one is not there yet
const bxTarget = `${inject}/better-xcloud.user.js`;
if (!existsSync(bxTarget) || sha256(readFileSync(bxTarget)) !== BX_SHA256) {
    const res = await fetch(BX_URL);
    if (!res.ok) {
        console.error(`Better xCloud ${BX_VERSION}: HTTP ${res.status} for ${BX_URL}`);
        process.exit(1);
    }
    const data = new Uint8Array(await res.arrayBuffer());
    if (sha256(data) !== BX_SHA256) {
        console.error(`Better xCloud ${BX_VERSION}: SHA-256 mismatch (got ${sha256(data)})`);
        process.exit(1);
    }
    writeFileSync(bxTarget, data);
}
console.log(`better-xcloud ${BX_VERSION} (official, ${BX_SHA256.slice(0, 12)}…)`);

// Add-on: build it from the better-xcloud repo, or take BX_GYRO_USERSCRIPT as is
const addonDir = resolve(import.meta.dirname, process.env.BX_GYRO_DIR ?? "../../better-xcloud/addon");
let addon = process.env.BX_GYRO_USERSCRIPT;
if (!addon) {
    if (!existsSync(`${addonDir}/build.ts`)) {
        console.error(`BX Gyro add-on not found in ${addonDir} (set BX_GYRO_DIR or BX_GYRO_USERSCRIPT)`);
        process.exit(existsSync(`${inject}/bx-gyro.user.js`) ? 0 : 1);
    }
    const built = spawnSync("bun", ["build.ts"], { cwd: addonDir, stdio: "inherit" });
    built.status === 0 || process.exit(built.status ?? 1);
    addon = `${addonDir}/dist/bx-gyro.user.js`;
}
copyFileSync(addon, `${inject}/bx-gyro.user.js`);
console.log(`bx-gyro: ${addon}`);
