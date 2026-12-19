#!/usr/bin/env python
"""Generate the deterministic synthetic evaluation corpus (formats, edge cases, URL fixtures).

Outputs:
  eval/local/corpus/synthetic/...   generated documents
  eval/local/manifest/synthetic.json  gold expectations for the parsing/URL eval

Everything is deterministic (fixed content, fixed seed) so the eval is reproducible.
"""
from __future__ import annotations

import io
import json
import os
import random

import fitz  # PyMuPDF
from PIL import Image, ImageDraw, ImageFont
from docx import Document
from docx.shared import Pt
from openpyxl import Workbook
from pptx import Presentation
from pptx.util import Inches, Pt as PptPt

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
OUT = os.path.join(ROOT, "eval", "local", "corpus", "synthetic")
MANIFEST = os.path.join(ROOT, "eval", "local", "manifest", "synthetic.json")

FONT_CJK = r"C:\Windows\Fonts\msyh.ttc"
FONT_CJK_BOLD = r"C:\Windows\Fonts\msyhbd.ttc"
FONT_EN = r"C:\Windows\Fonts\arial.ttf"
FONT_EN_BOLD = r"C:\Windows\Fonts\arialbd.ttf"


def write_text(path: str, text: str, encoding="utf-8"):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding=encoding, newline="") as f:
        f.write(text)


def render_text_page(pages, font_path=FONT_CJK, title_font_path=FONT_CJK_BOLD):
    """Render lines onto A4-ratio grayscale images, return list of PIL Images."""
    images = []
    for page_lines in pages:
        img = Image.new("RGB", (1240, 1754), "white")
        draw = ImageDraw.Draw(img)
        y = 110
        for i, (kind, text) in enumerate(page_lines):
            if kind == "title":
                font = ImageFont.truetype(title_font_path, 46)
                line_h = 64
                x = 110
            elif kind == "subtitle":
                font = ImageFont.truetype(font_path, 34)
                line_h = 52
                x = 110
            else:
                font = ImageFont.truetype(font_path, 30)
                line_h = 46
                x = 110
            # simple char wrap
            buf = ""
            for ch in text:
                if draw.textlength(buf + ch, font=font) > 1020:
                    draw.text((x, y), buf, fill="black", font=font)
                    y += line_h
                    buf = ch
                else:
                    buf += ch
            if buf:
                draw.text((x, y), buf, fill="black", font=font)
                y += line_h
            y += 10 if kind == "body" else 16
        images.append(img)
    return images


def images_to_pdf(images, path: str):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    doc = fitz.open()
    for img in images:
        w, h = img.size
        page = doc.new_page(width=w * 72 / 96, height=h * 72 / 96)
        tmp = path + ".tmp.png"
        img.save(tmp)
        page.insert_image(page.rect, filename=tmp)
        os.remove(tmp)
    doc.save(path)
    doc.close()


def images_to_pdf_jpeg(images, path: str, quality: int = 92):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    doc = fitz.open()
    for img in images:
        w, h = img.size
        page = doc.new_page(width=w * 72 / 96, height=h * 72 / 96)
        buf = io.BytesIO()
        img.convert("L").save(buf, format="JPEG", quality=quality, optimize=True)
        page.insert_image(page.rect, stream=buf.getvalue())
    doc.save(path)
    doc.close()


def build_bulk_printed_scans():
    """Clean multi-page printed scans (12 pages each) to exercise local-first OCR routing at scale."""
    specs = [
        {"title": "智慧园区运维手册", "date": "2026年6月", "dept": "综合管理部", "author": "李敏",
         "phone": "0759-8800123", "code": "YQ2026031", "amount": "320万元", "stock": "20套",
         "sla": "30分钟", "years": "5年", "reviewer": "王强", "version": "第二版",
         "chapter": "设备巡检规范", "focus": "设备温度、电源状态与网络连通"},
        {"title": "客户服务操作指引", "date": "2026年5月", "dept": "客户成功部", "author": "周舟",
         "phone": "0759-8800456", "code": "KF2026018", "amount": "180万元", "stock": "15套",
         "sla": "45分钟", "years": "3年", "reviewer": "赵敏", "version": "第三版",
         "chapter": "工单处理流程", "focus": "受理登记与分级派单"},
        {"title": "财务费用管理办法", "date": "2026年4月", "dept": "财务部", "author": "陈晨",
         "phone": "0759-8800789", "code": "CW2026007", "amount": "260万元", "stock": "25套",
         "sla": "60分钟", "years": "10年", "reviewer": "李娜", "version": "第二版",
         "chapter": "差旅费用标准", "focus": "交通票据与住宿标准"},
        {"title": "仓储物流管理规范", "date": "2026年3月", "dept": "供应链中心", "author": "张伟",
         "phone": "0759-8800321", "code": "CC2026052", "amount": "410万元", "stock": "40套",
         "sla": "25分钟", "years": "6年", "reviewer": "周舟", "version": "第二版",
         "chapter": "入库验收要求", "focus": "数量核对与入库登记"},
        {"title": "信息安全管理办法", "date": "2026年2月", "dept": "信息技术部", "author": "王强",
         "phone": "0759-8800654", "code": "AQ2026011", "amount": "150万元", "stock": "12套",
         "sla": "15分钟", "years": "8年", "reviewer": "陈晨", "version": "第四版",
         "chapter": "事件分级响应", "focus": "异常告警与隔离处置"},
        {"title": "软件验收管理办法", "date": "2026年1月", "dept": "研发中心", "author": "赵敏",
         "phone": "0759-8800987", "code": "YF2026026", "amount": "560万元", "stock": "30套",
         "sla": "50分钟", "years": "7年", "reviewer": "张伟", "version": "第三版",
         "chapter": "验收测试要求", "focus": "功能测试、性能测试与文档交付"},
    ]
    items = []
    for idx, sp in enumerate(specs, start=3):
        filename = f"scanned-{idx:02d}.pdf"
        pages = []
        for page_no in range(1, 13):
            lines = []
            if page_no == 1:
                lines.append(("title", sp["title"]))
            else:
                lines.append(("subtitle", f"第{page_no}章 {sp['chapter']} 第{page_no}节"))
            if page_no == 1:
                lines.append(("subtitle", f"发布日期 {sp['date']}  编制部门 {sp['dept']}"))
                lines.append(("body", f"文档编号 {sp['code']}  版本 {sp['version']}  编制人 {sp['author']}"))
                lines.append(("body", f"联系电话 {sp['phone']}  复核人 {sp['reviewer']}"))
                lines.append(("body", f"预算总额 {sp['amount']}  备件库存不少于 {sp['stock']}"))
                lines.append(("body", f"故障响应时间 {sp['sla']}  归档保存期限 {sp['years']}"))
                lines.append(("body", f"核心内容：{sp['chapter']}，重点关注{sp['focus']}。"))
            else:
                lines.append(("body", f"文档编号 {sp['code']}，编制部门 {sp['dept']}，版本 {sp['version']}。"))
                lines.append(("body", f"本章节由{sp['author']}负责，复核人为{sp['reviewer']}，联系电话 {sp['phone']}。"))
                lines.append(("body", f"请在{sp['date']}前完成本章培训，预算总额 {sp['amount']}，备件库存不少于 {sp['stock']}。"))
                lines.append(("body", f"故障响应时间不超过{sp['sla']}，归档保存期限为{sp['years']}。"))
                lines.append(("body", f"重点检查{sp['focus']}，并记录检查时间、责任人与处理结果。"))
                for k in range(1, 4):
                    lines.append(("body", f"第{page_no}章第{k}条：所有操作须留痕，按照{sp['chapter']}执行复核与归档，确保记录完整可追溯。"))
            pages.append(lines)
        path = os.path.join(OUT, "pdf", filename)
        images_to_pdf_jpeg(render_text_page(pages), path)
        required = [
            sp["title"], sp["date"], sp["dept"], sp["author"], sp["phone"], sp["code"],
            sp["amount"], sp["stock"], sp["sla"], sp["years"], sp["reviewer"], sp["version"],
            sp["chapter"], sp["focus"], "故障响应时间",
        ]
        items.append({
            "id": f"syn:scanned-{idx:02d}", "kind": "synthetic", "category": "pdf_scan", "format": "pdf",
            "path": f"corpus/synthetic/pdf/{filename}",
            "expect": {"shouldSucceed": True, "minChars": 120, "requiredPhrases": required,
                       "suggestedTitleContains": sp["title"]}
        })
    return items


def build_scanned_pdfs():
    items = []
    # scanned-01: 2 pages, printed Chinese white paper
    pages = [
        [
            ("title", "智慧城市数据治理白皮书"),
            ("subtitle", "2026年3月"),
            ("body", "第一章 总体目标"),
            ("body", "到2027年底，建成覆盖全市的统一数据共享平台，接入率达到95%以上。"),
            ("body", "重点任务包括：建立数据目录体系、完善数据质量规则、推进跨部门协同。"),
            ("body", "联系人：王敏 电话：0759-8899123"),
        ],
        [
            ("body", "第二章 保障措施"),
            ("body", "成立数据治理专班，每季度组织一次评估，对连续两次排名末位的单位进行通报。"),
            ("body", "预算总额为1280万元，其中软件开发680万元，运维服务600万元。"),
            ("body", "本白皮书自发布之日起施行，有效期三年。"),
        ],
    ]
    path = os.path.join(OUT, "pdf", "scanned-01.pdf")
    images_to_pdf(render_text_page(pages), path)
    items.append({
        "id": "syn:scanned-01", "kind": "synthetic", "category": "pdf_scan", "format": "pdf",
        "path": "corpus/synthetic/pdf/scanned-01.pdf",
        "expect": {"shouldSucceed": True, "minChars": 80,
                   "requiredPhrases": ["智慧城市数据治理白皮书", "2027年底", "95%以上", "王敏",
                                       "0759-8899123", "第二章 保障措施", "1280万元", "680万元", "600万元"],
                   "suggestedTitleContains": "智慧城市数据治理白皮书"}
    })

    # scanned-02: English invoice
    pages = [[
        ("title", "Guangzhou Harbor Logistics Co., Ltd."),
        ("subtitle", "Invoice No. GZ-2026-0417"),
        ("body", "Date: 2026-04-17"),
        ("body", "Cargo: 120 cartons of ceramic tiles"),
        ("body", "Total Amount: RMB 48650"),
        ("body", "Remark: Please keep this receipt for customs clearance."),
    ]]
    path = os.path.join(OUT, "pdf", "scanned-02.pdf")
    images_to_pdf(render_text_page(pages, FONT_EN, FONT_EN_BOLD), path)
    items.append({
        "id": "syn:scanned-02", "kind": "synthetic", "category": "pdf_scan", "format": "pdf",
        "path": "corpus/synthetic/pdf/scanned-02.pdf",
        "expect": {"shouldSucceed": True, "minChars": 60,
                   "requiredPhrases": ["Guangzhou Harbor Logistics", "GZ-2026-0417", "2026-04-17",
                                       "120 cartons", "48650", "customs clearance"]}
    })

    # mixed-01: page 1 real text layer + page 2 scanned image
    doc = fitz.open()
    p1 = doc.new_page(width=595, height=842)
    p1.insert_text((72, 90), "Hybrid Document Cover", fontsize=18, fontname="helv")
    p1.insert_text((72, 130), "This page has a real text layer and describes the contract overview.",
                   fontsize=12, fontname="helv")
    p1.insert_text((72, 160), "Reference code MIXTEXT-0042 is used for archive lookup.",
                   fontsize=12, fontname="helv")
    pages = [[
        ("title", "合同扫描页"),
        ("body", "本页为扫描页：合同编号 HT-2026-0098，签约日期 2026年5月20日。"),
        ("body", "甲方为海润科技有限公司，乙方为远景数据服务有限公司。"),
    ]]
    tmp_img = os.path.join(OUT, "pdf", "_mixed-page2.png")
    render_text_page(pages)[0].save(tmp_img)
    p2 = doc.new_page(width=1240 * 72 / 96, height=1754 * 72 / 96)
    p2.insert_image(p2.rect, filename=tmp_img)
    os.remove(tmp_img)
    path = os.path.join(OUT, "pdf", "mixed-01.pdf")
    doc.save(path)
    doc.close()
    items.append({
        "id": "syn:mixed-01", "kind": "synthetic", "category": "pdf_mixed", "format": "pdf",
        "path": "corpus/synthetic/pdf/mixed-01.pdf",
        "expect": {"shouldSucceed": True, "minChars": 100,
                   "requiredPhrases": ["Hybrid Document Cover", "MIXTEXT-0042", "合同扫描页",
                                       "HT-2026-0098", "2026年5月20日", "海润科技有限公司"]}
    })
    return items


def build_pptx():
    items = []
    prs = Presentation()
    # slide 1: title slide
    s = prs.slides.add_slide(prs.slide_layouts[0])
    s.shapes.title.text = "2026 年度产品规划"
    s.placeholders[1].text = "增长与体验双轮驱动"
    # slide 2: bullets + table
    s = prs.slides.add_slide(prs.slide_layouts[1])
    s.shapes.title.text = "核心目标"
    body = s.placeholders[1].text_frame
    body.text = "月活跃用户达到 120 万"
    for line in ("付费转化率提升至 8.5%", "平均响应时间低于 300 毫秒"):
        p = body.add_paragraph()
        p.text = line
    table = s.shapes.add_table(3, 2, Inches(1), Inches(4.2), Inches(6), Inches(1.5)).table
    rows = [["区域", "目标收入"], ["华东", "3200万元"], ["华南", "2800万元"]]
    for r, row in enumerate(rows):
        for c, val in enumerate(row):
            table.cell(r, c).text = val
    # slide 3: bullets + speaker notes
    s = prs.slides.add_slide(prs.slide_layouts[1])
    s.shapes.title.text = "风险与应对"
    body = s.placeholders[1].text_frame
    body.text = "供应链延迟：提前备货 30 天"
    p = body.add_paragraph()
    p.text = "模型调用成本：本地缓存与批处理"
    s.notes_slide.notes_text_frame.text = "演讲备注：重点强调华南区域增长，并补充第三季度预算评审时间 7月15日。"
    path = os.path.join(OUT, "pptx", "pptx-01.pptx")
    os.makedirs(os.path.dirname(path), exist_ok=True)
    prs.save(path)
    items.append({
        "id": "syn:pptx-01", "kind": "synthetic", "category": "pptx", "format": "pptx",
        "path": "corpus/synthetic/pptx/pptx-01.pptx",
        "expect": {"shouldSucceed": True, "minChars": 120,
                   "requiredPhrases": ["2026 年度产品规划", "增长与体验双轮驱动", "核心目标",
                                       "月活跃用户达到 120 万", "付费转化率提升至 8.5%",
                                       "平均响应时间低于 300 毫秒", "华东", "3200万元", "华南",
                                       "2800万元", "风险与应对", "供应链延迟", "提前备货 30 天",
                                       "模型调用成本", "7月15日"],
                   "requiredOrder": ["2026 年度产品规划", "核心目标", "风险与应对"],
                   "suggestedTitleContains": "2026 年度产品规划"}
    })

    prs = Presentation()
    s = prs.slides.add_slide(prs.slide_layouts[1])
    s.shapes.title.text = "季度复盘"
    tf = s.placeholders[1].text_frame
    tf.text = "完成率 92%"
    p = tf.add_paragraph()
    p.text = "遗留问题：报表导出耗时偏长"
    p.level = 1
    s = prs.slides.add_slide(prs.slide_layouts[1])
    s.shapes.title.text = "下季度计划"
    tf = s.placeholders[1].text_frame
    tf.text = "上线批量导入功能"
    p = tf.add_paragraph()
    p.text = "优化移动端预览"
    path = os.path.join(OUT, "pptx", "pptx-02.pptx")
    prs.save(path)
    items.append({
        "id": "syn:pptx-02", "kind": "synthetic", "category": "pptx", "format": "pptx",
        "path": "corpus/synthetic/pptx/pptx-02.pptx",
        "expect": {"shouldSucceed": True, "minChars": 60,
                   "requiredPhrases": ["季度复盘", "完成率 92%", "报表导出耗时偏长",
                                       "下季度计划", "上线批量导入功能", "优化移动端预览"],
                   "suggestedTitleContains": "季度复盘"}
    })
    return items


def build_docx():
    doc = Document()
    doc.add_heading("知识库验收规范", level=1)
    doc.add_heading("一、解析要求", level=2)
    p = doc.add_paragraph("所有上传文档需要保留原始结构与标题层级。")
    doc.add_paragraph("PDF 扫描件需要通过 OCR 提取正文", style="List Bullet")
    doc.add_paragraph("表格切片必须保留表头", style="List Bullet")
    doc.add_heading("二、验收方式", level=2)
    doc.add_paragraph("评审组按季度抽检并记录问题。", style="List Number")
    table = doc.add_table(rows=3, cols=2)
    table.style = "Table Grid"
    cells = [["格式", "最低要求"], ["PDF", "保留页码与段落"], ["DOCX", "保留标题层级"]]
    for r, row in enumerate(cells):
        for c, val in enumerate(row):
            table.cell(r, c).text = val
    path = os.path.join(OUT, "docx", "docx-01.docx")
    os.makedirs(os.path.dirname(path), exist_ok=True)
    doc.save(path)
    return [{
        "id": "syn:docx-01", "kind": "synthetic", "category": "docx", "format": "docx",
        "path": "corpus/synthetic/docx/docx-01.docx",
        "expect": {"shouldSucceed": True, "minChars": 80,
                   "requiredPhrases": ["知识库验收规范", "一、解析要求", "保留原始结构与标题层级",
                                       "PDF 扫描件需要通过 OCR 提取正文", "表格切片必须保留表头",
                                       "二、验收方式", "评审组按季度抽检", "格式", "最低要求",
                                       "保留页码与段落", "保留标题层级"],
                   "suggestedTitleContains": "知识库验收规范"}
    }]


def build_xlsx():
    wb = Workbook()
    ws = wb.active
    ws.title = "员工信息"
    ws.append(["工号", "姓名", "部门", "入职日期"])
    ws.append(["E1001", "张伟", "研发部", "2024-03-01"])
    ws.append(["E1002", "李娜", "市场部", "2023-11-15"])
    ws.append(["E1003", "王强", "财务部", "2025-01-20"])
    ws2 = wb.create_sheet("备注说明")
    ws2.append(["备注项", "内容"])
    ws2.append(["考勤规则", "工作日上午九点前打卡"])
    path = os.path.join(OUT, "xlsx", "xlsx-01.xlsx")
    os.makedirs(os.path.dirname(path), exist_ok=True)
    wb.save(path)
    items = [{
        "id": "syn:xlsx-01", "kind": "synthetic", "category": "xlsx", "format": "xlsx",
        "path": "corpus/synthetic/xlsx/xlsx-01.xlsx",
        "expect": {"shouldSucceed": True, "minChars": 60,
                   "requiredPhrases": ["员工信息", "工号", "姓名", "部门", "入职日期",
                                       "E1001", "张伟", "研发部", "2024-03-01", "备注说明",
                                       "考勤规则", "工作日上午九点前打卡"]}
    }]

    wb = Workbook()
    ws = wb.active
    ws.title = "数据"
    ws.append([101, 3.5, 200])
    ws.append([102, 4.25, 350])
    ws.append([103, 1.75, 180])
    path = os.path.join(OUT, "xlsx", "xlsx-02.xlsx")
    wb.save(path)
    items.append({
        "id": "syn:xlsx-02", "kind": "synthetic", "category": "xlsx", "format": "xlsx",
        "path": "corpus/synthetic/xlsx/xlsx-02.xlsx",
        "expect": {"shouldSucceed": True, "minChars": 20,
                   "requiredPhrases": ["101", "3.5", "200", "102", "4.25", "103", "1.75"]}
    })
    return items


def build_csv():
    os.makedirs(os.path.join(OUT, "csv"), exist_ok=True)
    items = []
    write_text(os.path.join(OUT, "csv", "csv-utf8.csv"),
               '姓名,部门,备注\n张三,研发部,"负责前端, 兼设计"\n李四,市场部,"第一行\n第二行"\n王五,运营部,普通成员\n')
    items.append({
        "id": "syn:csv-utf8", "kind": "synthetic", "category": "csv", "format": "csv",
        "path": "corpus/synthetic/csv/csv-utf8.csv",
        "expect": {"shouldSucceed": True, "minChars": 30,
                   "requiredPhrases": ["姓名", "部门", "备注", "张三", "负责前端", "李四", "第一行 第二行", "王五"]}
    })
    write_text(os.path.join(OUT, "csv", "csv-gbk.csv"),
               "课程,学分,教师\n高等数学,5,陈老师\n线性代数,4,刘老师\n", encoding="gbk")
    items.append({
        "id": "syn:csv-gbk", "kind": "synthetic", "category": "csv", "format": "csv",
        "path": "corpus/synthetic/csv/csv-gbk.csv",
        "expect": {"shouldSucceed": True, "minChars": 20,
                   "requiredPhrases": ["课程", "学分", "教师", "高等数学", "线性代数", "刘老师"]}
    })
    write_text(os.path.join(OUT, "csv", "csv-semicolon.csv"),
               "name;city;score\nAlice;Paris;91.5\nBob;Berlin;88\n")
    items.append({
        "id": "syn:csv-semicolon", "kind": "synthetic", "category": "csv", "format": "csv",
        "path": "corpus/synthetic/csv/csv-semicolon.csv",
        "expect": {"shouldSucceed": True, "minChars": 20,
                   "requiredPhrases": ["name", "city", "score", "Alice", "Paris", "91.5", "Bob", "Berlin"]}
    })
    return items


def build_text_markdown():
    items = []
    os.makedirs(os.path.join(OUT, "txt"), exist_ok=True)
    os.makedirs(os.path.join(OUT, "markdown"), exist_ok=True)
    write_text(os.path.join(OUT, "txt", "txt-gbk.txt"),
               "关于调整夏季作息时间的通知\n各部门：自2026年7月1日起，下午上班时间调整为14:30至18:00。\n请相互转告。\n",
               encoding="gbk")
    items.append({
        "id": "syn:txt-gbk", "kind": "synthetic", "category": "txt", "format": "txt",
        "path": "corpus/synthetic/txt/txt-gbk.txt",
        "expect": {"shouldSucceed": True, "minChars": 30,
                   "requiredPhrases": ["关于调整夏季作息时间的通知", "2026年7月1日", "14:30至18:00", "请相互转告"]}
    })
    write_text(os.path.join(OUT, "txt", "txt-utf8.txt"),
               "Meeting notes\nAction item: migrate the indexing service before Friday.\nOwner: platform team.\n")
    items.append({
        "id": "syn:txt-utf8", "kind": "synthetic", "category": "txt", "format": "txt",
        "path": "corpus/synthetic/txt/txt-utf8.txt",
        "expect": {"shouldSucceed": True, "minChars": 30,
                   "requiredPhrases": ["Meeting notes", "migrate the indexing service before Friday", "platform team"]}
    })

    md = """# 团队知识库手册

本手册说明知识库的日常维护流程与切片规范，适用于所有研发与运营同学。

## 一、上传与解析

上传前请确认文件未加密，并检查文件名是否清晰可读。

### 1.1 支持的格式

- PDF 文档
- Word 文档
- 表格文件

## 二、切片规范

### 2.1 表格处理

| 文档类型 | 切片要求 | 负责人 | 复核人 | 更新频率 | 备注说明 | 优先级 |
| --- | --- | --- | --- | --- | --- | --- |
| 产品手册 | 保留表头 | 张伟 | 李娜 | 每周 | 需要同步到客户成功团队并在例会上说明变更内容 | 高 |
| 接口文档 | 保留代码块 | 王强 | 赵敏 | 每两周 | 接口字段变更必须在发布前完成评审并更新示例请求与响应 | 高 |
| 运营周报 | 按周合并 | 陈晨 | 周舟 | 每月 | 汇总各渠道转化数据并标注异常波动的具体原因与跟进人 | 中 |

### 2.2 代码示例

```python
# 这不是标题，而是注释
def add(a, b):
    return a + b
```

## 三、归档

归档文档只读保存，超过一年未更新的文档需要在季度评审中确认是否删除。
"""
    write_text(os.path.join(OUT, "markdown", "markdown-01.md"), md)
    items.append({
        "id": "syn:markdown-01", "kind": "synthetic", "category": "markdown", "format": "md",
        "path": "corpus/synthetic/markdown/markdown-01.md",
        "expect": {"shouldSucceed": True, "minChars": 300,
                   "requiredPhrases": ["团队知识库手册", "上传与解析", "支持的格式", "表格处理",
                                       "保留表头", "接口文档", "保留代码块", "def add(a, b):",
                                       "这不是标题", "归档文档只读保存"],
                   "suggestedTitleContains": "团队知识库手册"}
    })
    return items


def build_url_fixtures():
    os.makedirs(os.path.join(OUT, "url"), exist_ok=True)
    items = []

    wechat = """<!DOCTYPE html><html><head><meta charset="utf-8">
<title>如何用本地知识库提升研发效率</title>
<style>.noise{display:none}</style></head>
<body>
<div id="js_pc_qr_code">微信扫一扫关注该公众号</div>
<h1 id="activity-name">如何用本地知识库提升研发效率</h1>
<a id="js_name">工程效能笔记</a>
<em id="publish_time">2026-06-18 09:30</em>
<div id="js_content" class="rich_media_content">
  <p>研发团队每天都在产生设计文档、接口说明与复盘记录，散落在聊天记录里的资料往往难以复用。</p>
  <p>把文档统一收进本地知识库之后，新同学遇到环境配置问题时，可以直接提问并拿到带出处的答案。</p>
  <p><img data-src="https://mmbiz.qpic.cn/example-architecture.png" src="https://mmbiz.qpic.cn/example-architecture.png" alt="架构示意"></p>
  <section><h2>三个落地建议</h2>
    <ul><li>先导入高频查阅的接口文档与部署手册</li><li>每周清理重复和过期资料</li><li>用真实问题定期做检索验收</li></ul>
  </section>
  <p>实践中，团队把平均定位问题的时间从二十分钟缩短到了三分钟以内，知识沉淀也逐渐形成了正循环。</p>
</div>
<div id="js_pc_qr_code_bottom">微信扫一扫关注该公众号</div>
<script>var noise = "SHOULD_NOT_APPEAR_IN_CONTENT";</script>
</body></html>"""
    write_text(os.path.join(OUT, "url", "wechat.html"), wechat)
    items.append({
        "id": "syn:url-wechat", "kind": "synthetic", "category": "url", "format": "url",
        "path": "corpus/synthetic/url/wechat.html",
        "url": "http://127.0.0.1:{{PORT}}/wechat.html",
        "expect": {"shouldSucceed": True, "minChars": 120,
                   "requiredPhrases": ["如何用本地知识库提升研发效率", "工程效能笔记", "2026-06-18 09:30",
                                       "散落在聊天记录里的资料", "三个落地建议", "高频查阅的接口文档与部署手册",
                                       "从二十分钟缩短到了三分钟以内", "example-architecture.png"],
                   "forbiddenPhrases": ["微信扫一扫关注该公众号", "SHOULD_NOT_APPEAR_IN_CONTENT"],
                   "meta": {"title": "如何用本地知识库提升研发效率", "author": "工程效能笔记",
                            "publishTime": "2026-06-18 09:30"}}
    })

    news = """<!DOCTYPE html><html lang="zh"><head><meta charset="utf-8">
<title>国产大模型推理成本下降四成 - 每日科技</title>
<meta name="author" content="李明"></head>
<body>
<header><nav>首页 要闻 财经 体育 娱乐 视频 广告位招租</nav></header>
<div class="ad-banner">广告位招租 联系商务</div>
<main><article>
<h1>国产大模型推理成本下降四成</h1>
<div class="byline">记者 李明 <time datetime="2026-07-02">2026-07-02 10:15</time></div>
<p>多家云服务厂商今日披露，新一代国产大模型的推理成本较上一代下降约四成，长文本场景的降幅更加明显。</p>
<p>业内人士表示，成本下降主要来自稀疏激活架构、算子融合优化以及推理集群利用率的提升。</p>
<p>对于中小企业而言，更低的调用价格意味着可以把大模型能力应用到客服质检、合同审阅等更多业务环节。</p>
<p>不过专家也提醒，企业在降低推理成本的同时，仍需关注数据安全与输出质量评估。</p>
</article></main>
<aside><h3>热门推荐</h3><ul><li>广告位招租</li><li>点击查看更多精彩内容</li></ul></aside>
<footer>版权所有 每日科技 未经许可不得转载</footer>
</body></html>"""
    write_text(os.path.join(OUT, "url", "news.html"), news)
    items.append({
        "id": "syn:url-news", "kind": "synthetic", "category": "url", "format": "url",
        "path": "corpus/synthetic/url/news.html",
        "url": "http://127.0.0.1:{{PORT}}/news.html",
        "expect": {"shouldSucceed": True, "minChars": 150,
                   "requiredPhrases": ["国产大模型推理成本下降四成", "李明", "2026-07-02",
                                       "推理成本较上一代下降约四成", "稀疏激活架构", "客服质检、合同审阅",
                                       "数据安全与输出质量评估"],
                   "forbiddenPhrases": ["广告位招租", "热门推荐", "点击查看更多精彩内容", "版权所有"],
                   "meta": {"title": "国产大模型推理成本下降四成", "author": "李明",
                            "publishTime": "2026-07-02"}}
    })

    blog = """<!DOCTYPE html><html><head><meta charset="utf-8"><title>使用 RRF 融合稀疏与稠密检索</title>
<meta name="author" content="林晓"></head><body>
<nav>博客首页 | 归档 | 关于</nav>
<article>
<h1>使用 RRF 融合稀疏与稠密检索</h1>
<div class="meta">作者：林晓 · 2026-05-11</div>
<p>倒数排名融合（RRF）是一种无需调参的融合方法，适合把 BM25 与向量召回的结果合并排序。</p>
<h2>核心公式</h2>
<p>每个文档的得分等于它在各路结果中排名倒数的累加，常数 k 通常取 60。</p>
<pre><code>def rrf_fusion(dense, sparse, k=60):
    scores = {}
    for results in (dense, sparse):
        for rank, doc in enumerate(results):
            scores[doc] = scores.get(doc, 0) + 1 / (k + rank + 1)
    return sorted(scores, key=scores.get, reverse=True)</code></pre>
<h2>实践建议</h2>
<ul><li>先取更大的候选集再交给重排模型</li><li>对附件场景增加文档过滤条件</li></ul>
</article>
<footer>订阅我们的邮件简报</footer>
</body></html>"""
    write_text(os.path.join(OUT, "url", "blog-code.html"), blog)
    items.append({
        "id": "syn:url-blog", "kind": "synthetic", "category": "url", "format": "url",
        "path": "corpus/synthetic/url/blog-code.html",
        "url": "http://127.0.0.1:{{PORT}}/blog-code.html",
        "expect": {"shouldSucceed": True, "minChars": 150,
                   "requiredPhrases": ["使用 RRF 融合稀疏与稠密检索", "林晓", "2026-05-11", "倒数排名融合",
                                       "常数 k 通常取 60", "def rrf_fusion(dense, sparse, k=60):",
                                       "先取更大的候选集再交给重排模型"],
                   "forbiddenPhrases": ["订阅我们的邮件简报", "博客首页 | 归档 | 关于"],
                   "meta": {"title": "使用 RRF 融合稀疏与稠密检索", "author": "林晓",
                            "publishTime": "2026-05-11"}}
    })

    noisy = """<!DOCTYPE html><html><head><meta charset="utf-8"><title>社区停水通知</title></head><body>
<div class="top-nav">设为首页 加入收藏 网站地图 联系我们 用户登录 注册</div>
<div class="ad">限时优惠 立即抢购 广告合作</div>
<div class="sidebar"><a href="#">新闻</a><a href="#">体育</a><a href="#">财经</a><a href="#">娱乐</a></div>
<article>
<h2>社区停水通知</h2>
<p>因管道检修，阳光小区将于2026年8月3日8时至18时停水，请居民提前储水。</p>
<p>如有疑问请联系物业服务中心，电话 020-55556666。</p>
</article>
<div class="recommend">猜你喜欢 相关阅读 精彩推荐</div>
<div class="newsletter">订阅我们的邮件简报</div>
</body></html>"""
    write_text(os.path.join(OUT, "url", "noisy.html"), noisy)
    items.append({
        "id": "syn:url-noisy", "kind": "synthetic", "category": "url", "format": "url",
        "path": "corpus/synthetic/url/noisy.html",
        "url": "http://127.0.0.1:{{PORT}}/noisy.html",
        "expect": {"shouldSucceed": True, "minChars": 40,
                   "requiredPhrases": ["社区停水通知", "2026年8月3日8时至18时", "阳光小区", "020-55556666"],
                   "forbiddenPhrases": ["设为首页", "限时优惠", "猜你喜欢", "订阅我们的邮件简报"],
                   "meta": {"title": "社区停水通知"}}
    })

    missing = """<!DOCTYPE html><html><head><meta charset="utf-8"><title>404 Not Found</title></head>
<body><h1>404 Not Found</h1><p>您访问的页面不存在或已被删除。</p></body></html>"""
    write_text(os.path.join(OUT, "url", "error-404.html"), missing)
    items.append({
        "id": "syn:url-404", "kind": "synthetic", "category": "url_error", "format": "url",
        "path": "corpus/synthetic/url/error-404.html",
        "url": "http://127.0.0.1:{{PORT}}/error-404.html",
        "expect": {"shouldSucceed": False}
    })
    return items


def build_image_fixture():
    os.makedirs(os.path.join(OUT, "image"), exist_ok=True)
    img = Image.new("RGB", (900, 520), "white")
    draw = ImageDraw.Draw(img)
    lines = [
        ("title", "电子发票信息"),
        ("body", "购买方：星辰科技有限公司"),
        ("body", "项目：知识库软件年度服务"),
        ("body", "金额：￥12,345.67"),
        ("body", "日期：2026年9月1日"),
        ("body", "发票号码：FP-20260901-0088"),
    ]
    y = 50
    for kind, text in lines:
        if kind == "title":
            font = ImageFont.truetype(FONT_CJK_BOLD, 50)
            draw.text((60, y), text, fill="black", font=font)
            y += 80
        else:
            font = ImageFont.truetype(FONT_CJK, 38)
            draw.text((60, y), text, fill="black", font=font)
            y += 66
    path = os.path.join(OUT, "image", "invoice-01.png")
    img.save(path)
    return [{
        "id": "syn:image-01", "kind": "synthetic", "category": "image", "format": "png",
        "path": "corpus/synthetic/image/invoice-01.png",
        "expect": {"shouldSucceed": True, "minChars": 30,
                   "requiredPhrases": ["星辰科技有限公司", "知识库软件年度服务", "12,345.67", "2026年9月1日",
                                       "FP-20260901-0088"]}
    }]


def build_edge_cases():
    os.makedirs(os.path.join(OUT, "edge"), exist_ok=True)
    items = []
    rnd = random.Random(42)

    write_text(os.path.join(OUT, "edge", "empty.txt"), "")
    items.append({"id": "syn:edge-empty", "kind": "synthetic", "category": "edge", "format": "txt",
                  "path": "corpus/synthetic/edge/empty.txt",
                  "expect": {"shouldSucceed": False}})

    write_text(os.path.join(OUT, "edge", "whitespace.md"), "   \n\n\t\n")
    items.append({"id": "syn:edge-whitespace", "kind": "synthetic", "category": "edge", "format": "md",
                  "path": "corpus/synthetic/edge/whitespace.md",
                  "expect": {"shouldSucceed": False}})

    with open(os.path.join(OUT, "edge", "corrupt.pdf"), "wb") as f:
        f.write(bytes(rnd.randrange(256) for _ in range(4096)))
    items.append({"id": "syn:edge-corrupt-pdf", "kind": "synthetic", "category": "edge", "format": "pdf",
                  "path": "corpus/synthetic/edge/corrupt.pdf",
                  "expect": {"shouldSucceed": False}})

    with open(os.path.join(OUT, "edge", "corrupt.pptx"), "wb") as f:
        f.write(bytes(rnd.randrange(256) for _ in range(2048)))
    items.append({"id": "syn:edge-corrupt-pptx", "kind": "synthetic", "category": "edge", "format": "pptx",
                  "path": "corpus/synthetic/edge/corrupt.pptx",
                  "expect": {"shouldSucceed": False}})

    with open(os.path.join(OUT, "edge", "corrupt.docx"), "wb") as f:
        f.write(bytes(rnd.randrange(256) for _ in range(2048)))
    items.append({"id": "syn:edge-corrupt-docx", "kind": "synthetic", "category": "edge", "format": "docx",
                  "path": "corpus/synthetic/edge/corrupt.docx",
                  "expect": {"shouldSucceed": False}})

    # 加密 PDF：需明确失败原因（已加密）
    enc = fitz.open()
    ep = enc.new_page()
    ep.insert_text((72, 90), "Confidential encrypted document for edge-case evaluation.", fontsize=14)
    enc_path = os.path.join(OUT, "edge", "encrypted.pdf")
    enc.save(enc_path, encryption=fitz.PDF_ENCRYPT_AES_256, owner_pw="owner-secret", user_pw="user-secret")
    enc.close()
    items.append({"id": "syn:edge-encrypted-pdf", "kind": "synthetic", "category": "edge", "format": "pdf",
                  "path": "corpus/synthetic/edge/encrypted.pdf",
                  "expect": {"shouldSucceed": False}})

    # 错误扩展名：纯文本伪装成 .pdf
    write_text(os.path.join(OUT, "edge", "wrong-ext.pdf"), "This is plain text saved with a .pdf extension.\n")
    items.append({"id": "syn:edge-wrong-extension", "kind": "synthetic", "category": "edge", "format": "pdf",
                  "path": "corpus/synthetic/edge/wrong-ext.pdf",
                  "expect": {"shouldSucceed": False}})

    # 异常偏大文本文件（约 1.5MB）：应正常解析且不崩溃
    large_line = "大文件解析边界用例：系统需在有限内存内稳定处理较长文本，并保留关键标识 LARGE-EDGE-2026。\n"
    large_path = os.path.join(OUT, "edge", "large.txt")
    os.makedirs(os.path.dirname(large_path), exist_ok=True)
    with open(large_path, "w", encoding="utf-8", newline="") as f:
        for _ in range(20000):
            f.write(large_line)
    items.append({"id": "syn:edge-large-txt", "kind": "synthetic", "category": "edge", "format": "txt",
                  "path": "corpus/synthetic/edge/large.txt",
                  "expect": {"shouldSucceed": True, "minChars": 1000,
                             "requiredPhrases": ["大文件解析边界用例", "LARGE-EDGE-2026"]}})
    return items


def main():
    os.makedirs(OUT, exist_ok=True)
    os.makedirs(os.path.dirname(MANIFEST), exist_ok=True)
    items = []
    items += build_scanned_pdfs()
    items += build_bulk_printed_scans()
    items += build_pptx()
    items += build_docx()
    items += build_xlsx()
    items += build_csv()
    items += build_text_markdown()
    items += build_url_fixtures()
    items += build_image_fixture()
    items += build_edge_cases()
    with open(MANIFEST, "w", encoding="utf-8") as f:
        json.dump({"version": 1, "items": items}, f, ensure_ascii=False, indent=2)
    print(f"generated {len(items)} synthetic items -> {OUT}")
    print(f"manifest -> {MANIFEST}")


if __name__ == "__main__":
    main()
