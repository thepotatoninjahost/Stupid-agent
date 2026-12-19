#!/usr/bin/env python3
"""Try to obtain the full text of the 100 selected sources for one subject.

Uses the OA/PMC URL map built from Unpaywall and Europe PMC. Writes under
research/fulltext_selected/. No repository files are touched.
"""
import argparse
import concurrent.futures as cf
import json
import os
import sys
import time

sys.path.insert(0, "research/tools")
from extract_corpus import fetch_one  # noqa: E402

KEYS = {1: "entries", 2: "sources", 3: "entries", 4: "works", 5: "entries"}


def authors_str(a):
    if isinstance(a, list):
        return ", ".join(a)
    return a or ""


def attempt(item, outdir):
    last = None
    for url in item.get("_urls", []):
        it = dict(item)
        it["oa_url"] = url
        it["file_prefix"] = "s%03d" % item["number"]
        res = fetch_one(it, outdir)
        last = res
        if res and res.get("status") == "ok":
            return res
        time.sleep(0.2)
    return last or {"status": "no_urls"}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--subject", type=int, required=True)
    ap.add_argument("--workers", type=int, default=6)
    args = ap.parse_args()
    n = args.subject
    key = KEYS[n]
    src = json.load(open(f"research/data/subject{n}_selected.json"))[key]
    oa = json.load(open(f"research/data/subject{n}_oa_map.json"))
    outdir = f"research/fulltext_selected/subject{n}"
    os.makedirs(outdir, exist_ok=True)
    items = []
    for i, e in enumerate(src):
        urls = oa.get(str(i), {}).get("urls", [])
        if not urls:
            continue
        it = {
            "number": e.get("number", i + 1),
            "title": e.get("title"),
            "authors": authors_str(e.get("authors")),
            "year": e.get("year"),
            "venue": e.get("venue"),
            "doi": e.get("doi") or oa.get(str(i), {}).get("doi", ""),
            "type": e.get("type"),
            "abstract": e.get("abstract", ""),
            "cited_by_count": e.get("cited_by_count", 0),
            "_urls": urls[:6],
        }
        items.append(it)
    results = []
    with cf.ThreadPoolExecutor(max_workers=args.workers) as ex:
        futs = {ex.submit(attempt, it, outdir): it for it in items}
        for i, fut in enumerate(cf.as_completed(futs), 1):
            it = futs[fut]
            res = fut.result()
            res["number"] = it["number"]
            res["title"] = it["title"]
            results.append(res)
            if i % 10 == 0:
                ok = sum(1 for r in results if r.get("status") == "ok")
                print(f"attempted {i}/{len(items)} ok={ok}", flush=True)
    oks = []
    for r in results:
        if r.get("status") == "ok":
            m = r["meta"]
            m["number"] = r["number"]
            oks.append(m)
    oks.sort(key=lambda x: x["number"])
    idx = {"subject": n, "attempted": len(items), "successes": len(oks),
           "failures": [r for r in results if r.get("status") != "ok"], "works": oks}
    with open(f"research/fulltext_selected/subject{n}_index.json", "w") as f:
        json.dump(idx, f, indent=1, ensure_ascii=False)
    print(f"SUBJECT {n}: {len(oks)} full texts from selected list")
    for m in oks:
        print(f"  #{m['number']:3d} {m['word_count']:6d}w | {(m.get('title') or '')[:90]}")
    print("FAILED:", [(r.get("number"), r.get("title", "")[:50], r.get("status")) for r in results if r.get("status") != "ok" and r.get("number")])


if __name__ == "__main__":
    main()
