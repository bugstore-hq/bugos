#!/usr/bin/env node
// bugos — build, simulate and deploy BugOS apps.
import { existsSync, mkdirSync, readFileSync, statSync, writeFileSync, watch } from "node:fs";
import { join, resolve } from "node:path";
import { tmpdir } from "node:os";

const ANDROID_PACKAGE = "dev.localml.bugos";
const REPO_PORT = 8787;
import { accept, checkPull, initOrg, readOrg, readPackage, reject, review, submissions, submit, validateManifest } from "@bugos/app-bundler";
import type { Review } from "@bugos/app-bundler";
import { buildApp } from "@bugos/app-bundler/build";
import { startSimulator } from "@bugos/simulator";
import { DEFAULT_PORT, api, devKey, hostUrl, loadPackage, parseArgs, repoKey, storeDir } from "./shared.ts";

const HELP = `bugos — build, simulate and deploy BugOS apps

  bugos dev                 Build this app, run it in the simulator and reload on changes
  bugos simulate [apps…]    Run the simulator with the given app folders or .bug files
  bugos build               Bundle this app into dist/<id>-<version>.bug
  bugos validate [path]     Check an app folder or .bug file
  bugos deploy [path]       Install this app on a running BugOS host
  bugos push [path]         Build this app and update it on a phone running Bug, over USB (adb)
  bugos submit [path]       Submit this app to Bugstore for review

  bugos store init          Create the Bugstore organisation (its folder and signing key)
  bugos store review        Show the submissions waiting for a decision
  bugos store accept <s…>   Publish submissions into the catalogue (or --all)
  bugos store reject <s> --reason "…"
  bugos store status        What is published, and what is waiting
  bugos store check --against <dir>
                            Judge a pull request: --store is the catalogue with it applied, --against without
  bugos store serve         Serve the published catalogue for testing (default port ${REPO_PORT})

  bugos devices             List devices on a running host
  bugos logs                Follow logs from a running host

Options
  --port <n>                Port for the simulator (default ${DEFAULT_PORT})
  --host <url>              Host to talk to for deploy, devices and logs
  --store <dir>             The Bugstore organisation's folder (default: the nearest bug-store/registry)
  --llm <url> --model <m>   Use a local OpenAI-compatible model server instead of mock inference
                            (for example --llm http://localhost:11434/v1 --model gemma3)
  --search <url>            A SearXNG server for apps that search the web (JSON output must be on)
  --speak                   Speak app output aloud (macOS)
`;

const { flags, positional } = parseArgs(process.argv.slice(2));
const [command = "help", ...rest] = positional;
const cwd = process.cwd();

function simOptions() {
  const llm = typeof flags.llm === "string" ? { endpoint: flags.llm, model: typeof flags.model === "string" ? flags.model : "default" } : undefined;
  mkdirSync(join(cwd, ".bugos", "host"), { recursive: true });
  return { dataDir: join(cwd, ".bugos", "host"), port: Number(flags.port ?? DEFAULT_PORT), llm, speakAloud: flags.speak === true, searchUrl: typeof flags.search === "string" ? flags.search : undefined, trustedKeys: [devKey(cwd).publicKey] };
}

function printReview(r: Review) {
  const s = r.submission;
  console.log(`${s.ref}`);
  console.log(`  ${s.name} ${s.version} by ${s.developer}  ·  ${s.category}  ·  ${Math.ceil(r.size / 1024)} KB`);
  console.log(`  ${r.newApp ? "New app" : `Update from ${r.published}`}${r.newDeveloper ? "  ·  first submission from this developer key" : ""}`);
  console.log(`  Permissions: ${r.permissions.join(", ") || "none"}${!r.newApp && r.newPermissions.length ? `  (new: ${r.newPermissions.join(", ")})` : ""}`);
  if (s.changes) console.log(`  Changes: ${s.changes}`);
}

function printLog(e: { ts: number; level: string; source: string; message: string }) {
  console.log(`${new Date(e.ts).toLocaleTimeString()} ${e.level.padEnd(5)} ${e.source}: ${e.message}`);
}

async function main() {
  switch (command) {
    case "simulate": {
      const sim = await startSimulator(simOptions());
      for (const path of rest) {
        const manifest = await sim.host.installApp(await loadPackage(path, cwd));
        sim.host.grant(manifest.id, "all"); // the simulator is a developer tool; a phone would prompt
      }
      sim.host.on("log", printLog);
      console.log(`BugOS simulator running at ${sim.url}`);
      console.log(`Inference: ${flags.llm ? `${flags.model ?? "default"} at ${flags.llm}` : "mock (pass --llm and --model to use a local model server)"}`);
      break;
    }

    case "dev": {
      const sim = await startSimulator(simOptions());
      sim.host.on("log", printLog);
      const load = async () => {
        const built = await buildApp(cwd, devKey(cwd));
        const manifest = await sim.host.installApp(built.bytes);
        sim.host.grant(manifest.id, "all");
        sim.host.setActiveApp(manifest.id);
        await sim.host.startApp(manifest.id);
      };
      await load();
      console.log(`BugOS simulator running at ${sim.url} — watching for changes`);
      let timer: NodeJS.Timeout | undefined;
      const onChange = () => {
        clearTimeout(timer);
        timer = setTimeout(() => load().catch((e) => console.error(`Build failed: ${e.message}`)), 150);
      };
      if (existsSync(join(cwd, "src"))) watch(join(cwd, "src"), { recursive: true }, onChange);
      watch(join(cwd, "manifest.json"), onChange);
      break;
    }

    case "build": {
      const built = await buildApp(cwd, devKey(cwd));
      mkdirSync(join(cwd, "dist"), { recursive: true });
      writeFileSync(join(cwd, "dist", built.fileName), built.bytes);
      console.log(`Built dist/${built.fileName} (${built.bytes.length} bytes, signed with your developer key)`);
      break;
    }

    case "push": {
      // Leaves the package in Bug's inbox on the phone; Bug checks and installs it like any other.
      const { execFileSync } = await import("node:child_process");
      const target = resolve(rest[0] ?? cwd);
      const bytes = target.endsWith(".bug") ? readFileSync(target) : (await buildApp(target, devKey(target))).bytes;
      const manifest = readPackage(bytes).manifest;
      const local = join(tmpdir(), `${manifest.id}-${manifest.version}.bug`);
      writeFileSync(local, bytes);
      const adb = (...args: string[]) => execFileSync("adb", args, { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] });
      const inbox = `/sdcard/Android/data/${ANDROID_PACKAGE}/files/inbox`;
      try {
        adb("shell", "mkdir", "-p", inbox);
        // Under a temporary name first, so Bug never reads half a file.
        adb("push", local, `${inbox}/${manifest.id}.part`);
        adb("shell", "mv", `${inbox}/${manifest.id}.part`, `${inbox}/${manifest.id}.bug`);
        adb("shell", "am", "start", "-n", `${ANDROID_PACKAGE}/.MainActivity`); // Bug installs what is waiting when it comes to the front
      } catch (e) {
        throw new Error(`Could not reach a phone over adb: ${String((e as { stderr?: string }).stderr ?? (e as Error).message).trim()}`);
      }
      console.log(`Sent ${manifest.name} ${manifest.version} to the phone. Bug installs it at once if it is open, otherwise the next time it opens.`);
      break;
    }

    case "submit": {
      // The developer's side: hand a signed package to Bugstore for review.
      const dir = storeDir(cwd, flags);
      const p = resolve(rest[0] ?? cwd);
      const metaFile = join(p, "store.json"); // category and release notes, kept beside the manifest
      const s = submit(dir, await loadPackage(p, cwd), existsSync(metaFile) ? JSON.parse(readFileSync(metaFile, "utf8")) : {});
      console.log(`Submitted ${s.name} ${s.version} to Bugstore. It is published once the organisation accepts it.`);
      break;
    }

    case "store": {
      // The organisation's side.
      const [action, ref] = rest;
      const dir = storeDir(cwd, flags);
      const key = () => repoKey(cwd); // only the organisation's own actions touch its key
      switch (action) {
        case "init": {
          const org = initOrg(dir, key(), typeof flags.description === "string" ? flags.description : undefined);
          console.log(`${org.name} organisation ready in ${dir}`);
          console.log(`Key fingerprint: ${org.fingerprint}`);
          break;
        }
        case "review": {
          const waiting = submissions(dir, "pending");
          if (!waiting.length) { console.log("Nothing is waiting for review."); break; }
          for (const s of waiting) {
            const r = review(dir, s.ref);
            printReview(r);
            for (const b of r.blockers) console.log(`  Cannot accept: ${b}`);
          }
          break;
        }
        case "accept": {
          const refs = ref === "--all" || flags.all === true ? submissions(dir, "pending").map((s) => s.ref) : rest.slice(1);
          if (!refs.length) throw new Error("Usage: bugos store accept <submission…> | --all");
          for (const r of refs) { const s = accept(dir, r, key()); console.log(`Published ${s.name} ${s.version}`); }
          break;
        }
        case "check": {
          // Run by the catalogue's repository on every pull request. Reads both folders as data; needs no key.
          if (typeof flags.against !== "string") throw new Error("Usage: bugos store check --store <catalogue with the pull request> --against <catalogue without it>");
          const result = checkPull(resolve(flags.against), dir);
          for (const r of result.reviews) printReview(r);
          if (result.problems.length) {
            for (const p of result.problems) console.log(`Cannot accept: ${p}`);
            process.exitCode = 1;
          } else console.log("Ready for the organisation to review.");
          break;
        }
        case "reject": {
          if (!ref || typeof flags.reason !== "string") throw new Error('Usage: bugos store reject <submission> --reason "why"');
          const s = reject(dir, ref, flags.reason);
          console.log(`Rejected ${s.name} ${s.version}: ${s.reason}`);
          break;
        }
        case "status": {
          const org = readOrg(dir);
          const index = JSON.parse(readFileSync(join(dir, "repo", "index.json"), "utf8"));
          console.log(`${org.name}  ·  key fingerprint ${org.fingerprint}`);
          console.log(`Published: ${index.apps.length} app${index.apps.length === 1 ? "" : "s"}`);
          for (const a of index.apps) console.log(`  ${a.name.padEnd(14)} ${a.versions.map((v: { version: string }) => v.version).join(", ")}  ·  ${a.author}`);
          console.log(`Waiting for review: ${submissions(dir, "pending").length}`);
          break;
        }
        case "serve": {
          const repo = join(dir, "repo");
          const { createServer } = await import("node:http");
          const port = Number(flags.port ?? REPO_PORT);
          createServer((req, res) => {
            const path = decodeURIComponent((req.url ?? "/").split("?")[0]);
            const file = resolve(join(repo, path));
            // Only the published catalogue, never submissions or anything else.
            if (!file.startsWith(repo + "/") || !existsSync(file) || !statSync(file).isFile()) { res.writeHead(404).end("Not found"); return; }
            res.writeHead(200, { "content-type": file.endsWith(".json") ? "application/json" : "application/octet-stream", "cache-control": "no-store" }).end(readFileSync(file));
          }).listen(port, "127.0.0.1", () => console.log(`Serving the Bugstore catalogue at http://127.0.0.1:${port} (this computer only)`));
          break;
        }
        default:
          throw new Error("Usage: bugos store init | review | check --against <dir> | accept <submission…> | reject <submission> --reason … | status | serve");
      }
      break;
    }

    case "validate": {
      const target = resolve(rest[0] ?? cwd);
      if (target.endsWith(".bug")) {
        const pkg = readPackage(readFileSync(target));
        console.log(`Valid package: ${pkg.manifest.name} ${pkg.manifest.version} (${pkg.signer ? "signed" : "unsigned"})`);
      } else {
        const problems = validateManifest(JSON.parse(readFileSync(join(target, "manifest.json"), "utf8")));
        if (problems.length) throw new Error(`manifest.json has problems:\n  - ${problems.join("\n  - ")}`);
        await buildApp(target);
        console.log("Valid: manifest and bundle are OK");
      }
      break;
    }

    case "deploy": {
      const bytes = await loadPackage(rest[0] ?? cwd, cwd);
      const base = hostUrl(flags);
      const r = await api(base, "/api/install?grant=all&start=1", { method: "POST", body: new Uint8Array(bytes) });
      console.log(`Installed and started ${r.manifest.name} ${r.manifest.version} on ${base}`);
      break;
    }

    case "devices": {
      const { host } = await api(hostUrl(flags), "/api/state");
      for (const d of host.devices) {
        const caps = Object.entries(d.capabilities as Record<string, { available: boolean }>).filter(([, c]) => c.available).map(([k]) => k);
        console.log(`${d.deviceId.padEnd(14)} ${d.name.padEnd(12)} ${d.deviceType.padEnd(9)} ${d.connected ? "connected   " : "disconnected"} ${String(d.battery.level).padStart(3)}%  ${caps.join(", ")}`);
      }
      break;
    }

    case "logs": {
      const base = hostUrl(flags);
      const res = await fetch(`${base}/api/stream?backlog`).catch(() => {
        throw new Error(`No BugOS host is running at ${base}.`);
      });
      let buffer = "";
      for await (const chunk of res.body!.pipeThrough(new TextDecoderStream())) {
        buffer += chunk;
        let i;
        while ((i = buffer.indexOf("\n\n")) >= 0) {
          const msg = JSON.parse(buffer.slice(6, i));
          buffer = buffer.slice(i + 2);
          if (msg.type === "log") printLog(msg.entry);
        }
      }
      break;
    }

    case "publish":
      throw new Error("Apps are published by the Bugstore organisation, not by developers. Send yours for review with `bugos submit`.");

    default:
      console.log(HELP);
  }
}

main().catch((e) => {
  console.error(`bugos: ${e.message}`);
  process.exit(1);
});
