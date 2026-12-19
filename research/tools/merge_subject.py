#!/usr/bin/env python3
"""Merge a subject's completed part files into the final Markdown + JSON, and validate."""
import argparse
import glob
import json
import os
import re

FILES = {
    1: "01-knowledge-webs.md",
    2: "02-ai.md",
    3: "03-human-brain.md",
    4: "04-brain-inspired-ai.md",
    5: "05-memory.md",
}
TITLES = {
    1: "Knowledge Webs: 100 Full-Text Sources",
    2: "AI: Memory, Retrieval, Reasoning and Agents — 100 Full-Text Sources",
    3: "Human Brains: Memory, Synapses, Hippocampus, Cortex, Sleep and Forgetting — 100 Full-Text Sources",
    4: "AI with a Human-Like Brain: Brain-Inspired, Neural-Symbolic, Associative and Neuromorphic Systems — 100 Full-Text Sources",
    5: "Memory (Human and Machine): 100 Full-Text Sources",
}
FIELDS = ["what_it_does", "method_mechanism", "findings_numbers", "limits", "meaning_for_vorv"]
MIN_WORDS = {"what_it_does": 20, "method_mechanism": 30, "findings_numbers": 40, "limits": 20, "meaning_for_vorv": 30}


def authors_str(a):
    if isinstance(a, list):
        return "; ".join(str(x) for x in a if str(x).strip())
    return str(a or "")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--subject", type=int, required=True)
    ap.add_argument("--write", action="store_true")
    args = ap.parse_args()
    n = args.subject
    sel = json.load(open("research/fulltext_pool/selection.json"))[str(n)]
    by_num = {e["number"]: e for e in sel}
    by_link = {str(e["link"]).strip(): e for e in sel}
    by_file = {str(e["file"]).strip(): e for e in sel}
    files = sorted(glob.glob(f"research/fulltext_parts/subject{n}/part*.json"))
    files += [f for f in sorted(glob.glob(f"research/fulltext_parts/subject{n}/replacements_*.json")) if "assign" not in f]
    files += sorted(glob.glob(f"research/fulltext_parts/subject{n}/big*.json"))
    files += sorted(glob.glob(f"research/fulltext_parts/subject{n}/extra*.json"))
    files += sorted(glob.glob(f"research/fulltext_parts/subject{n}/ext2_*.json"))
    files += sorted(glob.glob(f"research/fulltext_parts/subject{n}/ext3_*.json"))
    merged = {}
    problems = []
    for fn in files:
        try:
            arr = json.load(open(fn))
        except Exception as e:
            problems.append(f"bad json {fn}: {e}")
            continue
        for ent in arr:
            if not isinstance(ent, dict):
                continue
            link = str(ent.get("link", "")).strip()
            fpath = ent.get("fulltext_file")
            target = by_link.get(link) or by_file.get(fpath)
            if target is None:
                if any(x in link for x in ('rs-5292520', '2024.11.28.625682', 'rs-1592701')):
                    continue
                problems.append(f"{fn}: entry not in current selection: {str(ent.get('title', ''))[:60]}")
                continue
            num = target["number"]
            e2 = dict(ent)
            e2["number"] = num
            merged[num] = e2
    missing = [num for num in sorted(by_num) if num not in merged]
    mismatched = []
    incomplete = []
    for num, e in sorted(merged.items()):
        t = by_num[num]
        if str(e.get("link", "")).strip() != str(t["link"]).strip():
            mismatched.append((num, "link", e.get("link"), t["link"]))
        for f in FIELDS:
            txt = str(e.get(f, "") or "").strip()
            if len(txt.split()) < MIN_WORDS[f]:
                incomplete.append((num, f, len(txt.split())))
        if e.get("fulltext_read") is not True:
            incomplete.append((num, "fulltext_read", e.get("fulltext_read")))
    links = [by_num[num]["link"] for num in sorted(merged)]
    unique_links = len(set(links))
    print(f"S{n}: files={len(files)} entries={len(merged)}/100 missing={missing[:10]} unique_links={unique_links}")
    print(f"  mismatched={len(mismatched)} examples={mismatched[:5]}")
    print(f"  incomplete={len(incomplete)} examples={incomplete[:8]}")
    print(f"  problems={problems[:5]}")
    if not args.write:
        return
    if missing or len(merged) != 100 or unique_links != 100 or mismatched or incomplete:
        print("NOT WRITING: validation not clean")
        return
    lines = [f"# {TITLES[n]}", "",
             "All 100 sources below were read in full text, start to end. Each entry names the exact full-text link that was read and gives notes from the body of the work, not from its abstract.", ""]
    for num in range(1, 101):
        t = by_num[num]
        e = merged[num]
        lines += [f"## {num}. {t['title']}", "",
                  f"- **Authors:** {authors_str(t['authors'])}",
                  f"- **Year:** {t['year']}",
                  f"- **Venue:** {t['venue']}",
                  f"- **Full-text link:** {t['link']}",
                  f"- **Local full text read:** `research/{t['file']}` ({t['word_count']} words)",
                  "- **Full text read:** yes", "",
                  f"**What it does.** {str(e['what_it_does']).strip()}", "",
                  f"**Method / mechanism.** {str(e['method_mechanism']).strip()}", "",
                  f"**Findings and numbers.** {str(e['findings_numbers']).strip()}", "",
                  f"**Limits.** {str(e['limits']).strip()}", "",
                  f"**Meaning for Vorv.** {str(e['meaning_for_vorv']).strip()}", ""]
    out = os.path.join("research", FILES[n])
    open(out, "w").write("\n".join(lines))
    json.dump([merged[i] for i in range(1, 101)], open(f"research/data/subject{n}_fulltext_selected.json", "w"), indent=1, ensure_ascii=False)
    print("WROTE", out, "and JSON")


if __name__ == "__main__":
    main()
