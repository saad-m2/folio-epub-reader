import { describe, expect, it, vi, beforeEach, afterEach } from "vitest";
import { ReaderAdapter, ensurePublicationHead } from "../src/renderer/reader-adapter";

const createMockHost = () => {
  const host = document.createElement("div");
  document.body.appendChild(host);
  return host;
};

function renderedStyles(rendition: any): string {
  const doc = document.implementation.createHTMLDocument("Reader frame");
  rendition.hooks.content.register.mock.calls.at(-1)[0]({ document: doc });
  return doc.getElementById("reader-user-v1")?.textContent ?? "";
}

const createMockBook = () => ({
  ready: Promise.resolve(),
  packaging: { metadata: { title: "Test Book", creator: "Test Author", identifier: "test-id" } },
  navigation: { toc: [{ id: "ch1", label: "Chapter 1", href: "ch1.xhtml", subitems: [] }] },
  spine: {
    first: vi.fn(() => ({ href: "ch1.xhtml" })),
    get: vi.fn((href: string) => href === "ch1.xhtml" ? { href: "ch1.xhtml" } : undefined)
  },
  locations: { locationFromCfi: vi.fn(() => 0) },
  renderTo: vi.fn().mockReturnValue({
    destroy: vi.fn(),
    display: vi.fn().mockResolvedValue(undefined),
    next: vi.fn().mockResolvedValue(undefined),
    prev: vi.fn().mockResolvedValue(undefined),
    on: vi.fn(),
    hooks: { content: { register: vi.fn() } },
    themes: { register: vi.fn(), select: vi.fn() },
    currentLocation: vi.fn().mockReturnValue({ href: "ch1.xhtml", cfi: "epubcfi(/6/4)", percentage: 0.5 }),
    q: vi.fn().mockResolvedValue(null)
  }),
  destroy: vi.fn()
});

describe("ReaderAdapter", () => {
  let host: HTMLElement;

  beforeEach(() => {
    host = createMockHost();
    vi.resetModules();
  });

  afterEach(() => {
    host.remove();
    vi.clearAllMocks();
  });

  it("applies custom backgrounds and readable underlined links in both reading modes", async () => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host);
    const appearance = { theme: "custom" as const, backgroundColor: "#123456", fontSize: 18, margin: 48, lineHeight: 1.55, paragraphSpacing: 0.75, fontFamily: "Georgia" };
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "continuous", appearance });
    expect(host.style.backgroundColor).toBe("rgb(18, 52, 86)");
    expect(renderedStyles(mockBook.renderTo())).toContain("background: #123456 !important");
    expect(renderedStyles(mockBook.renderTo())).toContain("a { color: #ffffff !important; text-decoration: underline !important;");
    await adapter.setMode("paginated", { ...appearance, backgroundColor: "#ffdd99" });
    expect(renderedStyles(mockBook.renderTo())).toContain("background: #ffdd99 !important");
    expect(renderedStyles(mockBook.renderTo())).toContain("color: #000000 !important");
    await adapter.applyAppearance({ ...appearance, fontColor: "#e1d5b8" });
    expect(renderedStyles(mockBook.renderTo())).toContain("color: #e1d5b8 !important");
    expect(renderedStyles(mockBook.renderTo())).toContain("body * { color: #e1d5b8 !important; }");
    expect(renderedStyles(mockBook.renderTo())).toContain("a { color: #e1d5b8 !important; text-decoration: underline !important;");
    await adapter.setMode("continuous", { ...appearance, fontColor: "#e1d5b8" });
    expect(renderedStyles(mockBook.renderTo())).toContain("color: #e1d5b8 !important");
    await adapter.close();
  });

  it("defaults pagination to one page and restores the passage when choosing a spread", async () => {
    const mockBook = createMockBook();
    Object.assign(mockBook, { getRange: vi.fn().mockResolvedValue({}) });
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host);
    const appearance = { theme: "light" as const, fontSize: 18, margin: 48, lineHeight: 1.55, paragraphSpacing: 0.75, fontFamily: "Georgia" };
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "paginated", appearance });
    expect(mockBook.renderTo).toHaveBeenLastCalledWith(host, expect.objectContaining({ flow: "paginated", spread: "none" }));
    const marker = adapter.captureLocation();
    const rendition = mockBook.renderTo.mock.results.at(-1)!.value;
    await adapter.setPageLayout("double", appearance);
    expect(mockBook.renderTo).toHaveBeenLastCalledWith(host, expect.objectContaining({ flow: "paginated", spread: "always" }));
    expect(rendition.display).toHaveBeenLastCalledWith(marker.cfi);
    await adapter.next();
    await adapter.previous();
    expect(rendition.next).toHaveBeenCalledOnce();
    expect(rendition.prev).toHaveBeenCalledOnce();
    await adapter.setMode("continuous", appearance);
    expect(mockBook.renderTo).toHaveBeenLastCalledWith(host, expect.objectContaining({ flow: "scrolled-doc", spread: "none" }));
    await adapter.setMode("paginated", appearance);
    expect(mockBook.renderTo).toHaveBeenLastCalledWith(host, expect.objectContaining({ spread: "always" }));
    await adapter.setPageLayout("single", appearance);
    expect(rendition.display).toHaveBeenLastCalledWith(marker.cfi);
    await adapter.reflow(appearance);
    expect(rendition.display).toHaveBeenLastCalledWith("ch1.xhtml");
    await adapter.close();
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "paginated", pageLayout: "double", appearance });
    expect(mockBook.renderTo).toHaveBeenLastCalledWith(host, expect.objectContaining({ spread: "always" }));
    await adapter.close();
  });

  it("normalizes a missing XHTML head and preserves an existing head", () => {
    const doc = new DOMParser().parseFromString('<html xmlns="http://www.w3.org/1999/xhtml"><body><p>Text</p></body></html>', 'application/xhtml+xml');
    ensurePublicationHead(doc);
    expect(doc.documentElement.firstElementChild?.localName).toBe('head');
    expect(doc.getElementsByTagName('head')[0].namespaceURI).toBe('http://www.w3.org/1999/xhtml');
    const head = doc.getElementsByTagName('head')[0];
    ensurePublicationHead(doc);
    expect(doc.getElementsByTagName('head')).toHaveLength(1);
    expect(doc.getElementsByTagName('head')[0]).toBe(head);
    expect(doc.getElementsByTagName('p')[0].textContent).toBe('Text');
  });

  it("removes the engine's lowercase orientationchange callback on close", async () => {
    const mockBook = createMockBook(), callback = vi.fn();
    Object.assign(mockBook.renderTo(), { manager: { stage: { orientationChangeFunc: callback } } });
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host);
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "continuous", appearance: { theme: "light", fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" } });
    window.addEventListener('orientationchange', callback);
    window.dispatchEvent(new Event('orientationchange'));
    expect(callback).toHaveBeenCalledOnce();
    await adapter.close();
    window.dispatchEvent(new Event('orientationchange'));
    expect(callback).toHaveBeenCalledOnce();
  });

  it("removes rendition-owned spine hooks when switching modes and closing", async () => {
    const mockBook = createMockBook();
    const hooks: Function[] = [], removed: Function[] = [];
    Object.assign(mockBook.spine, { hooks: { content: { list: () => hooks, deregister: (hook: Function) => { removed.push(hook); hooks.splice(hooks.indexOf(hook), 1); } } } });
    const rendition = mockBook.renderTo();
    mockBook.renderTo.mockImplementation(() => { hooks.push(() => undefined); return rendition; });
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host);
    const appearance = { theme: "light" as const, fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" };
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "continuous", appearance });
    const first = hooks[1];
    await adapter.setMode('paginated', appearance);
    expect(removed).toContain(first);
    expect(hooks).toHaveLength(2);
    await adapter.close();
    expect(removed).toHaveLength(2);
    expect(hooks).toHaveLength(1);
  });

  it("uses relocated event data without measuring the publication DOM twice", async () => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host);
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "continuous", appearance: { theme: "light", fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" } });
    const rendition = mockBook.renderTo.mock.results[0].value;
    const relocated = rendition.on.mock.calls.find(([event]: [string]) => event === "relocated")[1];
    const listener = vi.fn();
    adapter.subscribe(listener);
    rendition.currentLocation.mockClear();
    relocated({ start: { href: "ch1.xhtml", cfi: "epubcfi(/6/4!/4/2:7)", percentage: .75 } });
    expect(rendition.currentLocation).not.toHaveBeenCalled();
    expect(listener.mock.calls[0][0].location).toMatchObject({ href: "ch1.xhtml", cfi: "epubcfi(/6/4!/4/2:7)", resourceProgress: .75 });
    await adapter.close();
  });

  it("opens and returns snapshot with title, toc, location", async () => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");

    const adapter = new ReaderAdapter(host);
    const snapshot = await adapter.open({
      archiveBytes: new ArrayBuffer(0),
      mode: "continuous",
      appearance: { theme: "light", fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" }
    });

    expect(snapshot.title).toBe("Test Book");
    expect(snapshot.toc.length).toBe(1);
    expect(snapshot.toc[0].id).toBe("ch1");
    expect(snapshot.location.href).toBe("ch1.xhtml");
    expect(snapshot.hasNavigation).toBe(true);
  });

  it("captures location with navId and navProgress when TOC matches", async () => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");

    const adapter = new ReaderAdapter(host);
    await adapter.open({
      archiveBytes: new ArrayBuffer(0),
      mode: "continuous",
      appearance: { theme: "light", fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" }
    });

    const location = adapter.captureLocation();
    expect(location.navId).toBe("ch1");
    expect(location.navProgress).toBe(0.5);
    expect(location.resourceProgress).toBe(0.5);
  });

  it("keeps captured quote context when flushing the same passage on exit", async () => {
    const mockBook = createMockBook();
    const doc = document.implementation.createHTMLDocument();
    doc.body.textContent = "Before the saved passage and after";
    const range = doc.createRange();
    range.setStart(doc.body.firstChild!, 11);
    range.collapse(true);
    mockBook.renderTo().getRange = vi.fn().mockReturnValue(range);
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host);
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "continuous", appearance: { theme: "light", fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" } });
    await vi.waitFor(() => expect(adapter.captureLocation().quote).toContain("saved passage"));
    const captured = adapter.captureLocation();
    expect(captured.quotePrefix).toBeDefined();
    expect(captured.quoteSuffix).toBeDefined();
    mockBook.renderTo().currentLocation = vi.fn().mockReturnValue({ href: "ch1.xhtml", cfi: "epubcfi(/6/6)", percentage: 0.6 });
    expect(adapter.captureLocation().quote).toBeUndefined();
  });

  it("shows overall spine progress when a book has no usable TOC", async () => {
    const mockBook = createMockBook();
    mockBook.navigation.toc = [];
    (mockBook.packaging as any).spine = [{}, {}, {}, {}];
    mockBook.spine.get = vi.fn().mockReturnValue({ href: "ch1.xhtml", index: 2 });
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host);
    const snapshot = await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "continuous", appearance: { theme: "light", fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" } });
    expect(snapshot.hasNavigation).toBe(false);
    expect(snapshot.progress).toBe(0.625);
  });

  it("keeps a TOC section active across later spine resources", async () => {
    const mockBook = createMockBook();
    mockBook.navigation.toc = [
      { id: "part-one", label: "Part One", href: "ch1.xhtml#start", subitems: [] },
      { id: "part-two", label: "Part Two", href: "ch3.xhtml#start", subitems: [] }
    ];
    (mockBook.packaging as any).spine = [{}, {}, {}, {}];
    mockBook.spine.get = vi.fn((href: string) => ({ "ch1.xhtml": { href: "ch1.xhtml", index: 0 }, "ch2.xhtml": { href: "ch2.xhtml", index: 1 }, "ch3.xhtml": { href: "ch3.xhtml", index: 2 } } as Record<string, { href: string; index: number }>)[href]);
    mockBook.renderTo().currentLocation = vi.fn().mockReturnValue({ href: "ch2.xhtml", percentage: 0.5 });
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host);
    const appearance = { theme: "light" as const, fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" };
    const snapshot = await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "continuous", appearance });
    expect(snapshot.label).toBe("Part One");
    expect(snapshot.location.navId).toBe("part-one");
    expect(snapshot.progress).toBe(0.75);
    await adapter.reflow(appearance);
    expect(mockBook.renderTo().display).toHaveBeenLastCalledWith("ch1.xhtml#start");
  });

  it("uses the current anchor range when several TOC entries share one resource", async () => {
    const mockBook = createMockBook();
    mockBook.navigation.toc = [
      { id: "one", label: "One", href: "ch1.xhtml#one", subitems: [] },
      { id: "two", label: "Two", href: "ch1.xhtml#two", subitems: [] }
    ];
    const doc = document.implementation.createHTMLDocument();
    doc.body.innerHTML = '<h2 id="one">One</h2><p>Earlier passage</p><h2 id="two">Two</h2><p>Current passage</p>';
    const text = doc.body.lastElementChild!.firstChild!;
    const range = doc.createRange();
    range.setStart(text, 4);
    range.collapse(true);
    const rendition = mockBook.renderTo();
    rendition.getRange = vi.fn().mockReturnValue(range);
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host);
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "continuous", appearance: { theme: "light", fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" } });
    const snapshot = adapter.captureLocation();
    expect(snapshot.navId).toBe("two");
    expect(snapshot.navProgress).toBeGreaterThan(0);
    expect(snapshot.navProgress).toBeLessThan(1);
    await adapter.applyAppearance({ theme: "dark", fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" });
    expect(rendition.display).toHaveBeenLastCalledWith("ch1.xhtml#two");
  });

  it("resolves a changed replacement quote through the loaded EPUB section", async () => {
    const mockBook = createMockBook();
    const doc = document.implementation.createHTMLDocument();
    doc.body.textContent = "Before a reliable marker after";
    const section = {
      document: doc,
      load: vi.fn().mockResolvedValue(doc.documentElement),
      cfiFromRange: vi.fn().mockReturnValue("epubcfi(/6/4!/4/2:9)")
    };
    mockBook.spine.get = vi.fn().mockReturnValue(section);
    (mockBook as any).getRange = vi.fn().mockResolvedValue(undefined);
    (mockBook as any).load = vi.fn();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const resolved = await ReaderAdapter.resolveReplacement(new ArrayBuffer(0), {
      href: "ch1.xhtml", quote: "reliable marker", quotePrefix: "Before a ", quoteSuffix: " after"
    });
    expect(section.load).toHaveBeenCalled();
    expect(section.cfiFromRange).toHaveBeenCalled();
    expect(resolved?.cfi).toBe("epubcfi(/6/4!/4/2:9)");
  });

  it("resolves system theme to light or dark", async () => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");

    const adapter = new ReaderAdapter(host);
    await adapter.open({
      archiveBytes: new ArrayBuffer(0),
      mode: "continuous",
      appearance: { theme: "system", fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" }
    });

    const rendition = (adapter as any).rendition;
    expect(renderedStyles(rendition)).toContain("background: #fafaf5");
  });

  it("registers chapter break theme for paginated mode", async () => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");

    const adapter = new ReaderAdapter(host);
    await adapter.open({
      archiveBytes: new ArrayBuffer(0),
      mode: "paginated",
      appearance: { theme: "light", fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" }
    });

    const rendition = (adapter as any).rendition;
    const css = renderedStyles(rendition);
    expect(css).toContain("page-break-before: always");
    expect(css).toContain("background: #fafaf5");
  });

  it("setMode recreates rendition and restores location", async () => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");

    const adapter = new ReaderAdapter(host);
    await adapter.open({
      archiveBytes: new ArrayBuffer(0),
      mode: "continuous",
      appearance: { theme: "light", fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" }
    });

    await adapter.setMode("paginated", { theme: "light", fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" });

    const rendition = (adapter as any).rendition;
    expect(rendition.destroy).toHaveBeenCalled();
    expect(mockBook.renderTo).toHaveBeenCalledTimes(2);
  });

  it("applies appearance with reflow fallback to active TOC item", async () => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");

    const adapter = new ReaderAdapter(host);
    await adapter.open({
      archiveBytes: new ArrayBuffer(0),
      mode: "continuous",
      appearance: { theme: "light", fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" }
    });

    await adapter.applyAppearance({ theme: "dark", fontSize: 18, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" });

    const rendition = (adapter as any).rendition;
    expect(renderedStyles(rendition)).toContain("background: #20251f");
  });

  it("coalesces rapid reflows and ends with the latest appearance", async () => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host);
    const base = { fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" } as const;
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "continuous", appearance: { ...base, theme: "light" } });
    await Promise.all([
      adapter.reflow({ ...base, theme: "sepia" }),
      adapter.reflow({ ...base, theme: "dark" })
    ]);
    expect(mockBook.renderTo).toHaveBeenCalledTimes(1);
    expect(renderedStyles(mockBook.renderTo())).toContain("background: #20251f");
  });

  it("delegates page movement without repeating the relocated event's DOM measurement", async () => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");

    const adapter = new ReaderAdapter(host);
    await adapter.open({
      archiveBytes: new ArrayBuffer(0),
      mode: "continuous",
      appearance: { theme: "light", fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" }
    });

    mockBook.renderTo().currentLocation.mockClear();
    await adapter.next();
    expect(mockBook.renderTo().next).toHaveBeenCalled();

    await adapter.previous();
    expect(mockBook.renderTo().prev).toHaveBeenCalled();
    expect(mockBook.renderTo().currentLocation).not.toHaveBeenCalled();
  });

  it("goTo navigates and updates snapshot", async () => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");

    const adapter = new ReaderAdapter(host);
    await adapter.open({
      archiveBytes: new ArrayBuffer(0),
      mode: "continuous",
      appearance: { theme: "light", fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" }
    });

    await adapter.goTo({ href: "ch1.xhtml", cfi: "epubcfi(/6/4)" });
    expect(mockBook.renderTo().display).toHaveBeenCalledWith("epubcfi(/6/4)");
  });

  it("close destroys rendition and book", async () => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");

    const adapter = new ReaderAdapter(host);
    await adapter.open({
      archiveBytes: new ArrayBuffer(0),
      mode: "continuous",
      appearance: { theme: "light", fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" }
    });

    await adapter.close();

    expect(mockBook.renderTo().destroy).toHaveBeenCalled();
    expect(mockBook.destroy).toHaveBeenCalled();
    expect(host.children.length).toBe(0);
  });

  it("a superseded archive open cannot close the replacement publication", async () => {
    let finishFirst!: () => void;
    const first = { ...createMockBook(), opened: new Promise<void>(resolve => { finishFirst = resolve; }) };
    const second = createMockBook();
    const engine = vi.fn().mockReturnValueOnce(first).mockReturnValueOnce(second);
    vi.doMock("epubjs", () => ({ default: engine }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host);
    const input = { archiveBytes: new ArrayBuffer(0), mode: "continuous" as const, appearance: { theme: "light" as const, fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" } };
    const pending = adapter.open(input);
    const rejected = expect(pending).rejects.toThrow("superseded");
    await Promise.resolve();
    await adapter.open(input);
    finishFirst();
    await rejected;
    expect(second.destroy).not.toHaveBeenCalled();
    expect((adapter as any).book).toBe(second);
    await adapter.close();
  });

  it("drops queued navigation when its publication closes", async () => {
    const book = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(book) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host);
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "continuous", appearance: { theme: "light", fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" } });
    const rejected = expect(adapter.next()).rejects.toThrow("superseded");
    await adapter.close();
    await rejected;
    expect(book.renderTo().next).not.toHaveBeenCalled();
    expect((adapter as any).snapshot).toBeUndefined();
  });

  it("subscribe notifies on updates", async () => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");

    const adapter = new ReaderAdapter(host);
    const listener = vi.fn();
    const unsubscribe = adapter.subscribe(listener);

    await adapter.open({
      archiveBytes: new ArrayBuffer(0),
      mode: "continuous",
      appearance: { theme: "light", fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" }
    });

    expect(listener).toHaveBeenCalled();

    listener.mockClear();
    unsubscribe();
    await adapter.next();
    expect(listener).not.toHaveBeenCalled();
  });

  it("emits bounded host-relative selection and clears it on deselect and navigation", async () => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host);
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "continuous", appearance: { theme: "light", fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" } });
    const frame = document.createElement("iframe");
    host.appendChild(frame);
    const frameDoc = frame.contentDocument!;
    frameDoc.body.innerHTML = "<p>Ein langer deutscher Satz.</p>";
    vi.spyOn(host, "getBoundingClientRect").mockReturnValue({ left: 10, top: 20 } as DOMRect);
    vi.spyOn(frame, "getBoundingClientRect").mockReturnValue({ left: 30, top: 50, width: 200, height: 100 } as DOMRect);
    const range = frameDoc.createRange();
    range.selectNodeContents(frameDoc.querySelector("p")!);
    const fragments = [{ left: 5, top: 6, width: 80, height: 14 }];
    Object.defineProperty(range, "getClientRects", { value: () => fragments });
    const selection = frame.contentWindow!.getSelection()!;
    selection.removeAllRanges();
    selection.addRange(range);
    const contents = { document: frameDoc, window: frame.contentWindow!, cfiFromRange: vi.fn().mockReturnValue("epubcfi(/6/4!/4/2)") };
    mockBook.renderTo().hooks.content.register.mock.calls[0][0](contents);
    const listener = vi.fn();
    adapter.subscribeSelection(listener);
    frameDoc.dispatchEvent(new Event("selectionchange"));
    expect(adapter.getSelection()).toMatchObject({ text: "Ein langer deutscher Satz.", cfi: "epubcfi(/6/4!/4/2)", rects: [{ x: 25, y: 36, width: 80, height: 14 }] });
    fragments.push(...Array(40).fill({ left: 5, top: 66, width: 80, height: 14 }));
    Object.defineProperty(range, "getBoundingClientRect", { value: () => ({ left: 5, top: 6, width: 80, height: 74 }) });
    frameDoc.dispatchEvent(new Event("selectionchange"));
    expect(adapter.getSelection()?.rects).toEqual([{ x: 25, y: 36, width: 80, height: 74 }]);
    contents.cfiFromRange.mockReturnValue("x".repeat(4_001));
    frameDoc.dispatchEvent(new Event("selectionchange"));
    expect(adapter.getSelection()?.cfi).toBeUndefined();
    selection.removeAllRanges();
    frameDoc.dispatchEvent(new Event("selectionchange"));
    expect(adapter.getSelection()).toBeUndefined();
    expect(listener).toHaveBeenLastCalledWith(undefined);
    const tooLong = vi.fn();
    adapter.subscribeSelectionTooLong(tooLong);
    frameDoc.querySelector("p")!.textContent = "x".repeat(5_001);
    range.selectNodeContents(frameDoc.querySelector("p")!);
    selection.addRange(range);
    frameDoc.dispatchEvent(new Event("selectionchange"));
    expect(adapter.getSelection()).toBeUndefined();
    expect(tooLong).toHaveBeenCalledOnce();
    await adapter.next();
    expect(adapter.getSelection()).toBeUndefined();
    await adapter.close();
    expect(adapter.getSelection()).toBeUndefined();
  });

  it.each(["paginated", "continuous"] as const)("reserves text clicks for native interactions in %s mode", async (mode) => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host);
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode, appearance: { theme: "light", fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" } });
    const frame = document.createElement("iframe");
    host.appendChild(frame);
    const doc = frame.contentDocument!;
    doc.body.innerHTML = '<p>Book <em>text</em></p>';
    mockBook.renderTo().hooks.content.register.mock.calls[0][0]({ document: doc, window: frame.contentWindow! });
    vi.spyOn(host, "getBoundingClientRect").mockReturnValue({ left: 0, width: 1000 } as DOMRect);
    vi.spyOn(frame, "getBoundingClientRect").mockReturnValue({ left: 0, width: 1000 } as DOMRect);
    const interactions = vi.fn();
    adapter.subscribeInteraction(interactions);
    const text = doc.querySelector("em")!;
    const caret = doc.createRange();
    caret.setStart(text.firstChild!, 1);
    Object.defineProperty(doc, "caretRangeFromPoint", { value: vi.fn(() => caret) });
    let rects: DOMRect[] = [];
    vi.spyOn(doc, "createRange").mockImplementation(() => ({ selectNodeContents: vi.fn(), getClientRects: () => rects }) as unknown as Range);
    for (const [x, zone] of [[50, "left"], [500, "center"], [950, "right"]] as const) {
      rects = [{ left: x - 10, right: x + 10, top: 20, bottom: 40, width: 20, height: 20 } as DOMRect];
      for (const detail of [1, 2, 3]) {
        const press = new MouseEvent("mousedown", { bubbles: true, cancelable: true, clientX: x, clientY: 30, detail });
        expect(text.dispatchEvent(press)).toBe(true);
        expect(press.defaultPrevented).toBe(false);
        const click = new MouseEvent("click", { bubbles: true, cancelable: true, clientX: x, clientY: 30, detail });
        expect(text.dispatchEvent(click)).toBe(true);
        expect(click.defaultPrevented).toBe(false);
      }
      expect(interactions).not.toHaveBeenCalled();
      // The caret API also returns nearby text for blank space below a line.
      text.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: x, clientY: 60 }));
      expect(interactions).toHaveBeenCalledExactlyOnceWith({ kind: "reader-click", zone });
      interactions.mockClear();
      // Repeated margin presses must not start Chromium's native word/line
      // selection, but every following click must still reach the reader.
      for (const detail of [1, 2, 3]) {
        const press = new MouseEvent("mousedown", { bubbles: true, cancelable: true, clientX: x, clientY: 60, detail });
        expect(text.dispatchEvent(press)).toBe(false);
        expect(press.defaultPrevented).toBe(true);
        text.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: x, clientY: 60, detail }));
        expect(interactions).toHaveBeenLastCalledWith({ kind: "reader-click", zone });
      }
      expect(interactions).toHaveBeenCalledTimes(3);
      interactions.mockClear();
    }
    for (const type of ["mousedown", "mousemove", "mouseup", "contextmenu", "auxclick"]) {
      expect(text.dispatchEvent(new MouseEvent(type, { bubbles: true, cancelable: true, button: 2 }))).toBe(true);
    }
    expect(interactions).not.toHaveBeenCalled();
    const selection = frame.contentWindow!.getSelection()!;
    const selectedRange = caret.cloneRange();
    selectedRange.selectNodeContents(text);
    selection.addRange(selectedRange);
    // A drag that finishes in the margin must keep the selection, not navigate.
    text.dispatchEvent(new MouseEvent("mousedown", { bubbles: true, clientX: 950, clientY: 30 }));
    text.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 990, clientY: 60 }));
    expect(interactions).not.toHaveBeenCalled();
    expect(selection.isCollapsed).toBe(false);
    // The first margin click dismisses only. The next click turns the page.
    text.dispatchEvent(new MouseEvent("mousedown", { bubbles: true, clientX: 990, clientY: 60 }));
    text.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 990, clientY: 60 }));
    expect(interactions).not.toHaveBeenCalled();
    expect(selection.isCollapsed).toBe(true);
    text.dispatchEvent(new MouseEvent("mousedown", { bubbles: true, clientX: 990, clientY: 60 }));
    text.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 990, clientY: 60 }));
    expect(interactions).toHaveBeenCalledExactlyOnceWith({ kind: "reader-click", zone: "right" });
    interactions.mockClear();
    // Outer epub.js containers are outside the publication iframe.
    const surface = document.createElement("div");
    host.appendChild(surface);
    for (const [clientX, zone] of [[10, "left"], [990, "right"], [500, "center"]] as const) {
      surface.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX }));
      expect(interactions).toHaveBeenLastCalledWith({ kind: "reader-click", zone });
    }
    await adapter.close();
    interactions.mockClear();
    host.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 990 }));
    expect(interactions).not.toHaveBeenCalled();
  });

  it.each([
    ["paginated", "left", 10],
    ["paginated", "center", 500],
    ["paginated", "right", 990],
    ["continuous", "left", 10],
    ["continuous", "center", 500],
    ["continuous", "right", 990],
  ] as const)("dismisses a selection before handling a %s reader click in the %s zone", async (mode, zone, clientX) => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host);
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode, appearance: { theme: "light", fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" } });
    const frame = document.createElement("iframe");
    host.appendChild(frame);
    const doc = frame.contentDocument!;
    doc.body.innerHTML = "<p>A selected passage</p>";
    mockBook.renderTo().hooks.content.register.mock.calls[0][0]({ document: doc, window: frame.contentWindow! });
    for (const element of [host, frame]) {
      vi.spyOn(element, "getBoundingClientRect").mockReturnValue({ left: 0, top: 0, width: 1000, height: 800 } as DOMRect);
    }
    const interactions = vi.fn();
    adapter.subscribeInteraction(interactions);
    const selection = frame.contentWindow!.getSelection()!;
    const range = doc.createRange();
    range.selectNodeContents(doc.querySelector("p")!);
    Object.defineProperty(range, "getClientRects", { value: () => [{ left: 20, top: 20, width: 90, height: 20 }] });
    for (const target of [doc.body, host]) {
      const send = (type: string) => target.dispatchEvent(new MouseEvent(type, { bubbles: true, cancelable: true, clientX, clientY: 400 }));
      for (const collapseBeforeClick of [false, true]) {
        interactions.mockClear();
        selection.addRange(range);
        doc.dispatchEvent(new Event("selectionchange"));
        expect(adapter.getSelection()).toBeDefined();
        send("mousedown");
        if (collapseBeforeClick) {
          selection.removeAllRanges();
          doc.dispatchEvent(new Event("selectionchange"));
        }
        send("click");
        expect(adapter.getSelection()).toBeUndefined();
        expect(selection.isCollapsed).toBe(true);
        expect(interactions).not.toHaveBeenCalled();
        send("mousedown");
        send("click");
        expect(interactions).toHaveBeenCalledExactlyOnceWith({ kind: "reader-click", zone });
      }
    }
    await adapter.close();
  });

  it("intercepts external links and emits frame navigation input", async () => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host);
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "paginated", appearance: { theme: "light", fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" } });
    const frame = document.createElement("iframe");
    host.appendChild(frame);
    const frameDoc = frame.contentDocument!;
    frameDoc.body.innerHTML = '<a href="https://example.org/essay">External</a><a href="http://example.org">Blocked</a><p>Book text</p>';
    mockBook.renderTo().hooks.content.register.mock.calls[0][0]({ document: frameDoc, window: frame.contentWindow! });
    const links = vi.fn();
    const interactions = vi.fn();
    adapter.subscribeExternalLink(links);
    adapter.subscribeInteraction(interactions);
    const external = frameDoc.querySelector("a")!;
    expect(external.dispatchEvent(new MouseEvent("mousedown", { bubbles: true, cancelable: true }))).toBe(true);
    const click = new MouseEvent("click", { bubbles: true, cancelable: true });
    expect(external.dispatchEvent(click)).toBe(false);
    expect(links).toHaveBeenCalledWith("https://example.org/essay");
    const blocked = frameDoc.querySelectorAll("a")[1]!;
    expect(blocked.dispatchEvent(new MouseEvent("click", { bubbles: true, cancelable: true }))).toBe(false);
    expect(links).toHaveBeenCalledTimes(1);
    const key = new KeyboardEvent("keydown", { key: "ArrowRight", bubbles: true, cancelable: true });
    expect(frameDoc.dispatchEvent(key)).toBe(false);
    expect(interactions).toHaveBeenCalledWith({ kind: "key", key: "ArrowRight", shiftKey: false });
    const wheel = new WheelEvent("wheel", { deltaY: 100, bubbles: true, cancelable: true });
    expect(frameDoc.dispatchEvent(wheel)).toBe(false);
    expect(interactions).toHaveBeenCalledWith({ kind: "wheel", deltaY: 100 });
    vi.spyOn(host, "getBoundingClientRect").mockReturnValue({ left: 20, width: 1000 } as DOMRect);
    vi.spyOn(frame, "getBoundingClientRect").mockReturnValue({ left: 100, width: 1000 } as DOMRect);
    frameDoc.querySelector("p")!.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 50 }));
    expect(interactions).toHaveBeenCalledWith({ kind: "reader-click", zone: "left" });
  });

  it("preserves passage and quote context under preserve-passage reflow policy", async () => {
    const mockBook = createMockBook();
    const doc = document.implementation.createHTMLDocument();
    doc.body.textContent = "Before the saved passage and after";
    const range = doc.createRange();
    range.setStart(doc.body.firstChild!, 11);
    range.collapse(true);
    Object.assign(mockBook, { getRange: vi.fn().mockResolvedValue(range) });
    const rendition = mockBook.renderTo();
    rendition.getRange = vi.fn().mockReturnValue(range);
    rendition.resize = vi.fn();
    rendition.currentLocation = vi.fn().mockReturnValue({ href: "ch1.xhtml", cfi: "epubcfi(/6/4!/4/2:11)", percentage: 0.5 });
    (mockBook.spine.get as any).mockImplementation((href: string) => href === "ch1.xhtml" ? { href: "ch1.xhtml", index: 0 } : undefined);
    (mockBook.packaging as any).spine = [{}];
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host, { reflowPolicy: "preserve-passage" });
    const appearance = { theme: "light" as const, fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" };
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "continuous", appearance });

    Object.defineProperty(host, "clientWidth", { value: 320, configurable: true });
    Object.defineProperty(host, "clientHeight", { value: 640, configurable: true });

    const snap = await adapter.applyAppearance({ ...appearance, fontSize: 20 });
    expect(rendition.display).toHaveBeenLastCalledWith("epubcfi(/6/4!/4/2:11)");
    expect(rendition.resize).toHaveBeenCalledWith(320, 640);
    expect(snap.location.cfi).toBe("epubcfi(/6/4!/4/2:11)");
    expect(snap.location.quote).toContain("saved passage");
    expect(snap.location.quotePrefix).toBeDefined();
    expect(snap.location.quoteSuffix).toBeDefined();

    await adapter.reflow({ ...appearance, fontSize: 18 });
    expect(rendition.display).toHaveBeenLastCalledWith("epubcfi(/6/4!/4/2:11)");
    await adapter.close();
  });

  it("captures synchronous quote context for mode/layout changes under preserve-passage policy", async () => {
    const mockBook = createMockBook();
    const doc = document.implementation.createHTMLDocument();
    doc.body.textContent = "Alpha beta gamma delta epsilon";
    const range = doc.createRange();
    range.setStart(doc.body.firstChild!, 6);
    range.collapse(true);
    Object.assign(mockBook, { getRange: vi.fn().mockResolvedValue(range) });
    const rendition = mockBook.renderTo();
    rendition.getRange = vi.fn().mockReturnValue(range);
    rendition.resize = vi.fn();
    rendition.currentLocation = vi.fn().mockReturnValue({ href: "ch1.xhtml", cfi: "epubcfi(/6/4!/4/2:6)", percentage: 0.2 });
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host, { reflowPolicy: "preserve-passage" });
    const appearance = { theme: "light" as const, fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" };
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "paginated", appearance });
    await adapter.setPageLayout("double", appearance);
    expect(rendition.display).toHaveBeenLastCalledWith("epubcfi(/6/4!/4/2:6)");
    await adapter.setMode("continuous", appearance);
    expect(rendition.display).toHaveBeenLastCalledWith("epubcfi(/6/4!/4/2:6)");
    await adapter.close();
  });

  it("preserve-passage avoids resize(0,0) but resizes when dimensions are positive", async () => {
    const mockBook = createMockBook();
    const rendition = mockBook.renderTo();
    rendition.resize = vi.fn();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host, { reflowPolicy: "preserve-passage" });
    const appearance = { theme: "light" as const, fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" };
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "continuous", appearance });

    Object.defineProperty(host, "clientWidth", { value: 0, configurable: true });
    Object.defineProperty(host, "clientHeight", { value: 0, configurable: true });
    rendition.resize.mockClear();
    await adapter.applyAppearance({ ...appearance, fontSize: 17 });
    expect(rendition.resize).not.toHaveBeenCalled();

    Object.defineProperty(host, "clientWidth", { value: 500, configurable: true });
    Object.defineProperty(host, "clientHeight", { value: 700, configurable: true });
    await adapter.applyAppearance({ ...appearance, fontSize: 18 });
    expect(rendition.resize).toHaveBeenCalledWith(500, 700);
    await adapter.close();
  });

  it("updates Android pagination insets through the engine gap when the effective margin changes", async () => {
    const book = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(book) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const appearance = { theme: "light" as const, fontSize: 16, margin: 24, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" };
    const adapter = new ReaderAdapter(host, { reflowPolicy: "preserve-passage", paginatedPageMargins: true });
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "paginated", appearance });
    expect(book.renderTo).toHaveBeenLastCalledWith(host, expect.objectContaining({ gap: 48 }));
    await adapter.applyAppearance({ ...appearance, margin: 70 });
    expect(book.renderTo).toHaveBeenLastCalledWith(host, expect.objectContaining({ gap: 140 }));
    expect(book.renderTo).toHaveBeenCalledTimes(2);
    await adapter.applyAppearance({ ...appearance, margin: 70, fontSize: 20 });
    expect(book.renderTo).toHaveBeenCalledTimes(2);
    await adapter.close();

    const desktop = new ReaderAdapter(host);
    await desktop.open({ archiveBytes: new ArrayBuffer(0), mode: "paginated", appearance });
    expect(book.renderTo.mock.lastCall?.[1]).not.toHaveProperty("gap");
    await desktop.close();
  });

  it("injects scrollbar-hiding rules only when requested", async () => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const appearance = { theme: "light" as const, fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" };

    const hidden = new ReaderAdapter(host, { hideScrollbars: true });
    await hidden.open({ archiveBytes: new ArrayBuffer(0), mode: "continuous", appearance });
    const hiddenCss = renderedStyles(mockBook.renderTo());
    expect(hiddenCss).toContain("scrollbar-width: none");
    expect(hiddenCss).toContain("::-webkit-scrollbar");
    await hidden.close();

    const normal = new ReaderAdapter(host);
    await normal.open({ archiveBytes: new ArrayBuffer(0), mode: "continuous", appearance });
    const normalCss = renderedStyles(mockBook.renderTo());
    expect(normalCss).not.toContain("scrollbar-width: none");
    expect(normalCss).not.toContain("::-webkit-scrollbar");
    await normal.close();
  });


  it("uses fontProvider for font CSS and validates payload", async () => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const host = createMockHost();
    const fontProvider = { getFontData: vi.fn().mockResolvedValue({ family: "Atkinson Hyperlegible Reader", mime: "font/ttf", data: "QUJDRA==" }) };
    const adapter = new ReaderAdapter(host, { fontProvider });
    const appearance = { theme: "light" as const, fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Atkinson Hyperlegible Reader" };
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "continuous", appearance });
    const css = renderedStyles(mockBook.renderTo());
    expect(fontProvider.getFontData).toHaveBeenCalledWith("Atkinson Hyperlegible Reader");
    expect(css).toContain("@font-face");
    expect(css).toContain("font-family: 'Atkinson Hyperlegible Reader'");
    expect(css).toContain("base64,QUJDRA==");
    await adapter.close();
    host.remove();
  });

  it("rejects invalid or mismatched fontProvider payloads", async () => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const host = createMockHost();
    const fontProvider = { getFontData: vi.fn().mockResolvedValue({ family: "Other Font", mime: "font/ttf", data: "QUJDRA==" }) };
    const adapter = new ReaderAdapter(host, { fontProvider });
    const appearance = { theme: "light" as const, fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Atkinson Hyperlegible Reader" };
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "continuous", appearance });
    const css = renderedStyles(mockBook.renderTo());
    expect(css).not.toContain("base64,QUJDRA==");
    expect(css).not.toContain("@font-face");
    await adapter.close();
    host.remove();
  });

  it("retries after an initial empty miss once a font becomes available", async () => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const host = createMockHost();
    const fontProvider = { getFontData: vi.fn()
      .mockResolvedValueOnce(undefined)
      .mockResolvedValueOnce({ family: "Source Serif 4 Reader", mime: "font/ttf", data: "Rk9OVA==" }) };
    const adapter = new ReaderAdapter(host, { fontProvider });
    const appearance = { theme: "light" as const, fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Source Serif 4 Reader" };
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "continuous", appearance });
    let css = renderedStyles(mockBook.renderTo());
    expect(css).not.toContain("base64,Rk9OVA==");
    await adapter.applyAppearance({ ...appearance, fontSize: 17 });
    css = renderedStyles(mockBook.renderTo());
    expect(fontProvider.getFontData).toHaveBeenCalledTimes(2);
    expect(css).toContain("base64,Rk9OVA==");
    await adapter.close();
    host.remove();
  });

  it("falls back to window.readerApi when no fontProvider is supplied", async () => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const host = createMockHost();
    (window as any).readerApi = {
      listFonts: vi.fn().mockResolvedValue({ ok: true, value: [{ id: "atkinson-hyperlegible", family: "Atkinson Hyperlegible Reader", installed: true }] }),
      getFontData: vi.fn().mockResolvedValue({ ok: true, value: { family: "Atkinson Hyperlegible Reader", mime: "font/ttf", data: "REVTS1RPUA==" } })
    };
    const adapter = new ReaderAdapter(host);
    const appearance = { theme: "light" as const, fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Atkinson Hyperlegible Reader" };
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "continuous", appearance });
    const css = renderedStyles(mockBook.renderTo());
    expect((window as any).readerApi.getFontData).toHaveBeenCalledWith("atkinson-hyperlegible");
    expect(css).toContain("base64,REVTS1RPUA==");
    await adapter.close();
    delete (window as any).readerApi;
    host.remove();
  });
  it("reports overallProgress in snapshot for TOC and non-TOC books", async () => {
    const mockBook = createMockBook();
    (mockBook.packaging as any).spine = [{}, {}, {}, {}];
    mockBook.spine.get = vi.fn().mockReturnValue({ href: "ch1.xhtml", index: 2 });
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host);
    const appearance = { theme: "light" as const, fontSize: 16, margin: 40, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" };
    const withToc = await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "continuous", appearance });
    expect(withToc.location.navId).toBe("ch1");
    expect(withToc.progress).toBe(0.5);
    expect(withToc.overallProgress).toBeCloseTo(0.625, 3);
    await adapter.close();

    vi.resetModules();
    const noTocBook = createMockBook();
    noTocBook.navigation.toc = [];
    (noTocBook.packaging as any).spine = [{}, {}, {}, {}];
    noTocBook.spine.get = vi.fn().mockReturnValue({ href: "ch1.xhtml", index: 2 });
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(noTocBook) }));
    const { ReaderAdapter: Adapter2 } = await import("../src/renderer/reader-adapter");
    const adapter2 = new Adapter2(host);
    const noToc = await adapter2.open({ archiveBytes: new ArrayBuffer(0), mode: "continuous", appearance });
    expect(noToc.hasNavigation).toBe(false);
    expect(noToc.progress).toBeCloseTo(0.625, 3);
    expect(noToc.overallProgress).toBeCloseTo(0.625, 3);
    await adapter2.close();
  });

  it("supports touchNavigation taps on text, paginated horizontal swipes, selection clearing, and goToProgress", async () => {
    const mockBook = createMockBook();
    (mockBook.packaging as any).spine = [{}, {}, {}, {}];
    const spineSections = [
      { href: "ch1.xhtml", index: 0 },
      { href: "ch2.xhtml", index: 1 },
      { href: "ch3.xhtml", index: 2 },
      { href: "ch4.xhtml", index: 3 },
    ];
    mockBook.spine.get = vi.fn((key: unknown) => {
      if (typeof key === "number") return spineSections[key];
      return spineSections.find((s) => s.href === key) ?? spineSections[0];
    });
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host, { touchNavigation: true });
    const appearance = { theme: "light" as const, fontSize: 16, margin: 24, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" };
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "paginated", appearance });

    const frame = document.createElement("iframe");
    host.appendChild(frame);
    const frameDoc = frame.contentDocument!;
    frameDoc.body.innerHTML = "<p>Readable body text</p>";
    const textNode = frameDoc.querySelector("p")!.firstChild!;
    const caret = frameDoc.createRange();
    caret.setStart(textNode, 0);
    caret.collapse(true);
    Object.defineProperty(frameDoc, "caretRangeFromPoint", { value: vi.fn(() => caret) });
    vi.spyOn(frameDoc, "createRange").mockImplementation(() => ({
      selectNodeContents: vi.fn(),
      getClientRects: () => [{ left: 0, right: 400, top: 0, bottom: 100, width: 400, height: 100 } as DOMRect],
    }) as unknown as Range);
    vi.spyOn(host, "getBoundingClientRect").mockReturnValue({ left: 0, width: 400 } as DOMRect);
    vi.spyOn(frame, "getBoundingClientRect").mockReturnValue({ left: 0, width: 400 } as DOMRect);
    mockBook.renderTo().hooks.content.register.mock.calls[0][0]({ document: frameDoc, window: frame.contentWindow! });

    const interactions = vi.fn();
    adapter.subscribeInteraction(interactions);

    // Tapping directly on text emits reader-click under touchNavigation (25% / 50% / 25% zones).
    frameDoc.querySelector("p")!.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 200, clientY: 50 }));
    expect(interactions).toHaveBeenLastCalledWith({ kind: "reader-click", zone: "center" });
    frameDoc.querySelector("p")!.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 60, clientY: 50 }));
    expect(interactions).toHaveBeenLastCalledWith({ kind: "reader-click", zone: "left" });
    frameDoc.querySelector("p")!.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 340, clientY: 50 }));
    expect(interactions).toHaveBeenLastCalledWith({ kind: "reader-click", zone: "right" });
    interactions.mockClear();

    // Active selection: tapping clears selection without firing a page turn or chrome toggle.
    const selection = frame.contentWindow!.getSelection()!;
    Object.defineProperty(selection, "isCollapsed", { value: false, configurable: true });
    const removeAllRanges = vi.spyOn(selection, "removeAllRanges");
    frameDoc.querySelector("p")!.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 200, clientY: 50 }));
    expect(removeAllRanges).toHaveBeenCalled();
    expect(interactions).not.toHaveBeenCalled();
    Object.defineProperty(selection, "isCollapsed", { value: true, configurable: true });

    // Horizontal swipe in paginated mode emits swipe next / previous and suppresses immediate ghost click.
    const makeTouch = (type: string, x: number, y: number) => {
      const ev = new Event(type, { bubbles: true }) as unknown as TouchEvent;
      Object.defineProperty(ev, "touches", { value: type === "touchstart" ? [{ clientX: x, clientY: y }] : [] });
      Object.defineProperty(ev, "changedTouches", { value: [{ clientX: x, clientY: y }] });
      return ev;
    };
    frameDoc.dispatchEvent(makeTouch("touchstart", 300, 200));
    frameDoc.dispatchEvent(makeTouch("touchend", 180, 208));
    expect(interactions).toHaveBeenCalledExactlyOnceWith({ kind: "swipe", direction: "next" });
    // Ghost click immediately after swipe is ignored.
    frameDoc.querySelector("p")!.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 180, clientY: 208 }));
    expect(interactions).toHaveBeenCalledTimes(1);

    // Swipe right goes previous.
    frameDoc.dispatchEvent(makeTouch("touchstart", 100, 200));
    frameDoc.dispatchEvent(makeTouch("touchend", 220, 195));
    expect(interactions).toHaveBeenLastCalledWith({ kind: "swipe", direction: "previous" });

    // goToProgress jumps to the corresponding spine section.
    const displaySpy = mockBook.renderTo().display;
    displaySpy.mockClear();
    await adapter.goToProgress(0.75);
    expect(displaySpy).toHaveBeenCalledWith("ch4.xhtml");
    await adapter.goToProgress(0.3);
    expect(displaySpy).toHaveBeenCalledWith("ch2.xhtml");

    await adapter.close();
  });

  it("suppresses page turns when Android collapses selection before click, and removes DOM ranges on programmatic clearSelection", async () => {
    const mockBook = createMockBook();
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host, { touchNavigation: true });
    const appearance = { theme: "light" as const, fontSize: 16, margin: 24, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" };
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "paginated", appearance });

    const frame = document.createElement("iframe");
    host.appendChild(frame);
    const frameDoc = frame.contentDocument!;
    frameDoc.body.innerHTML = "<p>Guten Morgen Welt</p>";
    const textNode = frameDoc.querySelector("p")!.firstChild!;
    const selectionRange = frameDoc.createRange();
    selectionRange.setStart(textNode, 0);
    selectionRange.setEnd(textNode, 12);
    Object.defineProperty(selectionRange, "getClientRects", {
      value: () => [{ left: 10, right: 120, top: 10, bottom: 30, width: 110, height: 20 } as DOMRect],
      configurable: true,
    });
    vi.spyOn(host, "getBoundingClientRect").mockReturnValue({ left: 0, top: 0, width: 400, height: 700 } as DOMRect);
    vi.spyOn(frame, "getBoundingClientRect").mockReturnValue({ left: 0, top: 0, width: 400, height: 700 } as DOMRect);
    mockBook.renderTo().hooks.content.register.mock.calls[0][0]({ document: frameDoc, window: frame.contentWindow! });

    const interactions = vi.fn();
    const selections = vi.fn();
    adapter.subscribeInteraction(interactions);
    adapter.subscribeSelection(selections);

    const selection = frame.contentWindow!.getSelection()!;
    let collapsed = false;
    Object.defineProperty(selection, "isCollapsed", { get: () => collapsed, configurable: true });
    Object.defineProperty(selection, "rangeCount", { get: () => (collapsed ? 0 : 1), configurable: true });
    vi.spyOn(selection, "getRangeAt").mockReturnValue(selectionRange);
    vi.spyOn(selection, "toString").mockImplementation(() => (collapsed ? "" : "Guten Morgen"));
    const removeAllRanges = vi.spyOn(selection, "removeAllRanges").mockImplementation(() => { collapsed = true; });

    const makeTouch = (type: string, x: number, y: number) => {
      const ev = new Event(type, { bubbles: true }) as unknown as TouchEvent;
      Object.defineProperty(ev, "touches", { value: type === "touchstart" ? [{ clientX: x, clientY: y }] : [] });
      Object.defineProperty(ev, "changedTouches", { value: [{ clientX: x, clientY: y }] });
      return ev;
    };

    // 1. Capture an active selection.
    frameDoc.dispatchEvent(new Event("selectionchange"));
    expect(selections).toHaveBeenLastCalledWith(expect.objectContaining({ text: "Guten Morgen" }));

    // 2. Simulate Android WebView tap-to-unselect: touchstart -> Chromium collapses selection (selectionchange) -> click.
    frameDoc.dispatchEvent(makeTouch("touchstart", 360, 200));
    collapsed = true;
    frameDoc.dispatchEvent(new Event("selectionchange"));
    frameDoc.dispatchEvent(makeTouch("touchend", 360, 200));
    frameDoc.querySelector("p")!.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 360, clientY: 200 }));
    expect(interactions).not.toHaveBeenCalled();

    // 3. The very next tap (with no active selection) turns the page immediately.
    frameDoc.dispatchEvent(makeTouch("touchstart", 360, 200));
    frameDoc.dispatchEvent(makeTouch("touchend", 360, 200));
    frameDoc.querySelector("p")!.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 360, clientY: 200 }));
    expect(interactions).toHaveBeenCalledExactlyOnceWith({ kind: "reader-click", zone: "right" });
    interactions.mockClear();

    // 4. Programmatic clearSelection() removes DOM ranges and lets the immediate next tap navigate.
    collapsed = false;
    removeAllRanges.mockClear();
    frameDoc.dispatchEvent(new Event("selectionchange"));
    expect(adapter.getSelection()?.text).toBe("Guten Morgen");
    adapter.clearSelection();
    expect(removeAllRanges).toHaveBeenCalledTimes(1);
    expect(collapsed).toBe(true);
    expect(adapter.getSelection()).toBeUndefined();
    expect(selections).toHaveBeenLastCalledWith(undefined);
    frameDoc.querySelector("p")!.dispatchEvent(new MouseEvent("click", { bubbles: true, clientX: 360, clientY: 200 }));
    expect(interactions).toHaveBeenCalledExactlyOnceWith({ kind: "reader-click", zone: "right" });

    await adapter.close();
  });

  it("locks paginated scrollLeft against browser selection drift and keeps page turns aligned", async () => {
    const mockBook = createMockBook();
    const container = document.createElement("div");
    host.appendChild(container);
    let scrollLeft = 0;
    let scrollTop = 0;
    Object.defineProperty(container, "scrollLeft", {
      get: () => scrollLeft,
      set: (value: number) => { scrollLeft = value; },
      configurable: true,
    });
    Object.defineProperty(container, "scrollTop", {
      get: () => scrollTop,
      set: (value: number) => { scrollTop = value; },
      configurable: true,
    });

    const manager = {
      container,
      settings: { axis: "horizontal", direction: "ltr" },
      scrollTo(x: number, y: number) {
        scrollLeft = x;
        scrollTop = y;
      },
      scrollBy(x: number, y: number) {
        scrollLeft += x;
        scrollTop += y;
      },
    };
    const rendition = mockBook.renderTo();
    Object.assign(rendition, { manager });
    mockBook.renderTo.mockImplementation((targetHost: HTMLElement) => {
      targetHost.appendChild(container);
      return rendition;
    });
    rendition.next.mockImplementation(async () => { manager.scrollBy(400, 0); });
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host, { touchNavigation: true });
    const appearance = { theme: "light" as const, fontSize: 16, margin: 24, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" };
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "paginated", appearance });

    const engineScrollListener = vi.fn();
    container.addEventListener("scroll", engineScrollListener);

    // Move intentionally to page 2 (scrollLeft = 400).
    manager.scrollTo(400, 0);
    expect(container.scrollLeft).toBe(400);

    // Simulate Chromium RevealSelection drifting container.scrollLeft to half-page (195).
    scrollLeft = 195;
    container.dispatchEvent(new Event("scroll", { bubbles: false }));
    expect(container.scrollLeft).toBe(400);
    expect(engineScrollListener).not.toHaveBeenCalled();

    // The follow-up scroll event emitted by snapping back to 400 is also suppressed.
    container.dispatchEvent(new Event("scroll", { bubbles: false }));
    expect(engineScrollListener).not.toHaveBeenCalled();

    // Next page advances cleanly from 400 to 800, not 195 + 400 = 595.
    await adapter.next();
    expect(container.scrollLeft).toBe(800);

    await adapter.close();
  });

  it("clamps paginated selections to the visible page when a split paragraph spills onto adjacent pages", async () => {
    const mockBook = createMockBook();
    const container = document.createElement("div");
    host.appendChild(container);
    let scrollLeft = 400;
    Object.defineProperty(container, "scrollLeft", {
      get: () => scrollLeft,
      set: (value: number) => { scrollLeft = value; },
      configurable: true,
    });
    const manager = {
      container,
      settings: { axis: "horizontal", direction: "ltr" },
      scrollTo(x: number) { scrollLeft = x; },
      scrollBy(x: number) { scrollLeft += x; },
    };
    const rendition = mockBook.renderTo();
    Object.assign(rendition, { manager });
    mockBook.renderTo.mockImplementation((targetHost: HTMLElement) => {
      targetHost.appendChild(container);
      return rendition;
    });
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host, { touchNavigation: true });
    const appearance = { theme: "light" as const, fontSize: 16, margin: 24, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" };
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "paginated", appearance });

    const frame = document.createElement("iframe");
    container.appendChild(frame);
    const frameDoc = frame.contentDocument!;
    // Page 1: [0..20) ("Ending on page one. "), Page 2: [20..44) ("Continuing on page two. "), Page 3: [44..66) ("Flowing to page three.")
    const fullText = "Ending on page one. Continuing on page two. Flowing to page three.";
    frameDoc.body.innerHTML = `<p>${fullText}</p>`;
    const textNode = frameDoc.querySelector("p")!.firstChild as Text;

    vi.spyOn(host, "getBoundingClientRect").mockReturnValue({ left: 0, right: 400, top: 0, bottom: 700, width: 400, height: 700 } as DOMRect);
    vi.spyOn(container, "getBoundingClientRect").mockReturnValue({ left: 0, right: 400, top: 0, bottom: 700, width: 400, height: 700 } as DOMRect);
    vi.spyOn(frame, "getBoundingClientRect").mockImplementation(() => ({
      left: -scrollLeft,
      right: 1200 - scrollLeft,
      top: 0,
      bottom: 700,
      width: 1200,
      height: 700,
    } as DOMRect));
    Object.defineProperty(frame, "clientWidth", { value: 1200, configurable: true });
    Object.defineProperty(frame, "clientHeight", { value: 700, configurable: true });

    const rectsForSlice = (start: number, end: number): DOMRect[] => {
      const rects: DOMRect[] = [];
      if (start < Math.min(end, 20)) {
        rects.push({ left: 20, right: 380, top: 640, bottom: 660, width: 360, height: 20 } as DOMRect);
      }
      if (Math.max(start, 20) < Math.min(end, 44)) {
        rects.push({ left: 420, right: 780, top: 20, bottom: 40, width: 360, height: 20 } as DOMRect);
      }
      if (Math.max(start, 44) < end) {
        rects.push({ left: 820, right: 1180, top: 20, bottom: 40, width: 360, height: 20 } as DOMRect);
      }
      return rects;
    };

    const origCreateRange = frameDoc.createRange.bind(frameDoc);
    vi.spyOn(frameDoc, "createRange").mockImplementation(() => {
      const r = origCreateRange();
      Object.defineProperty(r, "getClientRects", {
        value: () => rectsForSlice(r.startOffset, r.endOffset),
        configurable: true,
      });
      return r;
    });

    rendition.hooks.content.register.mock.calls[0][0]({ document: frameDoc, window: frame.contentWindow! });

    const selection = frame.contentWindow!.getSelection()!;
    let selAnchor = 43;
    let selFocus = 5;
    let collapsed = false;
    const currentRange = frameDoc.createRange();
    const syncRange = () => {
      const s = Math.min(selAnchor, selFocus);
      const e = Math.max(selAnchor, selFocus);
      currentRange.setStart(textNode, s);
      currentRange.setEnd(textNode, e);
    };
    syncRange();
    Object.defineProperty(selection, "isCollapsed", { get: () => collapsed, configurable: true });
    Object.defineProperty(selection, "rangeCount", { get: () => (collapsed ? 0 : 1), configurable: true });
    Object.defineProperty(selection, "anchorNode", { get: () => (collapsed ? null : textNode), configurable: true });
    Object.defineProperty(selection, "focusNode", { get: () => (collapsed ? null : textNode), configurable: true });
    Object.defineProperty(selection, "anchorOffset", { get: () => selAnchor, configurable: true });
    Object.defineProperty(selection, "focusOffset", { get: () => selFocus, configurable: true });
    vi.spyOn(selection, "getRangeAt").mockImplementation(() => currentRange);
    vi.spyOn(selection, "toString").mockImplementation(() => (collapsed ? "" : fullText.slice(currentRange.startOffset, currentRange.endOffset)));
    const setBaseAndExtent = vi.fn((_an: Node, ao: number, _fn: Node, fo: number) => {
      selAnchor = ao;
      selFocus = fo;
      collapsed = ao === fo;
      syncRange();
    });
    Object.defineProperty(selection, "setBaseAndExtent", { value: setBaseAndExtent, configurable: true });
    const removeAllRanges = vi.spyOn(selection, "removeAllRanges").mockImplementation(() => { collapsed = true; });

    // Case A: Backward drag on Page 2 spills onto Page 1 AND drifts scrollLeft half-screen.
    scrollLeft = 210;
    frameDoc.dispatchEvent(new Event("selectionchange"));
    expect(container.scrollLeft).toBe(400);
    expect(setBaseAndExtent).toHaveBeenLastCalledWith(textNode, 43, textNode, 20);
    expect(adapter.getSelection()?.text).toBe("Continuing on page two.");

    // Case B: Forward drag on Page 2 spills onto Page 3.
    selAnchor = 20;
    selFocus = 58;
    collapsed = false;
    syncRange();
    frameDoc.dispatchEvent(new Event("selectionchange"));
    expect(setBaseAndExtent).toHaveBeenLastCalledWith(textNode, 20, textNode, 44);
    expect(adapter.getSelection()?.text).toBe("Continuing on page two.");

    // Case C: Selection completely off-page (wholly on Page 1) is cleared.
    selAnchor = 0;
    selFocus = 18;
    collapsed = false;
    syncRange();
    removeAllRanges.mockClear();
    frameDoc.dispatchEvent(new Event("selectionchange"));
    expect(removeAllRanges).toHaveBeenCalled();
    expect(adapter.getSelection()).toBeUndefined();

    await adapter.close();
  });

  it("preserves active selection during continuous scrolling across multi-frame chapters and off-screen paragraph edges", async () => {
    const mockBook = createMockBook();
    const container = document.createElement("div");
    host.appendChild(container);
    let scrollLeft = 0;
    Object.defineProperty(container, "scrollLeft", {
      get: () => scrollLeft,
      set: (value: number) => { scrollLeft = value; },
      configurable: true,
    });
    const rendition = mockBook.renderTo();
    Object.assign(rendition, {
      manager: {
        container,
        settings: { axis: "vertical", direction: "ltr" },
      },
    });
    mockBook.renderTo.mockImplementation((targetHost: HTMLElement) => {
      targetHost.appendChild(container);
      return rendition;
    });
    vi.doMock("epubjs", () => ({ default: vi.fn().mockReturnValue(mockBook) }));
    const { ReaderAdapter } = await import("../src/renderer/reader-adapter");
    const adapter = new ReaderAdapter(host, { touchNavigation: true });
    const appearance = { theme: "light" as const, fontSize: 16, margin: 24, lineHeight: 1.5, paragraphSpacing: 0, fontFamily: "Georgia" };
    await adapter.open({ archiveBytes: new ArrayBuffer(0), mode: "continuous", appearance });

    const frame1 = document.createElement("iframe");
    const frame2 = document.createElement("iframe");
    container.appendChild(frame1);
    container.appendChild(frame2);
    const doc1 = frame1.contentDocument!;
    const doc2 = frame2.contentDocument!;
    doc1.body.innerHTML = '<p>Absatz im Scrollmodus</p><a href="#chapter-2">Jump</a>';
    doc2.body.innerHTML = "<p>Next chapter content</p>";

    vi.spyOn(host, "getBoundingClientRect").mockReturnValue({ left: 0, right: 400, top: 0, bottom: 700, width: 400, height: 700 } as DOMRect);
    vi.spyOn(frame1, "getBoundingClientRect").mockReturnValue({ left: 0, right: 400, top: -120, bottom: 580, width: 400, height: 700 } as DOMRect);
    vi.spyOn(frame2, "getBoundingClientRect").mockReturnValue({ left: 0, right: 400, top: 580, bottom: 1280, width: 400, height: 700 } as DOMRect);

    const contentHook = rendition.hooks.content.register.mock.calls[0][0];
    contentHook({ document: doc1, window: frame1.contentWindow! });
    contentHook({ document: doc2, window: frame2.contentWindow! });

    const textNode = doc1.querySelector("p")!.firstChild!;
    const range = doc1.createRange();
    range.setStart(textNode, 0);
    range.setEnd(textNode, 21);
    // Paragraph starts partially scrolled above the top edge (rect.top = 90 with frame.top = -120 -> y = -30)
    // and continues into the visible viewport (y = 10).
    Object.defineProperty(range, "getClientRects", {
      value: () => [
        { left: 20, right: 380, top: 90, bottom: 110, width: 360, height: 20 } as DOMRect,
        { left: 20, right: 240, top: 130, bottom: 150, width: 220, height: 20 } as DOMRect,
      ],
      configurable: true,
    });
    const sel1 = frame1.contentWindow!.getSelection()!;
    let collapsed = false;
    Object.defineProperty(sel1, "isCollapsed", { get: () => collapsed, configurable: true });
    Object.defineProperty(sel1, "rangeCount", { get: () => (collapsed ? 0 : 1), configurable: true });
    vi.spyOn(sel1, "getRangeAt").mockReturnValue(range);
    vi.spyOn(sel1, "toString").mockImplementation(() => (collapsed ? "" : "Absatz im Scrollmodus"));
    const removeAllRanges = vi.spyOn(sel1, "removeAllRanges").mockImplementation(() => { collapsed = true; });

    doc1.dispatchEvent(new Event("selectionchange"));
    expect(adapter.getSelection()?.text).toBe("Absatz im Scrollmodus");

    // Scroll container vertically (sibling frame2 also receives host scroll; horizontal drift resets to 0).
    scrollLeft = 24;
    container.dispatchEvent(new Event("scroll", { bubbles: false }));
    expect(container.scrollLeft).toBe(0);
    expect(adapter.getSelection()?.text).toBe("Absatz im Scrollmodus");
    expect(removeAllRanges).not.toHaveBeenCalled();

    // Continuous scroll triggers relocated; selection must stay active while snapshot updates.
    const relocated = rendition.on.mock.calls.find(([event]: [string]) => event === "relocated")![1];
    const snapshots = vi.fn();
    adapter.subscribe(snapshots);
    relocated({ start: { href: "ch1.xhtml", cfi: "epubcfi(/6/4!/4/2:10)", percentage: 0.35 } });
    expect(snapshots).toHaveBeenCalledOnce();
    expect(adapter.getSelection()?.text).toBe("Absatz im Scrollmodus");
    expect(removeAllRanges).not.toHaveBeenCalled();

    // Explicit internal anchor navigation still clears selection.
    doc1.querySelector("a")!.dispatchEvent(new MouseEvent("click", { bubbles: true, button: 0 }));
    expect(adapter.getSelection()).toBeUndefined();
    expect(removeAllRanges).toHaveBeenCalledOnce();

    await adapter.close();
  });
});
