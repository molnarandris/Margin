## PDF coordinate conventions

All in-memory page data uses **PR space**: native PDF points, y=0 at the top of the page, increasing downward.

- `char.bounds.top` = **baseline** (not the visual top of the glyph)
- `char.bounds.top - char.bounds.height()` = visual top (ascenders)
- `char.bounds.top` is consistent across all chars on the same line (same baseline)
- `word.bounds.top = min(char.bounds.top)` for chars in the word ≈ baseline

PDF annotations (`PDRectangle`, quad points) use **y=0 at the bottom** (PDF native). Convert to PR space with `pageH - y`.

`PdfRenderer` renders bitmaps with y=0 at the top, consistent with PR space.
