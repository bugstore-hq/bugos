// Explore: tap to identify a plant, animal, fungus or landmark. Double-tap to hear what you have found.
import { defineApp, errorCode } from "@bugos/sdk";
import type { AppContext, Block } from "@bugos/sdk";

interface Observation {
  at: number;
  text: string;
  confidence: number | null;
}

const SAFETY = "Never use this to decide whether something is safe to eat or touch.";
const MAX_SAVED = 50;

function certainty(confidence: number | undefined): string {
  if (confidence === undefined) return "I can't tell how reliable this is.";
  if (confidence >= 0.8) return "I'm fairly confident, but I can be wrong.";
  if (confidence >= 0.5) return "I'm not sure about this.";
  return "This is only a guess.";
}

async function observations(ctx: AppContext): Promise<Observation[]> {
  return (await ctx.storage.get<Observation[]>("observations")) ?? [];
}

async function show(ctx: AppContext, ...blocks: Block[]) {
  const saved = await observations(ctx);
  await ctx.ui.render({
    blocks: [
      { type: "camera" },
      ...blocks,
      ...(saved.length
        ? ([
            { type: "text", text: `${saved.length} saved observation${saved.length === 1 ? "" : "s"}`, style: "caption" },
            { type: "list", items: saved.slice(0, 5).map((o) => ({ title: o.text, subtitle: new Date(o.at).toLocaleDateString() })) },
            { type: "actions", items: [{ id: "clear", label: "Clear list", style: "secondary" }] },
          ] as Block[])
        : []),
      { type: "trigger", hints: ["Tap to identify", "Double-tap to hear your list"] },
    ],
  });
}

async function say(ctx: AppContext, text: string) {
  if (await ctx.settings.get<boolean>("speak")) await ctx.audio.speak(text);
}

async function identify(ctx: AppContext) {
  await show(ctx, { type: "status", text: "Identifying…", busy: true });
  const image = await ctx.camera.capture();
  const result = await ctx.ai.vision.analyze({
    image,
    prompt: "Identify the species or landmark in this image. Reply in at most two short sentences: the most likely name, then one interesting fact. Say so if you cannot tell.",
  });
  if (await ctx.settings.get<boolean>("save")) {
    const saved = [{ at: Date.now(), text: result.text, confidence: result.confidence ?? null }, ...(await observations(ctx))].slice(0, MAX_SAVED);
    await ctx.storage.set("observations", saved);
  }
  await show(ctx, { type: "text", text: result.text, style: "result" }, { type: "text", text: `${certainty(result.confidence)} ${SAFETY}`, style: "caption" });
  await say(ctx, `${result.text} ${certainty(result.confidence)} ${SAFETY}`);
}

async function recap(ctx: AppContext) {
  const saved = await observations(ctx);
  if (!saved.length) return say(ctx, "You haven't saved any observations yet.");
  await say(ctx, `You have ${saved.length} saved observation${saved.length === 1 ? "" : "s"}. The latest: ${saved[0].text}`);
}

const home = (ctx: AppContext) => show(ctx, { type: "text", text: "Point at a plant, an animal or a landmark and tap the button.", style: "body" }, { type: "text", text: SAFETY, style: "caption" });

export default defineApp({
  async onStart(ctx) {
    await home(ctx);
    ctx.events.on("ui.action", async ({ actionId }) => {
      if (actionId !== "clear") return;
      await ctx.storage.delete("observations");
      await home(ctx);
    });
    ctx.events.on("button.pressed", async (e) => {
      try {
        if (e.kind === "double") await recap(ctx);
        else await identify(ctx);
      } catch (err) {
        ctx.log("Explore failed:", errorCode(err) ?? String(err));
        const why = errorCode(err) === "MODEL_NOT_INSTALLED" ? "I need a vision model for that. You can add one in Models." : "Sorry, I couldn't identify that.";
        await show(ctx, { type: "text", text: why, style: "body" });
        await ctx.audio.speak(why).catch(() => {});
      }
    });
  },
});
