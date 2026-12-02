# probe-committed-fields.py — template chain probe gate (committed, docx-fix batch D).
# Gates on the BUILT (fielded) committed PDF:
#   (1) page ledger: PDF page count must equal coords.json _meta.pagesFromDocx
#       (the docx clean-export page count recorded at export time). Mismatch =
#       committed artifact diverged from its docx source = fail.
#   (2) background zero-marker: committed text layer must contain zero 值<N>
#       marker hits (values are filled at render time only; any baked value in
#       the committed template = the 2026-12-02 pollution incident class).
# Usage: python probe-committed-fields.py <committedPdf> <coordsJson>
# Exit: 0 pass / 1 violation.
import json
import re
import sys

import fitz

MARKER_RE = re.compile(r"值\d+\S{0,3}")


def fail(msg):
    print(f"PROBE-COMMITTED-FIELDS FAIL: {msg}")
    sys.exit(1)


def main():
    pdf_path, coords_path = sys.argv[1], sys.argv[2]
    with open(coords_path, encoding="utf-8") as f:
        coords = json.load(f)
    expected_pages = coords.get("_meta", {}).get("pagesFromDocx")
    if not isinstance(expected_pages, int) or expected_pages < 1:
        fail("coords.json _meta.pagesFromDocx missing - rerun export-template-pdf.mjs (禁兜底)")

    doc = fitz.open(pdf_path)
    pages = doc.page_count
    hits = []
    for i in range(pages):
        for m in MARKER_RE.finditer(doc[i].get_text("text")):
            hits.append((i + 1, m.group(0)))
    doc.close()

    if pages != expected_pages:
        fail(
            f"page ledger mismatch: committed pages={pages} != docx clean export pages={expected_pages}"
        )
    if hits:
        fail(f"committed text layer has 值<N> marker hits: {hits[:10]}")
    print(f"PROBE-COMMITTED-FIELDS PASS pages={pages}==docx:{expected_pages} markers=0")


if __name__ == "__main__":
    main()
