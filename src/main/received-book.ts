import fs from "node:fs/promises";
import path from "node:path";
import JSZip from "jszip";
import { limits } from "../shared/contracts";
import type { LibraryRepository } from "./library";

export type ReceivedEpubCover = {
  mime: "image/jpeg" | "image/png" | "image/webp";
  data: string;
};

export type ValidatedReceivedEpubMetadata = {
  title: string;
  author: string;
  packageId?: string;
  cover?: ReceivedEpubCover;
};

export class ReceivedEpubError extends Error {
  constructor(readonly code: "INVALID_EPUB" | "UNSUPPORTED_EPUB" | "QUOTA_EXCEEDED" | "SOURCE_CHANGED") {
    super(code);
    this.name = "ReceivedEpubError";
  }
}

function decodeXmlEntities(input: string): string {
  return input
    .replace(/&amp;/g, "&")
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&quot;/g, "\"")
    .replace(/&apos;/g, "'")
    .replace(/&#(\d+);/g, (_m, dec) => String.fromCodePoint(Number.parseInt(dec, 10)))
    .replace(/&#x([0-9a-fA-F]+);/g, (_m, hex) => String.fromCodePoint(Number.parseInt(hex, 16)))
    .trim();
}

function stripTags(input: string): string {
  return decodeXmlEntities(input.replace(/<[^>]+>/g, " ").replace(/\s+/g, " ").trim());
}

function parseAttributes(tag: string): Record<string, string> {
  const attrs: Record<string, string> = {};
  const attrRe = /([A-Za-z_][\w:.-]*)\s*=\s*(?:"([^"]*)"|'([^']*)')/g;
  let m: RegExpExecArray | null;
  while ((m = attrRe.exec(tag)) !== null) {
    attrs[m[1]!] = decodeXmlEntities(m[2] ?? m[3] ?? "");
  }
  return attrs;
}

function extractFirstTagText(xml: string, localName: string): string | undefined {
  const re = new RegExp(`<(?:[A-Za-z_][\\w.-]*:)?${localName}\\b[^>]*>([\\s\\S]*?)</(?:[A-Za-z_][\\w.-]*:)?${localName}>`, "i");
  const match = re.exec(xml);
  if (!match) return undefined;
  const text = stripTags(match[1]!);
  return text.length > 0 ? text : undefined;
}

function extractPackageId(packageXml: string): string | undefined {
  const pkgTagMatch = /<(?:[A-Za-z_][\w.-]*:)?package\b[^>]*>/i.exec(packageXml);
  const uniqueIdAttr = pkgTagMatch ? parseAttributes(pkgTagMatch[0])["unique-identifier"] : undefined;
  if (uniqueIdAttr) {
    const idRe = /<(?:[A-Za-z_][\w.-]*:)?identifier\b([^>]*)>([\s\S]*?)<\/(?:[A-Za-z_][\w.-]*:)?identifier>/gi;
    let m: RegExpExecArray | null;
    while ((m = idRe.exec(packageXml)) !== null) {
      const attrs = parseAttributes(m[1]!);
      if (attrs.id === uniqueIdAttr) {
        const value = stripTags(m[2]!);
        if (value) return value.slice(0, 500);
      }
    }
  }
  const fallback = extractFirstTagText(packageXml, "identifier");
  return fallback ? fallback.slice(0, 500) : undefined;
}

async function extractCoverFromPackage(
  archive: JSZip,
  packagePath: string,
  packageXml: string,
): Promise<ReceivedEpubCover | undefined> {
  let coverId: string | undefined;
  const metaRe = /<(?:[A-Za-z_][\w.-]*:)?meta\b[^>]*>/gi;
  let metaMatch: RegExpExecArray | null;
  while ((metaMatch = metaRe.exec(packageXml)) !== null) {
    const attrs = parseAttributes(metaMatch[0]);
    if (attrs.name?.toLowerCase() === "cover" && attrs.content) {
      coverId = attrs.content;
      break;
    }
  }

  let coverHref: string | undefined;
  let coverMime: string | undefined;
  const itemRe = /<(?:[A-Za-z_][\w.-]*:)?item\b[^>]*>/gi;
  let itemMatch: RegExpExecArray | null;
  while ((itemMatch = itemRe.exec(packageXml)) !== null) {
    const attrs = parseAttributes(itemMatch[0]);
    const props = (attrs.properties ?? "").split(/\s+/);
    const isCover = (coverId && attrs.id === coverId) || props.includes("cover-image");
    if (isCover && attrs.href) {
      coverHref = attrs.href;
      coverMime = attrs["media-type"];
      break;
    }
  }
  if (!coverHref) return undefined;
  if (coverMime !== "image/jpeg" && coverMime !== "image/png" && coverMime !== "image/webp") return undefined;

  const base = new URL(`https://archive.invalid/${packagePath}`);
  let coverPath: string;
  try {
    const resolved = new URL(coverHref, base);
    if (resolved.origin !== base.origin) return undefined;
    coverPath = decodeURIComponent(resolved.pathname.slice(1));
  } catch {
    return undefined;
  }

  const coverFile = archive.file(coverPath);
  if (!coverFile) return undefined;
  let coverBytes: Uint8Array;
  try {
    coverBytes = await coverFile.async("uint8array");
  } catch {
    return undefined;
  }
  if (coverBytes.byteLength === 0 || coverBytes.byteLength > limits.maxEntryBytes) return undefined;
  return {
    mime: coverMime,
    data: Buffer.from(coverBytes).toString("base64"),
  };
}

export async function validateReceivedEpubBuffer(
  bytes: Buffer,
  fallback: { title?: string; author?: string; packageId?: string } = {},
): Promise<ValidatedReceivedEpubMetadata> {
  if (bytes.byteLength === 0 || bytes.byteLength > limits.maxTrustedArchiveBytes) {
    throw new ReceivedEpubError(bytes.byteLength > limits.maxTrustedArchiveBytes ? "QUOTA_EXCEEDED" : "INVALID_EPUB");
  }
  let archive: JSZip;
  try {
    archive = await JSZip.loadAsync(bytes);
  } catch {
    throw new ReceivedEpubError("INVALID_EPUB");
  }
  if (archive.file("META-INF/encryption.xml")) {
    throw new ReceivedEpubError("UNSUPPORTED_EPUB");
  }
  const container = archive.file("META-INF/container.xml");
  if (!container) {
    throw new ReceivedEpubError("INVALID_EPUB");
  }
  let containerXml: string;
  try {
    containerXml = await container.async("text");
  } catch {
    throw new ReceivedEpubError("INVALID_EPUB");
  }
  if (/<!\s*(?:DOCTYPE|ENTITY)\b/i.test(containerXml)) {
    throw new ReceivedEpubError("UNSUPPORTED_EPUB");
  }
  const rootMatch = /<rootfile\b[^>]*\bfull-path\s*=\s*["']([^"']+)["']/i.exec(containerXml);
  if (!rootMatch || !rootMatch[1]) {
    throw new ReceivedEpubError("INVALID_EPUB");
  }
  const packagePath = rootMatch[1];
  const packageFile = archive.file(packagePath);
  if (!packageFile) {
    throw new ReceivedEpubError("INVALID_EPUB");
  }
  let packageXml: string;
  try {
    packageXml = await packageFile.async("text");
  } catch {
    throw new ReceivedEpubError("INVALID_EPUB");
  }
  if (/<!\s*(?:DOCTYPE|ENTITY)\b/i.test(packageXml)) {
    throw new ReceivedEpubError("UNSUPPORTED_EPUB");
  }
  if (
    /\brendition:layout\s*=\s*["']pre-paginated["']/i.test(packageXml)
    || /<meta\b[^>]*(?:property|name)\s*=\s*["']rendition:layout["'][^>]*(?:content\s*=\s*["']pre-paginated["']|>\s*pre-paginated\s*<)/i.test(packageXml)
    || /\bproperties\s*=\s*["'][^"']*\brendition:layout-pre-paginated\b/i.test(packageXml)
    || /\bmedia-overlay\s*=/i.test(packageXml)
    || /\bmedia-type\s*=\s*["']application\/smil\+xml["']/i.test(packageXml)
    || /\bmedia:duration\b/i.test(packageXml)
    || /\bproperties\s*=\s*["'][^"']*\bscripted\b/i.test(packageXml)
  ) {
    throw new ReceivedEpubError("UNSUPPORTED_EPUB");
  }

  const title = (extractFirstTagText(packageXml, "title") ?? fallback.title ?? "Untitled book").slice(0, 500);
  const author = (extractFirstTagText(packageXml, "creator") ?? fallback.author ?? "Unknown author").slice(0, 500);
  const packageId = extractPackageId(packageXml) ?? fallback.packageId;
  const cover = await extractCoverFromPackage(archive, packagePath, packageXml);

  return {
    title: title || "Untitled book",
    author: author || "Unknown author",
    ...(packageId ? { packageId } : {}),
    ...(cover ? { cover } : {}),
  };
}

export function sanitizeReceivedEpubFileName(titleOrName: string, contentHash: string): string {
  const base = titleOrName
    .replace(/\.epub$/i, "")
    .replace(/[<>:"/\\|?*\x00-\x1f]/g, " ")
    .replace(/\s+/g, " ")
    .trim()
    .replace(/[. ]+$/g, "");
  const clipped = (base || `book-${contentHash.slice(0, 8)}`).slice(0, 120);
  // Avoid Windows reserved device names (CON, PRN, AUX, NUL, COM1-9, LPT1-9)
  const safe = /^(?:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])$/i.test(clipped)
    ? `${clipped}-${contentHash.slice(0, 6)}`
    : clipped;
  return `${safe}.epub`;
}

export async function finalizeReceivedEpubFile(options: {
  tempFilePath: string;
  receivedBooksDir: string;
  contentHash: string;
  suggestedTitle: string;
  suggestedAuthor?: string;
  suggestedPackageId?: string;
  repository: LibraryRepository;
}): Promise<{
  outcome: "imported" | "relinked" | "already_present";
  bookId: string;
  title: string;
  author: string;
  filePath: string;
}> {
  const { tempFilePath, receivedBooksDir, contentHash, suggestedTitle, suggestedAuthor, suggestedPackageId, repository } = options;

  const bytes = await fs.readFile(tempFilePath);
  const meta = await validateReceivedEpubBuffer(bytes, {
    title: suggestedTitle,
    author: suggestedAuthor,
    packageId: suggestedPackageId,
  });

  await fs.mkdir(receivedBooksDir, { recursive: true });
  const baseName = sanitizeReceivedEpubFileName(meta.title || suggestedTitle, contentHash);
  let targetPath = path.join(receivedBooksDir, baseName);
  try {
    await fs.access(targetPath);
    // Avoid overwriting an existing unrelated file with the same title
    const stem = baseName.replace(/\.epub$/i, "");
    targetPath = path.join(receivedBooksDir, `${stem}-${contentHash.slice(0, 8)}.epub`);
  } catch {
    // Target path does not exist yet
  }

  await fs.rename(tempFilePath, targetPath);
  const stat = await fs.stat(targetPath);

  const existing = repository.findByHash(contentHash);
  if (existing) {
    let existingAccessible = false;
    try {
      await fs.access(existing.source_path);
      existingAccessible = true;
    } catch {
      existingAccessible = false;
    }
    if (existingAccessible) {
      // Remove duplicate newly written file since existing reference is intact
      if (path.resolve(existing.source_path) !== path.resolve(targetPath)) {
        await fs.unlink(targetPath).catch(() => undefined);
      }
      return {
        outcome: "already_present",
        bookId: existing.id,
        title: existing.title,
        author: existing.author,
        filePath: existing.source_path,
      };
    }
    repository.replace(existing.id, {
      sourcePath: path.resolve(targetPath),
      size: stat.size,
      mtimeMs: stat.mtimeMs,
      hash: contentHash,
      title: meta.title,
      author: meta.author,
      packageId: meta.packageId,
      cover: meta.cover,
      preserveProgress: true,
    });
    return {
      outcome: "relinked",
      bookId: existing.id,
      title: meta.title,
      author: meta.author,
      filePath: path.resolve(targetPath),
    };
  }

  const bookId = repository.add({
    sourcePath: path.resolve(targetPath),
    size: stat.size,
    mtimeMs: stat.mtimeMs,
    hash: contentHash,
    title: meta.title,
    author: meta.author,
    packageId: meta.packageId,
    cover: meta.cover,
  });
  return {
    outcome: "imported",
    bookId,
    title: meta.title,
    author: meta.author,
    filePath: path.resolve(targetPath),
  };
}
