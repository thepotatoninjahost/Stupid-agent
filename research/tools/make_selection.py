#!/usr/bin/env python3
"""Choose the 100 credible full-text sources per subject and write the selection file."""
import json

POOL = {
    1: [15, 20, 22, 25, 32, 34, 45, 46, 47, 48, 49, 65, 66, 72, 73, 75, 80, 83,
        92, 98, 99, 104, 110, 122, 124, 125, 126, 8, 59, 79, 96, 107, 123, 2,
        31, 36, 38, 44, 53, 69, 70, 81, 97, 106, 117, 127],
    2: [69, 76, 81, 101, 104, 120, 134, 20, 39, 67, 12, 23, 44, 79, 110, 42, 15, 40,
        35, 125, 29, 93, 3],
    3: [8, 9, 26, 17, 23, 185, 222, 4, 5, 24, 28, 29, 136, 137, 11, 18, 21, 108, 56,
        72, 78, 87, 97, 114, 115, 121, 129, 140, 142, 160, 164, 165, 166, 172, 198,
        19, 35, 46, 50, 51, 63, 66, 70, 77, 83, 90, 91, 94, 100, 107, 109, 111, 119,
        122, 125, 126, 143, 147, 148, 149, 152, 155, 156, 157, 163, 186, 200, 221,
        64, 76, 113, 146, 178],
    4: [155, 63, 98, 15, 4, 55, 107, 1, 11, 28, 40, 97, 103, 104, 119, 142, 151, 3,
        6, 12, 13, 14, 27, 45, 48, 68, 70, 75, 80, 94, 109, 16, 36, 44, 83, 85, 87,
        125, 127, 135, 136, 141, 145, 147, 152, 154, 29, 52, 114, 113, 91, 54, 20,
        2, 5, 8, 37, 60, 78],
    5: [31, 19, 5, 16, 51, 1, 14, 17, 2, 10, 12, 27, 33, 39, 42, 50, 57, 3, 6, 9,
        15, 18, 20, 21, 22, 23, 24, 29, 36, 37, 41, 43, 56, 65, 25, 26, 34, 76, 83,
        108, 109, 4, 13, 45, 61, 112, 115, 97, 95, 63, 77, 78, 82, 93, 49, 52, 72,
        80, 87, 102, 30, 28, 40, 59, 66, 92, 96, 105, 107, 110, 111, 119, 79],
}

# Selected full texts <=30000 words are included automatically.
SEL_IDS = {
    1: [131, 132, 133, 134, 135, 136, 137, 138, 139, 140, 141, 142, 143, 144, 145, 146, 147, 148, 149, 152, 153, 154, 155, 156, 157, 158, 159, 160, 161, 162, 163, 164, 165, 166, 167, 168, 169, 170, 171, 172, 173, 174, 175, 176, 177, 178, 180, 181, 182, 183, 184, 185, 186, 187],
    2: [148, 149, 150, 151, 152, 153, 154, 158, 159, 160, 161, 163, 164, 165, 168, 169, 170, 171, 172, 173, 174, 175, 176, 177, 178, 179, 180, 181, 184, 185, 186, 187, 188, 190, 191, 192, 193, 194, 195, 196, 200, 201, 202, 203, 204, 206, 208, 209, 210, 211, 212, 213, 214, 217, 218, 219, 220, 221, 222, 225, 227, 228, 229, 230, 231, 232, 233, 248, 249, 250, 251, 252, 253, 254, 255, 256, 257],
    3: [120, 38, 40, 41, 42, 44, 47, 52, 53, 54, 60, 61, 62, 67, 68, 82, 92, 104, 105, 116, 117, 132, 133, 134, 153, 161, 175],
    4: [159, 160, 161, 162, 163, 164, 165, 166, 168, 169, 170, 171, 172, 173, 174, 176, 177, 178, 179, 181, 182, 183, 184, 185, 186, 187, 188, 189, 190, 191, 192, 193, 194, 196, 197, 198, 200, 201, 202, 203, 204],
    5: [122, 123, 124, 125, 126, 127, 128, 129, 130, 131, 132, 133, 134, 135, 136, 137, 138, 139, 140, 141, 142, 143, 144, 145, 146, 148, 149],
}

master = json.load(open("research/fulltext_pool/master_index.json"))
selection = {}
for n in range(1, 6):
    byid = {m["master_id"]: m for m in master[str(n)]}
    ids = list(SEL_IDS[n]) + list(POOL[n])
    assert len(ids) == 100, (n, len(ids), len(set(ids)))
    assert len(set(ids)) == 100, n
    entries = []
    for i, mid in enumerate(ids, 1):
        m = byid[mid]
        e = {
            "number": i,
            "master_id": mid,
            "title": m.get("title"),
            "authors": m.get("authors"),
            "year": int(m.get("year") or 0),
            "venue": m.get("venue"),
            "link": m.get("fulltext_url"),
            "file": m.get("file"),
            "word_count": int(m.get("word_count") or 0),
            "source_origin": m.get("source_set"),
        }
        entries.append(e)
    REPLACE = {(2, 89): 5, (3, 32): 93, (4, 95): 7}
    for (sn, num), mid in REPLACE.items():
        if sn != n:
            continue
        m = byid[mid]
        entries[num - 1] = {
            "number": num, "master_id": mid, "title": m.get("title"), "authors": m.get("authors"),
            "year": int(m.get("year") or 0), "venue": m.get("venue"), "link": m.get("fulltext_url"),
            "file": m.get("file"), "word_count": int(m.get("word_count") or 0), "source_origin": m.get("source_set"),
        }
    missing = [(e["number"], k) for e in entries for k in ("title", "authors", "year", "venue", "link", "file", "word_count") if not e[k]]
    print(f"S{n}: 100 selected, words total={sum(e['word_count'] for e in entries)}, max={max(e['word_count'] for e in entries)}, missing={missing[:5]}")
    selection[str(n)] = entries
json.dump(selection, open("research/fulltext_pool/selection.json", "w"), indent=1, ensure_ascii=False)
