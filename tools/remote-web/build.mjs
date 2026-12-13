import { mkdir, readFile, rm, writeFile, cp } from "node:fs/promises";
import { dirname, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { build } from "esbuild";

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
const cssPath = outputs.find((path) => path.startsWith("assets/app-") && path.endsWith(".css"));
if (!appPath || !cssPath) {
  throw new Error(`esbuild did not emit the expected app bundle (js: ${appPath}, css: ${cssPath})`);
}

await cp(resolve(root, "licenses"), resolve(outputRoot, "licenses"), { recursive: true });
await cp(resolve(root, "favicon.svg"), resolve(outputRoot, "favicon.svg"));

let index = await readFile(resolve(root, "index.html"), "utf8");
index = index
  .replace("./assets/app.css", `./${cssPath}`)
  .replace("./assets/app.js", `./${appPath}`);
await writeFile(resolve(outputRoot, "index.html"), index, "utf8");

const chunks = outputs.filter((path) => path.startsWith("assets/chunks/")).sort();
const appSize = (await readFile(resolve(outputRoot, appPath))).length;
console.log(`remote web: ${appPath} (${appSize} bytes), ${cssPath}, ${chunks.length} chunks`);
