import type { Appearance, PageLayout, ReaderLocation, ReaderMode } from "../../../src/shared/contracts";
import type { TocItem, ReaderSnapshot } from "../../../src/renderer/reader-adapter";
import type { Settings } from "./bridge/android-bridge";

export const SPREAD_BREAKPOINT_PX = 760;

export const DEFAULT_ANDROID_APPEARANCE: Appearance = {
  theme: "system",
  fontSize: 18,
  margin: 24,
  lineHeight: 1.55,
  paragraphSpacing: 0.75,
  fontFamily: "Georgia",
};

export type NormalizedReaderSettings = {
  mode: ReaderMode;
  pageLayout: PageLayout;
  appearance: Appearance;
};

export function normalizeReaderSettings(settings: Settings | null): NormalizedReaderSettings {
  return {
    mode: settings?.mode ?? "continuous",
    pageLayout: settings?.pageLayout ?? "single",
    appearance: settings?.appearance ?? DEFAULT_ANDROID_APPEARANCE,
  };
}

export function resolveEffectivePageLayout(mode: ReaderMode, preferredLayout: PageLayout, viewportWidthPx: number): PageLayout {
  if (mode !== "paginated") return "single";
  if (!Number.isFinite(viewportWidthPx) || viewportWidthPx < SPREAD_BREAKPOINT_PX) return "single";
  return preferredLayout;
}

export function shouldTriggerViewportReflow(
  prev: { width: number; height: number },
  next: { width: number; height: number },
  viewportHint?: { visualHeight?: number; innerHeight?: number },
): boolean {
  if (next.width <= 0 || next.height <= 0) return false;
  if (prev.width <= 0 || prev.height <= 0) return false;
  const dw = Math.abs(next.width - prev.width);
  const dh = Math.abs(next.height - prev.height);
  if (dw >= 2) return true;
  if (dh === 0) return false;
  if (
    viewportHint?.visualHeight !== undefined &&
    viewportHint?.innerHeight !== undefined &&
    viewportHint.innerHeight - viewportHint.visualHeight >= 120
  ) {
    return false;
  }
  if (dh <= 56) return false;
  return true;
}

export function flattenToc(items: TocItem[], depth = 0): Array<{ item: TocItem; depth: number }> {
  const out: Array<{ item: TocItem; depth: number }> = [];
  for (const item of items) {
    out.push({ item, depth });
    if (item.children?.length) out.push(...flattenToc(item.children, depth + 1));
  }
  return out;
}

export function computeReaderStatus(
  snapshot: ReaderSnapshot | null,
  fallbackTitle: string,
  fallbackProgress: number,
): { label: string; percent: number } {
  if (snapshot) {
    const label = snapshot.hasNavigation ? (snapshot.label || snapshot.title) : (snapshot.title || fallbackTitle);
    const percent = Math.round(Math.max(0, Math.min(1, snapshot.progress)) * 100);
    return { label, percent };
  }
  return {
    label: fallbackTitle,
    percent: Math.round(Math.max(0, Math.min(1, fallbackProgress)) * 100),
  };
}