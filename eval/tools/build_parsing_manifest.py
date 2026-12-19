#!/usr/bin/env python
"""Build eval/local/manifest/parsing.json = synthetic gold + auto/manual gold for real corpus.

Reference extractors are independent of the Java pipeline (PyMuPDF, python-docx, openpyxl,
xlrd, python-pptx, antiword) so phrase recall is a meaningful measure.
"""
from __future__ import annotations

import csv
import io
import json
import os
import re
import subprocess

import fitz

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
LOCAL = os.path.join(ROOT, "eval", "local")
REAL_INDEX = os.path.join(LOCAL, "corpus", "real", "index.json")
SYN_MANIFEST = os.path.join(LOCAL, "manifest", "synthetic.json")
OUT = os.path.join(LOCAL, "manifest", "parsing.json")

# Manually labelled gold phrases (from reading rendered pages of the real scans/images).
MANUAL_GOLD = {
    "real:pdf_scan-01": ["广东海洋大学", "毛泽东思想和中国特色社会主义理论体系概论", "2023-2024",
                         "单项选择题", "和平统一", "中国特色社会主义"],
    "real:pdf_scan-02": ["MathorCup", "2023", "广东海洋大学", "钟骏毅", "廖尔展", "谭灿", "高升",
                         "二等奖", "MC2300099"],
    "real:pdf_scan-03": ["Asia and Pacific Mathematical Contest in Modeling", "Certificate of Achievement",
                         "Guangdong Ocean University", "Wenxuan Zeng", "ChenFeng Shi", "Third Prize",
                         "22CEEHPTUVW8"],
    "real:pdf_scan-04": ["Asia and Pacific Mathematical Contest in Modeling", "Guangdong Ocean University",
                         "Erzhan Liao", "Can Tan", "Junyi Zhong", "First Prize", "22DGHRTZ0479"],
    "real:pdf_scan-05": ["0.5", "0.8", "10", "中奖", "P(B|A)"],
    "real:pdf_scan-06": ["广东海洋大学管理学院", "2026年大学生创新创业训练计划", "加分证明", "学号",
                         "加分项目", "加分类型", "加分值", "班级", "姓名"],
    "real:pdf_scan-07": ["学号", "学院", "姓名", "班级", "一等奖", "二等奖", "三等奖"],
    "real:pdf_scan-08": ["iCAN", "第十七届", "华南赛区", "三等奖", "柑橘卫士", "广东海洋大学",
                         "温明明", "高升", "HN2023090"],
    "real:image-01": ["7"],
    "real:image-02": ["苍穹外卖", "入门必会的真项目"],
    "real:image-03": ["八喜临门"],
    "real:ppt-01": ["基本数据类型", "符号常量", "变量名", "C++中常量"],
    "real:ppt-02": ["婚姻继承法", "一夫一妻原则", "结婚的条件", "直系血亲"],
    "real:pdf_text-07": ["计算机软件著作权", "提交申请材料清单", "身份证明文件", "广东海洋大学",
                         "林燕祥", "2025"],
    "real:pptx-05": ["SpringSecurity完整流程", "过滤器链", "UsernamePasswordAuthenticationFilter",
                     "微服务学习路线", "微服务治理", "Docker技术", "分布式缓存", "分布式搜索"],
}

MIN_CHARS = {
    "pdf_text": 80, "pdf_scan": 40, "docx": 60, "doc": 40, "xlsx": 30, "xls": 30,
    "pptx": 60, "ppt": 40, "md": 60, "txt": 20, "csv": 20, "image": 20,
}


def norm_phrase(s: str) -> str:
    return re.sub(r"\s+", " ", s.replace("\u00a0", " ")).strip()


def useful_phrase(s: str) -> bool:
    s = norm_phrase(s)
    if len(s) < 4:
        return False
    cjk = re.findall(r"[\u4e00-\u9fff]", s)
    latin_words = re.findall(r"[A-Za-z]{4,}", s)
    digits = re.findall(r"\d{4,}", s)
    if len(cjk) < 2 and not latin_words and not digits:
        return False
    if s.startswith("http") or "[pic]" in s or "[image]" in s or "??" in s:
        return False
    # skip markdown separators / pure punctuation
    if re.fullmatch(r"[\s\-*_#>`~:.|]+", s):
        return False
    return True


def clean_markdown_line(s: str) -> str:
    s = re.sub(r"^\s*#{1,6}\s+", "", s)
    s = re.sub(r"^\s*[>\-*+]\s+", "", s)
    s = s.replace("`", "")
    return norm_phrase(s)


def pick_phrases(candidates, limit=8):
    out = []
    seen = set()
    for raw in candidates:
        s = clean_markdown_line(norm_phrase(str(raw)))
        if s.startswith("|") or re.fullmatch(r"[\s\-:|]+", s):
            continue
        if not useful_phrase(s):
            continue
        if len(s) > 26:
            s = s[:24].strip()
        key = re.sub(r"\s+", "", s).lower()
        if not key or key in seen:
            continue
        seen.add(key)
        out.append(s)
        if len(out) >= limit:
            break
    return out


def decode_text_file(path: str) -> str:
    data = open(path, "rb").read()
    for enc in ("utf-8-sig", "utf-8"):
        try:
            return data.decode(enc)
        except UnicodeDecodeError:
            continue
    return data.decode("gb18030", errors="replace")


def phrases_for(item):
    cat = item["category"]
    path = os.path.join(LOCAL, "corpus", "real", item["file"])
    try:
        if cat == "pdf_text":
            d = fitz.open(path)
            lines = []
            pages = list(range(len(d)))
            step = max(1, len(pages) // 5)
            for pi in pages[::step]:
                lines.extend(d.load_page(pi).get_text().splitlines())
            d.close()
            return pick_phrases(lines, 8)
        if cat == "docx":
            from docx import Document
            doc = Document(path)
            vals = [p.text for p in doc.paragraphs]
            for t in doc.tables:
                for row in t.rows:
                    for cell in row.cells:
                        vals.append(cell.text)
            return pick_phrases(vals, 8)
        if cat == "xlsx":
            from openpyxl import load_workbook
            wb = load_workbook(path, read_only=True, data_only=True)
            vals = []
            for ws in wb.worksheets:
                n = 0
                sheet_vals = []
                for row in ws.iter_rows(values_only=True):
                    for v in row:
                        if isinstance(v, str):
                            sheet_vals.append(v)
                        elif isinstance(v, (int, float)) and len(str(v)) >= 3:
                            sheet_vals.append(str(v))
                    n += 1
                    if n > 200:
                        break
                if any(str(v).strip() for v in sheet_vals):
                    vals.append(ws.title)
                    vals.extend(sheet_vals)
            wb.close()
            return pick_phrases(vals, 8)
        if cat == "xls":
            import xlrd
            wb = xlrd.open_workbook(path)
            vals = []
            for sh in wb.sheets()[:2]:
                sheet_vals = []
                for r in range(min(sh.nrows, 60)):
                    for c in range(min(sh.ncols, 20)):
                        v = sh.cell_value(r, c)
                        if isinstance(v, str):
                            sheet_vals.append(v)
                        elif isinstance(v, (int, float)) and len(str(v)) >= 3:
                            sheet_vals.append(str(v))
                if any(str(v).strip() for v in sheet_vals):
                    vals.append(sh.name)
                    vals.extend(sheet_vals)
            return pick_phrases(vals, 8)
        if cat == "pptx":
            from pptx import Presentation
            prs = Presentation(path)
            vals = []
            for slide in prs.slides:
                for shape in slide.shapes:
                    if shape.has_text_frame:
                        vals.extend(p.text for p in shape.text_frame.paragraphs if p.text.strip())
                    if getattr(shape, "has_table", False) and shape.has_table:
                        for row in shape.table.rows:
                            for cell in row.cells:
                                vals.append(cell.text)
                try:
                    if slide.has_notes_slide:
                        vals.append(slide.notes_slide.notes_text_frame.text)
                except Exception:
                    pass
            return pick_phrases(vals, 8)
        if cat == "doc":
            res = subprocess.run(["antiword", "-m", "UTF-8.txt", path], capture_output=True, timeout=30)
            if res.returncode == 0:
                return pick_phrases(res.stdout.decode("utf-8", errors="replace").splitlines(), 8)
            return []
        if cat in ("md", "txt"):
            return pick_phrases(decode_text_file(path).splitlines(), 8)
        if cat == "csv":
            text = decode_text_file(path)
            rows = list(csv.reader(io.StringIO(text)))
            vals = [cell for row in rows[:200] for cell in row]
            return pick_phrases(vals, 8)
    except Exception as e:  # noqa: BLE001
        print(f"reference extraction failed for {item['id']}: {e}")
    return []


def main():
    syn = json.load(open(SYN_MANIFEST, encoding="utf-8"))["items"]
    real_index = json.load(open(REAL_INDEX, encoding="utf-8"))
    items = list(syn)
    for entry in real_index:
        rid = entry["id"]
        cat = entry["category"]
        entry_path = os.path.join(LOCAL, "corpus", "real", entry["file"])
        gold = MANUAL_GOLD.get(rid) or phrases_for(entry)
        expect = {
            "shouldSucceed": True,
            "minChars": MIN_CHARS.get(cat, 20),
            "requiredPhrases": gold,
        }
        items.append({
            "id": rid,
            "kind": "real",
            "category": cat,
            "format": os.path.splitext(entry["file"])[1].lstrip(".").lower(),
            "path": "corpus/real/" + entry["file"],
            "size": entry["size"],
            "expect": expect,
        })
    with open(OUT, "w", encoding="utf-8") as f:
        json.dump({"version": 1, "items": items}, f, ensure_ascii=False, indent=2)
    missing = [it["id"] for it in items if it["kind"] == "real" and not it["expect"]["requiredPhrases"]
               and it["category"] not in ("image",)]
    print(f"wrote {len(items)} parsing items -> {OUT}")
    if missing:
        print("real items without auto gold:", ", ".join(missing))


if __name__ == "__main__":
    main()
