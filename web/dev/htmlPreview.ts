import { build } from "esbuild";
import type { Plugin } from "vite";

// Classic script so the opaque-origin iframe can load it under the existing
// script-src 'self' policy, without enabling CORS, eval, inline scripts or WASM.
export function htmlPreview(): Plugin {
  const fileName = "menaka-preview.js";
  async function bundle() {
    const result = await build({
      entryPoints: ["src/preview/frame.ts"],
      bundle: true, write: false, target: "es2022", format: "iife",
      minify: true, define: { "import.meta.url": "undefined", "process": "undefined" },
      loader: { ".guest": "text" }, external: ["module"], // Unreachable Node-only branch of QuickJS.
    });
    return result.outputFiles[0].text;
  }
  return {
    name: "html-preview",
    configureServer(server) {
      server.middlewares.use("/" + fileName, async (_req, res, next) => {
        try {
          res.setHeader("Content-Type", "text/javascript");
          res.end(await bundle());
        } catch (error) {
          next(error);
        }
      });
    },
    async generateBundle() {
      this.emitFile({ type: "asset", fileName, source: await bundle() });
    },
  };
}
