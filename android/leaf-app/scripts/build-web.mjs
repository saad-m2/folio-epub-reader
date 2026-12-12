import fs from "node:fs/promises";
import path from "node:path";
import { fileURLToPath } from "node:url";
import crypto from "node:crypto";

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const appDir = path.resolve(scriptDir, "..");
const webDir = path.join(appDir, "web");
const generatedDir = path.join(webDir, "generated");
const entryFile = path.join(appDir, "src", "main.tsx");
const targetBundle = path.join(generatedDir, "app.js");
const androidAssetsDir = path.join(appDir, "android", "app", "src", "main", "assets");

async function assertReadable(filePath, description) {
  try {
    await fs.access(filePath);
  } catch {
    throw new Error(`Missing ${description}: ${filePath}`);
  }
}

async function assertNonEmpty(filePath, description) {
  const stats = await fs.stat(filePath).catch(() => undefined);
  if (!stats || !stats.isFile() || stats.size === 0) {
    throw new Error(`Expected non-empty ${description} at ${filePath}`);
  }
  return stats.size;
}

const bundledFontFileName = "LiberationSans-Regular.ttf";
const bundledFontLicenseName = "OFL-Liberation.txt";
const expectedBundledFontSha256 = "f8ace1f892b2bd9dc1792ba7f097fa7588f84fed48321480e04de5390828221f";

async function sha256Hex(filePath) {
  const bytes = await fs.readFile(filePath);
  const hash = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(hash)).map((b) => b.toString(16).padStart(2, "0")).join("");
}

async function copyBundledFontsToAndroidAssets() {
  const assetsStats = await fs.stat(androidAssetsDir).catch(() => undefined);
  if (!assetsStats || !assetsStats.isDirectory()) {
    return false;
  }
  const repoRoot = path.resolve(appDir, "..", "..");
  const sourceFont = path.join(repoRoot, "src", "renderer", "public", "fonts", bundledFontFileName);
  const sourceLicense = path.join(repoRoot, "src", "renderer", "public", "fonts", bundledFontLicenseName);
  await assertReadable(sourceFont, "bundled Liberation Sans font");
  await assertReadable(sourceLicense, "bundled Liberation Sans license");
  const actualSha = await sha256Hex(sourceFont);
  if (actualSha !== expectedBundledFontSha256) {
    throw new Error(`Bundled font SHA-256 mismatch for ${bundledFontFileName}: expected ${expectedBundledFontSha256}, got ${actualSha}`);
  }
  const fontsDir = path.join(androidAssetsDir, "fonts");
  await fs.rm(fontsDir, { recursive: true, force: true });
  await fs.mkdir(fontsDir, { recursive: true });
  await fs.copyFile(sourceFont, path.join(fontsDir, bundledFontFileName));
  await fs.copyFile(sourceLicense, path.join(fontsDir, bundledFontLicenseName));
  return true;
}

async function copyWebToAndroidAssets() {
  const assetsStats = await fs.stat(androidAssetsDir).catch(() => undefined);
  if (!assetsStats || !assetsStats.isDirectory()) {
    return false;
  }

  const publicDir = path.join(androidAssetsDir, "public");
  await fs.rm(publicDir, { recursive: true, force: true });
  await fs.mkdir(publicDir, { recursive: true });
  await fs.cp(webDir, publicDir, { recursive: true });

  const capacitorConfigSrc = path.join(appDir, "capacitor.config.json");
  const capacitorConfigDest = path.join(androidAssetsDir, "capacitor.config.json");
  await fs.copyFile(capacitorConfigSrc, capacitorConfigDest);
  await copyBundledFontsToAndroidAssets();
  return true;
}

async function main() {
  await assertReadable(entryFile, "web entry source");

  const vite = await import("vite").catch((error) => {
    throw new Error(
      "Could not load root Vite. Run the repository's pinned install at the repo root.",
      { cause: error },
    );
  });
  const reactPlugin = await import("@vitejs/plugin-react").catch((error) => {
    throw new Error(
      "Could not load root @vitejs/plugin-react. Run the repository's pinned install at the repo root.",
      { cause: error },
    );
  });
  const react = reactPlugin.default ?? reactPlugin;

  // Clean generated output first so a failed build never leaves stale assets behind.
  await fs.rm(generatedDir, { recursive: true, force: true });
  await fs.mkdir(generatedDir, { recursive: true });

  await vite.build({
    configFile: false,
    root: appDir,
    logLevel: "warn",
    define: {
      "process.env.NODE_ENV": JSON.stringify("production"),
    },
    plugins: [react()],
    resolve: {
      preserveSymlinks: false,
    },
    build: {
      outDir: generatedDir,
      emptyOutDir: false,
      sourcemap: false,
      minify: false,
      target: "es2022",
      lib: {
        entry: entryFile,
        formats: ["es"],
        fileName: () => "app.js",
      },
      rollupOptions: {
        output: {
          inlineDynamicImports: true,
        },
      },
    },
  });

  const bundleBytes = await assertNonEmpty(targetBundle, "bundled app.js");
  const copied = await copyWebToAndroidAssets();
  const suffix = copied ? " and copied web assets into android/app/src/main/assets" : "";
  console.log(`Generated leaf-android-app web bundle: app.js (${bundleBytes} bytes)${suffix}`);
}

main().catch(async (error) => {
  await fs.rm(generatedDir, { recursive: true, force: true }).catch(() => undefined);
  console.error(`leaf-android-app web build failed: ${error instanceof Error ? error.message : String(error)}`);
  process.exitCode = 1;
});
