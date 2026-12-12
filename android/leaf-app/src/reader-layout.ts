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
  fontFamily: "Liberation Sans Reader",
};

export const APPEARANCE_BOUNDS = {
  fontSize: { min: 12, max: 36, step: 1 },
  margin: { min: 16, max: 120, step: 8 },
  lineHeight: { min: 1.1, max: 2.5, step: 0.1 },
  paragraphSpacing: { min: 0, max: 4, step: 0.1 },
} as const;

const MIN_READABLE_COLUMN_PX = 240;
const MIN_VIEWPORT_PX = 240;

export function clampEffectiveMargin(
  requestedMarginPx: number,
  viewportWidthPx: number,
  effectivePageLayout: PageLayout,
): { margin: number; clamped: boolean } {
  const requested = Number.isFinite(requestedMarginPx)
    ? Math.max(APPEARANCE_BOUNDS.margin.min, Math.min(APPEARANCE_BOUNDS.margin.max, Math.round(requestedMarginPx)))
    : APPEARANCE_BOUNDS.margin.min;
  const safeViewport = Number.isFinite(viewportWidthPx) && viewportWidthPx > 0 ? viewportWidthPx : MIN_VIEWPORT_PX;
  const pageWidth = effectivePageLayout === "double" ? Math.max(MIN_VIEWPORT_PX, safeViewport / 2) : Math.max(MIN_VIEWPORT_PX, safeViewport);
  const maxSafeMargin = Math.max(APPEARANCE_BOUNDS.margin.min, Math.floor((pageWidth - MIN_READABLE_COLUMN_PX) / 2));
  const margin = Math.max(APPEARANCE_BOUNDS.margin.min, Math.min(requested, maxSafeMargin));
  return { margin, clamped: margin < requested };
}

export function resolveEffectiveAppearance(
  appearance: Appearance,
  viewportWidthPx: number,
  effectivePageLayout: PageLayout,
  installedFamilies?: readonly string[],
): { appearance: Appearance; marginClamped: boolean; requestedMargin: number } {
  const requestedMargin = Number.isFinite(appearance.margin) ? appearance.margin : DEFAULT_ANDROID_APPEARANCE.margin;
  const marginResult = clampEffectiveMargin(requestedMargin, viewportWidthPx, effectivePageLayout);
  let fontFamily = appearance.fontFamily;
  if (installedFamilies && installedFamilies.length > 0 && !installedFamilies.includes(fontFamily)) {
    fontFamily = installedFamilies.includes(DEFAULT_ANDROID_APPEARANCE.fontFamily)
      ? DEFAULT_ANDROID_APPEARANCE.fontFamily
      : installedFamilies[0] ?? DEFAULT_ANDROID_APPEARANCE.fontFamily;
  }
  return {
    appearance: {
      ...appearance,
      margin: marginResult.margin,
      fontFamily,
    },
    marginClamped: marginResult.clamped,
    requestedMargin,
  };
}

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