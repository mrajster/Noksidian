# Plan: emoji glyphs in the file view (Library / UiList / VaultPicker rows)

v1.4.0 renders emoji in the Viewer but the file-browsing UI still strips them
(`Ui.clip` -> `Ui.plain`), so a vault full of emoji-named folders shows bare
names. This plan renders 16 px glyphs inline in list ROWS via a shared
single-line emoji text renderer, with the page cache hoisted out of Viewer so
the whole app shares one 8-page budget.

## Global Constraints

Same as the v1.4.0 plan (docs/superpowers/plans/2026-07-24-emoji-viewer.md):
Java 1.3 / CLDC 1.1 only; ASCII-only src/test; methods < ~150 lines;
nok.core.* imports no javax.*; tests are desktop suites printing
`ALL PASS <n>` listed in test.sh; ./build.sh (device build) is the only
compile gate for nok.ui. Emoji glyph geometry: 16 px glyphs, advance 18 px
(16 + 1 px inset each side), pages are 32-glyph strips fetched by page id.
The v1.4.0 Viewer behavior must not change visibly (same LRU semantics, same
OOM degradation, same draw output at factor 1 and factor > 1).

## Task A — nok.ui.EmojiText: shared page cache + single-line renderer

- **nok.core.Emoji**: add `public static boolean available()` — true iff the
  index loaded (ready). No behavior change to match(). Document in the
  CONTRACTS.md Emoji section; add a TestEmoji assert (available() true with
  the res classpath present).
- **Create `src/nok/ui/EmojiText.java`**: static-only class owning
  - the page LRU **moved verbatim from Viewer** (Hashtable + Vector order,
    cap 8, touch-on-draw, IOException -> permanent-blank for that page,
    OOM -> clear-all + retry-once-then-null). Public
    `static Image page(int n)`. Viewer's emojiPage/touchPage/loadPage are
    deleted and its drawEmoji/scaledEmoji call `EmojiText.page(...)`
    instead; Viewer keeps its own factor-upscale logic untouched.
  - `static int width(String s, Font f)` — pixel width of s with emoji
    measured as 18 px each, INVISIBLE units zero-width, everything else
    `f` text runs (use charsWidth/substringWidth over runs, no substring
    allocation). Degraded mode (see below): width of `Ui.plain(s)`.
  - `static void drawClipped(Graphics g, String s, Font f, int x, int y,
    int maxW)` — single-line walk: text runs drawn with the CALLER's
    already-set color/font, glyphs via
    `g.drawRegion(page, slot*16, 0, 16, 16, 0, penX + 1,
    y + (f.getHeight() - 16) / 2, TOP|LEFT)` (clamp the vertical offset at
    >= y - 3 so a 16 px glyph in a small-font row stays inside the fh+6
    row box), INVISIBLE skipped. When the remaining budget cannot fit the
    next piece plus a trailing ".." marker, stop and draw ".." (same
    marker as Ui.clip). A null page draws an empty 18 px advance, never
    crashes.
  - **Degraded fallback**: when `!Emoji.available()`, both methods delegate
    to the old path (`Ui.plain` + Ui.clip semantics) so a pack-less build
    is pixel-identical to v1.4.0 lists.
  - Per-frame cost note: rows re-walk the string each repaint exactly like
    Ui.clip re-measures today; no caching, no allocation in the walk loop
    beyond what Ui.clip already does (zero).
- ./test.sh green (TestEmoji grows), ./build.sh OK. Viewer refactor must be
  behavior-preserving: state that in the report and keep the diff surgical.

## Task B — adopt in the three row-draw sites

- `src/nok/ui/Library.java:320`, `src/nok/ui/UiList.java:200-206`,
  `src/nok/ui/VaultPicker.java:203`: replace
  `g.drawString(Ui.clip(lab, f, W), textX, ty, ...)` with
  `EmojiText.drawClipped(g, lab, f, textX, ty, W)` after the existing
  color/font g.set* calls (the helper draws text runs with whatever is
  set). Keep each site's width expression `listW - (textX - cx) - 2`
  verbatim. Row height, selection highlight, scroll math, folder-icon
  drawing: untouched.
- Sites that deliberately KEEP stripping (do not touch): Library.java:253
  (status/breadcrumb line, smaller font), Library.java:664 (find bar),
  soft-key labels, dialogs, Viewer title, Editor. Comment each untouched
  decision only where a comment already discusses stripping (UiList.java:200
  comment block must be rewritten to describe the new behavior).
- Grep nok/ui for other `Ui.clip(` uses and list them in the report with a
  keep/adopt verdict each (adopt ONLY the three named row sites in this
  task).
- CONTRACTS-UI.md: update the "lists/tables still strip" rule: file-list
  ROWS (Library, UiList, VaultPicker) now render glyphs via EmojiText;
  status lines, find bar, dialogs, tables, code blocks still strip.
- ./test.sh green, ./build.sh OK, report JAR size delta (expect ~unchanged).

## Task C — docs

- docs/markdown-reference.md + docs/user-guide.md + docs/troubleshooting.md:
  the "where emoji do NOT render" lists change — file lists now render
  glyphs; status/find/dialog chrome, tables, code blocks still don't.
  README.md feature line if it mentions the list limitation. ASCII-only
  additions matching existing dash conventions; no version bump.

## Execution notes (controller)

- Branch `emoji-filelist` off main (c7c5c52). Ledger:
  .superpowers/sdd/progress.md (same file, new section).
- Implementers + task reviewers: opus; Task C: sonnet. Final review: fable
  (scope: the Viewer page-cache refactor is the regression risk; the three
  row sites are additive).
- After tasks: emulator smoke with emoji-NAMED files/folders planted in
  tools/emu/fsroot/E (e.g. "🍕 Pizza notes.md", folder "😺 Cats/"), plus a
  Viewer open to prove no regression there; then report. Release only on
  user word.
