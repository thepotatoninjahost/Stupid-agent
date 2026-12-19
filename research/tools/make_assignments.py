#!/usr/bin/env python3
"""Split each subject's 100 selected sources into reading assignments."""
import json
import os

SUBJECT_NAMES = {
    1: "Knowledge webs (knowledge graphs, semantic and associative networks: building, storing, searching, pruning)",
    2: "AI (how AI systems work, focus on memory, retrieval, reasoning, agents)",
    3: "Human brains (how the brain stores, links and recalls memory: neurons, synapses, hippocampus, cortex, sleep, forgetting)",
    4: "AI with a human-like brain (brain-inspired AI, cognitive architectures, neural-symbolic systems, associative memory, neuromorphic computing)",
    5: "Memory (human and machine: working, episodic, semantic, procedural; consolidation, decay, retrieval, reconstruction, reconsolidation)",
}
MAX_WORDS = 65000
MAX_DOCS = 8

selection = json.load(open("research/fulltext_pool/selection.json"))
manifest = {}
for n in range(1, 6):
    entries = selection[str(n)]
    bins = []  # [total_words, [entries]]
    for e in sorted(entries, key=lambda x: -x["word_count"]):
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
    outdir = f"research/fulltext_parts/subject{n}"
    os.makedirs(outdir, exist_ok=True)
    parts = []
    for k, (words, es) in enumerate(bins, 1):
        es.sort(key=lambda x: x["number"])
        part = {
            "subject": n,
            "subject_name": SUBJECT_NAMES[n],
            "part": k,
            "total_parts": len(bins),
            "total_words": words,
            "output_file": f"research/fulltext_parts/subject{n}/part{k:02d}.json",
            "sources": [
                {key: e[key] for key in ("number", "title", "authors", "year", "venue", "link", "file", "word_count")}
                for e in es
            ],
        }
        p = f"{outdir}/assign{k:02d}.json"
        json.dump(part, open(p, "w"), indent=1, ensure_ascii=False)
        parts.append({"part": k, "assign": p, "output": part["output_file"], "words": words,
                      "numbers": [e["number"] for e in es]})
    manifest[str(n)] = {"subject_name": SUBJECT_NAMES[n], "n_parts": len(bins), "parts": parts}
    print(f"S{n}: {len(bins)} parts; words min/max="
          f"{min(b[0] for b in bins)}/{max(b[0] for b in bins)}; docs min/max={min(len(b[1]) for b in bins)}/{max(len(b[1]) for b in bins)}")
json.dump(manifest, open("research/fulltext_pool/assignments_manifest.json", "w"), indent=1, ensure_ascii=False)
print("TOTAL PARTS", sum(v["n_parts"] for v in manifest.values()))
