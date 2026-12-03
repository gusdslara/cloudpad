// Copies the userscript built by the better-xcloud fork into the app, so every build ships the current one.
import { copyFileSync, existsSync } from "node:fs";
import { resolve } from "node:path";

const source = resolve(import.meta.dirname, process.env.BX_USERSCRIPT ?? "../../better-xcloud/dist/better-xcloud.user.js");
const target = resolve(import.meta.dirname, "../src-tauri/inject/better-xcloud.user.js");

if (!existsSync(source)) {
    console.error(`Userscript not found: ${source}\nBuild the fork first (bun run build.ts --version <x>) or set BX_USERSCRIPT.`);
    process.exit(existsSync(target) ? 0 : 1);
}
copyFileSync(source, target);
console.log(`userscript: ${source} -> ${target}`);
