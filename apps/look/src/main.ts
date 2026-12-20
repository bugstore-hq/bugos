// Look: tap to hear what is in front of you. Double-tap to read text. Hold to ask a question.
import { defineApp, errorCode } from "@bugos/sdk";
import type { AppContext, Block, ButtonEvent } from "@bugos/sdk";

const TRIGGER: Block = { type: "trigger", hints: ["Tap to describe", "Double-tap to read", "Hold to ask"] };

function show(ctx: AppContext, ...blocks: Block[]) {
  return ctx.ui.render({ blocks: [{ type: "camera" }, ...blocks, TRIGGER] });
}

async function answer(ctx: AppContext, text: string, heading?: string) {
  await show(ctx, ...(heading ? [{ type: "text", text: heading, style: "caption" } as Block] : []), { type: "text", text, style: "result" });
  if (await ctx.settings.get<boolean>("speak")) await ctx.audio.speak(text);
}

async function describe(ctx: AppContext) {
  await show(ctx, { type: "status", text: "Looking…", busy: true });
  const image = await ctx.camera.capture();
  const detailed = (await ctx.settings.get<string>("detail")) === "detailed";
  const prompt = detailed
    ? "Describe what is in front of me in detail: the setting, the main objects, any people and any text."
    : "Describe what is in front of me in one or two short sentences.";
  await answer(ctx, (await ctx.ai.vision.analyze({ image, prompt })).text);
}

async function readText(ctx: AppContext) {
  await show(ctx, { type: "status", text: "Reading…", busy: true });
  const image = await ctx.camera.capture();
  const { text } = await ctx.ai.vision.ocr({ image });
  await answer(ctx, text.trim() ? text.trim() : "I can't see any text.", "Text");
}

async function ask(ctx: AppContext) {
  await show(ctx, { type: "status", text: "Listening…", busy: true });
  const audio = await ctx.microphone.record({ durationMs: 5000 });
  const question = (await ctx.ai.speech.transcribe({ audio })).text.trim();
  if (!question) return answer(ctx, "I didn't catch a question.");
  await show(ctx, { type: "text", text: question, style: "caption" }, { type: "status", text: "Looking…", busy: true });
  const image = await ctx.camera.capture();
  const result = await ctx.ai.vision.analyze({ image, prompt: `Answer this question about the image briefly: ${question}` });
  await answer(ctx, result.text, question);
}

const PROBLEMS: Record<string, string> = {
  PERMISSION_DENIED: "I don't have permission to do that.",
  DEVICE_DISCONNECTED: "The camera is disconnected.",
  MODEL_NOT_INSTALLED: "I need a model for that. You can add one in Models.",
  OFFLINE_REQUIRED: "That model isn't on this device, and offline mode is on.",
};

export default defineApp({
  async onStart(ctx) {
    await show(ctx, { type: "text", text: "Point the camera at something and tap the button.", style: "body" });
    ctx.events.on("button.pressed", async (e: ButtonEvent) => {
      try {
        if (e.kind === "double") await readText(ctx);
        else if (e.kind === "long") await ask(ctx);
        else await describe(ctx);
      } catch (err) {
        ctx.log("Look failed:", errorCode(err) ?? String(err));
        const why = PROBLEMS[errorCode(err) ?? ""] ?? "Sorry, that didn't work.";
        await show(ctx, { type: "text", text: why, style: "body" });
        await ctx.audio.speak(why).catch(() => {});
      }
    });
  },
  onStop(ctx) {
    ctx.log("Look stopped");
  },
});
