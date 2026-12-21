// Tools a language model can use, for any BugOS app: search the web, read a page, run a calculation.
// `chatWithTools` lets the model decide when to use them, so it can look something up when it does not
// know the answer well enough. Everything here runs inside the app's sandbox on top of four host calls:
// ai.chat, web.search, network.fetch and code.run.
import type { AppContext } from "./index.ts";

// ----- HTML to Markdown ----------------------------------------------------------------------

const ENTITIES: Record<string, string> = { amp: "&", lt: "<", gt: ">", quot: '"', apos: "'", nbsp: " ", ndash: "–", mdash: "—", hellip: "…", rsquo: "’", lsquo: "‘", rdquo: "”", ldquo: "“", copy: "©" };
const decode = (s: string) =>
  s
    .replace(/&#(\d+);/g, (m, n) => (Number(n) < 0x110000 ? String.fromCodePoint(Number(n)) : m))
    .replace(/&#x([0-9a-f]+);/gi, (m, n) => (parseInt(n, 16) < 0x110000 ? String.fromCodePoint(parseInt(n, 16)) : m))
    .replace(/&([a-z]+);/gi, (m, name) => ENTITIES[name.toLowerCase()] ?? m);

const NOISE = ["script", "style", "noscript", "nav", "footer", "header", "aside", "form", "iframe", "svg", "template", "button", "select"];

/** The inside of the first <tag>…</tag>, or null. */
function inside(html: string, tag: string): string | null {
  const open = new RegExp(`<${tag}(\\s[^>]*)?>`, "i").exec(html);
  if (!open) return null;
  const close = html.toLowerCase().lastIndexOf(`</${tag}>`);
  return close > open.index ? html.slice(open.index + open[0].length, close) : html.slice(open.index + open[0].length);
}

function absolute(href: string, base?: string): string | null {
  const h = decode(href.trim());
  if (/^https?:\/\//i.test(h)) return h;
  const origin = base ? /^(https?:\/\/[^/?#]+)/i.exec(base)?.[1] : undefined;
  if (!origin || /^(#|javascript:|mailto:|tel:|data:)/i.test(h) || !h) return null;
  if (h.startsWith("//")) return "https:" + h;
  if (h.startsWith("/")) return origin + h;
  return base!.replace(/[?#].*$/, "").replace(/\/[^/]*$/, "/") + h;
}

/**
 * A page's main content as Markdown a model can read: headings, paragraphs, lists, links and code are
 * kept; scripts, navigation, forms and the like are dropped. Prefers <article>, then <main>, then <body>.
 * Works on server-rendered HTML only; a page drawn by JavaScript has little to convert.
 */
export function htmlToMarkdown(html: string, baseUrl?: string): { title: string; markdown: string } {
  const text = (h: string) => decode(h.replace(/<[^>]*>/g, "")).replace(/\s+/g, " ").trim();
  const title = text(/<title[^>]*>([\s\S]*?)<\/title>/i.exec(html)?.[1] ?? "");
  let h = html.replace(/<!--[\s\S]*?-->/g, "");
  h = inside(h, "article") ?? inside(h, "main") ?? inside(h, "body") ?? h;
  for (const tag of NOISE) h = h.replace(new RegExp(`<${tag}(\\s[^>]*)?>[\\s\\S]*?</${tag}>`, "gi"), " ");
  // Code first, so its contents are not treated as markup below.
  const kept: string[] = [];
  const keep = (s: string) => `\u0000${kept.push(s) - 1}\u0000`;
  h = h.replace(/<pre[^>]*>([\s\S]*?)<\/pre>/gi, (_, c) => keep("\n\n```\n" + decode(String(c).replace(/<[^>]*>/g, "")).trim() + "\n```\n\n"));
  h = h.replace(/<code[^>]*>([\s\S]*?)<\/code>/gi, (_, c) => keep("`" + text(c) + "`"));
  h = h.replace(/\s+/g, " ");
  h = h.replace(/<h([1-6])[^>]*>([\s\S]*?)<\/h\1>/gi, (_, n, c) => `\n\n${"#".repeat(Number(n))} ${text(c)}\n\n`);
  h = h.replace(/<a\s[^>]*?href\s*=\s*["']([^"']*)["'][^>]*>([\s\S]*?)<\/a>/gi, (_, href, c) => {
    const label = text(c);
    const url = absolute(href, baseUrl);
    return !label ? "" : url && url.length <= 200 ? `[${label}](${url})` : label;
  });
  h = h.replace(/<img\s[^>]*?alt\s*=\s*["']([^"']+)["'][^>]*>/gi, (_, alt) => ` ${decode(alt)} `);
  h = h.replace(/<li[^>]*>/gi, "\n- ").replace(/<\/(td|th)>/gi, " | ").replace(/<\/tr>/gi, "\n").replace(/<br\s*\/?>/gi, "\n");
  h = h.replace(/<\/?(p|div|section|ul|ol|table|blockquote|figure|figcaption|dl|dt|dd|hr)(\s[^>]*)?>/gi, "\n\n");
  h = decode(h.replace(/<[^>]*>/g, ""));
  h = h.replace(/\u0000(\d+)\u0000/g, (_, i) => kept[Number(i)]);
  let fenced = false;
  const markdown = h
    .split("\n")
    .map((line) => {
      if (line.startsWith("```")) { fenced = !fenced; return line; }
      // Code keeps its spacing; everything else is tidied, and a table row loses its trailing bar.
      return fenced ? line.replace(/[ \t]+$/, "") : line.replace(/[ \t]+/g, " ").trim().replace(/( ?\|)+$/, "");
    })
    .join("\n")
    .replace(/\n{3,}/g, "\n\n")
    .trim();
  return { title, markdown };
}

// ----- reading a page ------------------------------------------------------------------------

export interface Page {
  url: string;
  title: string;
  /** Markdown for an HTML page, otherwise the text as it came. Cut to the length asked for. */
  content: string;
}

/** Fetches a public https page and returns what a model should read of it. Needs the "network" permission. */
export async function readPage(ctx: AppContext, url: string, maxLength = 5000): Promise<Page> {
  const target = /^https?:\/\//i.test(url) ? url : `https://${url}`;
  const res = await ctx.network.fetch(target, { headers: { accept: "text/html,text/plain;q=0.9,*/*;q=0.5" } });
  if (res.status >= 400) throw new Error(`The page answered ${res.status}`);
  const max = Math.min(20000, Math.max(50, maxLength));
  const looksHtml = /<html[\s>]|<body[\s>]|<!doctype html/i.test(res.body.slice(0, 2000));
  const { title, markdown } = looksHtml ? htmlToMarkdown(res.body, target) : { title: "", markdown: res.body };
  return { url: target, title, content: markdown.length > max ? markdown.slice(0, max) + "…" : markdown };
}

// ----- tools ---------------------------------------------------------------------------------

export interface Tool {
  name: string;
  /** One line telling the model when to use it. */
  description: string;
  /** The JSON the model writes to call it, as an example. */
  example: string;
  run(args: Record<string, unknown>): Promise<string>;
}

export interface Source {
  title: string;
  url: string;
}

const host = (url: string) => /^https?:\/\/([^/?#]+)/i.exec(url)?.[1]?.replace(/^www\./, "") ?? url;

/**
 * `web_search` and `web_fetch`. Search results are handed to the model as short references ("r3")
 * instead of long addresses, which saves a small model a lot of context; `web_fetch` turns a reference
 * back into its address. `sources` collects every page the model was shown, for citing.
 */
export function webTools(ctx: AppContext, sources: Source[] = []): Tool[] {
  const refs = new Map<string, string>();
  let count = 0;
  const seen = (s: Source) => void (sources.some((x) => x.url === s.url) || sources.push(s));
  return [
    {
      name: "web_search",
      description: "Search the web. Use it when you do not know something well enough, or it may have changed recently.",
      example: '{"tool":"web_search","query":"what to search for"}',
      async run(args) {
        const query = String(args.query ?? "").trim();
        if (!query) return "Error: give a query.";
        const results = (await ctx.web.search(query)).slice(0, 5);
        if (!results.length) return `No results for "${query}".`;
        return results
          .map((r) => {
            const ref = `r${++count}`;
            refs.set(ref, r.url);
            seen({ title: r.title, url: r.url });
            return `${ref}: ${r.title} (${host(r.url)})\n${r.text.slice(0, 300)}`;
          })
          .join("\n");
      },
    },
    {
      name: "web_fetch",
      description: "Read a page: a reference from web_search such as r1, or an address.",
      example: '{"tool":"web_fetch","url":"r1"}',
      async run(args) {
        const asked = String(args.url ?? args.ref ?? "").trim();
        if (/^r\d+$/.test(asked) && !refs.has(asked)) return `Error: unknown reference ${asked}. Call web_search first, then fetch one of its references.`;
        const page = await readPage(ctx, refs.get(asked) ?? asked, 3000);
        seen({ title: page.title || host(page.url), url: page.url });
        return `${page.title}\n${page.content}`;
      },
    },
  ];
}

/** `run_javascript`: the model's code runs in BugOS's isolated engine, with no network, files or app APIs. */
export function codeTool(ctx: AppContext): Tool {
  return {
    name: "run_javascript",
    description: "Run JavaScript and get the last expression's value. Use it for arithmetic, dates and text work. No network or files.",
    example: '{"tool":"run_javascript","code":"(2 + 3) * 4"}',
    async run(args) {
      const code = String(args.code ?? "");
      if (!code.trim()) return "Error: give some code.";
      return (await ctx.code.run(code)).result;
    },
  };
}

export interface Step {
  tool: string;
  /** What the model asked for, shortened. */
  input: string;
  ok: boolean;
  /** Why it failed, when it did. The error's code is kept so the app can explain. */
  error?: string;
  code?: string;
}

export interface ToolChatOptions {
  prompt: string;
  system?: string;
  model?: string;
  tools: Tool[];
  /**
   * The user's question on its own, without history. When the model answers that it cannot know or has
   * no access to current information instead of using `web_search`, this is searched for on its behalf.
   */
  question?: string;
  /** How many tool uses the model gets before it must answer. Default 4. */
  maxRounds?: number;
  /** Called with the answer so far while the model writes it. Text that looks like a tool request is held back. */
  onText?(soFar: string): void;
  /** Called before each tool runs, so the app can show what is happening. */
  onStep?(tool: string, input: string): void | Promise<void>;
}

/** Finds the tool call in a model's reply: a JSON object with a "tool" field, alone or inside a code fence. */
export function parseToolCall(reply: string): { tool: string; args: Record<string, unknown> } | null {
  const start = reply.indexOf("{");
  if (start < 0 || !/"tool"\s*:/.test(reply)) return null;
  // Take the first balanced {...}; models often add words around it.
  let depth = 0, quoted = false;
  for (let i = start; i < reply.length; i++) {
    const c = reply[i];
    if (quoted) { if (c === "\\") i++; else if (c === '"') quoted = false; continue; }
    if (c === '"') quoted = true;
    else if (c === "{") depth++;
    else if (c === "}" && --depth === 0) {
      try {
        const o = JSON.parse(reply.slice(start, i + 1));
        return typeof o === "object" && o !== null && typeof o.tool === "string" ? { tool: o.tool, args: o } : null;
      } catch {
        return null;
      }
    }
  }
  return null;
}

/** A reply that gives up for lack of current knowledge, rather than answering or using a tool. */
const GIVES_UP = /\b(do not|don't|cannot|can't|can not|unable to|no) (have |get )?(access|browse|know|provide|search|look up|real[- ]time)|real[- ]time (information|data|news|access)|knowledge cut-?off|as of my (last|latest|most recent)|(recommend|suggest) (searching|checking|looking|you (search|check|look))|i(?:'m| am) not (sure|certain|aware)|i don't know/i;

/**
 * A chat turn in which the model may use tools before answering. It works with any model BugOS can chat
 * with, because the tools are described in the prompt rather than relying on a model's own tool format.
 */
export async function chatWithTools(ctx: AppContext, options: ToolChatOptions): Promise<{ text: string; model: string; steps: Step[] }> {
  const { tools, maxRounds = 4 } = options;
  const steps: Step[] = [];
  const notes: string[] = [];
  const guide = [
    "You can use tools. To use one, reply with only one line of JSON and nothing else:",
    ...tools.map((t) => `${t.example} - ${t.description}`),
    "If you are sure of the answer, just answer. If you are not sure, or the answer may have changed recently, use a tool instead of guessing.",
    ...(tools.some((t) => t.name === "web_search") ? ["You can search the web through web_search. Never say you have no access to current information: search instead."] : []),
  ].join("\n");
  for (let round = 0; ; round++) {
    const last = round >= maxRounds || !tools.length;
    const system = [options.system, last ? (steps.length ? "Answer now, using what the tools returned. Do not use another tool." : "") : guide].filter(Boolean).join("\n\n");
    const prompt = notes.length ? `${options.prompt}\n\nWhat you have found so far:\n${notes.join("\n\n")}\n\n${last ? "Now answer the user." : "Answer the user, or use another tool."}` : options.prompt;
    const onText = options.onText && ((soFar: string) => { if (!/^\s*[{`]|\{\s*"?tool/.test(soFar)) options.onText!(soFar); });
    const reply = await ctx.ai.chat({ prompt, system: system || undefined, model: options.model, ...(onText ? { onText } : {}) });
    let call = last ? null : parseToolCall(reply.text);
    // Small models often say "I can't know that, try a web search" instead of searching. Do it for them, once.
    if (!call && !last && !steps.length && options.question?.trim() && tools.some((t) => t.name === "web_search") && GIVES_UP.test(reply.text))
      call = { tool: "web_search", args: { tool: "web_search", query: options.question.trim().slice(0, 200) } };
    if (!call) return { text: reply.text, model: reply.model, steps };
    const tool = tools.find((t) => t.name === call.tool);
    const input = String(call.args.query ?? call.args.url ?? call.args.ref ?? call.args.code ?? "").slice(0, 200);
    await options.onStep?.(call.tool, input);
    let result: string;
    try {
      if (!tool) throw new Error(`There is no tool called ${call.tool}`);
      result = await tool.run(call.args);
      steps.push({ tool: call.tool, input, ok: true });
    } catch (e) {
      const message = String((e as Error)?.message ?? e);
      steps.push({ tool: call.tool, input, ok: false, error: message, code: (e as { code?: string })?.code });
      result = `Error: ${message}`;
    }
    notes.push(`${call.tool}(${input}) returned:\n${result.slice(0, 3500)}`);
  }
}
