import { createRequire } from 'node:module';
import { describe, expect, it, vi } from 'vitest';
// @ts-expect-error epubjs internal ESM module has no ambient type declaration
import SrcContinuousViewManager from 'epubjs/src/managers/continuous/index.js';
// @ts-expect-error epubjs internal ESM module has no ambient type declaration
import SrcDefaultViewManager from 'epubjs/src/managers/default/index.js';

const require = createRequire(import.meta.url);
const LibContinuousViewManager = require('epubjs/lib/managers/continuous/index.js').default;
const LibDefaultViewManager = require('epubjs/lib/managers/default/index.js').default;

const DPR = 2.625;
const CONTAINER_TOP = 100;
const CONTAINER_HEIGHT = 260;

type FakeSection = {
  index: number;
  href: string;
  cfiBase: string;
  prev: () => FakeSection | undefined;
  next: () => FakeSection | undefined;
};

function quantizeDown(value: number, dpr = DPR): number {
  return Math.floor(value * dpr) / dpr;
}

function quantizeNearest(value: number, dpr = DPR): number {
  return Math.round(value * dpr) / dpr;
}

function createQuantizedContainer(getMaxScroll: () => number) {
  let scrollTop = 0;
  let scrollLeft = 0;
  const container = document.createElement('div');
  Object.defineProperty(container, 'scrollTop', {
    get: () => scrollTop,
    set: (value: number) => {
      const clamped = Math.max(0, Math.min(getMaxScroll(), Number(value) || 0));
      scrollTop = quantizeDown(clamped);
    },
    configurable: true,
  });
  Object.defineProperty(container, 'scrollLeft', {
    get: () => scrollLeft,
    set: (value: number) => {
      scrollLeft = Math.max(0, Number(value) || 0);
    },
    configurable: true,
  });
  Object.defineProperty(container, 'scrollHeight', {
    get: () => getMaxScroll() + CONTAINER_HEIGHT,
    configurable: true,
  });
  vi.spyOn(container, 'getBoundingClientRect').mockImplementation(
    () =>
      ({
        top: CONTAINER_TOP,
        bottom: CONTAINER_TOP + CONTAINER_HEIGHT,
        left: 0,
        right: 390,
        width: 390,
        height: CONTAINER_HEIGHT,
      }) as DOMRect,
  );
  return container;
}

function createFakeView(
  section: FakeSection,
  initialHeight: number,
  getOffsetTop: () => number,
  getScrollTop: () => number,
  locationMap: Record<string, { left: number; top: number }> = {},
) {
  let cssHeight = 0;
  let prevHeight = 0;
  const listeners = new Map<string, Array<(payload: any) => void>>();
  const view: any = {
    section,
    index: section.index,
    displayed: false,
    expanded: false,
    contents: { document: { body: {} } },
    on(event: string, fn: (payload: any) => void) {
      const list = listeners.get(event) ?? [];
      list.push(fn);
      listeners.set(event, list);
    },
    emitResize(nextHeight: number) {
      const delta = nextHeight - prevHeight;
      cssHeight = nextHeight;
      prevHeight = nextHeight;
      for (const fn of listeners.get('resized') ?? []) {
        fn({ width: 390, height: nextHeight, widthDelta: 0, heightDelta: delta });
      }
    },
    display: vi.fn(async () => {
      view.emitResize(initialHeight);
      view.displayed = true;
      return view;
    }),
    show: vi.fn(),
    hide: vi.fn(),
    destroy: vi.fn(),
    width: () => 390,
    height: () => cssHeight,
    renderedHeight: () => quantizeNearest(cssHeight),
    offset: () => ({ top: Math.floor(getOffsetTop()), left: 0 }),
    position: () => {
      const top = CONTAINER_TOP + getOffsetTop() - getScrollTop();
      const height = quantizeNearest(cssHeight);
      return {
        top,
        bottom: top + height,
        left: 0,
        right: 390,
        width: 390,
        height,
      } as DOMRect;
    },
    locationOf: (target: string) => locationMap[target] ?? { left: 0, top: 0 },
  };
  return view;
}

function createHarness(ContinuousManager: any, options: { ch1InitialHeight?: number; ch2Height?: number; locationMap?: Record<string, { left: number; top: number }> } = {}) {
  const ch1InitialHeight = options.ch1InitialHeight ?? 1801;
  const ch2Height = options.ch2Height ?? 1600;
  const ch1: FakeSection = {
    index: 0,
    href: 'chapter1.xhtml',
    cfiBase: '/6/4',
    prev: () => undefined,
    next: () => ch2,
  };
  const ch2: FakeSection = {
    index: 1,
    href: 'chapter2.xhtml',
    cfiBase: '/6/6',
    prev: () => ch1,
    next: () => undefined,
  };

  const viewList: any[] = [];
  const totalHeight = () => viewList.reduce((sum, view) => sum + view.renderedHeight(), 0);
  const container = createQuantizedContainer(() => Math.max(0, totalHeight() - CONTAINER_HEIGHT));

  const offsetOfView = (targetView: any): number => {
    let top = 0;
    for (const view of viewList) {
      if (view === targetView) return top;
      top += view.renderedHeight();
    }
    return top;
  };

  const manager = Object.create(ContinuousManager.prototype);
  manager.settings = {
    axis: 'vertical',
    direction: 'ltr',
    fullsize: false,
    offset: 500,
    offsetDelta: 250,
    afterScrolledTimeout: 10,
  };
  manager.isPaginated = false;
  manager.layout = {
    name: 'reflowable',
    height: CONTAINER_HEIGHT,
    props: { name: 'reflowable', spread: false, delta: 390 },
    count: (length: number, pageHeight: number) => ({ pages: Math.max(1, Math.ceil(length / pageHeight)) }),
  };
  manager.container = container;
  manager.stage = { bounds: () => container.getBoundingClientRect() };
  manager._bounds = container.getBoundingClientRect();
  manager.scrollTop = 0;
  manager.scrollLeft = 0;
  manager.ignore = false;
  manager.emit = vi.fn();
  manager._scrolled = vi.fn();
  manager.afterDisplayed = vi.fn();
  manager.afterResized = vi.fn();
  manager.updateAxis = vi.fn();
  manager.updateWritingMode = vi.fn();
  manager.request = vi.fn();
  manager.q = {
    enqueue: (fn: () => unknown) => Promise.resolve().then(() => fn()),
  };
  manager.mapping = {
    page: (_contents: unknown, cfiBase: string, startPos: number) => ({
      start: `epubcfi(${cfiBase}!/4/2@${Math.round(startPos)})`,
      end: `epubcfi(${cfiBase}!/4/20)`,
    }),
  };
  manager.views = {
    all: () => viewList,
    displayed: () => viewList.filter((view) => view.displayed),
    first: () => viewList[0],
    last: () => viewList[viewList.length - 1],
    find: (section: FakeSection) => viewList.find((view) => view.displayed && view.section.index === section.index),
    append: (view: any) => {
      viewList.push(view);
      return view;
    },
    prepend: (view: any) => {
      viewList.unshift(view);
      return view;
    },
    show: vi.fn(),
    hide: vi.fn(),
    clear: () => {
      viewList.length = 0;
    },
    get length() {
      return viewList.length;
    },
  };
  manager.createView = (section: FakeSection) => {
    const height = section.index === 0 ? ch1InitialHeight : ch2Height;
    const view = createFakeView(
      section,
      height,
      () => offsetOfView(view),
      () => container.scrollTop,
      options.locationMap,
    );
    return view;
  };

  return { manager, container, ch1, ch2, viewList };
}

const variants = [
  ['src (ESM)', SrcContinuousViewManager, SrcDefaultViewManager],
  ['lib (CJS)', LibContinuousViewManager, LibDefaultViewManager],
] as const;

describe.each(variants)('real epub.js %s continuous chapter-start and scrolledLocation fixes', (_label, ContinuousManager, DefaultManager) => {
  it('eliminates the previous-frame sliver on vertical continuous chapter-start jumps and post-prepend resizes at DPR 2.625', async () => {
    const { manager, container, ch2, viewList } = createHarness(ContinuousManager, { ch1InitialHeight: 1801, ch2Height: 1600 });

    await manager.display(ch2, 'chapter2.xhtml');

    expect(viewList.map((v) => v.section.href)).toEqual(['chapter1.xhtml', 'chapter2.xhtml']);
    const [ch1View, ch2View] = viewList;
    expect(ch1View.position().bottom).toBeLessThanOrEqual(CONTAINER_TOP);
    expect(ch2View.position().top).toBeLessThanOrEqual(CONTAINER_TOP);
    expect(ch2View.position().top).toBeGreaterThanOrEqual(CONTAINER_TOP - 1.5);
    expect(manager.visible().map((v: any) => v.section.href)).toEqual(['chapter2.xhtml']);
    expect(manager.scrolledLocation().map((s: any) => s.href)).toEqual(['chapter2.xhtml']);

    // Simulate async user-stylesheet / ResizeObserver growth of prepended ch1 after display() resolved.
    ch1View.emitResize(2453);
    expect(ch1View.position().bottom).toBeLessThanOrEqual(CONTAINER_TOP);
    expect(ch2View.position().top).toBeLessThanOrEqual(CONTAINER_TOP);
    expect(ch2View.position().top).toBeGreaterThanOrEqual(CONTAINER_TOP - 1.5);
    expect(manager.visible().map((v: any) => v.section.href)).toEqual(['chapter2.xhtml']);
    expect(manager.scrolledLocation().map((s: any) => s.href)).toEqual(['chapter2.xhtml']);
    expect(manager.scrolledLocation()[0].mapping.start).toContain('/6/6!');

    // Once the user scrolls manually, later prepended resizes preserve the user scroll rather than snapping back to chapter start.
    const scrolledDown = container.scrollTop + 420;
    container.scrollTop = scrolledDown;
    manager.ignore = false;
    manager.onScroll();
    expect(manager._anchoredSectionIndex).toBeUndefined();

    const beforeResizeScroll = container.scrollTop;
    ch1View.emitResize(2553);
    expect(container.scrollTop).toBeGreaterThan(beforeResizeScroll + 95);
    expect(ch2View.position().top).toBeLessThan(CONTAINER_TOP - 400);
  });

  it('aligns cleanly when jumping to a chapter start that is already in views with integer-rounded offsetTop and keeps it aligned if an added prior view resizes', async () => {
    const { manager, container, ch1, ch2, viewList } = createHarness(ContinuousManager, { ch1InitialHeight: 1801, ch2Height: 1600 });
    await manager.display(ch1, 'chapter1.xhtml');
    const ch2Appended = manager.append(ch2);
    await ch2Appended.display(manager.request);
    container.scrollTop = 200;
    manager.ignore = false;
    manager.onScroll();

    await manager.display(ch2, 'chapter2.xhtml');

    const [ch1View, ch2View] = viewList;
    expect(ch1View.position().bottom).toBeLessThanOrEqual(CONTAINER_TOP);
    expect(ch2View.position().top).toBeLessThanOrEqual(CONTAINER_TOP);
    expect(manager.scrolledLocation().map((s: any) => s.href)).toEqual(['chapter2.xhtml']);

    // Even when ch1 was created through add() (not prepend()), resizing ch1 keeps anchored ch2 aligned.
    ch1View.emitResize(2103);
    expect(ch1View.position().bottom).toBeLessThanOrEqual(CONTAINER_TOP);
    expect(ch2View.position().top).toBeLessThanOrEqual(CONTAINER_TOP);
    expect(manager.scrolledLocation().map((s: any) => s.href)).toEqual(['chapter2.xhtml']);
  });

  it('does not anchor fragment or CFI jumps to chapter start and clears anchor on next/prev', async () => {
    const { manager, container, ch2 } = createHarness(ContinuousManager, {
      ch1InitialHeight: 1801,
      ch2Height: 1600,
      locationMap: {
        'chapter2.xhtml#ch2-anchor': { left: 0, top: 640 },
        'epubcfi(/6/6!/4/10:0)': { left: 0, top: 520 },
      },
    });

    await manager.display(ch2, 'chapter2.xhtml#ch2-anchor');
    expect(manager._anchoredSectionIndex).toBeUndefined();
    expect(container.scrollTop).toBeGreaterThan(600);

    await manager.display(ch2, 'epubcfi(/6/6!/4/10:0)');
    expect(manager._anchoredSectionIndex).toBeUndefined();
    expect(container.scrollTop).toBeGreaterThan(500);

    await manager.display(ch2, 'chapter2.xhtml');
    expect(manager._anchoredSectionIndex).toBe(1);
    manager.next();
    expect(manager._anchoredSectionIndex).toBeUndefined();

    await manager.display(ch2, 'chapter2.xhtml');
    expect(manager._anchoredSectionIndex).toBe(1);
    manager.prev();
    expect(manager._anchoredSectionIndex).toBeUndefined();
  });

  it('does not leave ignore=true when scrollTop clamps on a short final chapter', async () => {
    const { manager, ch2 } = createHarness(ContinuousManager, { ch1InitialHeight: 1801, ch2Height: 100 });
    await manager.display(ch2, 'chapter2.xhtml');

    const ch2View = manager.views.find(ch2);
    manager.ignore = false;
    manager.alignToViewTop(ch2View);
    expect(manager.ignore).toBe(false);
  });

  it('drops a <=2px trailing vertical sliver in DefaultViewManager.scrolledLocation while preserving real overlap and horizontal mode', () => {
    function makeDefaultManager(axis: 'vertical' | 'horizontal', views: Array<{ index: number; href: string; cfiBase: string; rect: Partial<DOMRect> }>) {
      const dm = Object.create(DefaultManager.prototype);
      dm.settings = { axis, direction: 'ltr', fullsize: false };
      dm.container = {
        getBoundingClientRect: () =>
          ({ top: 100, bottom: 360, left: 0, right: 390, width: 390, height: 260 }) as DOMRect,
      };
      dm.layout = { count: () => ({ pages: 5 }) };
      dm.mapping = {
        page: (_contents: unknown, cfiBase: string) => ({
          start: `epubcfi(${cfiBase}!/4/2)`,
          end: `epubcfi(${cfiBase}!/4/8)`,
        }),
      };
      dm.visible = () =>
        views.map((item) => ({
          section: { index: item.index, href: item.href, cfiBase: item.cfiBase },
          contents: {},
          width: () => 390,
          height: () => 1800,
          position: () =>
            ({
              top: 0,
              bottom: 0,
              left: 0,
              right: 390,
              width: 390,
              height: 1800,
              ...item.rect,
            }) as DOMRect,
        }));
      return dm;
    }

    // 1.5px trailing sliver of chapter1 above chapter2 -> chapter2 wins start location.
    const sliverManager = makeDefaultManager('vertical', [
      { index: 0, href: 'chapter1.xhtml', cfiBase: '/6/4', rect: { top: -1698.5, bottom: 101.5 } },
      { index: 1, href: 'chapter2.xhtml', cfiBase: '/6/6', rect: { top: 101.5, bottom: 1901.5 } },
    ]);
    expect(sliverManager.scrolledLocation().map((s: any) => s.href)).toEqual(['chapter2.xhtml']);

    // Genuine 40px overlap of chapter1 above chapter2 -> chapter1 stays start location.
    const overlapManager = makeDefaultManager('vertical', [
      { index: 0, href: 'chapter1.xhtml', cfiBase: '/6/4', rect: { top: -1660, bottom: 140 } },
      { index: 1, href: 'chapter2.xhtml', cfiBase: '/6/6', rect: { top: 140, bottom: 1940 } },
    ]);
    expect(overlapManager.scrolledLocation().map((s: any) => s.href)).toEqual(['chapter1.xhtml', 'chapter2.xhtml']);

    // Single visible view is never dropped.
    const singleManager = makeDefaultManager('vertical', [
      { index: 0, href: 'chapter1.xhtml', cfiBase: '/6/4', rect: { top: -1698.5, bottom: 101.5 } },
    ]);
    expect(singleManager.scrolledLocation().map((s: any) => s.href)).toEqual(['chapter1.xhtml']);

    // Short view starting inside the viewport (top >= container.top) is never dropped.
    const shortInViewport = makeDefaultManager('vertical', [
      { index: 0, href: 'chapter1.xhtml', cfiBase: '/6/4', rect: { top: 100, bottom: 101.5 } },
      { index: 1, href: 'chapter2.xhtml', cfiBase: '/6/6', rect: { top: 101.5, bottom: 1901.5 } },
    ]);
    expect(shortInViewport.scrolledLocation().map((s: any) => s.href)).toEqual(['chapter1.xhtml', 'chapter2.xhtml']);

    // Horizontal axis is untouched.
    const horizontalManager = makeDefaultManager('horizontal', [
      { index: 0, href: 'chapter1.xhtml', cfiBase: '/6/4', rect: { top: -1698.5, bottom: 101.5, left: -388.5, right: 1.5 } },
      { index: 1, href: 'chapter2.xhtml', cfiBase: '/6/6', rect: { top: 101.5, bottom: 1901.5, left: 1.5, right: 391.5 } },
    ]);
    expect(horizontalManager.scrolledLocation().map((s: any) => s.href)).toEqual(['chapter1.xhtml', 'chapter2.xhtml']);
  });
});
