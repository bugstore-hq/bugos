import { defineApp } from "@bugos/sdk";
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
