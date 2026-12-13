import { createHash } from "node:crypto";
import { mkdir, readFile, rm, writeFile, cp } from "node:fs/promises";
import { dirname, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { build, transform } from "esbuild";
import { PurgeCSS } from "purgecss";

const root = dirname(fileURLToPath(import.meta.url));
const repoRoot = resolve(root, "../..");
const outputRoot = resolve(repoRoot, "app/src/main/assets/remote");
const assetsRoot = resolve(outputRoot, "assets");

await rm(outputRoot, { recursive: true, force: true });
await mkdir(assetsRoot, { recursive: true });

const result = await build({
  absWorkingDir: root,
  bundle: true,
  chunkNames: "assets/chunks/[name]-[hash]",
  entryNames: "assets/[name]-[hash]",
  entryPoints: { app: "app.js" },
  format: "esm",
  legalComments: "inline",
  metafile: true,
  minify: true,
  outdir: outputRoot,
  platform: "browser",
  splitting: true,
  target: ["es2022"],
});

const outputs = Object.keys(result.metafile.outputs)
  .map((path) => relative(outputRoot, resolve(root, path)).replaceAll("\\", "/"));
const appPath = outputs.find((path) => path.startsWith("assets/app-") && path.endsWith(".js"));
let cssPath = outputs.find((path) => path.startsWith("assets/app-") && path.endsWith(".css"));
if (!appPath || !cssPath) {
  throw new Error(`esbuild did not emit the expected app bundle (js: ${appPath}, css: ${cssPath})`);
}

// 清除 PureLXC 样式表中未使用的规则与 CSS 变量，完整保留 xterm.js 样式与动态状态类。
const rawCssAbsPath = resolve(outputRoot, cssPath);
const rawCss = await readFile(rawCssAbsPath, "utf8");
const purgeResults = await new PurgeCSS().purge({
  content: [
    resolve(root, "index.html"),
    resolve(root, "app.js"),
    resolve(root, "i18n.js"),
  ],
  css: [{ raw: rawCss }],
  variables: true,
  keyframes: true,
  fontFace: true,
  safelist: {
    standard: [
      "auth-screen",
      "is-open",
      "is-connected",
      "is-error",
      "is-info",
      "is-warn",
      "hidden",
      "active",
      "toast",
      "toast-error",
      "ok",
      "warn",
      "danger",
      "neutral",
    ],
    greedy: [/^xterm/],
  },
});

const minifiedCss = await transform(purgeResults[0].css, {
  loader: "css",
  minify: true,
  legalComments: "inline",
});
const cssHash = createHash("sha256").update(minifiedCss.code).digest("hex").slice(0, 8).toUpperCase();
const purgedCssPath = `assets/app-${cssHash}.css`;
await rm(rawCssAbsPath);
await writeFile(resolve(outputRoot, purgedCssPath), minifiedCss.code, "utf8");
cssPath = purgedCssPath;

await cp(resolve(root, "licenses"), resolve(outputRoot, "licenses"), { recursive: true });
await cp(resolve(root, "favicon.svg"), resolve(outputRoot, "favicon.svg"));

let index = await readFile(resolve(root, "index.html"), "utf8");
index = index
  .replace("./assets/app.css", `./${cssPath}`)
  .replace("./assets/app.js", `./${appPath}`);
await writeFile(resolve(outputRoot, "index.html"), index, "utf8");

const chunks = outputs.filter((path) => path.startsWith("assets/chunks/")).sort();
const appSize = (await readFile(resolve(outputRoot, appPath))).length;
const cssSize = Buffer.byteLength(minifiedCss.code, "utf8");
console.log(
  `remote web: ${appPath} (${appSize} bytes), ${cssPath} (${cssSize} bytes, raw ${Buffer.byteLength(rawCss, "utf8")} bytes), ${chunks.length} chunks`
);
