#!/usr/bin/env python3
"""Download open-access full texts for a subject and extract clean text.

Writes only under research/fulltext_pool/. No repository files are touched.
"""
import argparse
import concurrent.futures as cf
import hashlib
import io
import json
import os
import re
import sys
import time
from urllib.parse import urlparse, urljoin

import requests
from bs4 import BeautifulSoup
from pypdf import PdfReader

UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"
HEADERS = {"User-Agent": UA, "Accept": "application/pdf,text/html;q=0.9,*/*;q=0.8"}

SUBJECT_RULES = {
    1: {
        "require": r"knowledge graph|semantic network|associative network|linked data|ontology|\bRDF\b|SPARQL|graph database|knowledge representation|concept map|spreading activation|knowledge base|knowledge network|entity alignment|relation extraction|graph query|property graph|knowledge graph construction|knowledge graph completion|knowledge graph reasoning",
        "exclude": r"transplant|cancer risk|hydrolog|traffic|drug design|protein language|sensor",
    },
    2: {
        "require": r"large language model|\bLLM|retrieval.augmented|\bRAG\b|agent|memory|reasoning|chain.of.thought|transformer|attention|in.context|tool use|planning|benchmark|world model|language model|neural memory|external memory|episodic|reinforcement learning",
        "exclude": r"hydrolog|traffic|drug design|protein language|academic integrity|cancer|genom|molecul",
    },
    3: {
        "require": r"hippocamp|memory|synap|plasticity|\bLTP\b|\bLTD\b|engram|sleep|recall|forget|cortex|cortical|neuron|NMDA|AMPA|place cell|grid cell|consolidat|reconsolidat|dentate|CA1|CA3|amnesia|spine|replay",
        "exclude": r"neural network|machine learning|deep learning|LSTM|transformer|language model|catastrophic|continual learning|artificial intelligence|reinforcement learning|knowledge graph|recommendation|federated|cognitive load|instructional",
    },
    4: {
        "require": r"neuromorphic|spiking|neural.symbolic|neurosymbolic|cognitive architecture|hopfield|associative memory|reservoir computing|predictive coding|free.energy|global workspace|vector symbolic|hyperdimensional|in.memory computing|Loihi|TrueNorth|SpiNNaker|memrist|brain.inspired|synaptic plasticity|attractor network|sparse distributed memory",
        "exclude": r"cognitive load|instructional|minimal guidance|education|classroom|hydrolog|cancer",
    },
    5: {
        "require": r"memory|episodic|semantic memory|procedural|consolidat|reconsolidat|forget|recall|retriev|encoding|hippocamp|schema|continual learning|catastrophic forgetting|memory network|neural turing|retrieval.augmented|engram|sleep|amnesia|memory augmentation",
        "exclude": r"hydrolog|traffic|drug design|protein language|academic integrity|cancer|genom|molecul|instructional|cognitive load",
    },
}


def clean_doi(url):
    if not url:
        return ""
    m = re.search(r"10\.\d{4,9}/[^\s<>\"?#]+", url)
    return m.group(0).rstrip(".,;)/").lower() if m else ""


def slugify(s, n=60):
    s = re.sub(r"[^a-zA-Z0-9]+", "-", s).strip("-").lower()
    return (s[:n] or "work")


def html_to_text(html):
    soup = BeautifulSoup(html, "lxml")
    for tag in soup(["script", "style", "noscript", "svg", "form", "nav", "header", "footer", "aside"]):
        tag.decompose()
    # Prefer the main article region when present.
    node = None
    for sel in ["article", "main", "[role=main]", "div.fulltext", "div#fulltext", "div.article-body", "div#article-body"]:
        node = soup.select_one(sel)
        if node and len(node.get_text(" ", strip=True).split()) > 800:
            break
    if node is None:
        node = soup.body or soup
    text = node.get_text("\n", strip=True)
    text = re.sub(r"\n{3,}", "\n\n", text)
    text = re.sub(r"[ \t]{2,}", " ", text)
    return text


def fetch_pmc_xml(pmcid):
    url = f"https://www.ebi.ac.uk/europepmc/webservices/rest/{pmcid}/fullTextXML"
    r = requests.get(url, headers=HEADERS, timeout=30)
    if r.status_code != 200 or len(r.content) < 5000:
        return None, url
    soup = BeautifulSoup(r.content, "xml")
    for tag in soup(["ref-list", "back", "fig", "table-wrap"]):
        tag.decompose()
    text = soup.get_text("\n", strip=True)
    text = re.sub(r"\n{3,}", "\n\n", text)
    return text, url


def fetch_one(item, outdir):
    url = item.get("oa_url") or ""
    if not url:
        return None
    parsed = urlparse(url)
    host = parsed.netloc.lower()
    pmcid = None
    m = re.search(r"PMC(\d{5,9})", url, re.I)
    if m:
        pmcid = "PMC" + m.group(1)
    # arXiv abstract pages -> PDF
    m = re.search(r"arxiv\.org/(?:abs|html)/([0-9]{4}\.[0-9]{4,5}|[a-z\-]+/[0-9]{7})", url, re.I)
    arxiv_pdf = None
    if m:
        arxiv_pdf = f"https://arxiv.org/pdf/{m.group(1)}"
    try:
        text = ""
        used_url = url
        method = ""
        # PMC / Europe PMC XML first.
        if pmcid:
            t, u = fetch_pmc_xml(pmcid)
            if t and len(t.split()) >= 1000:
                text, used_url, method = t, u, "europepmc-xml"
        if not text:
            fetch_url = arxiv_pdf or url
            used_url = fetch_url
            r = requests.get(fetch_url, headers=HEADERS, timeout=35, allow_redirects=True)
            if r.status_code == 200 and len(r.content) > 8000:
                ctype = (r.headers.get("content-type") or "").lower()
                data = r.content
                if "pdf" in ctype or data[:5] == b"%PDF-" or fetch_url.lower().endswith(".pdf"):
                    reader = PdfReader(io.BytesIO(data))
                    pages = []
                    for p in reader.pages:
                        try:
                            pages.append(p.extract_text() or "")
                        except Exception:
                            pages.append("")
                    text = "\n\n".join(pages)
                    method = "pdf-pypdf"
                else:
                    html = r.text
                    text = html_to_text(html)
                    method = "html"
        text = re.sub(r"[ \t]{2,}", " ", text)
        text = re.sub(r"\n{3,}", "\n\n", text).strip()
        wc = len(text.split())
        if wc < 1200:
            return {"status": "too_short", "word_count": wc, "url": url}
        if wc > 60000:
            return {"status": "too_long", "word_count": wc, "url": url}
        # Reject obvious abstract-only pages.
        low = text.lower()
        if wc < 2500 and "references" not in low and "introduction" not in low:
            return {"status": "likely_abstract_only", "word_count": wc, "url": url}
        prefix = (item.get("file_prefix") or "")
        slug = slugify((prefix + "-" if prefix else "") + (item.get("title") or "work") + "-" + str(item.get("year") or ""))
        fn = os.path.join(outdir, slug + ".txt")
        header = (
            f"TITLE: {item.get('title')}\n"
            f"AUTHORS: {item.get('authors')}\n"
            f"YEAR: {item.get('year')}\n"
            f"VENUE: {item.get('venue')}\n"
            f"FULLTEXT_URL: {used_url}\n"
            f"ORIGINAL_OA_URL: {url}\n"
            f"WORD_COUNT: {wc}\n"
            f"METHOD: {method}\n"
            "----- FULL TEXT -----\n"
        )
        with open(fn, "w", encoding="utf-8") as f:
            f.write(header + text)
        meta = dict(item)
        meta.update({"fulltext_url": used_url, "source_oa_url": url, "word_count": wc,
                     "method": method, "file": os.path.relpath(fn, "research")})
        return {"status": "ok", "meta": meta}
    except Exception as e:
        return {"status": "error", "error": str(e)[:180], "url": url}


def candidate_list(subject):
    d = json.load(open(f"research/data/subject{subject}_candidates.json"))
    arr = d.get("works") or []
    rules = SUBJECT_RULES[subject]
    pat = re.compile(rules["require"], re.I)
    exc = re.compile(rules["exclude"], re.I)
    out = []
    seen = set()
    for w in arr:
        if w.get("is_retracted") or not w.get("oa_url"):
            continue
        title = (w.get("title") or "").strip()
        abstract = (w.get("abstract") or "")
        if not title or len(title) < 12:
            continue
        if not pat.search(title):
            continue
        if exc.search(title):
            continue
        doi = clean_doi(w.get("doi") or w.get("oa_url") or "")
        key = doi or title.lower()[:120]
        if key in seen:
            continue
        seen.add(key)
        years = w.get("year") or 0
        # Title relevance + citations + recency balance.
        t_hits = len(pat.findall(title))
        a_hits = len(pat.findall(abstract[:2500]))
        cites = w.get("cited_by_count") or 0
        score = 12 * min(t_hits, 4) + 2 * min(a_hits, 10) + 2.0 * (cites ** 0.35) + (0.5 if years >= 2015 else 0)
        w = dict(w)
        w["_score"] = round(score, 3)
        w["_key"] = key
        out.append(w)
    out.sort(key=lambda x: (-(x["_score"]), -(x.get("cited_by_count") or 0)))
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--subject", type=int, required=True)
    ap.add_argument("--attempts", type=int, default=180)
    ap.add_argument("--offset", type=int, default=0)
    ap.add_argument("--target", type=int, default=130)
    ap.add_argument("--workers", type=int, default=8)
    ap.add_argument("--suffix", default="")
    args = ap.parse_args()
    outdir = f"research/fulltext_pool/subject{args.subject}"
    os.makedirs(outdir, exist_ok=True)
    cands = candidate_list(args.subject)[args.offset: args.offset + args.attempts]
    print(f"subject {args.subject}: {len(cands)} candidates to attempt, target {args.target}")
    results = []
    ok = 0
    with cf.ThreadPoolExecutor(max_workers=args.workers) as ex:
        futs = {ex.submit(fetch_one, w, outdir): w for w in cands}
        for i, fut in enumerate(cf.as_completed(futs), 1):
            res = fut.result()
            w = futs[fut]
            res["title"] = w.get("title")
            results.append(res)
            if res.get("status") == "ok":
                ok += 1
                if ok % 10 == 0:
                    print(f"  ok={ok} attempts={i}", flush=True)
            else:
                if i % 25 == 0:
                    print(f"  ok={ok} attempts={i} last={res.get('status')}", flush=True)
            if ok >= args.target:
                # Keep running only to collect in-flight? Cancel remaining not-yet-started.
                for f2 in futs:
                    if not f2.done():
                        f2.cancel()
                if ok >= args.target:
                    break
    oks = [r["meta"] for r in results if r.get("status") == "ok"]
    fails = [r for r in results if r.get("status") != "ok"]
    oks.sort(key=lambda x: (-(x.get("_score") or 0), -(x.get("cited_by_count") or 0)))
    # renumber
    for i, m in enumerate(oks, 1):
        m["pool_id"] = i
    idx = {"subject": args.subject, "candidate_attempts": len(cands), "successes": len(oks), "failures": fails, "works": oks}
    with open(f"research/fulltext_pool/subject{args.subject}{args.suffix}_index.json", "w") as f:
        json.dump(idx, f, indent=1, ensure_ascii=False)
    # Save a compact list for inspection.
    for m in oks:
        print(f"{m['pool_id']:3d} {m.get('year')} {m['word_count']:6d}w | {(m.get('title') or '')[:90]} | {m.get('file')}")
    print(f"SUCCESS {len(oks)} / attempted {len(results)}")


if __name__ == "__main__":
    main()
