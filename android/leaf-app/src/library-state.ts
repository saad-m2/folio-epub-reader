import type { AndroidLibraryBook } from "./bridge/android-bridge";

export type ReadingStateFilter = "all" | "reading" | "to_read" | "finished";
export type BookReadingState = "to_read" | "reading" | "finished";

export function getBookReadingState(progress: number): BookReadingState {
  if (progress <= 0) return "to_read";
  if (progress >= 1) return "finished";
  return "reading";
}

export function formatProgressPercent(progress: number): number {
  if (progress <= 0) return 0;
  if (progress >= 1) return 100;
  return Math.min(99, Math.max(1, Math.round(progress * 100)));
}

export function sortBooksByMostRecentlyOpened(
  books: readonly AndroidLibraryBook[],
): AndroidLibraryBook[] {
  return [...books].sort((a, b) => {
    if (b.lastOpenedAt !== a.lastOpenedAt) return b.lastOpenedAt - a.lastOpenedAt;
    const byTitle = a.title.localeCompare(b.title);
    if (byTitle !== 0) return byTitle;
    return a.id.localeCompare(b.id);
  });
}

export function getContinueReadingBook(
  books: readonly AndroidLibraryBook[],
): AndroidLibraryBook | null {
  const sorted = sortBooksByMostRecentlyOpened(books);
  for (const book of sorted) {
    if (getBookReadingState(book.progress) === "reading") {
      return book;
    }
  }
  return null;
}

export function countBooksByFilter(books: readonly AndroidLibraryBook[]): {
  all: number;
  reading: number;
  to_read: number;
  finished: number;
} {
  let reading = 0;
  let to_read = 0;
  let finished = 0;
  for (const book of books) {
    const state = getBookReadingState(book.progress);
    if (state === "reading") reading += 1;
    else if (state === "to_read") to_read += 1;
    else finished += 1;
  }
  return { all: books.length, reading, to_read, finished };
}

export function filterBooks(
  books: readonly AndroidLibraryBook[],
  filter: ReadingStateFilter,
): AndroidLibraryBook[] {
  const sorted = sortBooksByMostRecentlyOpened(books);
  if (filter === "all") return sorted;
  return sorted.filter((book) => getBookReadingState(book.progress) === filter);
}

export const FALLBACK_COVER_PALETTE: ReadonlyArray<readonly [string, string]> = [
  ["#c5b994", "#323e32"],
  ["#203c4b", "#dfc68d"],
  ["#a85f48", "#f3dec0"],
  ["#304b3c", "#d4d4a3"],
  ["#c6b2b2", "#4f3a49"],
  ["#c79452", "#4b4230"],
  ["#384850", "#d0c9b4"],
  ["#7d8972", "#e7e3c9"],
];

export function getFallbackCoverPalette(title: string): { background: string; color: string } {
  const hash = Array.from(title).reduce((value, letter) => value + letter.charCodeAt(0), 0);
  const [background, color] = FALLBACK_COVER_PALETTE[hash % FALLBACK_COVER_PALETTE.length]!;
  return { background, color };
}

export function readingStateLabel(state: BookReadingState, progress: number): string {
  if (state === "reading") return `Reading \u00b7 ${formatProgressPercent(progress)}%`;
  if (state === "finished") return "Finished";
  return "To read";
}
