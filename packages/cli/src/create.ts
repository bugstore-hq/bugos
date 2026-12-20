#!/usr/bin/env node
// create-bugos-app — scaffold a new BugOS app.
import { existsSync, mkdirSync, writeFileSync } from "node:fs";
import { join, resolve, basename } from "node:path";
import { SDK_VERSION } from "@bugos/protocol";

const name = process.argv[2];
if (!name || name.startsWith("-")) {
  console.error("Usage: create-bugos-app <folder>");
  process.exit(1);
}
const dir = resolve(name);
if (existsSync(dir)) {
  console.error(`create-bugos-app: ${name} already exists`);
  process.exit(1);
}
const slug = basename(dir).toLowerCase().replace(/[^a-z0-9]+/g, "-").replace(/^-+|-+$/g, "") || "app";
const title = slug.split("-").map((w) => w[0].toUpperCase() + w.slice(1)).join(" ").slice(0, 40);

const manifest = {
  id: `com.example.${slug.replace(/^[^a-z]+/, "") || "app"}`,
  name: title,
  description: "Describes what the camera sees when you press the button.",
  version: "0.1.0",
  sdkVersion: SDK_VERSION,
  entry: "main.js",
  author: "You",
  permissions: ["camera.capture", "ai.vision", "audio.speak"],
  events: ["button.pressed"],
  requirements: { capabilities: ["camera.capture"], ai: ["vision.analyze"] },
  resources: { memoryMB: 32, backgroundExecution: false, networkAccess: false },
  icon: { symbol: "spark", color: "#C6F36B" },
};

const main = `import { defineApp } from "@bugos/sdk";
import type { AppContext, Block } from "@bugos/sdk";

// The app's own screen: a viewfinder, whatever it has to say, and the action button.
function show(ctx: AppContext, ...blocks: Block[]) {
  return ctx.ui.render({ blocks: [{ type: "camera" }, ...blocks, { type: "trigger", hints: ["Tap to describe"] }] });
}

// Runs on any device with a camera: a Beetle, or the phone itself.
export default defineApp({
  async onStart(ctx) {
    await show(ctx, { type: "text", text: "Point the camera at something and tap the button." });
    ctx.events.on("button.pressed", async () => {
      await show(ctx, { type: "status", text: "Looking…", busy: true });
      const image = await ctx.camera.capture();
      const result = await ctx.ai.vision.analyze({ image, prompt: "Describe the object in front of me." });
      await show(ctx, { type: "text", text: result.text, style: "result" });
      await ctx.audio.speak(result.text);
    });
  },
  onStop(ctx) {
    ctx.log("Application stopped");
  },
});
`;

mkdirSync(join(dir, "src"), { recursive: true });
writeFileSync(join(dir, "manifest.json"), JSON.stringify(manifest, null, 2) + "\n");
writeFileSync(join(dir, "src", "main.ts"), main);
writeFileSync(
  join(dir, "package.json"),
  JSON.stringify({ name: `bugos-app-${slug}`, private: true, version: "0.1.0", type: "module", scripts: { dev: "bugos dev", build: "bugos build", deploy: "bugos deploy" }, dependencies: { "@bugos/sdk": SDK_VERSION } }, null, 2) + "\n",
);
writeFileSync(join(dir, ".gitignore"), "node_modules/\ndist/\n.bugos/\n");
console.log(`Created ${name}

  cd ${name}
  bugos dev        run it in the simulator, reloading on every change
  bugos build      package it as a .bug file
  bugos deploy     install it on a running BugOS host
`);
