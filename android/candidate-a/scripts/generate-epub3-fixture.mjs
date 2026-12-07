import fs from "node:fs/promises";
import { createRequire } from "node:module";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { fillerParagraphs } from "./fixture-text.mjs";

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(scriptDir, "..", "..", "..");
const requireFromRoot = createRequire(path.join(repoRoot, "package.json"));
const JSZip = requireFromRoot("jszip");

const DETERMINISTIC_DATE = new Date("2026-01-01T00:00:00Z");
const TINY_PNG_BASE64 =
  "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9Wl7l+0AAAAASUVORK5CYII=";

async function fixtureBytes(zip) {
  for (const entry of Object.values(zip.files)) {
    entry.date = DETERMINISTIC_DATE;
  }
  return zip.generateAsync({ type: "nodebuffer", compression: "DEFLATE" });
}

/**
 * Generates a deterministic, inert, multi-viewport EPUB 3 fixture with an EPUB 3
 * Nav TOC (two chapters plus a fragment in each), local CSS with a
 * fixture-specific marker rule, and an embedded 1x1 PNG per chapter.
 *
 * Geometry is realistic for a short book chapter: both chapters are taller than
 * the diagnostic viewport, each fragment target has filler before and after it
 * (so continuous scroll and pagination can place either chapter or fragment
 * without clamping at the end of the scroller), and chapter 1 exceeds epub.js's
 * continuous lookahead on phone widths so chapter-two TOC jumps exercise the
 * real unbuffered section-transition path rather than masking engine issues.
 * Contains only toy text and zero scripts, forms or external links.
 *
 * The desktop fixture generator is left untouched; this file owns the Android
 * diagnostic fixture so its geometry can change without affecting desktop tests.
 */
export async function generateEpub3Fixture(outputPath) {
  const zip = new JSZip();

  zip.file("mimetype", "application/epub+zip", { compression: "STORE" });
  zip.file(
    "META-INF/container.xml",
    `<?xml version="1.0" encoding="UTF-8"?>` +
      `<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">` +
      `<rootfiles><rootfile full-path="EPUB/package.opf" media-type="application/oebps-package+xml"/></rootfiles>` +
      `</container>`,
  );

  zip.file(
    "EPUB/package.opf",
    `<?xml version="1.0" encoding="UTF-8"?>` +
      `<package xmlns="http://www.idpf.org/2007/opf" xmlns:dc="http://purl.org/dc/elements/1.1/" version="3.0" unique-identifier="id">` +
      `<metadata>` +
      `<dc:identifier id="id">candidate-a-epub3-benign</dc:identifier>` +
      `<dc:title>Nested EPUB 3 Toy Fixture</dc:title>` +
      `<dc:creator>Leaf Spike</dc:creator>` +
      `<dc:language>en</dc:language>` +
      `<meta property="dcterms:modified">2026-01-01T00:00:00Z</meta>` +
      `</metadata>` +
      `<manifest>` +
      `<item id="nav" href="nav.xhtml" properties="nav" media-type="application/xhtml+xml"/>` +
      `<item id="one" href="one.xhtml" media-type="application/xhtml+xml"/>` +
      `<item id="two" href="two.xhtml" media-type="application/xhtml+xml"/>` +
      `<item id="css" href="style.css" media-type="text/css"/>` +
      `<item id="image" href="pixel.png" media-type="image/png"/>` +
      `</manifest>` +
      `<spine>` +
      `<itemref idref="one"/>` +
      `<itemref idref="two"/>` +
      `</spine>` +
      `</package>`,
  );

  zip.file(
    "EPUB/nav.xhtml",
    `<?xml version="1.0" encoding="UTF-8"?>` +
      `<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">` +
      `<head><title>Contents</title></head>` +
      `<body>` +
      `<nav epub:type="toc">` +
      `<ol>` +
      `<li><a href="one.xhtml">First</a><ol><li><a href="one.xhtml#inner">Inner fragment</a></li></ol></li>` +
      `<li><a href="two.xhtml">Second</a><ol><li><a href="two.xhtml#two-anchor">Second anchor</a></li></ol></li>` +
      `</ol>` +
      `</nav>` +
      `</body>` +
      `</html>`,
  );

  zip.file(
    "EPUB/style.css",
    [
      "body { line-height: 1.5; }",
      "img { max-width: 100%; }",
      ".leaf-css-marker { border-left: 4px solid rgb(34, 102, 68); padding-left: 12px; }",
    ].join("\n"),
  );

  zip.file("EPUB/pixel.png", TINY_PNG_BASE64, { base64: true });

  zip.file(
    "EPUB/one.xhtml",
    `<?xml version="1.0" encoding="UTF-8"?>` +
      `<html xmlns="http://www.w3.org/1999/xhtml">` +
      `<head><title>First</title><link rel="stylesheet" type="text/css" href="style.css"/></head>` +
      `<body>` +
      `<h1>First</h1>` +
      `<p>Synthetic EPUB 3 chapter one opens the deterministic geometry fixture.</p>` +
      fillerParagraphs(4, "one-filler") +
      `<p id="inner" class="leaf-css-marker">Nested navigation resolves inside the first chapter.</p>` +
      fillerParagraphs(8, "one-tail") +
      `<img id="one-image" src="pixel.png" alt="Toy pixel one"/>` +
      `</body>` +
      `</html>`,
  );

  zip.file(
    "EPUB/two.xhtml",
    `<?xml version="1.0" encoding="UTF-8"?>` +
      `<html xmlns="http://www.w3.org/1999/xhtml">` +
      `<head><title>Second</title><link rel="stylesheet" type="text/css" href="style.css"/></head>` +
      `<body>` +
      `<h1>Second</h1>` +
      `<p>Synthetic EPUB 3 chapter two follows the first chapter in the spine.</p>` +
      fillerParagraphs(4, "two-filler") +
      `<p id="two-anchor" class="leaf-css-marker">Second chapter anchor marker for EPUB 3 Nav navigation checks.</p>` +
      fillerParagraphs(8, "two-tail") +
      `<img id="two-image" src="pixel.png" alt="Toy pixel two"/>` +
      `</body>` +
      `</html>`,
  );

  await fs.mkdir(path.dirname(outputPath), { recursive: true });
  const bytes = await fixtureBytes(zip);
  await fs.writeFile(outputPath, bytes);
  return bytes.byteLength;
}
