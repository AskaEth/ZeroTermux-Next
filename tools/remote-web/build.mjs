import { spawnSync } from "node:child_process";
import { mkdir, readFile, rm, writeFile, cp } from "node:fs/promises";
import { dirname, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { build } from "esbuild";

const root = dirname(fileURLToPath(import.meta.url));
const repoRoot = resolve(root, "../..");
// `--preview` builds a local preview with the in-page mock backend (?mock=<scenario>)
// into preview/; the default build is the bundle the app ships, which has no mock.
const preview = process.argv.includes("--preview");
const outputRoot = preview ? resolve(root, "preview") : resolve(repoRoot, "app/src/main/assets/remote");
const assetsRoot = resolve(outputRoot, "assets");

// The language packs and icon table are generated from the app's resources;
// building always refreshes them so strings.xml/drawable edits can never ship
// stale. Both scripts are plain python3 with no dependencies.
for (const script of ["export_i18n.py", "export_icons.py"]) {
  const run = spawnSync("python", [resolve(root, script)], { stdio: "inherit" });
  if (run.error || run.status !== 0) {
    const alt = spawnSync("python3", [resolve(root, script)], { stdio: "inherit" });
    if (alt.error || alt.status !== 0) {
      throw new Error(`${script} failed; install python3 or run the export scripts manually`);
    }
  }
}

await rm(outputRoot, { recursive: true, force: true });
await mkdir(assetsRoot, { recursive: true });

const result = await build({
  absWorkingDir: root,
  bundle: true,
  define: { ZT_PREVIEW: String(preview) },
  chunkNames: "assets/chunks/[name]-[hash]",
  entryNames: "assets/[name]-[hash]",
  entryPoints: { app: "src/main.js" },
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
// The page icon is the app's own icon, taken from its one source.
await cp(resolve(repoRoot, "doc/icon/zerotermux-next-icon.svg"), resolve(outputRoot, "favicon.svg"));

let index = await readFile(resolve(root, "index.html"), "utf8");
index = index
  .replace("./assets/app.css", `./${cssPath}`)
  .replace("./assets/app.js", `./${appPath}`);
await writeFile(resolve(outputRoot, "index.html"), index, "utf8");

const chunks = outputs.filter((path) => path.startsWith("assets/chunks/")).sort();
const appSize = (await readFile(resolve(outputRoot, appPath))).length;
const cssSize = (await readFile(resolve(outputRoot, cssPath))).length;
console.log(
  `remote web: ${appPath} (${appSize} bytes), ${cssPath} (${cssSize} bytes), ${chunks.length} chunks`
);
