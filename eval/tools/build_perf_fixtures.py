"""Generate deterministic local-only performance fixtures under eval/local/corpus/perf.

- scan-10.pdf: 10-page scanned (image-only) PDF built by repeating pages of synthetic scanned-01
- text-15.pdf: 15-page text PDF
- office-200kb.docx: ~200KB DOCX
"""
from pathlib import Path
import fitz
from docx import Document

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "local" / "corpus" / "perf"
OUT.mkdir(parents=True, exist_ok=True)

# 1) 10-page scanned PDF
src = fitz.open(ROOT / "local" / "corpus" / "synthetic" / "pdf" / "scanned-01.pdf")
out = fitz.open()
for _ in range(5):
    for i in range(src.page_count):
        out.insert_pdf(src, from_page=i, to_page=i)
    if out.page_count >= 10:
        break
out.set_metadata({"title": "扫描测试样本十页"})
out.save(OUT / "scan-10.pdf", deflate=True)
print("scan-10.pdf pages:", out.page_count, "size:", (OUT / "scan-10.pdf").stat().st_size)
out.close()
src.close()

# 2) 15-page text PDF
doc = fitz.open()
for p in range(1, 16):
    page = doc.new_page()
    y = 60
    page.insert_text((50, y), f"Quarterly Operations Report - Page {p}", fontsize=16)
    y += 28
    for i in range(1, 16):
        text = (
            f"Section {p}.{i}: The regional warehouse processed {100 + p * i} orders this cycle, "
            f"with on-time delivery rate at {90 + (i % 9)}.{i % 10}% and return rate under 2%. "
            "Operations teams reviewed staffing, inventory turnover and supplier lead times."
        )
        rect = fitz.Rect(50, y, 545, y + 70)
        page.insert_textbox(rect, text, fontsize=10.5)
        y += 46
doc.set_metadata({"title": "Quarterly Operations Report"})
doc.save(OUT / "text-15.pdf", deflate=True)
print("text-15.pdf pages:", doc.page_count, "size:", (OUT / "text-15.pdf").stat().st_size)
doc.close()

# 3) ~200KB DOCX
d = Document()
d.add_heading("企业知识管理制度汇编", level=1)
for i in range(1, 240):
    d.add_heading(f"第 {i} 条 资料管理规范", level=2)
    d.add_paragraph(
        f"第 {i} 条规定：各部门应在本季度内完成编号 KB-{i:04d} 的资料归档与复核，"
        "确保文件标题、责任人、更新时间与版本号完整一致。归档目录需按项目与年份分类，"
        "删除或替换旧版本前必须保留审批记录，并在知识库中登记变更摘要与适用范围。"
    )
d.core_properties.title = "企业知识管理制度汇编"
d.save(OUT / "office-200kb.docx")
print("office-200kb.docx size:", (OUT / "office-200kb.docx").stat().st_size)
