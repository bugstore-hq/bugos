// Builds the first-party apps as signed .bug packages and copies them into the Android project:
// bundled with the app (installed on first launch) and as fixtures for the Kotlin tests.
import { cpSync, mkdirSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { buildApp } from "@bugos/app-bundler/build";
import { generateSigningKey, packApp, updateRepo } from "@bugos/app-bundler";
import { devKey } from "../packages/cli/src/shared.ts";

const root = join(import.meta.dirname, "..");
const key = devKey(root);
const targets = [join(root, "android/app/src/main/assets/apps"), join(root, "android/core/src/test/resources")];
for (const dir of targets) mkdirSync(dir, { recursive: true });
for (const app of ["look", "translate", "explore", "chat"]) {
  const built = await buildApp(join(root, "apps", app), key);
  for (const dir of targets) writeFileSync(join(dir, `${app}.bug`), built.bytes);
  console.log(`${app}.bug  ${built.bytes.length} bytes`);
}
// The key these packages are signed with. The app trusts it; anything else needs developer mode.
for (const dir of targets) writeFileSync(join(dir, "trusted-keys.json"), JSON.stringify([key.publicKey], null, 2) + "\n");

// A small repository at three moments in time, for the Kotlin Bugstore tests:
//   a: Notes 1.0.0          b: Notes 1.1.0 published, and Look added          c: Notes 1.2.0, which asks for the camera
const store = join(root, "android/core/src/test/resources/store");
rmSync(store, { recursive: true, force: true });
const repo = generateSigningKey();
const notes = (version: string, permissions: string[]) =>
  packApp({
    "manifest.json": Buffer.from(JSON.stringify({
      id: "com.test.notes", name: "Notes", description: "Speaks a note back to you.", version, sdkVersion: "0.1.0", entry: "main.js", author: "Tests",
      permissions, events: ["button.pressed"], requirements: { capabilities: [], ai: [] }, resources: { memoryMB: 16, backgroundExecution: false, networkAccess: false },
      icon: { symbol: "book", color: "#B7A6FF" },
    })),
    "main.js": Buffer.from(`var __bugosApp = { default: { async onStart(ctx) { ctx.events.on("button.pressed", async () => { await ctx.audio.speak("notes ${version}"); }); } } };`),
  }, key);
const stage = (name: string, from: string | null, packages: Parameters<typeof updateRepo>[1], at: number) => {
  if (from) cpSync(join(store, from), join(store, name), { recursive: true });
  updateRepo(join(store, name), packages, repo, { name: "Test repository", description: "For tests." }, at);
};
stage("a", null, [{ bytes: notes("1.0.0", ["audio.speak"]), meta: { category: "Tools" } }], 1000);
stage("b", "a", [{ bytes: notes("1.1.0", ["audio.speak"]), meta: { changes: "Speaks faster." } }, { bytes: (await buildApp(join(root, "apps/look"), key)).bytes, meta: { category: "Vision" } }], 2000);
stage("c", "b", [{ bytes: notes("1.2.0", ["audio.speak", "camera.capture"]), meta: { changes: "Can read a note from a photo." } }], 3000);
// The same catalogue as b, signed by somebody else.
cpSync(join(store, "b"), join(store, "forged"), { recursive: true });
updateRepo(join(store, "forged"), [], generateSigningKey(), {}, 5000);
writeFileSync(join(store, "key.txt"), repo.publicKey);
console.log("store fixtures written");
