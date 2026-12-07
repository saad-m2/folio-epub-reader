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
 * Generates a deterministic, inert, multi-viewport EPUB 2 fixture with NCX
 * navigation, two chapters, specific chapter/anchor markers, local CSS, and an
 * embedded 1x1 PNG image in both chapters.
 *
 * Geometry is realistic for a short book chapter: both chapters are taller than
 * the diagnostic viewport, each fragment target has filler before and after it
 * (so continuous scroll and pagination can place either chapter or fragment
 * without clamping at the end of the scroller), and chapter 1 exceeds epub.js's
 * continuous lookahead on phone widths so chapter-two TOC jumps exercise the
 * real unbuffered section-transition path rather than masking engine issues.
 * Contains only toy text and zero scripts or external links.
 */
export async function generateEpub2Fixture(outputPath) {
  const zip = new JSZip();

  zip.file("mimetype", "application/epub+zip", { compression: "STORE" });
  zip.file(
    "META-INF/container.xml",
    `<?xml version="1.0" encoding="UTF-8"?>` +
      `<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">` +
      `<rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles>` +
      `</container>`,
  );

  zip.file(
    "OEBPS/package.opf",
    `<?xml version="1.0" encoding="UTF-8"?>` +
      `<package xmlns="http://www.idpf.org/2007/opf" xmlns:dc="http://purl.org/dc/elements/1.1/" version="2.0" unique-identifier="id">` +
      `<metadata>` +
      `<dc:title>Benign EPUB 2 Toy Fixture</dc:title>` +
      `<dc:identifier id="id">candidate-a-epub2-benign</dc:identifier>` +
      `<dc:creator>Leaf Spike</dc:creator>` +
      `<dc:language>en</dc:language>` +
      `</metadata>` +
      `<manifest>` +
      `<item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>` +
      `<item id="ch1" href="chapter1.xhtml" media-type="application/xhtml+xml"/>` +
      `<item id="ch2" href="chapter2.xhtml" media-type="application/xhtml+xml"/>` +
      `<item id="css" href="book.css" media-type="text/css"/>` +
      `<item id="image" href="pixel.png" media-type="image/png"/>` +
      `</manifest>` +
      `<spine toc="ncx">` +
      `<itemref idref="ch1"/>` +
      `<itemref idref="ch2"/>` +
      `</spine>` +
      `</package>`,
  );

  zip.file(
    "OEBPS/toc.ncx",
    `<?xml version="1.0" encoding="UTF-8"?>` +
      `<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">` +
      `<head><meta name="dtb:uid" content="candidate-a-epub2-benign"/></head>` +
      `<docTitle><text>Benign EPUB 2 Toy Fixture</text></docTitle>` +
      `<navMap>` +
      `<navPoint id="ch1" playOrder="1">` +
      `<navLabel><text>Chapter 1</text></navLabel>` +
      `<content src="chapter1.xhtml"/>` +
      `<navPoint id="ch1-marker" playOrder="2">` +
      `<navLabel><text>Chapter 1 marker</text></navLabel>` +
      `<content src="chapter1.xhtml#ch1-marker"/>` +
      `</navPoint>` +
      `</navPoint>` +
      `<navPoint id="ch2" playOrder="3">` +
      `<navLabel><text>Chapter 2</text></navLabel>` +
      `<content src="chapter2.xhtml"/>` +
      `<navPoint id="ch2-anchor" playOrder="4">` +
      `<navLabel><text>Chapter 2 anchor</text></navLabel>` +
      `<content src="chapter2.xhtml#ch2-anchor"/>` +
      `</navPoint>` +
      `</navPoint>` +
      `</navMap>` +
      `</ncx>`,
  );

  zip.file(
    "OEBPS/book.css",
    [
      "body { line-height: 1.5; }",
      "img { max-width: 100%; }",
      ".leaf-css-marker { border-left: 4px solid rgb(34, 102, 68); padding-left: 12px; }",
    ].join("\n"),
  );

  zip.file("OEBPS/pixel.png", TINY_PNG_BASE64, { base64: true });

  zip.file(
    "OEBPS/chapter1.xhtml",
    `<?xml version="1.0" encoding="UTF-8"?>` +
      `<html xmlns="http://www.w3.org/1999/xhtml">` +
      `<head><title>Chapter 1</title><link rel="stylesheet" type="text/css" href="book.css"/></head>` +
      `<body>` +
      `<h1>Chapter 1</h1>` +
      `<p>Toy opening paragraph for the inert EPUB 2 reader diagnostic.</p>` +
      fillerParagraphs(4, "ch1-filler") +
      `<p id="ch1-marker" class="leaf-css-marker">Toy EPUB 2 chapter one passage for benign reader verification.</p>` +
      fillerParagraphs(8, "ch1-tail") +
      `<img id="ch1-image" src="pixel.png" alt="Toy pixel"/>` +
      `</body>` +
      `</html>`,
  );

  zip.file(
    "OEBPS/chapter2.xhtml",
    `<?xml version="1.0" encoding="UTF-8"?>` +
      `<html xmlns="http://www.w3.org/1999/xhtml">` +
      `<head><title>Chapter 2</title><link rel="stylesheet" type="text/css" href="book.css"/></head>` +
      `<body>` +
      `<h1>Chapter 2</h1>` +
      `<p>Toy chapter two opening text before the target anchor marker.</p>` +
      fillerParagraphs(4, "ch2-filler") +
      `<p id="ch2-anchor" class="leaf-css-marker">Toy EPUB 2 chapter two anchor marker for NCX navigation checks.</p>` +
      fillerParagraphs(8, "ch2-tail") +
      `<img id="ch2-image" src="pixel.png" alt="Toy pixel chapter two"/>` +
      `</body>` +
      `</html>`,
  );

  await fs.mkdir(path.dirname(outputPath), { recursive: true });
  const bytes = await fixtureBytes(zip);
  await fs.writeFile(outputPath, bytes);
  return bytes.byteLength;
}
