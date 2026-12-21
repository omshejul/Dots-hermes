import { defineConfig } from "vite";
import preact from "@preact/preset-vite";
import { devRelay } from "./dev/relay";
import { htmlPreview } from "./dev/htmlPreview";

// En local, `vite` sert aussi le relais d'appairage (en mémoire) : la même API que la fonction
// Vercel de `api/pair.ts`, sans Upstash.
export default defineConfig({
  plugins: [preact(), devRelay(), htmlPreview()],
  // Keep even the small KaTeX fonts under the host's default-src 'self'.
  build: { assetsInlineLimit: (path) => /\.(woff2?|ttf)$/.test(path) ? false : undefined },
  server: { host: true, port: 5173 },
});
