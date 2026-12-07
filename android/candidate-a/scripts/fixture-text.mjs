/**
 * Deterministic inert filler shared by the Candidate A synthetic fixtures.
 *
 * The reader diagnostic needs chapters that are taller than the diagnostic
 * viewport (and, for the last chapter, taller than the viewport after the
 * fragment target) so epub.js can actually place the requested target at the
 * top of the continuous scroller. Short fixtures cannot be scrolled to their
 * own start: the browser clamps the scroll offset and epub.js reports the
 * still-visible previous chapter. Filler keeps the geometry deterministic
 * without adding scripts, links or user data.
 */
const SENTENCES = [
  "Synthetic filler keeps this inert chapter tall enough for deterministic scroll checks.",
  "Plain toy text only; this paragraph contains no scripts, links or external resources.",
  "The diagnostic fixture stays byte-identical between runs and platforms.",
  "Continuous scrolling and paginated layout must agree on this passage sequence.",
  "Geometry evidence is measured from the rendered frame rather than the requested target.",
  "Each paragraph is intentionally ordinary text so the reader treats it as publication content.",
  "Scroll placement, active frame and captured locator are independent observations.",
  "The embedded pixel exercises the local image path without decoding real artwork.",
];

export function fillerParagraphs(count, marker = "") {
  return Array.from({ length: count }, (_, index) => {
    const sentence = SENTENCES[index % SENTENCES.length];
    return `<p${marker ? ` id="${marker}-${index}"` : ""}>Filler ${index + 1}. ${sentence}</p>`;
  }).join("");
}
