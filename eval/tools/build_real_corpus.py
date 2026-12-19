#!/usr/bin/env python
"""Collect a stratified, hash-deduplicated sample of real documents into eval/local/corpus/real.

Real documents stay in eval/local (gitignored); only this script is checked in.
Usage: python eval/tools/build_real_corpus.py [--seed 42]
"""
from __future__ import annotations

import argparse
import collections
import hashlib
import json
import os
import random
import shutil
import sys

try:
    import fitz  # PyMuPDF
except Exception:  # pragma: no cover
    fitz = None

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
OUT_DIR = os.path.join(ROOT, "eval", "local", "corpus", "real")

WECHAT_DIR = r"D:\WeChat Files"
DOWNLOAD_DIR = r"E:\Download"
EXCLUDE_PATH_PARTS = ("jdk-17", "node_modules", "docs\\api\\", "$RECYCLE.BIN")

MAX_BYTES = 20 * 1024 * 1024
MIN_BYTES = 1024
QUOTAS = {
    "pdf_text": 8,
    "pdf_scan": 8,
    "docx": 8,
    "doc": 3,
    "xlsx": 6,
    "xls": 2,
    "pptx": 6,
    "ppt": 2,
    "md": 4,
    "txt": 3,
    "csv": 2,
    "image": 3,
}


def sha256_of(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def pdf_profile(path: str):
    """Return (pages, avg_chars_per_page, image_pages) or None on failure."""
    if fitz is None:
        return None
    try:
        doc = fitz.open(path)
        pages = len(doc)
        if pages == 0:
            doc.close()
            return None
        text_len = 0
        image_pages = 0
        for i in range(pages):
            page = doc.load_page(i)
            text_len += len(page.get_text().strip())
            if page.get_images():
                image_pages += 1
        doc.close()
        return pages, text_len / pages, image_pages
    except Exception:
        return None


def candidate_files():
    """Yield (category, path, size) candidates from the two real sources."""
    buckets = collections.defaultdict(list)
    for base in (WECHAT_DIR, DOWNLOAD_DIR):
        if not os.path.isdir(base):
            continue
        for root, dirs, files in os.walk(base):
            dirs[:] = [d for d in dirs if d not in ("node_modules", "$RECYCLE.BIN")]
            if any(part in root for part in EXCLUDE_PATH_PARTS):
                continue
            for name in files:
                if name.startswith("~$") or name.startswith("."):
                    continue
                ext = os.path.splitext(name)[1].lower()
                path = os.path.join(root, name)
                try:
                    size = os.path.getsize(path)
                except OSError:
                    continue
                if size < MIN_BYTES or size > MAX_BYTES:
                    continue
                if ext in (".docx", ".docm"):
                    buckets["docx"].append(path)
                elif ext == ".doc":
                    buckets["doc"].append(path)
                elif ext in (".xlsx", ".xlsm"):
                    buckets["xlsx"].append(path)
                elif ext == ".xls":
                    buckets["xls"].append(path)
                elif ext in (".pptx", ".pptm"):
                    buckets["pptx"].append(path)
                elif ext == ".ppt":
                    buckets["ppt"].append(path)
                elif ext == ".md":
                    buckets["md"].append(path)
                elif ext == ".txt":
                    buckets["txt"].append(path)
                elif ext in (".csv", ".tsv"):
                    buckets["csv"].append(path)
                elif ext in (".png", ".jpg", ".jpeg"):
                    buckets["image"].append(path)
                elif ext == ".pdf":
                    buckets["pdf"].append(path)
    return buckets


def classify_pdfs(pdf_paths, seed):
    rnd = random.Random(seed)
    paths = list(pdf_paths)
    rnd.shuffle(paths)
    text_pdfs, scan_pdfs = [], []
    for path in paths:
        if len(text_pdfs) >= QUOTAS["pdf_text"] and len(scan_pdfs) >= QUOTAS["pdf_scan"]:
            break
        profile = pdf_profile(path)
        if not profile:
            continue
        pages, avg_chars, image_pages = profile
        if pages > 60:
            continue
        if avg_chars < 30 and image_pages > 0 and len(scan_pdfs) < QUOTAS["pdf_scan"]:
            scan_pdfs.append((path, profile))
        elif avg_chars >= 80 and len(text_pdfs) < QUOTAS["pdf_text"]:
            text_pdfs.append((path, profile))
    return text_pdfs, scan_pdfs


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--seed", type=int, default=42)
    args = parser.parse_args()
    rnd = random.Random(args.seed)

    if os.path.isdir(OUT_DIR):
        shutil.rmtree(OUT_DIR)
    os.makedirs(OUT_DIR, exist_ok=True)

    buckets = candidate_files()
    selected = []  # (category, path, profile)
    seen_hashes = set()

    def take(category, candidates, profile_fn=None):
        rnd.shuffle(candidates)
        taken = 0
        for path in candidates:
            if taken >= QUOTAS[category]:
                break
            try:
                digest = sha256_of(path)
            except OSError:
                continue
            if digest in seen_hashes:
                continue
            profile = profile_fn(path) if profile_fn else None
            if profile_fn and not profile:
                continue
            if profile_fn and category == "pdf_scan" and not (
                profile[1] < 30 and profile[2] > 0 and profile[0] <= 40
            ):
                continue
            if profile_fn and category == "pdf_text" and not (profile[1] >= 80 and profile[0] <= 60):
                continue
            seen_hashes.add(digest)
            selected.append((category, path, digest, profile))
            taken += 1

    text_pdfs, scan_pdfs = classify_pdfs(buckets["pdf"], args.seed)
    for cat, items in (
        ("pdf_text", text_pdfs),
        ("pdf_scan", scan_pdfs),
    ):
        for path, profile in items[: QUOTAS[cat]]:
            selected.append((cat, path, sha256_of(path), profile))

    for cat in ("docx", "doc", "xlsx", "xls", "pptx", "ppt", "md", "txt", "csv", "image"):
        take(cat, list(buckets.get(cat, [])))

    # Copy files under stable, non-identifying names (real originals remain in local index only).
    index = []
    counters = collections.Counter()
    for category, src, digest, profile in selected:
        counters[category] += 1
        ext = os.path.splitext(src)[1].lower()
        name = f"{category}-{counters[category]:02d}{ext}"
        cat_dir = os.path.join(OUT_DIR, category)
        os.makedirs(cat_dir, exist_ok=True)
        dst = os.path.join(cat_dir, name)
        shutil.copy2(src, dst)
        entry = {
            "id": f"real:{category}-{counters[category]:02d}",
            "category": category,
            "file": f"{category}/{name}",
            "size": os.path.getsize(src),
            "sha256": digest,
        }
        if profile:
            entry["pdfPages"] = profile[0]
            entry["avgCharsPerPage"] = round(profile[1], 1)
            entry["imagePages"] = profile[2]
        index.append(entry)

    with open(os.path.join(OUT_DIR, "index.json"), "w", encoding="utf-8") as f:
        json.dump(index, f, ensure_ascii=False, indent=2)

    summary = collections.Counter(e["category"] for e in index)
    print("Sampled real corpus into", OUT_DIR)
    for cat in sorted(summary):
        print(f"  {cat}: {summary[cat]}")
    print("total:", len(index))


if __name__ == "__main__":
    sys.exit(main())
