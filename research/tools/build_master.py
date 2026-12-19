#!/usr/bin/env python3
"""Build a unified index of every extracted full text (selected + candidate pools)."""
import glob
import json
import os
import re


def parse_header(path):
    head = open(path, encoding="utf-8", errors="replace").read(6000)

    def field(k):
        m = re.search(rf"^{k}: (.*)$", head, re.M)
        return m.group(1).strip() if m else ""

    return {
        "title": field("TITLE"),
        "authors": field("AUTHORS"),
        "year": int(field("YEAR") or 0),
        "venue": field("VENUE"),
        "fulltext_url": field("FULLTEXT_URL"),
        "word_count": int(field("WORD_COUNT") or 0),
        "file": os.path.relpath(path, "research"),
        "method": field("METHOD"),
    }


def main():
    master = {}
    for n in range(1, 6):
        items = []
        seen_files = set()
        for src, pattern in [
            ("selected", f"research/fulltext_selected/subject{n}_index.json"),
            ("pool", f"research/fulltext_pool/subject{n}_index.json"),
        ]:
            if not os.path.exists(pattern):
                continue
            d = json.load(open(pattern))
            for m in d.get("works", []):
                m = dict(m)
                m["source_set"] = src
                m["file"] = os.path.relpath("research/" + m["file"], "research")
                items.append(m)
                seen_files.add(os.path.normpath("research/" + m["file"]))
        for folder, src in [
            (f"research/fulltext_pool/subject{n}", "pool"),
            (f"research/fulltext_selected/subject{n}", "selected"),
        ]:
            for fn in glob.glob(folder + "/*.txt"):
                nf = os.path.normpath(fn)
                if nf in seen_files:
                    continue
                m = parse_header(fn)
                m["source_set"] = src
                items.append(m)
                seen_files.add(nf)
        by = {}
        for m in items:
            k = re.sub(r"\s+", " ", (m.get("title") or "").strip().lower())
            if not k:
                continue
            if k in by:
                old = by[k]
                # Prefer the selected-list copy, then the one with more words.
                if m.get("source_set") == "selected" and old.get("source_set") != "selected":
                    by[k] = m
                elif m.get("source_set") == old.get("source_set") and m.get("word_count", 0) > old.get("word_count", 0):
                    by[k] = m
            else:
                by[k] = m
        def yr(m):
            try:
                return int(m.get("year") or 0)
            except (TypeError, ValueError):
                return 0
        arr = sorted(by.values(), key=lambda m: (-(m.get("_score") or 0), -(m.get("cited_by_count") or 0), yr(m)))
        for i, m in enumerate(arr, 1):
            m["master_id"] = i
        master[str(n)] = arr
        sel = sum(1 for m in arr if m.get("source_set") == "selected")
        print(f"SUBJECT {n}: {len(arr)} unique full texts ({sel} from selected list, "
              f"{sum(1 for m in arr if 1200 <= m['word_count'] <= 16000 and m['word_count'] > 0)} in 1200-16000w)")
    json.dump(master, open("research/fulltext_pool/master_index.json", "w"), indent=1, ensure_ascii=False)


if __name__ == "__main__":
    main()
