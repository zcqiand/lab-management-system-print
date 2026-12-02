# probe-background-clean.py — template chain probe gate (committed, docx-fix batch D).
# Gates (docx-fix-brief.md scope D):
#   (1) page ledger bookkeeping: records the docx clean-export page count into
#       coords.json _meta.pagesFromDocx; the build gate compares the committed
#       PDF page count against it (build-template-fields.mjs).
#   (2) background zero-marker: the placeholder-stripped background PDF text
#       layer must contain zero 值<N> marker hits (2026-12-02 QA-件 pollution
#       incident class). Any hit = background polluted = fail.
# Usage: python probe-background-clean.py <backgroundPdf> <coordsJson>
# Exit: 0 pass / 1 violation.
import json
import re
import sys

import fitz

MARKER_RE = re.compile(r"值\d+\S{0,3}")


def fail(msg):
    print(f"PROBE-BACKGROUND-CLEAN FAIL: {msg}")
    sys.exit(1)


def main():
    pdf_path, coords_path = sys.argv[1], sys.argv[2]
    doc = fitz.open(pdf_path)
    pages = doc.page_count
    hits = []
    for i in range(pages):
        for m in MARKER_RE.finditer(doc[i].get_text("text")):
            hits.append((i + 1, m.group(0)))
    doc.close()
    if hits:
        fail(f"background text layer has 值<N> marker hits: {hits[:10]}")
    if pages < 1:
        fail("exported PDF has no pages")

    with open(coords_path, encoding="utf-8") as f:
        coords = json.load(f)
    meta = coords.get("_meta")
    if not isinstance(meta, dict):
        fail("coords.json missing _meta object (禁兜底)")
    meta["pagesFromDocx"] = pages
    with open(coords_path, "w", encoding="utf-8") as f:
        json.dump(coords, f, ensure_ascii=False, indent=2)
        f.write("\n")
    print(f"PROBE-BACKGROUND-CLEAN PASS pages={pages} markers=0; _meta.pagesFromDocx recorded")


if __name__ == "__main__":
    main()
