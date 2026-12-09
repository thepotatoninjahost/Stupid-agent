#!/usr/bin/env python3
"""Vorv-L: fine-tune a 9B-class open model on the owner's own corpus.

This is the quality path. It runs on a free GPU (Kaggle T4×2 / P100, or Colab
T4), reads exactly the two files tools/train/prepare_corpus.py produced, and
writes one artifact only if the tuned model is better than the model it started
from — measured on the held-out slice, before and after.

    python train_vorv_l.py --corpus corpus/ --out run1/ \
        --base Tesslate/OmniCoder-9B-GGUF --steps 300

Nothing here decides what "better" means on its own: it writes metrics.json in
the same shape the phone's PromotionGate reads, so the same refusal rules apply
on both paths. The one decision this file makes itself is the plan's clause 1:
a tuned adapter that did not beat its base model is not saved at all.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import sys
from pathlib import Path


class TrainError(Exception):
    """Something the owner must see: no artifact is written when this is raised."""


def read_jsonl(path: Path) -> list[dict]:
    if not path.is_file():
        raise TrainError(f"{path} is missing — run prepare_corpus.py first")
    rows = []
    for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
        text = line.strip()
        if not text:
            continue
        try:
            row = json.loads(text)
        except json.JSONDecodeError as exc:
            raise TrainError(f"{path} line {number}: not valid JSON ({exc.msg})") from exc
        for key in ("input", "output"):
            if not isinstance(row.get(key), str) or not row[key].strip():
                raise TrainError(f"{path} line {number}: '{key}' is empty")
        rows.append(row)
    if not rows:
        raise TrainError(f"{path} has no rows")
    return rows


def example_weight(row: dict) -> float:
    weight = row.get("weight", 1.0)
    if not isinstance(weight, (int, float)) or isinstance(weight, bool) or weight <= 0:
        raise TrainError("weight must be a positive number")
    return float(weight)


def positive_flags_problem(steps: int, batch: int, grad_accum: int, lr: float) -> str | None:
    """The sentence for a non-positive numeric flag, or None.

    #263: TrainingArguments treats max_steps <= 0 as "use num_train_epochs", so
    a zero silently trains the default schedule instead of the requested steps.
    """
    for name, value in (("--steps", steps), ("--batch", batch),
                        ("--grad-accum", grad_accum), ("--lr", lr)):
        if value <= 0:
            return f"{name} must be positive; {value} would silently fall back to a default"
    return None


def precision_flags(cuda_available: bool, bf16_supported: bool) -> tuple[bool, bool]:
    """(bf16, fp16) for TrainingArguments.

    #230: no CUDA means no half precision of either kind — CPU fp16 is not
    """
    if not cuda_available:
        return False, False
    return (True, False) if bf16_supported else (False, True)


def to_prompt(row: dict) -> str:
    """One training string. Corrections are phrased as the thing to do instead."""
    kind = row.get("kind", "CHAT_ASSISTANT")
    if kind == "CORRECTION":
        return f"### Correction\nInstead of: {row['input']}\nDo this: {row['output']}"
    if kind == "PATCH":
        return f"### Change requested\n{row['input']}\n### Patch\n{row['output']}"
    return f"### Request\n{row['input']}\n### Answer\n{row['output']}"


def is_improvement(base_loss: float, tuned_loss: float) -> bool:
    """The plan's clause: the tuned model must beat its base, not tie with it."""
    return tuned_loss < base_loss


def manifest(base: str, corpus: Path, train_rows: int, val_rows: int, config: dict) -> dict:
    digest = hashlib.sha256()
    for name in ("train.jsonl", "val.jsonl"):
        digest.update((corpus / name).read_bytes())
    return {
        "baseModel": base,
        "trainRows": train_rows,
        "valRows": val_rows,
        "corpusSha256": digest.hexdigest(),
        "config": json.dumps(config, sort_keys=True),
        "createdAt": int(__import__("time").time() * 1000),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--corpus", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--base", default="Tesslate/OmniCoder-9B-GGUF")
    parser.add_argument("--steps", type=int, default=300)
    parser.add_argument("--lr", type=float, default=2e-4)
    parser.add_argument("--max-seq", type=int, default=2048)
    parser.add_argument("--batch", type=int, default=1)
    parser.add_argument("--grad-accum", type=int, default=8)
    parser.add_argument("--gguf", type=Path, default=None,
                        help="merged model in .gguf form, needed to build the phone bundle")
    parser.add_argument("--probes", type=Path, default=None,
                        help="probe results for this app's suite, needed to build the phone bundle")
    parser.add_argument("--bundle", type=Path, default=None,
                        help="where to write the zip the phone imports")
    args = parser.parse_args(argv)
    # A-263: max_steps only overrides epochs when positive; 0 silently runs the
    # default three epochs. Refuse the flags instead of renting a GPU for it.
    problem = positive_flags_problem(args.steps, args.batch, args.grad_accum, args.lr)
    if problem:
        print(f"train refused: {problem}", file=sys.stderr)
        return 2

    try:
        train = read_jsonl(args.corpus / "train.jsonl")
        val = read_jsonl(args.corpus / "val.jsonl")
        if not val:
            raise TrainError(
                "val.jsonl is empty: with no held-out slice this run could only prove "
                "the model changed, not that it got better. Record more turns on the "
                "phone (ten answerable rows is the minimum for a validation slice)."
            )
    except TrainError as exc:
        print(f"train refused: {exc}", file=sys.stderr)
        return 2

    args.out.mkdir(parents=True, exist_ok=True)
    config = {
        "base": args.base, "steps": args.steps, "lr": args.lr,
        "maxSeq": args.max_seq, "batch": args.batch, "gradAccum": args.grad_accum,
        "loraR": 16, "loraAlpha": 32, "loraDropout": 0.05, "quant": "nf4",
    }

    try:
        import torch
        # A-263: the 4-bit quantizer's runtime, imported here so a host without
        # it gets the named refusal instead of a traceback inside from_pretrained.
        import bitsandbytes  # noqa: F401
        from datasets import Dataset
        from peft import LoraConfig, get_peft_model, prepare_model_for_kbit_training
        from transformers import (
            AutoModelForCausalLM,
            AutoTokenizer,
            BitsAndBytesConfig,
            DataCollatorForLanguageModeling,
            Trainer,
            TrainingArguments,
        )
    except ImportError as exc:
        print(
            f"train refused: this run needs torch/datasets/transformers/peft/bitsandbytes ({exc})",
            file=sys.stderr,
        )
        return 3

    tokenizer = AutoTokenizer.from_pretrained(args.base, trust_remote_code=True)
    if tokenizer.pad_token is None:
        tokenizer.pad_token = tokenizer.eos_token

    def encode(rows: list[dict]) -> Dataset:
        texts = [to_prompt(r) for r in rows]
        enc = tokenizer(texts, truncation=True, max_length=args.max_seq, padding=False)
        return Dataset.from_dict({k: v for k, v in enc.items()})

    train_ds = encode(train)
    val_ds = encode(val)

    quant = BitsAndBytesConfig(
        load_in_4bit=True,
        bnb_4bit_quant_type="nf4",
        bnb_4bit_compute_dtype=torch.bfloat16,
        bnb_4bit_use_double_quant=True,
    )
    model = AutoModelForCausalLM.from_pretrained(
        args.base, quantization_config=quant, device_map="auto", trust_remote_code=True
    )
    model = prepare_model_for_kbit_training(model)
    model = get_peft_model(model, LoraConfig(
        r=config["loraR"], lora_alpha=config["loraAlpha"], lora_dropout=config["loraDropout"],
        bias="none", task_type="CAUSAL_LM",
        target_modules=["q_proj", "k_proj", "v_proj", "o_proj", "gate_proj", "up_proj", "down_proj"],
    ))

    # #230: on a CPU-only host the old expression set fp16=True, which
    # Transformers rejects. A host with no CUDA gets neither half precision.
    _cuda = torch.cuda.is_available()
    want_bf16, want_fp16 = precision_flags(
        _cuda, torch.cuda.is_bf16_supported() if _cuda else False,
    )

    trainer = Trainer(
        model=model,
        args=TrainingArguments(
            output_dir=str(args.out / "checkpoints"),
            max_steps=args.steps,
            per_device_train_batch_size=args.batch,
            gradient_accumulation_steps=args.grad_accum,
            learning_rate=args.lr,
            logging_steps=10,
            save_strategy="no",
            report_to=[],
            bf16=want_bf16,
            fp16=want_fp16,
        ),
        train_dataset=train_ds,
        data_collator=DataCollatorForLanguageModeling(tokenizer, mlm=False),
    )

    base_eval = trainer.evaluate(eval_dataset=val_ds)
    base_loss = float(base_eval.get("eval_loss", float("nan")))
    trainer.train()
    tuned_eval = trainer.evaluate(eval_dataset=val_ds)
    tuned_loss = float(tuned_eval.get("eval_loss", float("nan")))

    metrics = {
        "baseLoss": base_loss,
        "tunedLoss": tuned_loss,
        # #231: the held-out measurement the phone's promotion gate compares
        # against. Writing only tunedLoss made every bundle fall back silently.
        "valLoss": tuned_loss,
        "trainRows": len(train),
        "valRows": len(val),
        "stepped": args.steps,
    }
    (args.out / "metrics.json").write_text(json.dumps(metrics, indent=2) + "\n", encoding="utf-8")

    if not (base_loss == base_loss and tuned_loss == tuned_loss):  # NaN check
        print("train refused: the loss could not be measured, so nothing is saved", file=sys.stderr)
        return 4
    if not is_improvement(base_loss, tuned_loss):
        print(
            f"train refused: tuned loss {tuned_loss:.4f} did not beat base {base_loss:.4f}; "
            "no adapter is written",
            file=sys.stderr,
        )
        return 5

    adapter = args.out / "adapter"
    model.save_pretrained(adapter)
    tokenizer.save_pretrained(adapter)
    (args.out / "manifest.json").write_text(
        json.dumps(
            manifest(args.base, args.corpus, len(train), len(val), config),
            indent=2,
        ) + "\n",
        encoding="utf-8",
    )
    print(f"kept: tuned loss {tuned_loss:.4f} beat base {base_loss:.4f}; adapter in {adapter}")

    if args.bundle is None:
        print(
            "no phone bundle was written: pass --gguf and --probes and --bundle, or run "
            "tools/train/make_bundle.py afterwards. Without probe counts the phone cannot "
            "grade this model and will refuse it.",
            file=sys.stderr,
        )
        return 0
    if args.gguf is None or args.probes is None:
        print(
            "bundle not written: --bundle needs --gguf (the merged model) and --probes "
            "(this app's suite results). Train succeeded; nothing was packed.",
            file=sys.stderr,
        )
        return 6
    import make_bundle

    try:
        # A-262: `--corpus` is prepare_corpus.py's output directory, and its
        # manifest records the digest of the export the phone can check.
        corpus_manifest = make_bundle.read_json(str(args.corpus / "manifest.json"))
        bundle_manifest = make_bundle.build_manifest(
            str(args.gguf),
            make_bundle.read_json(str(args.probes)),
            metrics,
            args.base,
            corpus_sha256_of(args.corpus),
            corpus_manifest.get("sourceSha256", ""),
            json.dumps(config),
        )
        make_bundle.write_bundle(str(args.gguf), bundle_manifest, str(args.out / "metrics.json"), str(args.bundle))
    except make_bundle.BundleError as exc:
        print(f"bundle not written: {exc}", file=sys.stderr)
        return 6
    print(f"phone bundle: {args.bundle} — copy it to the phone and pick it on the Brain screen")
    print(f"model sha256 {bundle_manifest['model']['sha256']}")
    return 0


def corpus_sha256_of(corpus: Path) -> str:
    """The fingerprint the phone compares against its own export."""
    digest = hashlib.sha256()
    for part in sorted(corpus.glob("*.jsonl")):
        digest.update(part.name.encode())
        digest.update(part.read_bytes())
    return digest.hexdigest()


if __name__ == "__main__":
    raise SystemExit(main())
