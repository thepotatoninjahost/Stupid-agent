#!/usr/bin/env python3
"""Fetch OpenAlex works for one research subject and save a de-duplicated JSON file.

Only reads from the network and writes inside research/data/. No repository files.
"""
import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

MAILTO = "research@example.org"
BASE = "https://api.openalex.org/works"
SELECT = ",".join([
    "id", "doi", "title", "publication_year", "publication_date", "authorships",
    "primary_location", "best_oa_location", "cited_by_count", "type", "is_retracted",
    "abstract_inverted_index", "open_access", "ids", "language", "biblio",
])


def abstract_from_inverted(inv):
    if not inv:
        return ""
    positions = []
    for word, idxs in inv.items():
        for idx in idxs:
            positions.append((idx, word))
    positions.sort()
    return " ".join(w for _, w in positions)


def get_json(url, tries=5):
    last = None
    for attempt in range(tries):
        req = urllib.request.Request(url, headers={
            "User-Agent": "vorv-research/1.0 (mailto:%s)" % MAILTO,
            "Accept": "application/json",
        })
        try:
            with urllib.request.urlopen(req, timeout=90) as r:
                return json.load(r)
        except urllib.error.HTTPError as e:
            last = e
            print("HTTP %s on attempt %d" % (e.code, attempt + 1), file=sys.stderr)
            if e.code == 429:
                time.sleep(20 * (attempt + 1))
            elif e.code in (500, 502, 503, 504):
                time.sleep(5 * (attempt + 1))
            else:
                raise
        except Exception as e:
            last = e
            print("ERR %s on attempt %d" % (e, attempt + 1), file=sys.stderr)
            time.sleep(5 * (attempt + 1))
    raise last


def simplify(w):
    src = ((w.get("primary_location") or {}).get("source") or {})
    authors = []
    for a in (w.get("authorships") or []):
        name = (a.get("author") or {}).get("display_name")
        if name:
            authors.append(name)
    doi = w.get("doi") or ""
    landing = ((w.get("primary_location") or {}).get("landing_page_url") or "")
    oa = ((w.get("best_oa_location") or {}).get("pdf_url") or
          (w.get("best_oa_location") or {}).get("landing_page_url") or
          (w.get("open_access") or {}).get("oa_url") or "")
    return {
        "openalex_id": w.get("id"),
        "doi": doi,
        "title": (w.get("title") or "").strip(),
        "year": w.get("publication_year"),
        "date": w.get("publication_date"),
        "authors": authors,
        "venue": src.get("display_name") or "",
        "publisher": src.get("host_organization_name") or "",
        "type": w.get("type"),
        "cited_by_count": w.get("cited_by_count", 0),
        "is_retracted": w.get("is_retracted", False),
        "abstract": abstract_from_inverted(w.get("abstract_inverted_index")),
        "landing_url": landing or doi,
        "oa_url": oa,
        "language": w.get("language"),
    }


def key_of(w):
    if w.get("doi"):
        return w["doi"].lower().replace("https://doi.org/", "").strip()
    if w.get("openalex_id"):
        return w["openalex_id"]
    return (w.get("title") or "").lower()[:160]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True, help="JSON output path under research/data/")
    ap.add_argument("--query", action="append", required=True, help="Search phrase (repeatable)")
    ap.add_argument("--per-page", type=int, default=100)
    ap.add_argument("--min-year", type=int, default=1800)
    ap.add_argument("--max-year", type=int, default=2100)
    ap.add_argument("--field", default="title_and_abstract.search",
                    help="OpenAlex filter field, e.g. title_and_abstract.search")
    ap.add_argument("--type", default="article|book-chapter|book|review")
    ap.add_argument("--no-abstract", action="store_true")
    ap.add_argument("--merge", action="store_true", help="Merge into existing --out file")
    args = ap.parse_args()

    os.makedirs(os.path.dirname(args.out) or ".", exist_ok=True)
    existing = []
    if args.merge and os.path.exists(args.out):
        existing = json.load(open(args.out)).get("works", [])

    by_key = {key_of(w): w for w in existing}
    stats = []
    for phrase in args.query:
        flt = [
            '%s:"%s"' % (args.field, phrase),
            "type:" + args.type,
            "from_publication_date:%d-01-01" % args.min_year,
            "to_publication_date:%d-12-31" % args.max_year,
        ]
        if not args.no_abstract:
            flt.append("has_abstract:true")
        params = {
            "filter": ",".join(flt),
            "sort": "cited_by_count:desc",
            "per-page": str(args.per_page),
            "select": SELECT,
            "mailto": MAILTO,
        }
        url = BASE + "?" + urllib.parse.urlencode(params)
        data = get_json(url)
        results = data.get("results", [])
        added = 0
        for raw in results:
            w = simplify(raw)
            k = key_of(w)
            if k not in by_key:
                by_key[k] = w
                added += 1
        stats.append({"query": phrase, "count": data.get("meta", {}).get("count"), "fetched": len(results), "new": added})
        print("QUERY %r: total=%s fetched=%d new=%d" % (phrase, data.get("meta", {}).get("count"), len(results), added))
        time.sleep(1.5)

    works = sorted(by_key.values(), key=lambda w: (-(w.get("cited_by_count") or 0), w.get("year") or 0))
    out = {"generated_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()), "queries": stats, "works": works}
    with open(args.out, "w") as f:
        json.dump(out, f, indent=1, ensure_ascii=False)
    print("SAVED %d unique works to %s" % (len(works), args.out))


if __name__ == "__main__":
    main()
