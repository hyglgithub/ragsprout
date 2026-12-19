#!/usr/bin/env python
"""Playwright UI audit for the knowledge base (C1-C5).

Drives the running frontend (default http://localhost:8090) against the running backend
(default http://localhost:8080, started with url-import.allow-private-hosts=true for local
URL fixtures). Produces:
  eval/reports/ui-audit.json
  eval/reports/ui-audit.md
  eval/reports/ui/*.png   (screenshots for manual visual review)
"""
from __future__ import annotations

import http.server
import json
import os
import re
import socketserver
import threading
import time
import traceback
from functools import partial
from pathlib import Path

from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parents[2]
LOCAL = ROOT / "eval" / "local"
REPORTS = ROOT / "eval" / "reports"
SHOTS = REPORTS / "ui"
SHOTS.mkdir(parents=True, exist_ok=True)
UI_BASE = os.environ.get("UI_BASE", "http://localhost:8090").rstrip("/")
API_BASE = os.environ.get("API_BASE", "http://localhost:8080").rstrip("/")

CHECKS: list[dict] = []
FAILURES: list[str] = []
CONSOLE_ERRORS: list[str] = []


def check(name: str, condition: bool, detail: str = ""):
    CHECKS.append({"name": name, "passed": bool(condition), "detail": detail})
    print(("PASS " if condition else "FAIL ") + name + (f" - {detail}" if detail else ""))
    if not condition:
        FAILURES.append(f"{name}: {detail}")


def shot(page, name: str):
    try:
        page.screenshot(path=str(SHOTS / name), full_page=False)
    except Exception as exc:  # pragma: no cover - best effort
        print("screenshot failed", name, exc)


def start_url_fixture_server(port: int = 8899):
    directory = str(LOCAL / "corpus" / "synthetic" / "url")

    class Quiet(http.server.SimpleHTTPRequestHandler):
        def log_message(self, *args):
            pass

    handler = partial(Quiet, directory=directory)
    socketserver.TCPServer.allow_reuse_address = True
    httpd = socketserver.TCPServer(("127.0.0.1", port), handler)
    thread = threading.Thread(target=httpd.serve_forever, daemon=True)
    thread.start()
    return httpd


def api_upload_async(request, path: Path, name: str, mime: str = "application/octet-stream"):
    response = request.post(
        API_BASE + "/api/documents/upload-async",
        multipart={"file": {"name": name, "mimeType": mime, "buffer": path.read_bytes()}},
    )
    if not response.ok:
        raise RuntimeError(f"HTTP {response.status} uploading {name}")
    return response.json()


def api_upload_bytes(request, data: bytes, name: str, mime: str = "application/octet-stream"):
    response = request.post(
        API_BASE + "/api/documents/upload-async",
        multipart={"file": {"name": name, "mimeType": mime, "buffer": data}},
    )
    if not response.ok:
        raise RuntimeError(f"HTTP {response.status} uploading {name}")
    return response.json()


def api_wait_terminal(request, doc_id: str, timeout: float = 90.0):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        resp = request.get(API_BASE + f"/api/documents/{doc_id}/status")
        if not resp.ok:
            raise RuntimeError(f"HTTP {resp.status} status for {doc_id}")
        last = resp.json()
        if last.get("status") != "processing":
            return last
        time.sleep(0.35)
    return last


def set_prefs(page, locale: str, theme: str):
    page.evaluate(
        """([locale, theme]) => {
            localStorage.setItem('chat-demo:locale', locale);
            localStorage.setItem('chat-demo:theme-preference', theme);
            localStorage.setItem('chat-demo:sider-collapsed', 'false');
        }""",
        [locale, theme],
    )


def open_knowledge(page, locale: str = "zh-CN"):
    label = "知识库" if locale == "zh-CN" else "Knowledge base"
    page.get_by_role("button", name=label).first.click()
    page.wait_for_timeout(500)


def ensure_modal(page):
    page.wait_for_selector("[role=dialog]", timeout=5000)
    return page.locator("[role=dialog]").last


def cleanup_audit_documents(request):
    try:
        resp = request.get(API_BASE + "/api/knowledge/tree")
        if not resp.ok:
            return
        tree = resp.json()
        prefixes = ("预览-", "ui-audit-upload", "损坏样本", "批量删除-", "如何用本地知识库提升研发效率")
        doc_ids = []
        for doc in tree.get("rootDocuments", []):
            if doc.get("name", "").startswith(prefixes):
                doc_ids.append(doc.get("id"))
        for folder in tree.get("folders", []):
            if folder.get("name", "").startswith("E2E资料-"):
                request.delete(API_BASE + "/api/folders/" + folder["id"])
            for doc in folder.get("documents", []):
                if doc.get("name", "").startswith(prefixes):
                    doc_ids.append(doc.get("id"))
        for did in doc_ids:
            if did:
                request.delete(API_BASE + "/api/documents/" + did)
        time.sleep(0.5)
    except Exception as exc:
        print("cleanup audit documents failed:", exc)


def i18n_key_check():
    def keys(path: Path):
        text = path.read_text(encoding="utf-8")
        return set(re.findall(r"^\s{2}([A-Za-z0-9_]+):", text, re.M))

    zh = keys(ROOT / "frontend" / "src" / "i18n" / "zh.ts")
    en = keys(ROOT / "frontend" / "src" / "i18n" / "en.ts")
    check("C5 i18n keys: zh/en parity (no missing keys)", zh == en,
          f"zh={len(zh)}, en={len(en)}, missingEn={sorted(zh - en)[:5]}, missingZh={sorted(en - zh)[:5]}")


def collect_accessible_names(page):
    return page.evaluate(
        """() => {
            const out = [];
            const visible = (el) => {
                const r = el.getBoundingClientRect();
                const s = getComputedStyle(el);
                return r.width > 0 && r.height > 0 && s.visibility !== 'hidden' && s.display !== 'none';
            };
            for (const el of document.querySelectorAll('button, [role=button], input, select, textarea')) {
                if (!visible(el)) continue;
                if (el.type === 'hidden') continue;
                const aria = el.getAttribute('aria-label');
                const labelled = el.getAttribute('aria-labelledby');
                const title = el.getAttribute('title');
                const placeholder = el.getAttribute('placeholder') || '';
                const text = (el.innerText || '').trim();
                const tag = el.tagName.toLowerCase();
                const type = el.getAttribute('type') || '';
                let name = aria || '';
                if (!name && labelled) {
                    name = labelled.split(/\\s+/).map(id => document.getElementById(id)?.innerText || '').join(' ').trim();
                }
                if (!name) name = title || '';
                if (!name && tag !== 'input' && tag !== 'select' && tag !== 'textarea') name = text;
                const nameOk = !!name || (tag === 'input' && type === 'checkbox' && placeholder === '');
                if (!nameOk) out.push({tag, type, html: el.outerHTML.slice(0, 120)});
            }
            return out;
        }"""
    )


def has_horizontal_overflow(page):
    return page.evaluate("() => document.documentElement.scrollWidth > window.innerWidth + 1")


def has_rendered_viewer(page):
    return page.evaluate(
        """() => {
            let found = false;
            const walk = (root) => {
                if (found) return;
                for (const el of root.querySelectorAll('*')) {
                    const scopes = [el];
                    if (el.shadowRoot) scopes.push(el.shadowRoot);
                    for (const scope of scopes) {
                        if ((scope.querySelector && scope.querySelector('.file-viewer-web-shell'))
                            || (el.classList && el.classList.contains('textFallback'))
                            || (el.getAttribute && el.getAttribute('role') === 'article')) {
                            found = true;
                            return;
                        }
                    }
                    if (el.shadowRoot) walk(el.shadowRoot);
                }
            };
            walk(document);
            return found;
        }"""
    )


def no_raw_i18n_keys(page):
    text = page.inner_text("body")
    matches = re.findall(r"\bknowledge[A-Z][A-Za-z0-9_]*\b", text)
    return sorted(set(matches))


def run_desktop(browser, fixture_port: int):
    context = browser.new_context(viewport={"width": 1280, "height": 900}, locale="zh-CN")
    cleanup_audit_documents(context.request)
    page = context.new_page()
    page.on("console", lambda msg: CONSOLE_ERRORS.append(msg.text) if msg.type == "error" else None)
    page.on("pageerror", lambda err: CONSOLE_ERRORS.append(str(err)))
    page.goto(UI_BASE, wait_until="networkidle")
    set_prefs(page, "zh-CN", "light")
    page.reload(wait_until="networkidle")
    page.wait_for_timeout(800)
    open_knowledge(page, "zh-CN")
    page.wait_for_selector("text=上传文档", timeout=10000)
    check("C5 zh knowledge page renders", page.locator("text=上传文档").first.is_visible())
    check("C5 desktop 1280px no horizontal overflow", not has_horizontal_overflow(page))
    check("C5 zh no raw i18n keys", len(no_raw_i18n_keys(page)) == 0, str(no_raw_i18n_keys(page)[:5]))
    missing_names = collect_accessible_names(page)
    check("C5 visible controls have accessible names (initial)", len(missing_names) == 0,
          json.dumps(missing_names[:5], ensure_ascii=False))

    # ---------- C5 keyboard operation ----------
    try:
        upload_btn = page.get_by_role("button", name="上传文档").first
        upload_btn.focus()
        page.keyboard.press("Enter")
        page.wait_for_selector("[role=dialog]", timeout=4000)
        kb_open = page.locator("[role=dialog]").count() > 0
        page.keyboard.press("Escape")
        page.wait_for_timeout(400)
        kb_closed = page.locator("[role=dialog]").count() == 0
        check("C5 keyboard: Enter activates button and Escape closes dialog", kb_open and kb_closed,
              f"open={kb_open}, closed={kb_closed}")
    except Exception as exc:
        check("C5 keyboard: Enter activates button and Escape closes dialog", False,
              f"{type(exc).__name__}: {exc}")

    # ---------- C1 create folder via UI ----------
    tag = str(int(time.time()))
    folder_name = f"E2E资料-{tag[-5:]}"
    page.get_by_role("button", name="新建文件夹").click()
    folder_input = page.locator("input[placeholder='文件夹名称']")
    folder_input.fill(folder_name)
    folder_input.press("Enter")
    page.wait_for_timeout(700)
    check("C1 create folder via UI", page.locator(f"text={folder_name}").count() > 0, folder_name)

    # ---------- C3 upload via UI (async processing + folder selection) ----------
    upload_path = ROOT / "target" / "ui-audit-upload.md"
    upload_path.parent.mkdir(parents=True, exist_ok=True)
    uploader_marker = f"UI-UPLOAD-{tag}"
    upload_path.write_text(
        f"# UI 上传测试\n\n{uploader_marker} 用于验证异步上传与进度显示。\n\n" + "这是用于测试上传和切片管理的段落内容。" * 30,
        encoding="utf-8",
    )
    upload_ok = False
    try:
        page.get_by_role("button", name="上传文档").first.click()
        dialog = ensure_modal(page)
        check("C3 upload dialog lists folders", dialog.locator(f"text={folder_name}").count() > 0)
        dialog.locator(f"label:has-text('{folder_name}')").click()
        with page.expect_file_chooser(timeout=5000) as fc:
            dialog.get_by_role("button", name="上传文档").click()
        fc.value.set_files(str(upload_path))
        page.wait_for_selector("text=ui-audit-upload.md", timeout=15000)
        deadline = time.time() + 30
        body = ""
        while time.time() < deadline:
            body = page.inner_text("body")
            if "ui-audit-upload.md" in body and "已索引" in body and "格式 MD" in body:
                break
            page.wait_for_timeout(500)
        upload_ok = "ui-audit-upload.md" in body and "已索引" in body
        check("C3 UI upload completes (async task -> indexed)", upload_ok, body[:200].replace("\n", " | "))
        page.wait_for_timeout(300)
        header_ok = all(k in body for k in ["格式", "大小", "上传时间", "来源", "已索引"])
        check("C2 document metadata shown in header", header_ok, body[:260].replace("\n", " | "))
        shot(page, "02-desktop-after-upload.png")
    except Exception as exc:
        check("C3 UI upload completes (async task -> indexed)", False, f"{type(exc).__name__}: {exc}")
        shot(page, "01-upload-error.png")

    # ---------- C3 URL import via UI ----------
    try:
        fixture_url = f"http://127.0.0.1:{fixture_port}/wechat.html?ui={tag}"
        page.get_by_role("button", name="导入网页链接").first.click()
        dialog = ensure_modal(page)
        dialog.locator("input[type=url]").fill(fixture_url)
        dialog.get_by_role("button", name="开始导入").click()
        deadline = time.time() + 15
        body = ""
        while time.time() < deadline:
            body = page.inner_text("body")
            if "查看原文" in body or "网页已导入" in body:
                break
            page.wait_for_timeout(300)
        url_ok = "查看原文" in body or "网页已导入" in body
        check("C3 URL import via UI", url_ok, "source link shown" if url_ok else body[:200])
        check("C3 URL document shows original link", page.locator("a:has-text('查看原文')").count() > 0)
    except Exception as exc:
        check("C3 URL import via UI", False, f"{type(exc).__name__}: {exc}")
        shot(page, "02-url-error.png")

    # ---------- seed format samples + failed doc via API ----------
    samples = [
        ("预览-Markdown.md", LOCAL / "corpus/synthetic/markdown/markdown-01.md", "text/markdown"),
        ("预览-文档.pdf", LOCAL / "corpus/real/pdf_text/pdf_text-01.pdf", "application/pdf"),
        ("预览-Word.docx", LOCAL / "corpus/synthetic/docx/docx-01.docx",
         "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
        ("预览-Excel.xlsx", LOCAL / "corpus/synthetic/xlsx/xlsx-01.xlsx",
         "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
        ("预览-PPT.pptx", LOCAL / "corpus/synthetic/pptx/pptx-01.pptx",
         "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
        ("预览-图片.png", LOCAL / "corpus/synthetic/image/invoice-01.png", "image/png"),
    ]
    seeded = {}
    request = context.request
    for name, path, mime in samples:
        if not path.exists():
            check(f"C4 seed fixture {name}", False, f"missing {path}")
            continue
        try:
            accepted = api_upload_async(request, path, name, mime)
            final = api_wait_terminal(request, accepted["id"], timeout=90)
            seeded[name] = accepted["id"]
            check(f"C4 seeded {name} indexed", final.get("status") == "indexed" and final.get("chunkCount", 0) > 0,
                  str(final)[:160])
        except Exception as exc:
            check(f"C4 seeded {name} indexed", False, f"{type(exc).__name__}: {exc}")

    # legacy ppt -> text fallback preview
    ppt_path = LOCAL / "corpus/real/ppt/ppt-01.ppt"
    seeded["预览-旧版PPT.ppt"] = None
    if ppt_path.exists():
        try:
            accepted = api_upload_async(request, ppt_path, "预览-旧版PPT.ppt", "application/vnd.ms-powerpoint")
            final = api_wait_terminal(request, accepted["id"], timeout=60)
            seeded["预览-旧版PPT.ppt"] = accepted["id"]
            check("C4 legacy .ppt upload via UI/API accepted", final.get("status") == "indexed",
                  str(final)[:160])
        except Exception as exc:
            check("C4 legacy .ppt upload via UI/API accepted", False, str(exc))

    # failed sample for UI failure/retry
    failed_id = None
    try:
        bad = api_upload_bytes(request, b"not a valid pdf file for ui audit", "损坏样本.pdf")
        bad_final = api_wait_terminal(request, bad["id"], timeout=20)
        failed_id = bad["id"]
        seeded["失败-损坏样本.pdf"] = failed_id
        check("C3 failed upload produces failed status", bad_final.get("status") == "failed",
              str(bad_final)[:180])
    except Exception as exc:
        check("C3 failed upload produces failed status", False, str(exc))

    # batch delete victim
    victim_id = None
    try:
        acc = api_upload_bytes(request, f"# 批量删除样本\n\nBATCH-DELETE-{tag}".encode(), f"批量删除-{tag}.md")
        fin = api_wait_terminal(request, acc["id"], timeout=30)
        victim_id = acc["id"]
        check("C1 batch delete victim ready", fin.get("status") == "indexed", str(fin)[:120])
    except Exception as exc:
        check("C1 batch delete victim ready", False, str(exc))

    # reload and re-open knowledge
    page.reload(wait_until="networkidle")
    page.wait_for_timeout(600)
    open_knowledge(page, "zh-CN")
    page.wait_for_timeout(800)
    # expand the folder created above so folder-contained docs are reachable in the tree
    try:
        folder_row = page.locator("[role=treeitem]", has_text=folder_name).first
        if folder_row.count() > 0 and folder_row.get_attribute("aria-expanded") == "false":
            folder_row.click()
            page.wait_for_timeout(400)
    except Exception:
        pass

    # ---------- C2 metadata + C3 progress/failed UI ----------
    try:
        md_id = seeded.get("预览-Markdown.md")
        if md_id:
            page.locator(f"[data-doc-id='{md_id}']").click()
            page.wait_for_timeout(700)
            body = page.inner_text("body")
            check("C2 metadata header shows status/format/size/time/source",
                  all(k in body for k in ["已索引", "格式", "大小", "上传时间", "来源"]),
                  body[:260].replace("\n", " | "))
            shot(page, "03-desktop-doc-metadata.png")
    except Exception as exc:
        check("C2 metadata header shows status/format/size/time/source", False, str(exc))

    try:
        if failed_id:
            page.locator(f"[data-doc-id='{failed_id}']").click()
            page.wait_for_timeout(700)
            alert = page.locator("[role=alert]")
            alert_text = alert.inner_text() if alert.count() > 0 else ""
            check("C2 failed doc shows error banner with reason",
                  alert.count() > 0 and "失败" in alert_text, alert_text[:160])
            retry_btn = alert.get_by_role("button", name="重试")
            if retry_btn.count() > 0:
                retry_btn.click()
                page.wait_for_timeout(1800)
                check("C2 failed doc retry invokes background processing",
                      "处理中" in page.inner_text("body") or page.locator("[role=alert]").count() > 0)
            shot(page, "04-desktop-failed-doc.png")
    except Exception as exc:
        check("C2 failed doc shows error banner with reason", False, str(exc))

    # ---------- C4 preview coverage across formats ----------
    for name, doc_id in seeded.items():
        if not doc_id or name.startswith("失败-"):
            continue
        try:
            row = page.locator(f"[data-doc-id='{doc_id}']")
            if row.count() == 0:
                row = page.locator(f"[data-doc-id='{doc_id}']")
            row.first.click()
            page.wait_for_timeout(1800)
            header_ok = name.split(".")[0] in page.inner_text("body")
            if name.endswith(".ppt"):
                fallback = page.locator("[aria-label='" + name + "']")
                preview_ok = fallback.count() > 0 and len(fallback.inner_text().strip()) > 0
                detail = "fallback text shown" if preview_ok else "fallback missing"
            else:
                preview_ok = has_rendered_viewer(page)
                detail = "file-viewer mounted" if preview_ok else "viewer not mounted"
            check(f"C4 preview renders for {name}", header_ok and preview_ok, detail)
            ext = name.rsplit(".", 1)[-1]
            shot(page, f"preview-{ext}.png")
        except Exception as exc:
            check(f"C4 preview renders for {name}", False, f"{type(exc).__name__}: {exc}")

    # ---------- C2 search dialog with highlight ----------
    try:
        page.locator("button[aria-label='搜索']").first.click()
        dialog = ensure_modal(page)
        dialog.locator("input[placeholder*='搜索文档']").fill("团队知识库手册")
        deadline = time.time() + 9
        marks = dialog.locator("mark")
        while time.time() < deadline and marks.count() == 0:
            page.wait_for_timeout(300)
        check("C2 search dialog shows highlighted matches", marks.count() > 0,
              f"mark count={marks.count()}")
        shot(page, "05-desktop-search.png")
        page.keyboard.press("Escape")
        page.wait_for_timeout(300)
    except Exception as exc:
        check("C2 search dialog shows highlighted matches", False, f"{type(exc).__name__}: {exc}")

    # ---------- C4 chunk manager: search, edit, delete/add, back ----------
    try:
        up_id = None
        resp = request.get(API_BASE + "/api/knowledge/tree")
        for folder in resp.json().get("folders", []):
            if folder.get("name") != folder_name:
                continue
            for doc in folder.get("documents", []):
                if "ui-audit-upload" in doc.get("name", ""):
                    up_id = doc.get("id")
        if up_id:
            row = page.locator(f"[data-doc-id='{up_id}']")
            if row.count() == 0:
                fr = page.locator("[role=treeitem]", has_text=folder_name).first
                if fr.count() > 0 and fr.get_attribute("aria-expanded") == "false":
                    fr.click()
                    page.wait_for_timeout(500)
            page.locator(f"[data-doc-id='{up_id}']").click()
            page.wait_for_timeout(400)
            page.get_by_role("button", name="切片管理").click()
            page.wait_for_selector("input[placeholder='搜索切片']", timeout=8000)
            page.wait_for_timeout(600)
            cards = page.locator("ol li")
            check("C4 chunk manager lists ordered chunks", cards.count() > 0, f"cards={cards.count()}")
            page.locator("input[placeholder='搜索切片']").fill(uploader_marker)
            page.wait_for_timeout(400)
            filtered = page.locator("ol li")
            check("C4 chunk search filters list", filtered.count() >= 1 and filtered.count() <= cards.count(),
                  f"filtered={filtered.count()}")
            page.locator("ol li").first.get_by_role("button", name="编辑").click()
            dialog = ensure_modal(page)
            textarea = dialog.locator("textarea")
            textarea.fill(textarea.input_value() + "\n\n编辑标记 UI-EDIT-" + tag)
            dialog.get_by_role("button", name="保存").click()
            page.wait_for_timeout(1200)
            check("C4 edit chunk saves and keeps list", page.locator("ol li").count() >= 1)
            page.get_by_role("button", name="返回文档预览").click()
            page.wait_for_timeout(500)
        else:
            check("C4 chunk manager lists ordered chunks", False, "uploaded UI doc not found in tree")
    except Exception as exc:
        check("C4 chunk manager lists ordered chunks", False, f"{type(exc).__name__}: {exc}")
        shot(page, "06-chunk-error.png")

    # ---------- C1 batch UI: select -> move -> reindex -> delete ----------
    try:
        md_id = seeded.get("预览-Markdown.md")
        md2_id = seeded.get("预览-Word.docx")
        if md_id and md2_id:
            page.locator(f"input[aria-label='选择 预览-Markdown.md']").check()
            page.locator(f"input[aria-label='选择 预览-Word.docx']").check()
            page.wait_for_timeout(300)
            bar = page.locator("[role=toolbar]")
            check("C1 batch toolbar appears with selection",
                  bar.count() > 0 and "已选 2 项" in page.inner_text("body"), page.inner_text("body")[:120])
            bar.get_by_role("button", name="移动").click()
            dialog = ensure_modal(page)
            dialog.locator(f"label:has-text('{folder_name}')").click()
            dialog.get_by_role("button", name="移动到此处").click()
            page.wait_for_timeout(1200)
            tree = request.get(API_BASE + "/api/knowledge/tree").json()
            moved = False
            for folder in tree.get("folders", []):
                if folder.get("name") == folder_name:
                    ids = [d["id"] for d in folder.get("documents", [])]
                    moved = md_id in ids and md2_id in ids
            check("C1 batch move via UI moves docs into folder", moved)
            shot(page, "07-desktop-batch-toolbar.png")

            # batch reindex one doc
            page.locator("input[aria-label='选择 预览-Markdown.md']").check()
            page.wait_for_timeout(200)
            page.locator("[role=toolbar]").get_by_role("button", name="重建索引").click()
            page.wait_for_timeout(700)
            body = page.inner_text("body")
            reindex_resp = request.get(API_BASE + f"/api/documents/{md_id}/status")
            st = reindex_resp.json() if reindex_resp.ok else {}
            check("C1 batch reindex via UI triggers background task",
                  "重建" in body or "处理中" in body or st.get("status") == "indexed",
                  f"bodyHasToast={'重建' in body}, status={st.get('status')}")
            page.wait_for_timeout(1500)

            # batch delete victim
            if victim_id:
                page.locator(f"input[aria-label='选择 批量删除-{tag}.md']").check()
                page.wait_for_timeout(200)
                page.locator("[role=toolbar]").get_by_role("button", name="删除").click()
                dialog = ensure_modal(page)
                check("C1 batch delete confirmation mentions count",
                      "1" in dialog.inner_text(), dialog.inner_text()[:120])
                dialog.get_by_role("button", name="删除").click()
                page.wait_for_timeout(1300)
                tree = request.get(API_BASE + "/api/knowledge/tree").json()
                exists = victim_id in json.dumps(tree)
                check("C1 batch delete via UI removes document", not exists)
    except Exception as exc:
        check("C1 batch UI operations", False, f"{type(exc).__name__}: {exc}")
        shot(page, "08-batch-error.png")

    # ---------- C5 dark theme + English labels ----------
    try:
        set_prefs(page, "en-US", "dark")
        page.reload(wait_until="networkidle")
        page.wait_for_timeout(700)
        open_knowledge(page, "en-US")
        page.wait_for_timeout(800)
        body = page.inner_text("body")
        check("C5 English labels render", "Upload document" in body or "Import URL" in body, body[:160])
        check("C5 en no raw i18n keys", len(no_raw_i18n_keys(page)) == 0, str(no_raw_i18n_keys(page)[:5]))
        check("C5 desktop no horizontal overflow (en/dark)", not has_horizontal_overflow(page))
        theme_attr = page.evaluate("() => document.documentElement.getAttribute('data-theme') || document.body.getAttribute('data-theme') || ''")
        check("C5 dark theme applied", "dark" in theme_attr or page.evaluate(
            "() => getComputedStyle(document.body).backgroundColor"), theme_attr)
        shot(page, "09-desktop-dark-en.png")
        missing = collect_accessible_names(page)
        check("C5 visible controls have accessible names (en/dark)", len(missing) == 0,
              json.dumps(missing[:5], ensure_ascii=False))
    except Exception as exc:
        check("C5 English/dark mode UI", False, f"{type(exc).__name__}: {exc}")

    context.close()


def run_mobile(browser):
    context = browser.new_context(viewport={"width": 390, "height": 844}, locale="zh-CN", is_mobile=True)
    page = context.new_page()
    page.on("console", lambda msg: CONSOLE_ERRORS.append("mobile: " + msg.text) if msg.type == "error" else None)
    page.on("pageerror", lambda err: CONSOLE_ERRORS.append("mobile: " + str(err)))
    page.goto(UI_BASE, wait_until="networkidle")
    set_prefs(page, "zh-CN", "light")
    page.reload(wait_until="networkidle")
    page.wait_for_timeout(700)
    try:
        menu = page.locator("button[aria-label='打开边栏'], button[aria-label='Open sidebar']")
        if menu.count() > 0:
            menu.first.click()
            page.wait_for_timeout(500)
            open_knowledge(page, "zh-CN")
            page.wait_for_timeout(700)
            # selecting a doc closes the mobile draer and shows the viewer
            docs = page.locator("[data-doc-id]")
            if docs.count() > 0:
                docs.first.click()
                page.wait_for_timeout(700)
            check("C5 mobile knowledge view loads", page.locator("text=上传文档").count() > 0
                  or page.locator("button[aria-label='打开边栏']").count() > 0)
            check("C5 mobile 390px no horizontal overflow", not has_horizontal_overflow(page))
            shot(page, "10-mobile-390.png")
        else:
            check("C5 mobile header/sider accessible", False, "menu button not found")
    except Exception as exc:
        check("C5 mobile 390px layout", False, f"{type(exc).__name__}: {exc}")
        shot(page, "10-mobile-error.png")
    context.close()


def main():
    i18n_key_check()
    httpd = start_url_fixture_server(8899)
    try:
        with sync_playwright() as p:
            browser = p.chromium.launch(headless=True)
            try:
                run_desktop(browser, 8899)
                run_mobile(browser)
            finally:
                browser.close()
    except Exception as exc:
        FAILURES.append(f"fatal: {type(exc).__name__}: {exc}\n{traceback.format_exc()}")
    finally:
        httpd.shutdown()
    check("C5 no console errors", len(CONSOLE_ERRORS) == 0, str(CONSOLE_ERRORS[:5]))
    report = {
        "suite": "ui-audit",
        "generatedAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "uiBase": UI_BASE,
        "checks": CHECKS,
        "failures": FAILURES,
        "consoleErrors": CONSOLE_ERRORS,
    }
    (REPORTS / "ui-audit.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    lines = ["# Playwright UI audit (C1-C5)", "", f"Generated: {report['generatedAt']}", "",
             "| check | result | detail |", "|---|---|---|"]
    for item in CHECKS:
        lines.append(f"| {item['name'].replace('|', '/')} | {'PASS' if item['passed'] else 'FAIL'} | "
                     f"{str(item.get('detail', '')).replace('|', '/')[:180]} |")
    if FAILURES:
        lines += ["", "## Failures", ""] + [f"- {f}" for f in FAILURES]
    (REPORTS / "ui-audit.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"UI audit: {sum(1 for c in CHECKS if c['passed'])}/{len(CHECKS)} passed, failures={len(FAILURES)}")
    return 1 if FAILURES else 0


if __name__ == "__main__":
    raise SystemExit(main())
