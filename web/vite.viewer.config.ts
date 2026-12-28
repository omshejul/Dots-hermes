import { defineConfig, type Plugin } from "vite";
import preact from "@preact/preset-vite";
import { htmlPreview } from "./dev/htmlPreview";

// The web client is light only. Mix the card colors with the theme so saved cards stay readable in dark mode.
const mix = (color: string, share: number, base: string) => `color-mix(in srgb, ${color} ${share}%, var(--ink-${base}))`;
const adaptive: Record<string, string> = {
  "--muted-foreground: #65656d": `--muted-foreground: ${mix("var(--ink-primary)", 68, "surface")}`,
  "--destructive: #c32d25": `--destructive: ${mix("#e0372d", 78, "primary")}`,
  "--destructive-surface: #ffe8e6": `--destructive-surface: ${mix("#e0372d", 13, "surface")}`,
  "--warning: #985500": `--warning: ${mix("#c07000", 68, "primary")}`,
  "--warning-surface: #fff5d9": `--warning-surface: ${mix("#e29e00", 15, "surface")}`,
  "--success: #167a40": `--success: ${mix("#1d9a52", 72, "primary")}`,
  "--info: #1764d6": `--info: ${mix("#2f7df0", 72, "primary")}`,
};

const themedCards: Plugin = {
  name: "themed-cards",
  generateBundle(_, bundle) {
    const frame = bundle["menaka-preview.js"];
    if (frame?.type !== "asset") throw new Error("Missing card runtime");
    let source = String(frame.source);
    for (const [from, to] of Object.entries(adaptive)) {
      if (!source.includes(from)) throw new Error("Card color changed: " + from);
      source = source.replace(from, to);
    }
    frame.source = source;
  },
};

export default defineConfig({
  root: "viewer",
  publicDir: false,
  plugins: [preact(), htmlPreview(), themedCards],
  build: { outDir: "../dist-viewer", emptyOutDir: true, assetsInlineLimit: 0 },
});
