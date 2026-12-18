import type { AnkiCardJob, AnkiDeckProfileSummary, AnkiGeneratedCard } from "../../shared/anki";
import { AnkiConnectError, escapeAnkiQueryValue, type AnkiClient } from "./anki-client";
import { ankiDeckScope, validateGeneratedCardPayload } from "./deck-store";

function normalizeFieldText(value: string): string {
  return value
    .replace(/<[^>]*>|\[sound:[^\]]+\]/gi, "")
    .replace(/&nbsp;/gi, " ")
    .replace(/&amp;/gi, "&")
    .replace(/\s+/g, " ")
    .normalize("NFC")
    .trim()
    .toLowerCase();
}

async function findDuplicateNote(
  anki: AnkiClient,
  deck: AnkiDeckProfileSummary,
  card: AnkiGeneratedCard,
): Promise<number | undefined> {
  const keys = new Set([normalizeFieldText(card.fields[deck.keyField]), normalizeFieldText(card.lemma)].filter(Boolean));
  for (const key of keys) {
    const term = escapeAnkiQueryValue(key).replaceAll("*", "\\*");
    const ids = await anki.findNotes(`${ankiDeckScope(deck.deckName, deck.modelName)} "${term}"`);
    for (let i = 0; i < ids.length; i += 100) {
      const matches = await anki.notesInfo(ids.slice(i, i + 100));
      const match = matches.find(
        (note) => note.modelName === deck.modelName && keys.has(normalizeFieldText(note.fields[deck.keyField]?.value ?? "")),
      );
      if (match) return match.noteId;
    }
  }
  return undefined;
}

export async function deliverAnkiCard(
  anki: AnkiClient,
  deck: AnkiDeckProfileSummary,
  job: AnkiCardJob,
): Promise<{ noteId: number | null; duplicate: boolean }> {
  const card = validateGeneratedCardPayload(job.generated, deck.fields, deck.keyField);
  const decks = await anki.deckNames();
  if (!decks.includes(deck.deckName)) {
    throw new Error("Missing source deck. Check your open Anki profile.");
  }

  const marker = "autoanki-job-" + job.id;
  const [existing] = await anki.findNotes("tag:" + marker);
  if (existing) return { noteId: existing, duplicate: false };

  const fields = await anki.modelFieldNames(deck.modelName);
  if (JSON.stringify(fields) !== JSON.stringify(deck.fields)) {
    throw new Error("The Anki note type has changed. Set up the deck again under a new profile ID.");
  }

  if (!job.allowDuplicate) {
    const found = await findDuplicateNote(anki, deck, card);
    if (found) return { noteId: found, duplicate: true };
  }

  if (!decks.includes(deck.targetDeckName)) {
    await anki.createDeck(deck.targetDeckName);
  }

  try {
    const noteId = await anki.addNote({
      deckName: deck.targetDeckName,
      modelName: deck.modelName,
      fields: card.fields,
      tags: [...new Set([...deck.defaultTags, ...job.tags, ...card.tags, marker])],
      allowDuplicate: job.allowDuplicate,
      duplicateScope: "deck",
      duplicateScopeDeckName: deck.deckName,
    });
    return { noteId, duplicate: false };
  } catch (error) {
    if (!job.allowDuplicate && error instanceof AnkiConnectError && /duplicate/i.test(error.message)) {
      return { noteId: null, duplicate: true };
    }
    throw error;
  }
}

export async function ensureAnkiPlacement(
  anki: AnkiClient,
  noteId: number,
  targetDeckName: string,
): Promise<void> {
  const ids = await anki.findCards("nid:" + noteId);
  if (!ids.length) {
    throw new Error("The note produced no cards. Check the Anki template.");
  }
  const cards = await anki.cardsInfo(ids);
  const moved = cards
    .filter((c) => c.note === noteId && c.type === 0 && c.deckName !== targetDeckName)
    .map((c) => c.cardId);
  if (moved.length) {
    await anki.changeDeck(moved, targetDeckName);
    const verified = await anki.cardsInfo(moved);
    if (verified.length !== moved.length || verified.some((c) => c.deckName !== targetDeckName)) {
      throw new Error("Anki could not place the new cards in " + targetDeckName);
    }
  }
}
