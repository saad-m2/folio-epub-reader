import { describe, expect, it } from "vitest";
import { selectionPopupLayout } from "../src/renderer/translation-ui";

const reader = { width: 1000, height: 800 };
const bubble = { width: 560, height: 150 };
const line = (x: number, y: number) => ({ x, y, width: 100, height: 20 });

describe("desktop selection popups", () => {
  it("prefers above even with more space below and centers across unordered fragments", () => {
    const layout = selectionPopupLayout([line(300, 225), line(600, 200)], reader, bubble);
    expect(layout).toEqual({ left: 220, top: 42, maxHeight: 150 });
  });

  it("fits the action above but puts a taller result below the last line", () => {
    const lines = [line(900, 90), line(820, 115), line(810, 140)];
    expect(selectionPopupLayout(lines, reader, { width: 240, height: 44 }).top).toBe(38);
    expect(selectionPopupLayout(lines, reader, bubble)).toEqual({ left: 428, top: 168, maxHeight: 150 });
  });

  it("limits the result to the larger gap when neither side fits", () => {
    const lines = [line(10, 140), line(12, 690)];
    expect(selectionPopupLayout(lines, reader, bubble)).toEqual({ left: 12, top: 12, maxHeight: 120 });
    expect(selectionPopupLayout([line(10, 80), line(12, 640)], reader, bubble))
      .toEqual({ left: 12, top: 668, maxHeight: 120 });
  });

  it("keeps a scrollable strip at the edge for a selection spanning the viewport", () => {
    const layout = selectionPopupLayout([line(400, 0), line(400, 780)], reader, bubble);
    expect(layout.top).toBe(12);
    expect(layout.maxHeight).toBeGreaterThan(0);
    expect(layout.maxHeight).toBeLessThan(bubble.height);
  });
});
