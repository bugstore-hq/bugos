// Translate: tap to translate the text in view. Hold to translate what you say.
import { defineApp, errorCode } from "@bugos/sdk";
import type { AppContext, Block } from "@bugos/sdk";

const LANGUAGES: Record<string, string> = { en: "English", es: "Spanish", fr: "French", de: "German", hi: "Hindi" };

async function target(ctx: AppContext): Promise<string> {
  const saved = await ctx.settings.get<string>("target");
  return LANGUAGES[saved] ? saved : "en";
}

async function show(ctx: AppContext, ...blocks: Block[]) {
  await ctx.ui.render({
    blocks: [
      { type: "camera" },
      { type: "choice", id: "target", label: "Translate to", value: await target(ctx), options: Object.entries(LANGUAGES).map(([value, label]) => ({ value, label })) },
      ...blocks,
      { type: "trigger", hints: ["Tap to translate text", "Hold to translate speech"] },
    ],
  });
}

const home = (ctx: AppContext) => show(ctx, { type: "text", text: "Point at some text and tap the button.", style: "body" });

async function say(ctx: AppContext, text: string) {
  if (await ctx.settings.get<boolean>("speak")) await ctx.audio.speak(text);
}

async function translate(ctx: AppContext, source: string) {
  const text = source.trim();
  if (!text) {
    await show(ctx, { type: "text", text: "I couldn't find anything to translate.", style: "body" });
    return say(ctx, "I couldn't find anything to translate.");
  }
  await show(ctx, { type: "text", text, style: "caption" }, { type: "status", text: "Translating…", busy: true });
  const result = await ctx.ai.translate({ text, to: await target(ctx) });
  await show(ctx, { type: "text", text, style: "caption" }, { type: "text", text: result.text, style: "result" });
  await say(ctx, result.text);
}

const PROBLEMS: Record<string, string> = {
  PERMISSION_DENIED: "I don't have permission to do that.",
  MODEL_NOT_INSTALLED: "I need a language pack for that.",
};

export default defineApp({
  async onStart(ctx) {
    await home(ctx);
    ctx.events.on("ui.action", async ({ actionId, value }) => {
      if (actionId !== "target" || !value || !LANGUAGES[value]) return;
      await ctx.settings.set("target", value);
      await home(ctx);
    });
    ctx.events.on("settings.changed", ({ key }) => (key === "target" ? home(ctx) : undefined));
    ctx.events.on("button.pressed", async (e) => {
      try {
        if (e.kind === "long") {
          await show(ctx, { type: "status", text: "Listening…", busy: true });
          const audio = await ctx.microphone.record({ durationMs: 5000 });
          await translate(ctx, (await ctx.ai.speech.transcribe({ audio })).text);
        } else {
          await show(ctx, { type: "status", text: "Reading…", busy: true });
          const image = await ctx.camera.capture();
          await translate(ctx, (await ctx.ai.vision.ocr({ image })).text);
        }
      } catch (err) {
        ctx.log("Translate failed:", errorCode(err) ?? String(err));
        const why = PROBLEMS[errorCode(err) ?? ""] ?? "Sorry, I couldn't translate that.";
        await show(ctx, { type: "text", text: why, style: "body" });
        await ctx.audio.speak(why).catch(() => {});
      }
    });
  },
});
