import type { ReaderFontProvider } from "../../../src/renderer/reader-adapter";
import type { AndroidFontRecord, LeafAndroidBridge } from "./bridge/android-bridge";

const loadedFamilies = new Set<string>();
const inFlightLoads = new Map<string, Promise<boolean>>();
const FONT_DATA_BASE64_RE = /^[A-Za-z0-9+/=]+$/;

function canUseFontFace(): boolean {
  return typeof FontFace !== "undefined" && typeof document !== "undefined" && typeof (document as Document & { fonts?: unknown }).fonts !== "undefined";
}

export async function ensureShellFontLoaded(
  bridge: LeafAndroidBridge,
  font: Pick<AndroidFontRecord, "fontId" | "familyName" | "installed">,
): Promise<boolean> {
  if (!font.installed) return false;
  if (!canUseFontFace()) return false;
  if (loadedFamilies.has(font.familyName)) return true;

  const existing = inFlightLoads.get(font.familyName);
  if (existing) return existing;

  const promise = (async (): Promise<boolean> => {
    try {
      const res = await bridge.getFontData({ fontId: font.fontId });
      if (!res.ok) return false;
      if (res.value.familyName !== font.familyName) return false;
      if (res.value.mime !== "font/ttf") return false;
      if (!res.value.dataBase64 || !FONT_DATA_BASE64_RE.test(res.value.dataBase64)) return false;

      const face = new FontFace(res.value.familyName, `url(data:font/ttf;base64,${res.value.dataBase64})`);
      const loaded = await face.load();
      (document.fonts as unknown as { add(face: FontFace): void }).add(loaded);
      loadedFamilies.add(font.familyName);
      return true;
    } catch {
      return false;
    } finally {
      inFlightLoads.delete(font.familyName);
    }
  })();

  inFlightLoads.set(font.familyName, promise);
  return promise;
}

export function createBridgeFontProvider(
  bridge: LeafAndroidBridge,
  getFonts: () => readonly AndroidFontRecord[],
): ReaderFontProvider {
  return {
    async getFontData(family: string) {
      try {
        const fonts = getFonts();
        const entry = fonts.find((item) => item.installed && item.familyName === family);
        if (!entry) return undefined;
        const res = await bridge.getFontData({ fontId: entry.fontId });
        if (!res.ok) return undefined;
        if (res.value.familyName !== family) return undefined;
        if (res.value.mime !== "font/ttf") return undefined;
        if (!res.value.dataBase64 || !FONT_DATA_BASE64_RE.test(res.value.dataBase64)) return undefined;
        return {
          family: res.value.familyName,
          mime: res.value.mime,
          data: res.value.dataBase64,
        };
      } catch {
        return undefined;
      }
    },
  };
}