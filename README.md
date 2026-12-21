# BugOS

> An operating environment for local AI apps that can see and hear the physical world.

BugOS runs AI apps on a phone, on-device and offline. Apps are small TypeScript plugins that ask for capabilities (a camera, a microphone, a speaker, a vision model) and BugOS supplies them from whatever hardware is available: the phone's own sensors, a Beetle wearable, or any other device that speaks the Device Protocol.

The full requirements are in `docs/PRD.md`, which is kept out of the public repository.

## Try it

Needs Node 24 or later.

```bash
npm install
```

```bash
npm run simulate
```

Open http://localhost:4780. You get a simulated Beetle, a simulated phone, and the three first-party apps. Press the Beetle's button, or the phone's own button with the Beetle disconnected: the same app runs either way.

Inference is mocked by default. To use a real local model, point the simulator at any OpenAI-compatible server on this machine, for example Ollama:

```bash
node packages/cli/src/bin.ts simulate apps/look apps/translate apps/explore --llm http://localhost:11434/v1 --model gemma3n:e2b
```

Run the tests:

```bash
npm test
```

## Write an app

```bash
npx create-bugos-app examples/my-app
```

```bash
npm install
```

Then, inside the new folder, `npx bugos dev` builds it, runs it in the simulator and reloads on every change.

```typescript
import { defineApp } from "@bugos/sdk";

export default defineApp({
  async onStart(ctx) {
    ctx.events.on("button.pressed", async () => {
      const image = await ctx.camera.capture();
      const result = await ctx.ai.vision.analyze({ image, prompt: "Describe the object in front of me." });
      await ctx.audio.speak(result.text);
    });
  },
});
```

This app never mentions a device. BugOS picks one for each call, in this order:

1. the device the app names (`ctx.camera.capture({ device })`),
2. the device the user just used (press the Beetle, capture from the Beetle; press the phone, capture from the phone),
3. any connected wearable,
4. the phone.

Speech goes to the same device if it has a speaker, otherwise to the phone.

| Command | What it does |
|---|---|
| `bugos dev` | Build, run in the simulator, reload on change |
| `bugos simulate [apps…]` | Run the simulator with app folders or `.bug` files |
| `bugos build` | Bundle and sign `dist/<id>-<version>.bug` |
| `bugos validate [path]` | Check an app folder or `.bug` file |
| `bugos deploy` | Install on a running host |
| `bugos devices` / `bugos logs` | Inspect a running host |

`@bugos/sdk` and the CLI are not published to npm. An app can live in any folder: build, submit and push it by path from this workspace (`node packages/cli/src/bin.ts submit ../my-app`), and the tools supply the SDK. For editor type hints and `bugos dev`, keep it under `apps/` or `examples/` here.

### Tools for models: web search, pages and code

Any app can let a model look things up or calculate before it answers. The SDK ships the pieces, and
`apps/chat` is a complete app built from them.

```ts
import { chatWithTools, webTools, codeTool } from "@bugos/sdk";

const sources = [];
const reply = await chatWithTools(ctx, {
  prompt: "How tall is Aconcagua in feet?",
  tools: [...webTools(ctx, sources), codeTool(ctx)],
  onStep: (tool, input) => ctx.log(tool, input),
});
// reply.text, reply.steps (what it did), sources (the pages it was shown)
```

| Piece | What it does |
| --- | --- |
| `chatWithTools` | A chat turn in which the model may call tools, up to `maxRounds` times (default 4). Tools are described in the prompt, so it works with every model BugOS can chat with. |
| `webTools` | `web_search` and `web_fetch`. Results reach the model as short references (`r1`) rather than long addresses. |
| `codeTool` | `run_javascript`, backed by `ctx.code.run`. |
| `readPage`, `htmlToMarkdown` | Fetch a page and turn its main content into Markdown a model can read. |
| `ctx.web.search(query)` | Searches through the SearXNG server the user set in Settings → Web search (simulator: `--search <url>`). Needs `network`; refused in offline mode. BugOS has no search service of its own. |
| `ctx.code.run(source)` | Runs JavaScript in a fresh engine with no network, files, timers or BugOS APIs, a 16 MB heap and a 3 second limit. On Android this is the system's JavaScript sandbox (V8 in a separate process); where a device lacks it, an in-process QuickJS engine. |
| `ctx.network.fetch` | Public `https` sites only; addresses on the device or local network are refused. |

Screens gained two blocks for this kind of app: `messages` (a conversation) and `input` (a box to type in;
sending arrives as `ui.action` with the text as its value).

### Screens with more than one page, conversations and attachments

A screen can carry a `toolbar` (up to three header buttons), a `back` action id (going back then stays inside
the app, for its own inner pages), list rows that can be tapped (`id`), show a note (`trailing`) or be deleted
(`remove`, which the host asks the user to tap twice), and a `messages` block whose assistant messages are
drawn as Markdown with `sources` the user can open, small `actions` under them and a `pending` state.

An `input` with `attach: true` lets the user add up to four photos or text files. They arrive on the same
`ui.action` as `attachments`: a photo as an image handle (pass it to `ctx.ai.vision.analyze`, or show it in a
message), a text file as its text (first 20,000 characters). Other kinds of file are refused by the host.
`apps/chat` uses all of this: separate conversations with titles, a memory the user can see and delete,
attachments, and Try again.

`chatWithTools` also takes `question`: if the model replies that it cannot know instead of calling
`web_search`, the SDK searches for the question once on its behalf.

Optional on-device search (SearXNG as a runtime) is described in `runtimes/search/README.md`.

## What is built

| Area | Status |
|---|---|
| Device Protocol, capability model (`packages/protocol`) | Working, JSON encoding |
| Core services: device manager, hardware abstraction, event bus, permissions, app manager, storage, AI engine with queue (`packages/host`) | Working |
| Plugin runtime with memory and execution limits (`packages/host`) | Working; see the security note |
| SDK, `.bug` packaging with Ed25519 signatures, CLI, scaffolder | Working |
| Simulator with Beetle and phone, web UI, optional webcam as phone camera | Working |
| Look, Translate, Explore (`apps/`) | Working |
| AI backends | Mock, and any local OpenAI-compatible server. Speech-to-text is mock only |
| Android host app (`android/`) | Builds and runs the same `.bug` apps on the phone's own camera, microphone and speaker; see below for what is missing |
| ESP32-S3 firmware (`firmware/`), hardware (`hardware/`) | Not started |
| Bug Store (`bug-store/`), Context Engine, Memory Service | Not started (post-MVP) |

The TypeScript host is a reference implementation: it defines and tests the behaviour the Android host reproduces, and it is what the simulator and `bugos dev` run on.

## Android host

`android/` is a Gradle project with two modules:

- `core` is plain Kotlin with no Android dependency: package verification, permissions, event bus, device routing, storage, the AI queue and the QuickJS plugin runtime. Its tests run on a desktop JVM and load the real Look, Translate and Explore packages built by the TypeScript bundler.
- `app` is the phone app, shown to users as **Bug**. It is laid out like a phone OS rather than a single app:
  - **Home screen**: a grid of installed apps over a wallpaper, with the system apps (Models, Privacy, Settings) in a dock. Long-press an app for its menu.
  - **Apps open full-screen.** An app describes its screen as a list of blocks (`ctx.ui.render`) and the system draws them natively; no app code runs in the UI.
  - **Setup per app**, generated from the package: what it does (`setup.highlights`), what it may use (permissions), and which models it needs (`requirements.ai`, `optionalAi`), with a one-tap download for anything missing.
  - **Settings per app**, declared in the manifest (`settings`), shown behind the ··· button and under Settings → the app, next to its permissions and the models it uses.
  - **Models** is the shared library. Apps never bundle or download models; they ask for a capability and the system uses whichever installed model provides it. Models download from Hugging Face or ModelScope with resume and checksum verification, and run on the phone through LiteRT-LM.

### Optional runtimes

LiteRT-LM is the only model runtime inside the app. llama.cpp and ONNX Runtime are **not bundled**: the user installs each from Models → Runtimes, and can remove it again.

| Runtime | Comes from | How it runs |
|---|---|---|
| llama.cpp `b13550` | The project's official Android build on GitHub (88 MB) | As `llama-server`, a separate process started through the system linker, listening on loopback only, on a random port, behind a per-launch key |
| ONNX Runtime `1.32.0` | Microsoft's official Android package on Maven Central (59 MB) | In-process. Only its small Java API is compiled into the app; the native library is loaded from the installed runtime |

Each download is pinned to a version and SHA-256 in `core/.../Runtimes.kt`, verified before unpacking, and unpacked read-only. A model is only offered to apps while its runtime is installed.

Two things to know before shipping this:

- **Google Play does not allow apps to download executable code.** This design suits sideloaded and developer builds. A Play build would need Play Feature Delivery modules instead; `RuntimeStore` is the one place that would change.
- **Checked on a phone (Snapdragon 8s Gen 3, Android 16):** both runtimes install, load and report their version. llama.cpp starts through the system linker and lists the Adreno GPU. ONNX Runtime loads through `RuntimeClassLoader`, a second class loader whose native library folder is the installed runtime. Not yet checked there: a GGUF model answering on the GPU, and Whisper transcribing a real recording.

The build of each runtime is chosen for the device (`runtimesFor`): on Qualcomm phones with an Adreno GPU llama.cpp's Snapdragon build is used and models are sent to the GPU, falling back to the CPU if that fails; other phones get the general CPU build. Debug data is stripped from every library at install (`ElfStrip`), which takes llama.cpp from about 300 MB to about 30 MB on disk. A new build must start on the device before it replaces one that is already installed.

### Updating apps without reinstalling Bug

Apps are separate from Bug. A newer `.bug` package replaces the installed app in place: its saved data, settings and granted permissions stay, and it starts again if it was running. There are two ways to deliver one:

- **From a computer:** `node packages/cli/src/bin.ts push apps/explore` builds and signs the app and sends it over adb to Bug's inbox on the phone. Bug installs it at once if it is open, otherwise the next time it opens.
- **On the phone:** Settings, then "Add or update an app", then choose a `.bug` file. Bug shows the version change, the signature and any new permissions before anything is installed.

Outside developer mode an update must be signed by the same key as the installed version and cannot be older than it. A version that asks for new permissions waits for the user to review them. The copies bundled inside Bug only install when they are newer than what is on the phone, so reinstalling Bug never rolls an app back.

### Bugstore

Bugstore is the app catalogue inside Bug, and the **Bugstore organisation** is the only body that publishes to it. Developers do not publish: they submit a signed package, the organisation reviews it, and an accepted version goes into the catalogue under the organisation's key. Bug installs from that one catalogue. Other sources cannot be added yet.

The organisation lives in `bug-store/registry/`:

```
org.json                       the organisation and its public key
developers.json                which developer key owns which app (set by the first accepted version)
submissions/<id>-<version>/    package.bug and submission.json (pending, accepted or rejected)
repo/                          the published catalogue phones read: index.json, index.sig.json, packages/*.bug
```

A developer submits from the app's folder. A `store.json` beside the manifest gives the `category` and the release notes (`changes`). The package is signed with the developer's own key, which the tools create in `.bugos/dev-key.json` on first use; the first key to have an app accepted owns that app.

```bash
node packages/cli/src/bin.ts submit apps/explore
```

**Submitting from outside.** The catalogue is a public repository, and a submission is a pull request to it that adds one folder under `submissions/`. Fork [bugstore-hq/catalogue](https://github.com/bugstore-hq/catalogue), clone the fork into `bug-store/registry`, run `submit` as above, then commit the new `submissions/<id>-<version>/` folder and open the pull request. The catalogue's own [SUBMITTING.md](https://github.com/bugstore-hq/catalogue/blob/main/SUBMITTING.md) has the steps.

Every pull request is checked automatically with `store check`, which compares the catalogue with and without the pull request and needs no key. It fails if the pull request touches anything except new submission folders, if a submission is not pending, if what `submission.json` says differs from the signed package, or for any reason `store review` would refuse it. A passing check means the submission is well formed, not that it is accepted: the organisation still merges it, reviews it and publishes it.

```bash
node packages/cli/src/bin.ts store check --store <catalogue with the pull request> --against <catalogue without it>
```

The organisation reviews what is waiting, then accepts or rejects:

```bash
node packages/cli/src/bin.ts store review
```

```bash
node packages/cli/src/bin.ts store accept com.localml.explore
```

`store review` shows whether it is a new app or an update, whether the developer key is new, and which permissions are new. A submission cannot be accepted if another developer key owns the app, if the version is not newer than the published one, or if the package changed after it was submitted. `store reject <submission> --reason "…"`, `store status` and `store serve` (a local server for testing) complete the set. The organisation's private key is in `.bugos/repo-key.json`, outside version control; whoever holds it is the organisation.

What the phone does (`core/Store.kt`):

- **One source.** Bug is built with the catalogue's address and the organisation's public key (`-Pbugstore.url=… -Pbugstore.key=…`, the key from `org.json`). Every catalogue must be signed by that key and must not be older than the last one seen; otherwise the last good one is kept and the reason is shown. A repository remembered from an earlier build is dropped. Built without both values, Bugstore is empty.
- **Installing** downloads the package and checks its size, SHA-256 and developer key against the catalogue before the host's own install checks run. Apps in the catalogue install without developer mode.
- **Updates** are offered only for apps signed by the same developer key as the installed copy. An update pop-up appears on the home screen, with Update, Later (not asked again for that version) and the release notes.
- **Automatic updates** (off by default) install versions that ask for no new permissions, never while that app is open in front of the user. A version that wants more always waits for the user.
- **Background checks** (on by default, about twice a day, needs a connection) post a notification when updates are available or were installed.

**Online.** The organisation is `bugstore-hq` on GitHub and the catalogue is the public repository [bugstore-hq/catalogue](https://github.com/bugstore-hq/catalogue), which is `bug-store/registry/` pushed as it is. Phones read `https://raw.githubusercontent.com/bugstore-hq/catalogue/main/repo`. Accepting a submission changes only the local folder; it reaches phones once that folder is committed and pushed (`git -C bug-store/registry push`). GitHub serves these files with a few minutes of caching, so a phone can lag a push by about five minutes. Build Bug against it with:

```bash
./gradlew :app:assembleDebug -Pbugstore.url=https://raw.githubusercontent.com/bugstore-hq/catalogue/main/repo -Pbugstore.key="$(node -p "require('../bug-store/registry/org.json').publicKey")"
```

Not part of this: installing a `.bug` file by hand (Settings, or `bugos push`) still works for packages signed by a key Bug trusts, and for anything in developer mode.

```bash
npm run android:assets
```

```bash
cd android && ./gradlew :core:test :app:assembleDebug
```

The first command builds and signs the first-party apps and copies them into the Android project; the second needs JDK 17 and the Android SDK (platform 37.2) and leaves the APK in `android/app/build/outputs/apk/debug/`.

Checked on a real phone (Android 16): install, launch, the home screen, Settings, an app's setup model step, and (on the previous UI) Look's read-text loop. Not yet checked on a device: downloading a model and running it, the hub browser, and first-run setup from its first page. Downloads are tested on a desktop JVM against a local stand-in hub, and the real Hugging Face and ModelScope endpoints were probed by hand.

| Capability | Android status |
|---|---|
| Reading text (`vision.ocr`) | On-device, ML Kit, built in |
| Translation (`text.translate`) | On-device, ML Kit; each language pack downloads once and is refused in offline mode until it has |
| Describing images, chat (`vision.analyze`, `text.chat`) | A LiteRT-LM model from the library. Gemma 4 E2B (2.5 GB, Apache-2.0) is the recommended download. Written against LiteRT-LM 0.21 but not yet run on a device |
| Speech-to-text (`speech.transcribe`) | Whisper Base on the optional ONNX Runtime. The pipeline is tested on a desktop JVM with real speech; not yet run on a device |
| Model formats | LiteRT-LM (`.litertlm`) built in. GGUF with the optional llama.cpp runtime. ONNX for Whisper with the optional ONNX Runtime |
| Beetle over Bluetooth | Not built; the phone is the only device |
| App isolation | One QuickJS engine per app with memory and execution-time limits, all in one process. The separate-process isolation the PRD requires for untrusted apps is not built, so only packages signed by the bundled key install unless developer mode is on |

## Security note

The reference host runs each app in its own worker thread inside a bare JavaScript context with no Node APIs, no network and no `eval`, behind a message-only bridge where every call is permission-checked. That is good enough for development, but `node:vm` is not a security boundary. Do not run untrusted `.bug` files on it. The PRD's isolation requirements (separate processes, QuickJS, permission-checked IPC) apply to the Android host.

The simulated protocol link is in-process, so pairing authentication and transport encryption (SEC-001, SEC-002) are not implemented yet.

## Layout

| Folder | Contents |
|---|---|
| `packages/protocol` | Device Protocol messages, capabilities, error codes, manifest types |
| `packages/sdk` | `@bugos/sdk`: `defineApp` and the app-facing types |
| `packages/app-bundler` | Manifest validation, `.bug` archives, signing, esbuild bundling |
| `packages/host` | The BugOS core services and plugin runtime |
| `packages/simulator` | Simulated devices, sample scenes, local server and web UI |
| `packages/cli` | `bugos` and `create-bugos-app` |
| `apps/` | First-party apps |
| `examples/` | Example apps |
| `tests/` | End-to-end and security tests |
| `android/` | Android host: `core` (Kotlin services and QuickJS runtime) and `app` (phone app) |
| `scripts/` | `export-android.ts`: builds the first-party apps into the Android project |
| `firmware/`, `hardware/`, `bug-store/`, `models/` | Reserved for work not yet started |

## Licence

Apache-2.0; see [LICENSE](LICENSE). It covers this repository's code. Apps submitted to Bugstore stay under their developers' own terms, and the licence gives no right to use the Bug or Bugstore names.
