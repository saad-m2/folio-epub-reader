import fs from "node:fs/promises";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { generateEpub2Fixture } from "./generate-epub2-fixture.mjs";
import { generateEpub3Fixture } from "./generate-epub3-fixture.mjs";

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const candidateDir = path.resolve(scriptDir, "..");
const generatedDir = path.join(candidateDir, "web", "generated");
const entryFile = path.join(candidateDir, "src", "reader-checkpoint.ts");
const targetFixture = path.join(generatedDir, "sample.epub");
const targetEpub2Fixture = path.join(generatedDir, "sample-epub2.epub");
const targetBundle = path.join(generatedDir, "reader-checkpoint.js");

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

async function main() {
  await assertReadable(entryFile, "checkpoint entry source");
  const vite = await import("vite").catch((error) => {
    throw new Error("Could not load root Vite. Run `pnpm install --frozen-lockfile` at the repository root.", { cause: error });
  });

  // Remove previous generated assets first so a failed build never leaves stale outputs behind.
  await fs.rm(generatedDir, { recursive: true, force: true });
  await fs.mkdir(generatedDir, { recursive: true });

  await generateEpub3Fixture(targetFixture);
  const epubBytes = await assertNonEmpty(targetFixture, "bundled sample EPUB 3");

  await generateEpub2Fixture(targetEpub2Fixture);
  const epub2Bytes = await assertNonEmpty(targetEpub2Fixture, "bundled sample EPUB 2");

  await vite.build({
    configFile: false,
    root: candidateDir,
    logLevel: "warn",
    resolve: {
      // Resolve epubjs / jszip from the repository root's pinned node_modules.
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
        fileName: () => "reader-checkpoint.js",
      },
      rollupOptions: {
        output: {
          inlineDynamicImports: true,
        },
      },
    },
  });

  const bundleBytes = await assertNonEmpty(targetBundle, "bundled reader-checkpoint.js");
  console.log(
    `Generated candidate-a web assets: sample.epub (${epubBytes} bytes), sample-epub2.epub (${epub2Bytes} bytes), reader-checkpoint.js (${bundleBytes} bytes)`
  );
}

main().catch(async (error) => {
  await fs.rm(generatedDir, { recursive: true, force: true }).catch(() => undefined);
  console.error(`candidate-a web asset build failed: ${error instanceof Error ? error.message : String(error)}`);
  process.exitCode = 1;
});
