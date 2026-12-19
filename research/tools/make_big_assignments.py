#!/usr/bin/env python3
"""Re-bin only the still-missing sources into larger assignments (<=110k words, <=14 docs)."""
import glob
import json
import os

NAMES = {
    1: "Knowledge webs (knowledge graphs, semantic and associative networks: building, storing, searching, pruning)",
    2: "AI (how AI systems work, focus on memory, retrieval, reasoning, agents)",
    3: "Human brains (how the brain stores, links and recalls memory: neurons, synapses, hippocampus, cortex, sleep, forgetting)",
    4: "AI with a human-like brain (brain-inspired AI, cognitive architectures, neural-symbolic systems, associative memory, neuromorphic computing)",
    5: "Memory (human and machine: working, episodic, semantic, procedural; consolidation, decay, retrieval, reconstruction, reconsolidation)",
}
MAX_WORDS, MAX_DOCS = 110000, 14
sel = json.load(open("research/fulltext_pool/selection.json"))
manifest = {}
for n in range(1, 6):
    files = [f for f in sorted(glob.glob(f"research/fulltext_parts/subject{n}/part*.json"))
             + sorted(glob.glob(f"research/fulltext_parts/subject{n}/replacements_*.json"))
             + sorted(glob.glob(f"research/fulltext_parts/subject{n}/big*.json"))
             + sorted(glob.glob(f"research/fulltext_parts/subject{n}/extra*.json"))
             + sorted(glob.glob(f"research/fulltext_parts/subject{n}/ext2_*.json")) if "assign" not in f]
    done = set()
    for fn in files:
        try:
            for e in json.load(open(fn)):
                if isinstance(e, dict) and e.get("link"):
                    done.add(e["link"].strip())
        except Exception:
            pass
    rem = [e for e in sel[str(n)] if e["link"].strip() not in done]
    bins = []
    for e in sorted(rem, key=lambda x: -x["word_count"]):
        best = None
        for b in bins:
            if len(b[1]) < MAX_DOCS and b[0] + e["word_count"] <= MAX_WORDS:
                if best is None or b[0] > best[0]:
                    best = b
        if best is None:
            best = [0, []]
            bins.append(best)
        best[0] += e["word_count"]
        best[1].append(e)
    bins.sort(key=lambda b: min(e["number"] for e in b[1]))
    os.makedirs(f"research/fulltext_parts/subject{n}", exist_ok=True)
    parts = []
    for k, (words, es) in enumerate(bins, 1):
        es.sort(key=lambda x: x["number"])
        out = f"research/fulltext_parts/subject{n}/big{k:02d}.json"
        part = {
            "subject": n, "subject_name": NAMES[n], "part": f"big{k:02d}",
            "total_words": words, "output_file": out,
            "sources": [{key: e[key] for key in ("number", "title", "authors", "year", "venue", "link", "file", "word_count")} for e in es],
        }
        p = f"research/fulltext_parts/big_assign_s{n}_{k:02d}.json"
        json.dump(part, open(p, "w"), indent=1, ensure_ascii=False)
        parts.append({"part": f"big{k:02d}", "assign": p, "output": out, "words": words,
                      "numbers": [e["number"] for e in es], "docs": len(es)})
    manifest[str(n)] = {"n_parts": len(bins), "parts": parts}
    print(f"S{n}: {len(rem)} missing sources -> {len(bins)} bins; words {min([p['words'] for p in parts], default=0)}-{max([p['words'] for p in parts], default=0)}")
json.dump(manifest, open("research/fulltext_pool/big_assignments_manifest.json", "w"), indent=1, ensure_ascii=False)
print("TOTAL BINS", sum(v["n_parts"] for v in manifest.values()))
