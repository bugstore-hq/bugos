import { test } from "node:test";
import assert from "node:assert/strict";
import { createServer } from "node:http";
import { join } from "node:path";
import { zip, unzip, packApp, readPackage, generateSigningKey, validateManifest } from "@bugos/app-bundler";
import { buildApp } from "@bugos/app-bundler/build";
import { OpenAICompatibleBackend, openAICompatibleModel } from "@bugos/host";
import { startSimulator } from "@bugos/simulator";
import { rig, pack, manifest, until, sleep, tmp } from "./helpers.ts";

const APPS = join(import.meta.dirname, "..", "apps");
const DESCRIBE = `ctx.events.on("button.pressed", async () => {
  const image = await ctx.camera.capture();
  const r = await ctx.ai.vision.analyze({ image, prompt: "Describe" });
  await ctx.audio.speak(r.text);
});`;

// ----- packaging ---------------------------------------------------------------------------------

test("zip round-trips and rejects oversized archives", () => {
  const files = { "a.txt": Buffer.from("hello"), "dir/b.bin": Buffer.alloc(5000, 7) };
  const out = unzip(zip(files), { maxEntries: 10, maxTotalBytes: 1e6 });
  assert.deepEqual(Object.keys(out).sort(), ["a.txt", "dir/b.bin"]);
  assert.equal(out["a.txt"].toString(), "hello");
  assert.throws(() => unzip(zip(files), { maxEntries: 10, maxTotalBytes: 100 }), /too large/);
});

test("builds are reproducible", async () => {
  const a = await buildApp(join(APPS, "look"));
  const b = await buildApp(join(APPS, "look"));
  assert.ok(a.bytes.equals(b.bytes));
});

test("manifest validation catches bad manifests", () => {
  assert.deepEqual(validateManifest(manifest()), []);
  assert.match(validateManifest(manifest({ id: "Not An Id" })).join(), /reverse-DNS/);
  assert.match(validateManifest(manifest({ permissions: ["root.everything"] })).join(), /unknown entry/);
  assert.match(validateManifest(manifest({ sdkVersion: "9.0.0" })).join(), /not compatible/);
  assert.match(validateManifest(manifest({ permissions: ["network"] })).join(), /declared together/);
  assert.match(validateManifest(manifest({ entry: "../../evil.js" })).join(), /entry/);
});

test("manifest validation covers icons, setup and settings", () => {
  const toggle = { key: "speak", type: "toggle", label: "Speak", default: true };
  const choice = { key: "lang", type: "choice", label: "Language", default: "en", options: [{ value: "en", label: "English" }, { value: "fr", label: "French" }] };
  assert.deepEqual(validateManifest(manifest({ icon: { symbol: "eye", color: "#C6F36B" }, setup: { highlights: [{ title: "Hi", text: "There" }] }, settings: [toggle, choice] })), []);
  assert.match(validateManifest(manifest({ icon: { symbol: "skull", color: "#C6F36B" } })).join(), /icon\.symbol/);
  assert.match(validateManifest(manifest({ icon: { symbol: "eye", color: "lime" } })).join(), /icon\.color/);
  assert.match(validateManifest(manifest({ setup: { highlights: [{ title: "", text: "x" }] } })).join(), /highlights/);
  assert.match(validateManifest(manifest({ settings: [toggle, toggle] })).join(), /declared twice/);
  assert.match(validateManifest(manifest({ settings: [{ ...toggle, default: "yes" }] })).join(), /default must be true or false/);
  assert.match(validateManifest(manifest({ settings: [{ ...choice, default: "de" }] })).join(), /not one of the options/);
  assert.match(validateManifest(manifest({ settings: [{ ...toggle, key: "Bad Key" }] })).join(), /camelCase/);
  assert.match(validateManifest(manifest({ settings: [{ ...toggle, type: "slider" }] })).join(), /unknown type/);
  assert.match(validateManifest(manifest({ requirements: { capabilities: [], ai: [], optionalAi: ["mind.read"] } })).join(), /unknown entry/);
});

test("packages with unsafe paths, missing files or bad signatures are rejected", () => {
  const m = Buffer.from(JSON.stringify(manifest()));
  const js = Buffer.from("var __bugosApp = {default: {}}");
  assert.throws(() => readPackage(zip({ "manifest.json": m, "main.js": js, "../escape.txt": js })), { code: "INVALID_PACKAGE" });
  assert.throws(() => readPackage(zip({ "manifest.json": m, "main.js": js, "native.so": js })), { code: "INVALID_PACKAGE" });
  assert.throws(() => readPackage(zip({ "manifest.json": m })), /main.js is missing/);
  assert.throws(() => readPackage(Buffer.from("not a zip")), { code: "INVALID_PACKAGE" });

  const key = generateSigningKey();
  const signed = readPackage(packApp({ "manifest.json": m, "main.js": js }, key));
  assert.equal(signed.signer, key.publicKey);
  // Swap the code but keep the old signature.
  const tampered = zip({ ...signed.files, "main.js": Buffer.from("var __bugosApp = {default: {evil: true}}") });
  assert.throws(() => readPackage(tampered), /signature does not match/);
});

test("outside developer mode only packages from trusted keys install", async () => {
  const trusted = generateSigningKey();
  const stranger = generateSigningKey();
  const { host } = await rig({ developerMode: false, trustedKeys: [trusted.publicKey] });
  await assert.rejects(host.installApp(pack("")), /unsigned/);
  await assert.rejects(host.installApp(pack("", {}, stranger)), /untrusted/);
  await host.installApp(pack("", {}, trusted));
  assert.equal(host.snapshot().apps[0].trust, "trusted");
  await host.shutdown();
});

// ----- the main loop -----------------------------------------------------------------------------

test("Beetle button → plugin → Beetle camera → local model → phone speaks", async () => {
  const { host, beetle, phone, run } = await rig();
  beetle.setScene("resistor");
  await run((await buildApp(join(APPS, "look"))).bytes);
  beetle.press("single");
  await until(() => phone.spoken.length === 1, "speech");
  assert.match(phone.spoken[0], /resistor/);
  assert.equal(beetle.recording, false, "indicator is off again after capture");
  assert.deepEqual(host.activity.filter((a) => a.kind === "camera").map((a) => a.deviceId), ["beetle_001"]);
  await host.shutdown();
});

test("the same app runs on the phone alone, with no Beetle", async () => {
  const { host, beetle, phone, run } = await rig();
  beetle.disconnect();
  await run((await buildApp(join(APPS, "look"))).bytes);
  phone.press("double"); // read text
  await until(() => phone.spoken.length === 1, "speech");
  assert.equal(phone.spoken[0], "Salida de emergencia");
  assert.equal(host.activity.find((a) => a.kind === "camera")?.deviceId, "phone_local");
  await host.shutdown();
});

test("capture follows the device the user pressed", async () => {
  const { host, beetle, phone, run } = await rig();
  beetle.setScene("mushroom");
  phone.setScene("oak-leaf");
  await run(pack(DESCRIBE));
  phone.press();
  await until(() => phone.spoken.length === 1);
  beetle.press();
  await until(() => phone.spoken.length === 2);
  assert.match(phone.spoken[0], /leaf/);
  assert.match(phone.spoken[1], /mushroom/);
  await host.shutdown();
});

test("a second app does a different job on unchanged devices: Translate", async () => {
  const { host, beetle, phone, run } = await rig();
  beetle.setScene("sign");
  const id = await run((await buildApp(join(APPS, "translate"))).bytes);
  beetle.press("single"); // OCR the Spanish sign, translate to English
  await until(() => phone.spoken.length === 1);
  assert.equal(phone.spoken[0], "emergency exit");
  const app = () => host.snapshot().apps[0];
  const blocks = () => (app().screen?.blocks ?? []) as any[];
  assert.equal(blocks().find((b) => b.type === "text" && b.style === "result")?.text, "emergency exit");
  await assert.rejects(host.uiAction(id, "target"), /options/); // a choice needs a value
  await assert.rejects(host.uiAction(id, "target", "xx"), /options/);
  await assert.rejects(host.uiAction(id, "nope"), /Unknown action/);
  await host.uiAction(id, "target", "fr"); // switch target language from the app's own screen
  await until(() => blocks().find((b) => b.type === "choice")?.value === "fr", "choice re-rendered");
  assert.equal(app().settings.find((x: any) => x.key === "target")?.value, "fr");
  beetle.utterance = "Thank you";
  beetle.press("long"); // translate speech
  await until(() => phone.spoken.length === 2);
  assert.equal(phone.spoken[1], "merci");
  host.setSetting(id, "speak", false); // the user's side: the app's settings page
  host.setSetting(id, "target", "es");
  await until(() => blocks().find((b) => b.type === "choice")?.value === "es", "settings.changed re-render");
  beetle.utterance = "Thank you";
  beetle.press("long");
  await until(() => blocks().some((b) => b.style === "result" && b.text === "gracias"), "silent translation");
  assert.equal(phone.spoken.length, 2);
  await host.shutdown();
});

test("Explore states uncertainty, warns about safety and saves observations", async () => {
  const { host, beetle, phone, run } = await rig();
  beetle.setScene("mushroom");
  const id = await run((await buildApp(join(APPS, "explore"))).bytes);
  beetle.press();
  await until(() => phone.spoken.length === 1);
  assert.match(phone.spoken[0], /fly agaric/);
  assert.match(phone.spoken[0], /not sure/);
  assert.match(phone.spoken[0], /safe to eat/);
  assert.equal((host.storage.get(id, "observations") as unknown[]).length, 1);
  const blocks = () => (host.snapshot().apps[0].screen?.blocks ?? []) as any[];
  await until(() => blocks().some((b) => b.type === "list" && b.items.length === 1), "saved list on screen");
  await host.uiAction(id, "clear");
  await until(() => host.storage.get(id, "observations") === undefined, "list cleared");
  host.setSetting(id, "save", false);
  beetle.press();
  await until(() => phone.spoken.length === 2);
  assert.equal(host.storage.get(id, "observations"), undefined);
  await host.shutdown();
});

// ----- permissions and isolation -----------------------------------------------------------------

test("apps cannot start before their permissions are reviewed", async () => {
  const { host } = await rig();
  const m = await host.installApp(pack(DESCRIBE));
  assert.equal(host.snapshot().apps[0].state, "Validated");
  await assert.rejects(host.startApp(m.id), { code: "PERMISSION_DENIED" });
  await host.shutdown();
});

test("ungranted and revoked permissions are denied at call time", async () => {
  const { host, beetle, phone, logs } = await rig();
  const body = `ctx.events.on("button.pressed", async () => {
    try { await ctx.camera.capture(); await ctx.audio.speak("captured"); }
    catch (e) { await ctx.audio.speak("error " + e.code); }
  });`;
  const m = await host.installApp(pack(body));
  host.grant(m.id, ["audio.speak"]); // the user allows speech but not the camera
  await host.startApp(m.id);
  beetle.press();
  await until(() => phone.spoken.length === 1);
  assert.equal(phone.spoken[0], "error PERMISSION_DENIED");
  assert.equal(beetle.recording, false);

  host.grant(m.id, ["camera.capture"]);
  beetle.press();
  await until(() => phone.spoken.length === 2);
  assert.equal(phone.spoken[1], "captured");

  host.revoke(m.id, "camera.capture"); // takes effect immediately, while running
  beetle.press();
  await until(() => phone.spoken.length === 3);
  assert.equal(phone.spoken[2], "error PERMISSION_DENIED");
  assert.ok(host.permissions.audit.some((a) => a.action === "denied" && a.permission === "camera.capture"));
  assert.ok(!logs.some((l) => /crash/i.test(l)));
  await host.shutdown();
});

test("apps cannot use permissions or events they did not declare", async () => {
  const { host, phone, run } = await rig();
  await run(
    pack(
      `const out = [];
       try { await ctx.microphone.record(); } catch (e) { out.push(e.code); }
       try { await ctx.network.fetch("https://example.com"); } catch (e) { out.push(e.code); }
       await ctx.audio.speak(out.join(","));
       ctx.events.on("motion.detected", () => {});`,
    ),
  );
  await until(() => phone.spoken.length === 1);
  assert.equal(phone.spoken[0], "PERMISSION_DENIED,PERMISSION_DENIED");
  assert.throws(() => host.grant("com.test.app", ["microphone.record"]), /did not declare/);
  await host.shutdown();
});

test("the sandbox has no Node APIs, no network and no eval", async () => {
  const { host, phone, run } = await rig();
  await run(
    pack(
      `const seen = ["process", "require", "fetch", "Buffer", "XMLHttpRequest", "WebSocket"].filter((k) => typeof globalThis[k] !== "undefined");
       let evalWorks = true;
       try { new Function("return 1")(); } catch { evalWorks = false; }
       await ctx.audio.speak(JSON.stringify({ seen, evalWorks }));`,
    ),
  );
  await until(() => phone.spoken.length === 1);
  assert.deepEqual(JSON.parse(phone.spoken[0]), { seen: [], evalWorks: false });
  await host.shutdown();
});

test("one app cannot use another app's media handles or storage", async () => {
  const { host, beetle, phone } = await rig();
  const a = await host.installApp(
    pack(`ctx.events.on("button.pressed", async () => { const image = await ctx.camera.capture(); await ctx.storage.set("secret", "a-data"); await ctx.audio.speak(image.id); });`, { id: "com.test.a" }),
  );
  const b = await host.installApp(pack(`await ctx.audio.speak("b:" + String(await ctx.storage.get("secret")));`, { id: "com.test.b" }));
  host.grant(a.id, "all");
  host.grant(b.id, "all");
  host.setActiveApp(a.id);
  await host.startApp(a.id);
  beetle.press();
  await until(() => phone.spoken.length === 1);
  const handle = { kind: "image", id: phone.spoken[0] };
  await host.call(a.id, "ai.vision.ocr", [{ image: handle }]); // the owner can use it
  await assert.rejects(host.call(b.id, "ai.vision.ocr", [{ image: handle }]), { code: "INVALID_REQUEST" });
  await host.startApp(b.id);
  await until(() => phone.spoken.length === 2);
  assert.equal(phone.spoken[1], "b:undefined");
  await host.shutdown();
});

// ----- resource limits and recovery --------------------------------------------------------------

test("an app stuck in an infinite loop is terminated; other apps keep working", async () => {
  const { host, beetle, phone } = await rig();
  const bad = await host.installApp(pack(`ctx.events.on("button.pressed", () => { while (true) {} });`, { id: "com.test.loop" }));
  const good = await host.installApp(pack(DESCRIBE, { id: "com.test.good" }));
  host.grant(bad.id, "all");
  host.grant(good.id, "all");
  host.setActiveApp(bad.id);
  await host.startApp(bad.id);
  beetle.press();
  await until(() => host.snapshot().apps.find((a) => a.id === bad.id)!.state === "Crashed", "watchdog", 5000);
  assert.match(host.snapshot().apps.find((a) => a.id === bad.id)!.error!, /execution time limit/);

  host.setActiveApp(good.id);
  beetle.press(); // starts the good app on demand
  await until(() => phone.spoken.length === 1);
  await host.shutdown();
});

test("an app that exhausts its memory limit is terminated", async () => {
  const { host, beetle } = await rig();
  const id = (await host.installApp(pack(`ctx.events.on("button.pressed", () => { const hog = []; while (true) hog.push(new Array(100000).fill("x")); });`))).id;
  host.grant(id, "all");
  await host.startApp(id);
  beetle.press();
  await until(() => host.snapshot().apps[0].state === "Crashed", "memory limit", 8000);
  assert.match(host.snapshot().apps[0].error!, /memory limit|execution time limit/);
  await host.shutdown();
});

test("a crashing app is reported and can be restarted without restarting BugOS", async () => {
  const { host, run } = await rig();
  await assert.rejects(run(pack(`throw new Error("boom")`)), /boom/);
  assert.equal(host.snapshot().apps[0].state, "Crashed");
  await run(pack(`ctx.log("fixed")`)); // an update replaces it
  assert.equal(host.snapshot().apps[0].state, "Running");
  await host.stopApp("com.test.app");
  assert.equal(host.snapshot().apps[0].state, "Stopped");
  await host.shutdown();
});

test("emergency stop halts every app at once", async () => {
  const { host, run } = await rig();
  await run(pack(DESCRIBE));
  host.emergencyStop();
  await until(() => host.snapshot().apps[0].state === "Stopped");
  await host.shutdown();
});

// ----- devices -----------------------------------------------------------------------------------

test("disconnects are reported, fall back to the phone, and recover on reconnect", async () => {
  const { host, beetle, phone, run } = await rig();
  beetle.setScene("resistor");
  await run(
    pack(
      `ctx.events.on("button.pressed", async () => {
         try { const i = await ctx.camera.capture({ device: "beetle_001" }); await ctx.audio.speak("beetle ok"); }
         catch (e) { await ctx.audio.speak(e.code); }
       });`,
    ),
  );
  beetle.disconnect();
  await until(() => !host.snapshot().devices.find((d) => d.deviceId === "beetle_001")!.connected);
  phone.press();
  await until(() => phone.spoken.length === 1);
  assert.equal(phone.spoken[0], "DEVICE_DISCONNECTED");
  await host.pairDevice(beetle.connect());
  phone.press();
  await until(() => phone.spoken.length === 2);
  assert.equal(phone.spoken[1], "beetle ok");
  await host.shutdown();
});

test("unsupported capabilities return explicit errors and low battery raises an event", async () => {
  const { host, beetle, phone, run } = await rig();
  await run(
    pack(
      `ctx.events.on("device.battery.low", async (e) => ctx.audio.speak("low " + e.level));
       try { await ctx.audio.speak("hi", { device: "beetle_001" }); } catch (e) { await ctx.audio.speak(e.code); }`,
      { events: ["device.battery.low"] },
    ),
  );
  await until(() => phone.spoken.length === 1);
  assert.equal(phone.spoken[0], "CAPABILITY_UNAVAILABLE"); // the Beetle has no speaker
  beetle.setBattery(12);
  await until(() => phone.spoken.length === 2);
  assert.equal(phone.spoken[1], "low 12");
  await host.shutdown();
});

test("an app whose required hardware is missing does not start", async () => {
  const { host } = await rig();
  const m = await host.installApp(pack("", { requirements: { capabilities: ["lidar.scan"], ai: [] } }));
  host.grant(m.id, "all");
  await assert.rejects(host.startApp(m.id), { code: "CAPABILITY_UNAVAILABLE" });
  await host.shutdown();
});

// ----- AI engine ---------------------------------------------------------------------------------

test("a local model server is used when configured; remote models are refused offline", async () => {
  const seen: any[] = [];
  const server = createServer((req, res) => {
    let body = "";
    req.on("data", (c) => (body += c));
    req.on("end", () => {
      seen.push(JSON.parse(body));
      res.setHeader("content-type", "application/json");
      res.end(JSON.stringify({ choices: [{ message: { content: "A red mug on a desk." } }] }));
    });
  });
  await new Promise<void>((r) => server.listen(0, "127.0.0.1", r));
  const port = (server.address() as { port: number }).port;

  const { host, beetle, phone, run } = await rig();
  host.ai.registerBackend(new OpenAICompatibleBackend());
  host.ai.registerModel(openAICompatibleModel(`http://127.0.0.1:${port}/v1`, "test-vlm"), true);
  await run(pack(DESCRIBE));
  beetle.press();
  await until(() => phone.spoken.length === 1);
  assert.equal(phone.spoken[0], "A red mug on a desk.");
  assert.equal(seen[0].model, "test-vlm");
  assert.match(seen[0].messages[0].content[1].image_url.url, /^data:image\//);

  // A non-loopback endpoint is a remote provider: refused in offline mode, with no silent fallback to another model.
  host.ai.registerModel(openAICompatibleModel("https://models.example.com/v1", "cloud-vlm"), true);
  await assert.rejects(host.ai.request("text.chat", { prompt: "hi" }, { owner: "t" }), { code: "OFFLINE_REQUIRED" });
  server.close();
  await host.shutdown();
});

test("missing models, timeouts and cancellation produce the documented errors", async () => {
  const { host } = await rig();
  host.ai.removeModel("bugos-mock");
  await assert.rejects(host.ai.request("text.chat", { prompt: "hi" }, { owner: "t" }), { code: "MODEL_NOT_INSTALLED" });
  host.ai.registerBackend({ id: "slow", run: () => sleep(2000) });
  host.ai.registerModel({ id: "slow", name: "Slow", version: "1", capabilities: ["text.chat"], backend: "slow", offline: true, license: "x" });
  await assert.rejects(host.ai.request("text.chat", { prompt: "hi" }, { owner: "t", timeoutMs: 50 }), { code: "TIMEOUT" });
  const running = host.ai.request("text.chat", { prompt: "1" }, { owner: "a" });
  const queued = host.ai.request("text.chat", { prompt: "2" }, { owner: "a" });
  host.ai.cancelOwner("a");
  await assert.rejects(running, { code: "CANCELLED" });
  await assert.rejects(queued, { code: "CANCELLED" });
  await host.shutdown();
});

// ----- app screens and settings ------------------------------------------------------------------

test("screens are validated, and interactive ones need ui.action declared", async () => {
  const { host, phone, run } = await rig();
  const id = await run(
    pack(`
      const tries = [
        { blocks: [{ type: "video" }] },
        { blocks: [{ type: "text", text: "" }] },
        { blocks: [{ type: "choice", id: "c", value: "z", options: [{ value: "a", label: "A" }, { value: "b", label: "B" }] }] },
        { blocks: [{ type: "actions", items: [{ id: "go", label: "Go" }] }] },
        "nope",
      ];
      const codes = [];
      for (const t of tries) { try { await ctx.ui.render(t); codes.push("ok"); } catch (e) { codes.push(e.code); } }
      await ctx.ui.render({ title: "Hello", blocks: [{ type: "camera" }, { type: "status", text: "Ready" }, { type: "trigger", hints: ["Tap"] }] });
      await ctx.audio.speak(codes.join());`),
  );
  await until(() => phone.spoken.length === 1);
  assert.equal(phone.spoken[0], "INVALID_REQUEST,INVALID_REQUEST,INVALID_REQUEST,PERMISSION_DENIED,INVALID_REQUEST");
  const app = host.snapshot().apps[0];
  assert.equal(app.screen?.title, "Hello");
  assert.deepEqual(app.screen?.blocks.map((b) => b.type), ["camera", "status", "trigger"]);
  assert.equal(app.card, null);
  await host.stopApp(id);
  await until(() => host.snapshot().apps[0].state === "Stopped");
  assert.equal(host.snapshot().apps[0].screen, null);
  await host.shutdown();
});

test("image blocks show the app's own captures and refuse another app's handle", async () => {
  const { host, beetle, phone, run } = await rig();
  const show = `ctx.events.on("button.pressed", async () => {
    const image = await ctx.camera.capture();
    await ctx.ui.render({ blocks: [{ type: "image", image }] });
    await ctx.audio.speak(image.id);
  });`;
  const a = await run(pack(show, { id: "com.test.a" }));
  beetle.press();
  await until(() => phone.spoken.length === 1);
  const block = host.snapshot().apps.find((x) => x.id === a)!.screen!.blocks[0] as any;
  assert.match(block.src, /^data:image\/png;base64,/);
  const b = (await host.installApp(pack("", { id: "com.test.b" }))).id;
  host.grant(b, "all");
  await assert.rejects(host.call(b, "ui.render", [{ blocks: [{ type: "image", image: { kind: "image", id: phone.spoken[0] } }] }]), /Not a valid image handle/);
  await host.shutdown();
});

test("apps read and change their own settings; the user's changes reach the app", async () => {
  const settings = [
    { key: "speak", type: "toggle", label: "Speak", default: true },
    { key: "lang", type: "choice", label: "Language", default: "en", options: [{ value: "en", label: "English" }, { value: "fr", label: "French" }] },
    { key: "name", type: "text", label: "Name", default: "" },
  ];
  const dataDir = tmp();
  const first = await rig({ dataDir });
  const id = await first.run(
    pack(
      `
      const codes = [];
      for (const f of [() => ctx.settings.get("missing"), () => ctx.settings.set("lang", "de"), () => ctx.settings.set("speak", "yes"), () => ctx.settings.set("missing", 1)]) {
        try { await f(); codes.push("ok"); } catch (e) { codes.push(e.code); }
      }
      ctx.events.on("settings.changed", (e) => ctx.audio.speak("changed " + e.key + "=" + e.value));
      await ctx.settings.set("name", "Ada");
      await ctx.audio.speak(JSON.stringify(await ctx.settings.all()) + " " + (await ctx.settings.get("lang")) + " " + codes.join());`,
      { settings, events: ["button.pressed", "settings.changed"] },
    ),
  );
  const { host, phone } = first;
  await until(() => phone.spoken.length === 2);
  assert.ok(phone.spoken.includes("changed name=Ada"));
  assert.ok(phone.spoken.includes('{"speak":true,"lang":"en","name":"Ada"} en INVALID_REQUEST,INVALID_REQUEST,INVALID_REQUEST,INVALID_REQUEST'));
  host.setSetting(id, "lang", "fr");
  host.setSetting(id, "lang", "fr"); // unchanged: no second event
  await until(() => phone.spoken.length === 3);
  assert.equal(phone.spoken[2], "changed lang=fr");
  assert.throws(() => host.setSetting(id, "lang", "de"), /not one of the options/);
  assert.throws(() => host.setSetting(id, "volume", 3), /not a setting/);
  await sleep(50);
  assert.equal(phone.spoken.length, 3);
  await host.shutdown();

  const second = await rig({ dataDir }); // persisted
  const values = () => Object.fromEntries(second.host.snapshot().apps[0].settings.map((x) => [x.key, x.value]));
  assert.deepEqual(values(), { speak: true, lang: "fr", name: "Ada" });
  // An update keeps values that are still valid and drops the rest.
  await second.host.installApp(pack("", { version: "1.0.1", settings: [settings[0], { ...settings[1], options: [{ value: "en", label: "English" }, { value: "es", label: "Spanish" }] }, settings[2]] }));
  assert.deepEqual(values(), { speak: true, lang: "en", name: "Ada" });
  await second.host.uninstallApp(id);
  await second.host.installApp(pack("", { settings }));
  assert.deepEqual(values(), { speak: true, lang: "en", name: "" });
  await second.host.shutdown();
});

// ----- persistence and the developer API ---------------------------------------------------------

test("installed apps and grants survive a restart; uninstall removes data", async () => {
  const dataDir = tmp();
  const first = await rig({ dataDir });
  const id = await first.run(pack(`await ctx.storage.set("k", 1);`));
  await until(() => first.host.storage.get(id, "k") === 1);
  await first.host.shutdown();

  const second = await rig({ dataDir });
  assert.equal(second.host.snapshot().apps[0].state, "Ready");
  assert.ok(second.host.permissions.has(id, "camera.capture"));
  assert.equal(second.host.storage.get(id, "k"), 1);
  await second.host.uninstallApp(id);
  assert.equal(second.host.snapshot().apps.length, 0);
  assert.equal(second.host.storage.get(id, "k"), undefined);
  assert.equal(second.host.permissions.has(id, "camera.capture"), false);
  await second.host.shutdown();
});

test("the simulator's HTTP API installs apps, presses buttons and refuses foreign origins", async () => {
  const sim = await startSimulator({ dataDir: tmp(), port: 0, latencyMs: 0 });
  const post = (path: string, body: BodyInit, headers: Record<string, string> = {}) => fetch(sim.url + path, { method: "POST", body, headers });
  const built = await buildApp(join(APPS, "look"));
  const r = (await (await post("/api/install?grant=all&start=1", new Uint8Array(built.bytes))).json()) as any;
  assert.equal(r.manifest.id, "com.localml.look");
  await post("/api/action", JSON.stringify({ action: "press", device: "phone_local", kind: "single" }));
  await until(() => sim.phone.spoken.length === 1);
  const state = (await (await fetch(sim.url + "/api/state")).json()) as any;
  assert.equal(state.host.apps[0].state, "Running");
  assert.equal(state.host.devices.length, 2);
  const foreign = await post("/api/action", JSON.stringify({ action: "emergency-stop" }), { origin: "https://evil.example" });
  assert.equal(foreign.status, 403);
  const bad = await post("/api/install", "garbage");
  assert.equal(bad.status, 400);
  await sim.close();
});

test("a Bugstore repository lists versions newest first, keeps older ones, and its index is signed", async () => {
  const { updateRepo, verifyIndex, signIndex, fingerprint, generateSigningKey, packApp, readPackage } = await import("@bugos/app-bundler");
  const { mkdtempSync, readFileSync, existsSync } = await import("node:fs");
  const { tmpdir } = await import("node:os");
  const { join } = await import("node:path");
  const { createHash } = await import("node:crypto");
  const dir = mkdtempSync(join(tmpdir(), "bugstore-"));
  const dev = generateSigningKey(), repo = generateSigningKey();
  const manifest = (version: string) => ({
    id: "com.test.store", name: "Store Test", description: "For the repository test.", version, sdkVersion: "0.1.0", entry: "main.js", author: "Tests",
    permissions: ["audio.speak"], events: [], requirements: { capabilities: [], ai: [] }, resources: { memoryMB: 16, backgroundExecution: false, networkAccess: false },
  });
  const pkg = (version: string, key = dev) => packApp({ "manifest.json": Buffer.from(JSON.stringify(manifest(version))), "main.js": Buffer.from("var __bugosApp = { default: {} };") }, key);

  updateRepo(dir, [{ bytes: pkg("1.0.0"), meta: { category: "Tools" } }], repo, { name: "Test repo" }, 1000);
  const index = updateRepo(dir, [{ bytes: pkg("1.10.0"), meta: { changes: "Better." } }, { bytes: pkg("1.2.0") }], repo, {}, 1000);
  assert.equal(index.name, "Test repo");
  assert.ok(index.updated > 1000, "every rewrite moves the index forward");
  const app = index.apps[0];
  assert.deepEqual(app.versions.map((v) => v.version), ["1.10.0", "1.2.0", "1.0.0"]);
  assert.equal(app.category, "Tools");
  assert.equal(app.versions[0].changes, "Better.");
  assert.equal(app.signer, dev.publicKey);

  const body = readFileSync(join(dir, "index.json"));
  const sig = JSON.parse(readFileSync(join(dir, "index.sig.json"), "utf8"));
  assert.equal(verifyIndex(body, sig), repo.publicKey);
  assert.equal(fingerprint(repo.publicKey).length, 64);
  assert.throws(() => verifyIndex(Buffer.concat([body, Buffer.from(" ")]), sig));
  assert.throws(() => verifyIndex(body, { ...signIndex(body, generateSigningKey()), publicKey: repo.publicKey }));

  const file = readFileSync(join(dir, app.versions[0].file));
  assert.equal(createHash("sha256").update(file).digest("hex"), app.versions[0].sha256);
  assert.equal(readPackage(file).manifest.version, "1.10.0");

  // The oldest version drops off, and nobody else can publish under an existing app.
  const trimmed = updateRepo(dir, [{ bytes: pkg("2.0.0") }], repo);
  assert.deepEqual(trimmed.apps[0].versions.map((v) => v.version), ["2.0.0", "1.10.0", "1.2.0"]);
  assert.throws(() => updateRepo(dir, [{ bytes: pkg("3.0.0", generateSigningKey()) }], repo), /different developer key/);
  assert.throws(() => updateRepo(dir, [{ bytes: packApp({ "manifest.json": Buffer.from(JSON.stringify(manifest("3.0.0"))), "main.js": Buffer.from("x") }) }], repo), /not signed/);
  assert.ok(existsSync(join(dir, "packages/com.test.store-2.0.0.bug")));
});

test("apps reach Bugstore only through a submission the organisation accepts", async () => {
  const { initOrg, submit, submissions, review, accept, reject, verifyIndex, generateSigningKey, packApp } = await import("@bugos/app-bundler");
  const { mkdtempSync, readFileSync, writeFileSync } = await import("node:fs");
  const { tmpdir } = await import("node:os");
  const { join } = await import("node:path");
  const dir = mkdtempSync(join(tmpdir(), "bugstore-org-"));
  const orgKey = generateSigningKey(), alice = generateSigningKey(), mallory = generateSigningKey();
  const pkg = (version: string, key: typeof alice | undefined, permissions = ["audio.speak"]) => packApp({
    "manifest.json": Buffer.from(JSON.stringify({
      id: "com.alice.notes", name: "Notes", description: "Notes.", version, sdkVersion: "0.1.0", entry: "main.js", author: "Alice",
      permissions, events: [], requirements: { capabilities: [], ai: [] }, resources: { memoryMB: 16, backgroundExecution: false, networkAccess: false },
    })),
    "main.js": Buffer.from("var __bugosApp = { default: {} };"),
  }, key);
  const index = () => JSON.parse(readFileSync(join(dir, "repo/index.json"), "utf8"));

  assert.throws(() => submit(dir, pkg("1.0.0", alice)), /no Bugstore organisation/);
  const org = initOrg(dir, orgKey);
  assert.equal(org.name, "Bugstore");
  assert.throws(() => initOrg(dir, generateSigningKey()), /different key/);
  assert.equal(index().name, "Bugstore");
  assert.equal(index().apps.length, 0);

  // Submitting publishes nothing.
  assert.throws(() => submit(dir, pkg("1.0.0", undefined)), /not signed/);
  const s = submit(dir, pkg("1.0.0", alice), { category: "Tools" });
  assert.equal(s.status, "pending");
  assert.equal(index().apps.length, 0);
  const first = review(dir, s.ref);
  assert.ok(first.newApp && first.newDeveloper);
  assert.deepEqual(first.blockers, []);

  // Only the organisation's key publishes, and the catalogue it writes carries that key's signature.
  assert.throws(() => accept(dir, s.ref, alice), /organisation's own key/);
  accept(dir, s.ref, orgKey);
  assert.equal(index().apps[0].versions[0].version, "1.0.0");
  assert.equal(index().apps[0].category, "Tools");
  assert.equal(verifyIndex(readFileSync(join(dir, "repo/index.json")), JSON.parse(readFileSync(join(dir, "repo/index.sig.json"), "utf8"))), orgKey.publicKey);
  assert.throws(() => accept(dir, s.ref, orgKey), /already accepted/);
  assert.throws(() => submit(dir, pkg("1.0.0", alice)), /already in Bugstore/);

  // An update is reviewed against what is published: new permissions are pointed out.
  const up = submit(dir, pkg("1.1.0", alice, ["audio.speak", "camera.capture"]), { changes: "Photos." });
  const second = review(dir, "com.alice.notes"); // the app id alone finds its pending submission
  assert.equal(second.published, "1.0.0");
  assert.ok(!second.newApp && !second.newDeveloper);
  assert.deepEqual(second.newPermissions, ["camera.capture"]);
  accept(dir, up.ref, orgKey);
  assert.deepEqual(index().apps[0].versions.map((v: { version: string }) => v.version), ["1.1.0", "1.0.0"]);

  // Someone else cannot take the app over, an old version cannot come back, and a package changed after submitting is caught.
  const hijack = submit(dir, pkg("2.0.0", mallory));
  assert.match(review(dir, hijack.ref).blockers.join(), /another developer key/);
  assert.throws(() => accept(dir, hijack.ref, orgKey), /cannot be accepted/);
  assert.equal(reject(dir, hijack.ref, "Not the owner").status, "rejected");
  const stale = submit(dir, pkg("1.0.5", alice));
  assert.match(review(dir, stale.ref).blockers.join(), /not newer/);
  const swapped = submit(dir, pkg("1.2.0", alice));
  writeFileSync(join(dir, "submissions", swapped.ref, "package.bug"), pkg("1.2.0", mallory));
  assert.match(review(dir, swapped.ref).blockers.join(), /no longer matches/);
  assert.equal(index().apps[0].versions[0].version, "1.1.0");
  assert.deepEqual(submissions(dir, "pending").map((x) => x.version), ["1.0.5", "1.2.0"]);
});

test("a pull request to the catalogue may only add a well-formed submission", async () => {
  const { initOrg, submit, accept, checkPull } = await import("@bugos/app-bundler");
  const { cpSync, writeFileSync, readFileSync, rmSync, symlinkSync, mkdirSync } = await import("node:fs");
  const orgKey = generateSigningKey(), alice = generateSigningKey(), mallory = generateSigningKey();
  const pkg = (version: string, key: ReturnType<typeof generateSigningKey>) => packApp({
    "manifest.json": Buffer.from(JSON.stringify({
      id: "com.alice.notes", name: "Notes", description: "Notes.", version, sdkVersion: "0.1.0", entry: "main.js", author: "Alice",
      permissions: ["audio.speak"], events: [], requirements: { capabilities: [], ai: [] }, resources: { memoryMB: 16, backgroundExecution: false, networkAccess: false },
    })),
    "main.js": Buffer.from("var __bugosApp = { default: {} };"),
  }, key);
  const base = tmp();
  initOrg(base, orgKey);
  accept(base, submit(base, pkg("1.0.0", alice)).ref, orgKey);
  // Each case starts from the catalogue as it stands and applies what a pull request would.
  const pull = (change: (dir: string) => void) => { const dir = tmp(); cpSync(base, dir, { recursive: true }); change(dir); return checkPull(base, dir); };
  const edit = (dir: string, ref: string, change: (s: Record<string, unknown>) => void) => {
    const file = join(dir, "submissions", ref, "submission.json"); const s = JSON.parse(readFileSync(file, "utf8")); change(s); writeFileSync(file, JSON.stringify(s));
  };

  const good = pull((d) => submit(d, pkg("1.1.0", alice), { changes: "Faster." }));
  assert.deepEqual(good.problems, []);
  assert.equal(good.reviews[0].submission.version, "1.1.0");
  assert.equal(good.reviews[0].published, "1.0.0");

  assert.match(pull(() => {}).problems.join(), /does not add a submission/);
  // Anything that is the organisation's stays the organisation's.
  assert.match(pull((d) => writeFileSync(join(d, "developers.json"), "{}")).problems.join(), /Changes developers\.json/);
  assert.match(pull((d) => rmSync(join(d, "repo/index.sig.json"))).problems.join(), /Removes repo\/index\.sig\.json/);
  assert.match(pull((d) => edit(d, "com.alice.notes-1.0.0", (s) => { s.changes = "x"; })).problems.join(), /Changes submissions\/com\.alice\.notes-1\.0\.0/);
  assert.match(pull((d) => { mkdirSync(join(d, ".github/workflows"), { recursive: true }); writeFileSync(join(d, ".github/workflows/x.yml"), ""); }).problems.join(), /Adds \.github/);
  assert.match(pull((d) => { submit(d, pkg("1.1.0", alice)); symlinkSync("/etc/hosts", join(d, "submissions/com.alice.notes-1.1.0/extra")); }).problems.join(), /Adds submissions/);
  // A developer cannot decide their own submission, take over an app, go backwards, or claim things the package does not say.
  assert.match(pull((d) => edit(d, submit(d, pkg("1.1.0", alice)).ref, (s) => { s.status = "accepted"; })).problems.join(), /must be pending/);
  assert.match(pull((d) => edit(d, submit(d, pkg("1.1.0", alice)).ref, (s) => { s.decided = 1; })).problems.join(), /cannot set: decided/);
  assert.match(pull((d) => submit(d, pkg("2.0.0", mallory))).problems.join(), /another developer key/);
  assert.match(pull((d) => submit(d, pkg("0.9.0", alice))).problems.join(), /not newer/);
  assert.match(pull((d) => edit(d, submit(d, pkg("1.1.0", alice)).ref, (s) => { s.developer = "Bugstore"; })).problems.join(), /different app or developer/);
  assert.match(pull((d) => edit(d, submit(d, pkg("2.0.0", mallory)).ref, (s) => { s.key = alice.publicKey; })).problems.join(), /no longer matches/);
  assert.match(pull((d) => { const ref = submit(d, pkg("1.1.0", alice)).ref; writeFileSync(join(d, "submissions", ref, "package.bug"), "not a package"); }).problems.join(), /com\.alice\.notes-1\.1\.0: /);
  assert.match(pull((d) => { const ref = submit(d, pkg("1.1.0", alice)).ref; rmSync(join(d, "submissions", ref, "package.bug")); }).problems.join(), /needs both/);
});

test("the SDK turns a web page into Markdown a model can read", async () => {
  const { htmlToMarkdown, parseToolCall } = await import("@bugos/sdk");
  const page = `<!doctype html><html><head><title>Aconcagua &amp; friends</title><style>p{color:red}</style></head><body>
    <nav><a href="/home">Home</a></nav><header><h1>Site name</h1></header>
    <main><h1>Aconcagua</h1><p>It is the <b>highest</b> mountain in the <a href="/wiki/Americas">Americas</a>,
    at 6,961&nbsp;metres.</p><ul><li>Range: Andes</li><li>First ascent: 1897</li></ul>
    <pre><code>height = 6961 &lt; 7000</code></pre><script>track("x")</script>
    <table><tr><td>Country</td><td>Argentina</td></tr></table><form><input name="q"></form></main>
    <footer>Copyright</footer></body></html>`;
  const { title, markdown } = htmlToMarkdown(page, "https://example.org/wiki/Aconcagua");
  assert.equal(title, "Aconcagua & friends");
  assert.equal(markdown, "# Aconcagua\n\nIt is the highest mountain in the [Americas](https://example.org/wiki/Americas), at 6,961 metres.\n\n- Range: Andes\n- First ascent: 1897\n\n```\nheight = 6961 < 7000\n```\n\nCountry | Argentina");
  assert.equal(htmlToMarkdown("<p>No body tag, <i>still</i> fine</p>").markdown, "No body tag, still fine");

  assert.deepEqual(parseToolCall('Sure!\n```json\n{"tool":"web_search","query":"a {b} \\"c\\""}\n```'), { tool: "web_search", args: { tool: "web_search", query: 'a {b} "c"' } });
  assert.equal(parseToolCall("The answer is {42}."), null);
  assert.equal(parseToolCall('{"tool": 5}'), null);
});

test("apps can run code in isolation and search the web through the user's search service", async () => {
  const { host, run, phone } = await rig({ searchUrl: "http://search.test:8888/" });
  const realFetch = globalThis.fetch;
  const fetched: string[] = [];
  globalThis.fetch = (async (url: URL | string) => {
    fetched.push(String(url));
    return new Response(JSON.stringify({ results: [{ title: "<b>Aconcagua</b>", url: "https://example.org/a", content: "Highest  peak\nin the Americas." }, { title: "", url: "https://example.org/b" }, { title: "Bad link", url: "javascript:alert(1)" }] }), { status: 200 });
  }) as typeof fetch;
  try {
    const out = async (body: string, over = {}) => { const n = phone.spoken.length; await run(pack(`const t = async (f) => { try { return JSON.stringify(await f()); } catch (e) { return e.code + ": " + e.message; } }; await ctx.audio.speak(await t(async () => { ${body} }));`, { id: "com.test.t" + Math.random().toString(36).slice(2, 8), ...over })); await until(() => phone.spoken.length > n); return phone.spoken.at(-1)!; };
    // Isolated code: a value comes back; nothing of the app, the host or Node is reachable; runaway code is stopped.
    assert.equal(await out(`return (await ctx.code.run("const a = [1, 2, 3]; a.reduce((x, y) => x + y) * 7")).result;`), '"42"');
    assert.equal(await out(`return (await ctx.code.run("[typeof require, typeof process, typeof fetch, typeof ctx, typeof globalThis.setTimeout].join()")).result;`), '"undefined,undefined,undefined,undefined,undefined"');
    assert.match(await out(`return await ctx.code.run("nope(");`), /^INVALID_REQUEST/);
    assert.match(await out(`return await ctx.code.run("for (;;) {}");`), /^(INVALID_REQUEST|TIMEOUT)/);

    // Search needs the network permission, is refused offline, and returns cleaned-up results only.
    const net = { permissions: ["audio.speak", "network"], resources: { memoryMB: 32, backgroundExecution: false, networkAccess: true } };
    assert.match(await out(`return await ctx.web.search("x");`), /^PERMISSION_DENIED/);
    assert.match(await out(`return await ctx.web.search("x");`, net), /^OFFLINE_REQUIRED/);
    host.ai.offlineMode = false;
    assert.equal(await out(`return await ctx.web.search("tallest mountain");`, net), '[{"title":"Aconcagua","url":"https://example.org/a","text":"Highest peak in the Americas."}]');
    assert.deepEqual(fetched, ["http://search.test:8888/search?format=json&q=tallest%20mountain"]);
    assert.ok(host.snapshot().activity.some((a: { kind: string; detail?: string }) => a.kind === "search" && a.detail === "tallest mountain"));
    // An app cannot use its own network access to reach this machine or the local network.
    assert.match(await out(`return await ctx.network.fetch("https://localhost/x");`, net), /^INVALID_REQUEST: Apps can only reach public websites/);
    assert.match(await out(`return await ctx.network.fetch("https://192.168.1.10/x");`, net), /^INVALID_REQUEST: Apps can only reach public websites/);
    host.searchUrl = undefined;
    assert.match(await out(`return await ctx.web.search("x");`, net), /^CAPABILITY_UNAVAILABLE: Web search is not set up/);
  } finally {
    globalThis.fetch = realFetch;
  }
});

test("Chat lets the chosen model search, read a page and calculate before it answers", async () => {
  const { host, run } = await rig({ searchUrl: "http://search.test:8888" });
  // A scripted model: it asks for tools in turn, then answers from what they returned.
  const asked: { model: string; prompt: string; system: string }[] = [];
  host.ai.registerBackend({
    id: "script",
    async run(model, _cap, input: any) {
      const prompt = String(input.prompt), system = String(input.system ?? "");
      asked.push({ model: model.id, prompt, system });
      const question = prompt.split("\n\nWhat you have found so far:")[0].split("\n").at(-1)!;
      if (question === "Title:") return { text: '"A Scripted Title."' };
      if (/vegetarian/.test(question) && !/remember\(/.test(prompt)) return { text: '{"tool":"remember","fact":"The user is vegetarian"}' };
      if (/give up/.test(question)) return { text: /web_search\(/.test(prompt) ? "answered after being helped" : "I do not have access to real-time information. I recommend searching the web." };
      if (!/tall/.test(question)) return { text: `plain answer to: ${question}` };
      if (!/Do not use another tool/.test(system)) {
        if (!/web_search\(/.test(prompt)) return { text: 'I should look that up.\n{"tool":"web_search","query":"Aconcagua height"}' };
        if (!/web_fetch\(/.test(prompt)) return { text: '{"tool":"web_fetch","url":"r1"}' };
        if (!/run_javascript\(/.test(prompt)) return { text: '{"tool":"run_javascript","code":"Math.round(6961 * 3.28084)"}' };
      }
      return { text: /6,961 metres/.test(prompt) && /returned:\n22838/.test(prompt) ? "Aconcagua is 6,961 metres, about 22,838 feet (example.org)." : "I could not find out." };
    },
  });
  host.ai.registerModel({ id: "script-1", name: "Scripted", version: "1", capabilities: ["text.chat"], backend: "script", offline: true, license: "x" });
  const id = await run((await buildApp(join(APPS, "chat"))).bytes);
  const screen = () => host.snapshot().apps.find((a) => a.id === id)!.screen!;
  const block = (type: string) => screen().blocks.find((b) => b.type === type) as any;
  const messages = () => ((block("messages")?.items ?? []) as any[]).filter((m) => !m.pending && !m.streaming) as { role: string; text: string; note?: string; sources?: unknown; actions?: unknown; attachments?: any[] }[];
  const texts = () => screen().blocks.map((b) => (b.type === "text" ? b.text : "")).join();
  const say = async (text: string) => { const n = messages().length; await host.uiAction(id, "say", text); await until(() => messages().length === n + 2 && !block("input").busy, `an answer to "${text}"`); };

  await until(() => !!block("input"));
  assert.deepEqual(block("choice").options.map((o: { label: string }) => o.label), ["BugOS Mock Models", "Scripted"]);
  await assert.rejects(host.uiAction(id, "say", "   "), /Nothing to send/);

  // The first model answers by default; picking another switches, and earlier turns go along.
  // A new chat offers things to try; tapping one sends it. The model can only be picked before the first message.
  assert.equal(screen().title, "New chat");
  assert.equal(block("list").items.length, 4);
  await host.uiAction(id, "model", "1");
  await until(() => block("choice").value === "1");
  await host.uiAction(id, "model", "0");
  await until(() => block("choice").value === "0");
  // The answer is shown while it is being written, then replaced by the finished one.
  await host.uiAction(id, "say", "hello");
  await until(() => (block("messages")?.items ?? []).some((m: any) => m.streaming && /^\(mock model\)/.test(m.text)), "a streamed part of the answer");
  await until(() => messages().length === 2 && !block("input").busy);
  assert.equal(messages()[1].note, "BugOS Mock Models");
  assert.deepEqual(messages()[1].actions, [{ id: "retry", label: "Try again" }]);
  assert.equal(block("choice"), undefined);
  await host.uiAction(id, "chats");
  await until(() => screen().title === "Chats");
  assert.equal(screen().back, "close");
  await host.uiAction(id, "close");
  await until(() => screen().title !== "Chats");
  // Picking another model: start a new chat, pick, and say something.
  await host.uiAction(id, "new");
  await until(() => !!block("choice"));
  await host.uiAction(id, "model", "1");
  await until(() => block("choice").value === "1");
  await say("hello again");
  await until(() => screen().title === "A Scripted Title");
  asked.length = 0;
  await say("what is two plus two?");
  assert.equal(messages()[3].text, "plain answer to: User: what is two plus two?");
  assert.equal(messages()[3].note, "Scripted"); // it knew, so it used no tool
  assert.match(asked[0].prompt, /Conversation so far:\nUser: hello again\nAssistant: /);
  assert.match(asked[0].system, /"tool":"web_search".*\n.*"tool":"web_fetch".*\n.*"tool":"run_javascript".*\n.*"tool":"remember"/);

  const realFetch = globalThis.fetch;
  const fetched: string[] = [];
  globalThis.fetch = (async (url: URL | string) => {
    fetched.push(String(url));
    if (String(url).startsWith("http://search.test")) return new Response(JSON.stringify({ results: [{ title: "Aconcagua", url: "https://example.org/aconcagua", content: "Mountain in Argentina." }] }), { status: 200 });
    return new Response("<html><head><title>Aconcagua facts</title></head><body><nav>menu</nav><article><h1>Aconcagua</h1><p>It stands 6,961 metres tall.</p></article></body></html>", { status: 200 });
  }) as typeof fetch;
  try {
    // Offline mode: the model asks to search, is told it cannot, and the user is told why.
    await say("how tall is Aconcagua?");
    assert.deepEqual(fetched, []);
    assert.match(texts(), /offline mode is on/);
    assert.equal(messages().at(-1)!.text, "I could not find out.");

    // Allowed: search, then read the page it picked, then calculate, then answer with its sources.
    host.ai.offlineMode = false;
    await say("how tall is Aconcagua in feet?");
    assert.deepEqual(fetched, ["http://search.test:8888/search?format=json&q=Aconcagua%20height", "https://example.org/aconcagua"]);
    assert.equal(messages().at(-1)!.text, "Aconcagua is 6,961 metres, about 22,838 feet (example.org).");
    assert.equal(messages().at(-1)!.note, "Scripted · searched the web · read 1 page · ran a calculation");
    assert.deepEqual(messages().at(-1)!.sources, [{ title: "Aconcagua", url: "https://example.org/aconcagua" }]);
    assert.match(asked.at(-1)!.prompt, /web_search\(Aconcagua height\) returned:\nr1: Aconcagua \(example\.org\)\nMountain in Argentina\.\n\nweb_fetch\(r1\) returned:\nAconcagua facts\n# Aconcagua\n\nIt stands 6,961 metres tall\./);

    // A model that says it cannot know, instead of searching, has the search done for it and then answers.
    const before = fetched.length;
    await say("give up on the tall tale");
    assert.equal(fetched[before], "http://search.test:8888/search?format=json&q=give%20up%20on%20the%20tall%20tale");
    assert.equal(messages().at(-1)!.text, "answered after being helped");
    assert.equal(messages().at(-1)!.note, "Scripted · searched the web");

    // With web search switched off in Chat's settings the model is not offered it at all.
    host.setSetting(id, "web", false);
    asked.length = 0;
    await say("and how tall is K2?");
    assert.doesNotMatch(asked[0].system, /web_search/);
    assert.match(asked[0].system, /run_javascript/);
    assert.equal(fetched.length, 3);
  } finally {
    globalThis.fetch = realFetch;
  }

  // The conversation is kept across a restart, and "New chat" clears it.
  const before = messages().length;
  await host.stopApp(id);
  await host.startApp(id);
  await until(() => messages().length === before);
  await host.uiAction(id, "new");
  await until(() => !block("messages"));

  // Memory: the model saves a fact it is told, the user's own "remember that" is kept word for word,
  // and both are given to the model in a different conversation.
  await say("I am vegetarian by the way");
  assert.match(messages().at(-1)!.note!, /saved to memory/);
  await say("remember that my dog is called Biscuit");
  assert.match(messages().at(-1)!.note!, /saved to memory/);
  await host.uiAction(id, "new");
  await until(() => !block("messages"));
  asked.length = 0;
  await say("what should I cook?");
  assert.match(asked[0].system, /What you know about the user:\n- The user is vegetarian\n- my dog is called Biscuit/);
  await host.uiAction(id, "chats");
  await until(() => screen().title === "Chats");
  const lists = () => screen().blocks.filter((b) => b.type === "list") as any[];
  assert.equal(lists()[0].items[0].subtitle, "2 things remembered about you");
  await host.uiAction(id, "memory");
  await until(() => screen().title === "Memory");
  assert.deepEqual(lists()[0].items.map((i: any) => [i.title, i.remove]), [["The user is vegetarian", "forget:0"], ["my dog is called Biscuit", "forget:1"]]);
  await host.uiAction(id, "forget:0");
  await until(() => lists()[0].items.length === 1);
  await host.uiAction(id, "chats"); // back

  // Conversations: each is listed with its own title, opens with its own messages, and can be deleted.
  await until(() => screen().title === "Chats");
  const chats = () => lists()[1].items as { title: string; id: string; remove: string; subtitle?: string }[];
  assert.equal(chats().length, 4);
  assert.equal(chats()[0].subtitle, "Open now");
  const other = chats().find((c) => c.title === "hello")!;
  await host.uiAction(id, other.id);
  await until(() => screen().title === "hello");
  assert.deepEqual(messages().map((m) => m.text).slice(0, 1), ["hello"]);
  await host.uiAction(id, "chats");
  await until(() => screen().title === "Chats");
  await host.uiAction(id, other.remove);
  await until(() => chats().length === 3);
  await host.uiAction(id, "new");
  await until(() => screen().title === "New chat");

  // Attachments: a text file is given to the model as text, a photo as what a vision model sees in it.
  const attach = async (text: string, files: { name: string; bytes: Buffer }[]) => { const n = messages().length; await host.uiAction(id, "say", text, files); await until(() => messages().length === n + 2 && !block("input").busy, "an answer about an attachment"); };
  asked.length = 0;
  await attach("when is the launch?", [{ name: "notes.txt", bytes: Buffer.from("The launch is on Friday.") }]);
  assert.match(asked[0].prompt, /\[Attached file "notes\.txt"\]\nThe launch is on Friday\.\n\[End of file\]\n\nwhen is the launch\?/);
  assert.deepEqual(messages().at(-2)!.attachments, [{ name: "notes.txt" }]);
  asked.length = 0;
  const png = Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==", "base64");
  await attach("", [{ name: "photo.png", bytes: png }]);
  assert.equal(messages().at(-2)!.text, "What is in this photo?");
  assert.match(messages().at(-2)!.attachments![0].src, /^data:image\/png;base64,/);
  assert.match(asked.find((a) => /Attached photo/.test(a.prompt))!.prompt, /\[Attached photo "photo\.png"\. A vision model describes it: .+\]/);
  await assert.rejects(host.uiAction(id, "say", "x", [{ name: "a.bin", bytes: Buffer.from([0, 1, 2, 255, 254]) }]), /not a photo or a text file/);
  await assert.rejects(host.uiAction(id, "say", "x", Array(5).fill({ name: "a.txt", bytes: Buffer.from("a") })), /At most 4/);
});
