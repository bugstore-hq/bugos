// Chat: talk to any language model in the library. It keeps separate conversations, remembers what
// you tell it about yourself, reads the photos and files you attach, and looks things up when it does not know.
import { chatWithTools, codeTool, defineApp, errorCode, webTools } from "@bugos/sdk";
import type { AppContext, Attachment, Block, ChatMessage, Screen, Source, Step, Tool } from "@bugos/sdk";

interface Turn {
  role: "user" | "assistant";
  text: string;
  /** Shown under an answer: the model, and what it did to get there. */
  note?: string;
  sources?: Source[];
  /** What was attached. `image` is a handle that only lasts while this conversation stays on screen; it is never saved. */
  attachments?: { name: string; image?: { kind: "image"; id: string } }[];
  /** What the attachments say, for the model: a file's text, or a description of a photo. */
  context?: string;
}
interface Session {
  id: string;
  title: string;
  updated: number;
}
interface Model {
  id: string;
  name: string;
  offline: boolean;
}

const SHOWN = 40; // turns on screen
const KEPT = 80; // turns saved per conversation
const SESSIONS = 40; // conversations kept
const MEMORIES = 40;
const CONTEXT = 5000; // characters of earlier conversation the model is given
const FILE_TEXT = 6000; // characters of an attached file the model is given
const BASE = "You are a helpful assistant running on the user's own device. Answer clearly and briefly, using Markdown where it helps. If you do not know, say so.";
const IDEAS = ["Give me three ideas for dinner tonight", "Explain how vaccines work, simply", "What is in the news today?", "Help me write a polite reminder to a colleague"];

let view: "chat" | "chats" | "memory" = "chat";
let sessions: Session[] = [];
let current: Session | null = null; // null until the first message of a new chat
let turns: Turn[] = [];
let memory: string[] = [];
let models: Model[] = [];
let model: string | undefined;
let busy: string | null = null;
/** The answer so far, while the model is writing it. */
let partial: string | null = null;
let notice: string | null = null;
/** A delete-everything button that has been tapped once and is waiting for the second tap. */
let confirming: string | null = null;

const short = (s: string, n: number) => (s.length > n ? s.slice(0, n - 1) + "…" : s);
const hostOf = (url: string) => /^https?:\/\/([^/?#]+)/i.exec(url)?.[1]?.replace(/^www\./, "") ?? url;
const newId = () => Date.now().toString(36) + Math.random().toString(36).slice(2, 6);

function when(t: number): string {
  const mins = Math.floor((Date.now() - t) / 60000);
  if (mins < 1) return "now";
  if (mins < 60) return `${mins} min`;
  if (mins < 24 * 60) return `${Math.floor(mins / 60)} h`;
  const d = new Date(t);
  return mins < 7 * 24 * 60 ? d.toLocaleDateString("en", { weekday: "short" }) : d.toLocaleDateString("en", { day: "numeric", month: "short" });
}

function chatScreen(): Screen {
  const blocks: Block[] = [];
  if (!turns.length) {
    blocks.push({ type: "text", text: memory.length ? "Good to see you again." : "What can I help with?", style: "hero" });
    if (models.length > 1) blocks.push({ type: "choice", id: "model", label: "Model", value: String(Math.max(0, models.findIndex((m) => m.id === model))), options: models.slice(0, 12).map((m, i) => ({ value: String(i), label: short(m.name, 40) })) });
    if (!busy) blocks.push({ type: "list", items: IDEAS.map((title, i) => ({ title, id: `idea:${i}` })) });
  }
  const shown = turns.slice(-SHOWN);
  const items: ChatMessage[] = shown.map((t, i) => ({
    role: t.role,
    text: short(t.text, 8000),
    ...(t.note ? { note: short(t.note, 200) } : {}),
    ...(t.sources?.length ? { sources: t.sources.filter((s) => /^https:\/\//.test(s.url)).slice(0, 8).map((s) => ({ title: short(s.title || hostOf(s.url), 200), url: short(s.url, 500) })) } : {}),
    ...(t.attachments?.length ? { attachments: t.attachments.slice(0, 4).map((a) => ({ name: short(a.name, 120), ...(a.image ? { image: a.image } : {}) })) } : {}),
    ...(!busy && t.role === "assistant" && i === shown.length - 1 ? { actions: [{ id: "retry", label: "Try again" }] } : {}),
  }));
  if (busy) items.push(partial ? { role: "assistant", text: short(partial, 8000), streaming: true } : { role: "assistant", text: busy, pending: true });
  if (items.length) blocks.push({ type: "messages", items });
  if (notice) blocks.push({ type: "text", text: short(notice, 400), style: "caption" });
  blocks.push({ type: "input", id: "say", placeholder: "Message", busy: !!busy, attach: true });
  return {
    title: short(current?.title ?? "New chat", 80),
    toolbar: [{ id: "chats", icon: "list", label: "Chats" }, { id: "new", icon: "edit", label: "New chat" }],
    blocks,
  };
}

function chatsScreen(): Screen {
  const blocks: Block[] = [];
  blocks.push({ type: "list", items: [{ title: "Memory", subtitle: memory.length ? `${memory.length} thing${memory.length === 1 ? "" : "s"} remembered about you` : "Nothing remembered yet", id: "memory" }] });
  if (sessions.length) blocks.push({ type: "list", items: sessions.slice(0, 50).map((s) => ({ title: short(s.title, 120), trailing: when(s.updated), id: `open:${s.id}`, remove: `del:${s.id}`, ...(s.id === current?.id ? { subtitle: "Open now" } : {}) })) });
  else blocks.push({ type: "text", text: "Your conversations will be listed here.", style: "caption" });
  if (sessions.length > 1) blocks.push({ type: "actions", items: [{ id: "del-all", label: confirming === "del-all" ? "Tap again to delete all chats" : "Delete all chats", style: "secondary" }] });
  return { title: "Chats", back: "close", toolbar: [{ id: "new", icon: "edit", label: "New chat" }], blocks };
}

function memoryScreen(): Screen {
  const blocks: Block[] = [{ type: "text", text: "Things Chat has learned about you. They are given to the model in every conversation and never leave this phone unless the model you picked runs elsewhere. Say “remember that…” to add one.", style: "caption" }];
  if (memory.length) {
    blocks.push({ type: "list", items: memory.map((m, i) => ({ title: short(m, 500), remove: `forget:${i}` })) });
    blocks.push({ type: "actions", items: [{ id: "forget-all", label: confirming === "forget-all" ? "Tap again to forget everything" : "Forget everything", style: "secondary" }] });
  } else blocks.push({ type: "text", text: "Nothing yet.", style: "body" });
  return { title: "Memory", back: "chats", blocks };
}

/** Redraws as the answer grows, never more than one drawing at a time. */
let drawing = false, stale = false;
function grow(ctx: AppContext, soFar: string) {
  if (!busy) return;
  partial = soFar;
  if (drawing) return void (stale = true);
  drawing = true;
  void (async () => {
    try {
      do {
        stale = false;
        if (busy && partial) await draw(ctx);
      } while (stale);
    } catch {
      // The finished answer is drawn anyway.
    } finally {
      drawing = false;
    }
  })();
}

async function draw(ctx: AppContext) {
  const screen = view === "chats" ? chatsScreen() : view === "memory" ? memoryScreen() : chatScreen();
  try {
    await ctx.ui.render(screen);
  } catch (e) {
    // A photo's handle ran out: show the conversation without thumbnails rather than not at all.
    if (!turns.some((t) => t.attachments?.some((a) => a.image))) throw e;
    for (const t of turns) for (const a of t.attachments ?? []) delete a.image;
    await ctx.ui.render(view === "chat" ? chatScreen() : screen);
  }
}

// ----- storage -----------------------------------------------------------------------------------

const keeps = (ctx: AppContext) => ctx.settings.get<boolean>("remember");
const forSaving = (ts: Turn[]) => ts.slice(-KEPT).map((t) => ({ ...t, attachments: t.attachments?.map((a) => ({ name: a.name })) }));

async function save(ctx: AppContext) {
  await ctx.storage.set("prefs", { model, current: current?.id });
  await ctx.storage.set("memory", memory);
  if (!(await keeps(ctx))) return;
  for (const gone of sessions.splice(SESSIONS)) await ctx.storage.delete(`chat:${gone.id}`);
  await ctx.storage.set("index", sessions);
  if (current) await ctx.storage.set(`chat:${current.id}`, forSaving(turns));
}

async function wipe(ctx: AppContext) {
  for (const key of await ctx.storage.keys()) if (key.startsWith("chat:") || key === "index" || key === "turns") await ctx.storage.delete(key);
}

async function open(ctx: AppContext, id: string | null) {
  current = id ? sessions.find((s) => s.id === id) ?? null : null;
  turns = current ? ((await ctx.storage.get<Turn[]>(`chat:${current.id}`)) ?? []) : [];
  notice = null;
  view = "chat";
}

async function load(ctx: AppContext) {
  const prefs = (await ctx.storage.get<{ model?: string; current?: string }>("prefs")) ?? {};
  model = prefs.model;
  memory = ((await ctx.storage.get<string[]>("memory")) ?? []).filter((m) => typeof m === "string");
  if (!(await keeps(ctx))) return;
  sessions = (await ctx.storage.get<Session[]>("index")) ?? [];
  // The first version kept one conversation, under "turns".
  const old = await ctx.storage.get<Turn[]>("turns");
  if (old?.length) {
    const s = { id: newId(), title: short(old.find((t) => t.role === "user")?.text ?? "Earlier chat", 48), updated: Date.now() };
    sessions.unshift(s);
    await ctx.storage.set(`chat:${s.id}`, old);
    await ctx.storage.set("index", sessions);
  }
  if (old) await ctx.storage.delete("turns");
  await open(ctx, prefs.current ?? null);
}

async function refreshModels(ctx: AppContext) {
  models = await ctx.ai.models().catch(() => []);
  if (!models.some((m) => m.id === model)) model = models[0]?.id;
}

// ----- memory ------------------------------------------------------------------------------------

function learn(fact: string): boolean {
  const f = fact.replace(/\s+/g, " ").trim().replace(/[.。]+$/, "").slice(0, 300);
  if (f.length < 3 || memory.some((m) => m.toLowerCase() === f.toLowerCase())) return false;
  memory.push(f);
  memory = memory.slice(-MEMORIES);
  return true;
}

/** "Remember that I'm vegetarian" → "The user is vegetarian" is the model's job; this keeps the user's own words when they ask outright. */
const ASKED = /^(?:please\s+)?(?:remember|keep in mind|don't forget|do not forget)\s+(?:that\s+)?(.{3,300})$/i;

function memoryTool(saved: string[]): Tool {
  return {
    name: "remember",
    description: "Save a lasting fact about the user (their name, where they live, what they like, how they want answers) when they tell you one. Not for passing details.",
    example: '{"tool":"remember","fact":"The user is vegetarian"}',
    async run(args) {
      const fact = String(args.fact ?? "");
      if (!learn(fact)) return "Already known, or nothing to save.";
      saved.push(fact);
      return "Saved. Now answer the user.";
    },
  };
}

// ----- answering ---------------------------------------------------------------------------------

/** The earlier conversation, newest kept, within what a small model can hold. */
function earlier(): string {
  const lines: string[] = [];
  let size = 0;
  for (const t of turns.slice(0, -1).reverse()) {
    const line = `${t.role === "user" ? "User" : "Assistant"}: ${t.context ? short(t.context, 800) + "\n" : ""}${short(t.text, 1200)}`;
    if (size + line.length > CONTEXT) break;
    lines.unshift(line);
    size += line.length;
  }
  return lines.join("\n");
}

const DOING: Record<string, (input: string) => string> = {
  web_search: (q) => `Searching for ${short(q, 60)}…`,
  web_fetch: () => "Reading a page…",
  run_javascript: () => "Working it out…",
  remember: () => "Making a note…",
};

/** When a tool could not be used, say why once, in words the user can act on. */
function whyNot(steps: Step[]): string | null {
  const failed = steps.find((s) => !s.ok && s.tool !== "run_javascript" && s.tool !== "remember");
  if (!failed) return null;
  if (failed.code === "OFFLINE_REQUIRED") return "The model wanted to look this up, but offline mode is on. Turn it off in Settings to let Chat search.";
  if (failed.code === "PERMISSION_DENIED") return "The model wanted to look this up, but Chat is not allowed to use the network. You can allow it in Chat's settings.";
  if (failed.tool === "web_search" && failed.code === "CAPABILITY_UNAVAILABLE") return /not set up/.test(failed.error ?? "") ? "The model wanted to look this up, but web search is not set up. Add a search service in Bug's Settings." : "The model wanted to look this up, but the search service did not answer.";
  return null;
}

/** Turns attachments into text a language model can use: a file's contents, or what a vision model sees in a photo. */
async function read(ctx: AppContext, attachments: Attachment[], question: string): Promise<{ context: string; problem: string | null }> {
  const parts: string[] = [];
  let problem: string | null = null;
  for (const a of attachments) {
    if (a.kind === "file") {
      parts.push(`[Attached file "${a.name}"${a.truncated || a.text.length > FILE_TEXT ? ", beginning only" : ""}]\n${a.text.slice(0, FILE_TEXT)}\n[End of file]`);
      continue;
    }
    busy = "Looking at the photo…";
    await draw(ctx);
    try {
      const seen = await ctx.ai.vision.analyze({ image: a.image, prompt: `Describe this image in detail, including any text in it, so that this can be answered from your description: ${short(question, 300)}` });
      parts.push(`[Attached photo "${a.name}". A vision model describes it: ${short(seen.text.trim(), 1500)}]`);
    } catch (e) {
      parts.push(`[Attached photo "${a.name}", which could not be looked at]`);
      problem =
        errorCode(e) === "PERMISSION_DENIED" ? "Chat is not allowed to use vision models, so it could not look at the photo. You can allow it in Chat's settings."
        : errorCode(e) === "MODEL_NOT_INSTALLED" ? "There is no model that can look at photos. Add one in Models."
        : "The photo could not be looked at.";
    }
  }
  return { context: parts.join("\n\n"), problem };
}

/** Answers the last turn, which is the user's. */
async function answer(ctx: AppContext, fresh: Attachment[] = []) {
  const asked = turns.at(-1)!;
  busy = "Thinking…";
  await draw(ctx);
  try {
    if (fresh.length) {
      const { context, problem } = await read(ctx, fresh, asked.text);
      asked.context = context;
      notice = problem;
      busy = "Thinking…";
      await draw(ctx);
    }
    const settings = await ctx.settings.all();
    const sources: Source[] = [];
    const saved: string[] = [];
    const direct = settings.memory ? ASKED.exec(asked.text.trim())?.[1] : undefined;
    if (direct && learn(direct)) saved.push(direct);
    const tools: Tool[] = [...(settings.web ? webTools(ctx, sources) : []), ...(settings.code ? [codeTool(ctx)] : []), ...(settings.memory && !direct ? [memoryTool(saved)] : [])];
    const history = earlier();
    const message = asked.context ? `${asked.context}\n\n${asked.text}` : asked.text;
    const reply = await chatWithTools(ctx, {
      model,
      tools,
      // Searching the web for the name of an attachment helps nobody.
      question: asked.context ? undefined : asked.text,
      system: [
        BASE,
        String(settings.instructions ?? "").trim(),
        settings.memory && memory.length ? `What you know about the user:\n${memory.map((m) => `- ${m}`).join("\n")}` : "",
        `Today is ${new Date().toDateString()}.`,
        settings.web ? "When you used web pages, say which ones." : "",
      ].filter(Boolean).join("\n"),
      prompt: history ? `Conversation so far:\n${history}\n\nUser: ${message}` : message,
      onText: (soFar) => grow(ctx, soFar),
      async onStep(tool, input) {
        partial = null;
        busy = (DOING[tool] ?? (() => "Working…"))(input);
        await draw(ctx);
      },
    });
    const used = models.find((m) => m.id === (reply.model || model));
    const did = reply.steps.filter((s) => s.ok);
    const searched = did.some((s) => s.tool === "web_search"), pages = did.filter((s) => s.tool === "web_fetch").length, ran = did.some((s) => s.tool === "run_javascript");
    notice = whyNot(reply.steps) ?? notice;
    turns.push({
      role: "assistant",
      text: reply.text.trim() || "(The model gave an empty answer.)",
      note: [used?.name, used && !used.offline ? "runs off this phone" : "", searched ? "searched the web" : "", pages ? `read ${pages} page${pages === 1 ? "" : "s"}` : "", ran ? "ran a calculation" : "", saved.length ? "saved to memory" : ""].filter(Boolean).join(" · ") || undefined,
      ...(sources.length && (searched || pages) ? { sources } : {}),
    });
    if (!current) {
      current = { id: newId(), title: short(asked.text.replace(/\s+/g, " ").trim() || asked.attachments?.[0]?.name || "New chat", 48), updated: Date.now() };
      sessions.unshift(current);
      void name(ctx, current, asked.text, reply.text);
    } else {
      current.updated = Date.now();
      sessions = [current, ...sessions.filter((s) => s !== current)];
    }
  } catch (e) {
    ctx.log("Chat failed:", errorCode(e) ?? String(e));
    turns.pop(); // the question was not answered, so it is not part of the conversation
    notice =
      errorCode(e) === "MODEL_NOT_INSTALLED" ? "There is no language model to talk to. Add one in Models."
      : errorCode(e) === "OFFLINE_REQUIRED" ? "That model runs off this phone and offline mode is on. Pick another model, or turn offline mode off in Settings."
      : errorCode(e) === "TIMEOUT" ? "The model took too long. Try a shorter question, or another model."
      : "The model could not answer that. Try again.";
  } finally {
    busy = null;
    partial = null;
    await save(ctx).catch(() => {});
    await draw(ctx);
  }
}

/** Gives a new conversation a short title, the way a person would label it. Keeps the first words if the model's is no good. */
async function name(ctx: AppContext, session: Session, question: string, reply: string) {
  try {
    if (!question.trim()) return;
    const r = await ctx.ai.chat({ model, system: "You write short titles. Reply with the title only: at most five words, no quotes, no full stop.", prompt: `User: ${short(question, 400)}\nAssistant: ${short(reply, 400)}\n\nTitle:` });
    const title = r.text.trim().split("\n")[0].replace(/^["'“*#\s]+|["'”*.\s]+$/g, "");
    if (title.length < 3 || title.length > 48 || title.split(/\s+/).length > 7 || !sessions.includes(session)) return;
    session.title = title;
    await save(ctx);
    if (!busy) await draw(ctx);
  } catch {
    // The first words of the question are a fine title.
  }
}

async function send(ctx: AppContext, message: string, attachments: Attachment[] = []) {
  if (busy) return;
  notice = null;
  view = "chat";
  const text = message || (attachments.some((a) => a.kind === "image") ? "What is in this photo?" : "Summarise this file.");
  turns.push({ role: "user", text, ...(attachments.length ? { attachments: attachments.map((a) => ({ name: a.name, ...(a.kind === "image" ? { image: { kind: "image" as const, id: a.image.id } } : {}) })) } : {}) });
  await answer(ctx, attachments);
}

export default defineApp({
  async onStart(ctx) {
    await load(ctx);
    await refreshModels(ctx);
    await draw(ctx);

    ctx.events.on("settings.changed", async ({ key, value }) => {
      if (key === "remember" && value === false) await wipe(ctx), (sessions = current ? [current] : []);
      if (key === "remember" && value === true) await save(ctx);
    });
    ctx.events.on("ui.action", async ({ actionId, value, attachments }) => {
      if (actionId === "say") return send(ctx, (value ?? "").trim(), attachments ?? []);
      if (busy) return;
      const [verb, arg] = actionId.split(/:(.*)/s);
      if ((verb === "del-all" || verb === "forget-all") && confirming !== verb) {
        confirming = verb;
        return draw(ctx);
      }
      confirming = null;
      if (verb === "idea" && IDEAS[Number(arg)]) return send(ctx, IDEAS[Number(arg)]);
      if (verb === "retry" && turns.at(-1)?.role === "assistant" && turns.length > 1) {
        turns.pop();
        notice = null;
        return answer(ctx);
      }
      if (verb === "new") await open(ctx, null);
      else if (verb === "chats") view = "chats";
      else if (verb === "close") view = "chat";
      else if (verb === "memory") view = "memory";
      else if (verb === "open") await open(ctx, arg);
      else if (verb === "del") {
        sessions = sessions.filter((s) => s.id !== arg);
        await ctx.storage.delete(`chat:${arg}`);
        if (current?.id === arg) (current = null), (turns = []);
      } else if (verb === "del-all") {
        await wipe(ctx);
        sessions = [];
        current = null;
        turns = [];
      } else if (verb === "forget") memory.splice(Number(arg), 1);
      else if (verb === "forget-all") memory = [];
      else if (verb === "model") {
        await refreshModels(ctx); // the library may have changed since the list was drawn
        model = models[Number(value)]?.id ?? model;
      }
      await save(ctx).catch(() => {});
      await draw(ctx);
    });
  },
});
