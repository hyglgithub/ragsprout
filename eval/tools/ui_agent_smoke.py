#!/usr/bin/env python
"""Playwright smoke test for the agentic RAG UI (execution steps panel, web sources, 联网搜索 toggle).

Mocks /api responses via Playwright route interception, so it does not need a running
backend or an LLM API key. Only the frontend dev server is required:

    cd frontend && pnpm dev -- --port 8091
    python eval/tools/ui_agent_smoke.py

Writes a screenshot to eval/reports/ui/agent-smoke.png and exits non-zero on failure.
"""
from __future__ import annotations

import json
import os
import re
import sys
from pathlib import Path

from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parents[2]
SHOTS = ROOT / "eval" / "reports" / "ui"
SHOTS.mkdir(parents=True, exist_ok=True)
UI_BASE = os.environ.get("UI_BASE", "http://localhost:8091").rstrip("/")

CHECKS: list[tuple[str, bool, str]] = []
CONSOLE_ERRORS: list[str] = []
STREAM_REQUESTS: list[dict] = []
STREAM_CALLS = 0


def check(name: str, condition: bool, detail: str = "") -> None:
    CHECKS.append((name, bool(condition), detail))
    print(("PASS " if condition else "FAIL ") + name + (f" - {detail}" if detail else ""))


STEP_KB_ARGS = {"query": "退货政策"}
STEP_WEB_ARGS = {"query": "最新退货法规"}

HISTORY_STEPS = [
    {
        "stepIndex": 0,
        "toolCallId": "call_hist_1",
        "tool": "search_knowledge",
        "argsSummary": "退货政策",
        "args": STEP_KB_ARGS,
        "status": "success",
        "summary": "命中 1 条切片",
        "hits": 1,
        "error": None,
        "durationMs": 812,
        "reasoning": "先检索退货政策",
    },
    {
        "stepIndex": 1,
        "toolCallId": "call_hist_2",
        "tool": "web_search",
        "argsSummary": "最新退货法规",
        "args": STEP_WEB_ARGS,
        "status": "success",
        "summary": "找到 1 条网页结果",
        "hits": 1,
        "results": [
            {
                "title": "退货法规解读",
                "url": "https://example.com/law",
                "siteName": "Example",
                "date": "2026-12-18T00:00:00Z",
                "snippet": "解读内容",
                "siteIcon": None,
            }
        ],
        "error": None,
        "durationMs": 1234,
        "reasoning": None,
    },
]

HISTORY_CITATIONS = [
    {
        "index": 1,
        "source": "售后与退货政策.md",
        "sourceUrl": "/knowledge/doc-1/chunks",
        "chunkContent": "7 天内支持无理由退货",
    }
]

HISTORY_SEARCH_HITS = [
    {
        "docId": "doc-1",
        "chunkId": "c1",
        "name": "售后与退货政策.md",
        "sourceUrl": "/knowledge/doc-1/chunks",
        "chunkText": "7 天内支持无理由退货",
        "score": 0.9,
        "uploadTime": "2026-12-18 10:00:00",
    }
]


def sse(event: str, data) -> str:
    payload = data if isinstance(data, str) else json.dumps(data, ensure_ascii=False)
    return f"event:{event}\ndata:{payload}\n\n"


STREAM_BODY = "".join(
    [
        sse(
            "step",
            {
                "stepIndex": 0,
                "toolCallId": "call_live_1",
                "tool": "search_knowledge",
                "argsSummary": "退货政策",
                "args": STEP_KB_ARGS,
                "status": "running",
                "reasoning": "正在检索退货政策",
            },
        ),
        sse(
            "step",
            {
                "stepIndex": 0,
                "toolCallId": "call_live_1",
                "tool": "search_knowledge",
                "argsSummary": "退货政策",
                "args": STEP_KB_ARGS,
                "status": "success",
                "summary": "命中 1 条切片",
                "hits": 1,
                "durationMs": 420,
                "reasoning": "正在检索退货政策",
            },
        ),
        sse(
            "search",
            {"query": "退货政策", "results": HISTORY_SEARCH_HITS},
        ),
        sse("token", {"token": "根据资料[1]，支持 7 天无理由退货。"}),
        sse(
            "done",
            {
                "answer": "根据资料[1]，支持 7 天无理由退货。",
                "sessionId": "s1",
                "intent": "agent",
                "citations": HISTORY_CITATIONS,
                "steps": [
                    {
                        "stepIndex": 0,
                        "toolCallId": "call_live_1",
                        "tool": "search_knowledge",
                        "argsSummary": "退货政策",
                        "args": STEP_KB_ARGS,
                        "status": "success",
                        "summary": "命中 1 条切片",
                        "hits": 1,
                        "durationMs": 420,
                        "reasoning": "正在检索退货政策",
                    }
                ],
                "webSources": [],
            },
        ),
    ]
)


def route_handler(route) -> None:
    request = route.request
    url = request.url
    path = re.sub(r"^https?://[^/]+", "", url).split("?")[0]
    method = request.method
    if path == "/api/auth/status":
        route.fulfill(status=200, content_type="application/json",
                      body=json.dumps({"authenticated": True, "authEnabled": False}))
        return
    if path == "/api/rag/sessions" and method == "GET":
        route.fulfill(status=200, content_type="application/json", body=json.dumps({
            "sessions": [
                {
                    "sessionId": "s1",
                    "title": "测试会话",
                    "lastMessage": "退货政策是 7 天内无理由退货[1]。",
                    "lastTime": "2026-12-18 20:00:05",
                    "createdAt": "2026-12-18 20:00:00",
                    "messageCount": 2,
                    "pinned": False,
                }
            ]
        }, ensure_ascii=False))
        return
    if path == "/api/rag/sessions/s1/messages" and method == "GET":
        route.fulfill(status=200, content_type="application/json", body=json.dumps({
            "messages": [
                {"role": "user", "content": "退货政策是什么？", "timestamp": "2026-12-18 20:00:00"},
                {
                    "role": "assistant",
                    "content": "退货政策是 7 天内无理由退货[1]。",
                    "timestamp": "2026-12-18 20:00:05",
                    "citations": HISTORY_CITATIONS,
                    "searchResults": HISTORY_SEARCH_HITS,
                    "agentSteps": HISTORY_STEPS,
                },
            ]
        }, ensure_ascii=False))
        return
    if path == "/api/rag/stream" and method == "POST":
        try:
            STREAM_REQUESTS.append(json.loads(request.post_data or "{}"))
        except Exception:
            STREAM_REQUESTS.append({})
        global STREAM_CALLS
        STREAM_CALLS += 1
        if STREAM_CALLS == 1:
            body = STREAM_BODY
        elif STREAM_CALLS == 3:
            # 第三次流：正文 -> 晚到 thinking -> done(citations + webSources)，验证引用不丢失且答案在主内容区
            body = "".join(
                [
                    sse("step", {
                        "stepIndex": 0,
                        "toolCallId": "call_read_1",
                        "tool": "read_document",
                        "argsSummary": "doc-open",
                        "args": {"docId": "doc-open"},
                        "status": "success",
                        "summary": "读取 1 个切片（共 1 个）",
                        "hits": 1,
                        "hitSources": ["开放文档.md"],
                        "durationMs": 120,
                    }),
                    sse("token", {"token": "文档答案[1]内容"}),
                    sse("thinking", {"thinking": "最终思考内容"}),
                    sse("done", {
                        "answer": "文档答案[1]内容",
                        "sessionId": "s1",
                        "intent": "agent",
                        "citations": [{
                            "index": 1,
                            "source": "开放文档.md",
                            "sourceUrl": "/knowledge/doc-open/chunks",
                            "chunkContent": "文档片段",
                        }],
                        "steps": [{
                            "stepIndex": 0,
                            "toolCallId": "call_read_1",
                            "tool": "read_document",
                            "argsSummary": "doc-open",
                            "args": {"docId": "doc-open"},
                            "status": "success",
                            "summary": "读取 1 个切片（共 1 个）",
                            "hits": 1,
                            "hitSources": ["开放文档.md"],
                            "durationMs": 120,
                        }],
                        "webSources": [{
                            "title": "网页来源A",
                            "url": "https://example.com/web-a",
                            "siteName": "Example",
                            "snippet": "网页摘要",
                        }],
                    }),
                ]
            )
        else:
            # 第二次流只发出 running 步骤后断开：前端应把运行中步骤归一化为失败并显示“执行已中断”
            body = sse(
                "step",
                {
                    "stepIndex": 0,
                    "toolCallId": "call_interrupted_1",
                    "tool": "getOrderStatus",
                    "argsSummary": "ORD-1",
                    "args": {"orderId": "ORD-1"},
                    "status": "running",
                    "reasoning": "正在查询订单",
                },
            )
        route.fulfill(status=200, headers={"Content-Type": "text/event-stream; charset=utf-8"},
                      body=body)
        return
    if path.startswith("/api/rag/sessions/s1") or path.startswith("/api/rag/sessions"):
        route.fulfill(status=200, content_type="application/json", body=json.dumps({"status": "ok"}))
        return
    route.fulfill(status=200, content_type="application/json", body="{}")


def main() -> int:
    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)
        context = browser.new_context(viewport={"width": 1280, "height": 860})
        page = context.new_page()
        page.on("console", lambda msg: CONSOLE_ERRORS.append(msg.text) if msg.type == "error" else None)
        page.on("pageerror", lambda err: CONSOLE_ERRORS.append(str(err)))
        page.route("**/api/**", route_handler)
        page.goto(UI_BASE, wait_until="domcontentloaded")
        page.wait_for_timeout(1200)

        # 打开历史会话
        page.get_by_text("测试会话").first.click()
        page.get_by_text("退货政策是 7 天内无理由退货").first.wait_for(timeout=8000)

        # 1) 历史消息的执行过程默认折叠，标题显示步骤数
        header = page.get_by_text("已执行 2 步")
        check("history steps panel header visible", header.is_visible())
        check("history steps collapsed by default", not page.get_by_text("搜索知识库").first.is_visible())

        # 2) 展开步骤区，检查工具名、参数摘要、状态、耗时
        header.click()
        page.get_by_text("搜索知识库").first.wait_for(timeout=4000)
        check("step rows visible after expand", page.get_by_text("联网搜索").first.is_visible())
        check("step args summary shown", page.get_by_text("最新退货法规").first.is_visible())
        check("step summary shown", page.get_by_text("命中 1 条切片").first.is_visible())
        check("step duration shown", page.get_by_text("812ms").first.is_visible())

        # 3) 展开第一步：显示思考过程与参数 JSON
        page.get_by_text("搜索知识库").first.click()
        page.get_by_text("先检索退货政策").first.wait_for(timeout=4000)
        check("step reasoning shown", page.get_by_text("先检索退货政策").first.is_visible())
        check("step args json shown", page.locator("pre", has_text='"query": "退货政策"').first.is_visible())

        # 4) 展开第二步：显示网页结果链接
        page.get_by_text("联网搜索").first.click()
        link = page.locator('a[href="https://example.com/law"]').first
        link.wait_for(timeout=4000)
        check("step web result link shown", link.is_visible())

        # 5) 网页来源卡片分组（与知识库来源分开），可点击打开
        web_summary = page.get_by_text("网页来源 · 1")
        check("web sources summary visible", web_summary.is_visible())
        web_summary.click()
        page.get_by_text("检索结果").first.wait_for(timeout=4000)
        panel_link = page.locator('a[href="https://example.com/law"]').last
        check("web source card opens external link", panel_link.is_visible())
        web_summary.click()  # 收起面板

        # 6) 联网搜索开关存在且可切换
        toggle = page.locator('button[aria-label="联网搜索"]').first
        check("web search toggle visible", toggle.is_visible())
        check("web search toggle off by default", toggle.get_attribute("aria-pressed") in ("false", None))
        toggle.click()
        check("web search toggle turns on", toggle.get_attribute("aria-pressed") == "true")

        # 7) 发送消息，验证 step SSE 渲染与完成后自动折叠
        textarea = page.locator("textarea").first
        textarea.fill("退货政策是什么？")
        textarea.press("Enter")
        page.get_by_text("根据资料").first.wait_for(timeout=8000)
        stream_header = page.get_by_text("已执行 1 步").first
        stream_header.wait_for(timeout=8000)
        page.get_by_text("支持 7 天无理由退货").first.wait_for(timeout=8000)
        page.wait_for_timeout(400)
        check("streamed answer rendered", page.get_by_text("支持 7 天无理由退货").first.is_visible())
        stream_panel = stream_header.locator("xpath=..")
        check("streamed steps auto-collapsed after completion",
              stream_panel.get_by_text("搜索知识库").count() == 0,
              f"row count={stream_panel.get_by_text('搜索知识库').count()}")
        check("stream request enabled web search toggle",
              bool(STREAM_REQUESTS) and STREAM_REQUESTS[-1].get("search") is True,
              str(STREAM_REQUESTS[-1].get("search") if STREAM_REQUESTS else "no request"))
        check("stream request did not send thinking by default",
              bool(STREAM_REQUESTS) and STREAM_REQUESTS[-1].get("thinking") is False,
              str(STREAM_REQUESTS[-1].get("thinking") if STREAM_REQUESTS else "no request"))

        # 8) 流中断：running 步骤不得停留在“进行中”，面板应显示“执行已中断”且步骤为失败
        textarea.fill("帮我查一下订单 ORD-1")
        textarea.press("Enter")
        interrupted_header = page.get_by_text("执行已中断").first
        interrupted_header.wait_for(timeout=8000)
        page.wait_for_timeout(300)
        check("interrupted panel header visible", interrupted_header.is_visible())
        interrupted_header.click()
        page.wait_for_timeout(200)
        interrupted_panel = interrupted_header.locator("xpath=../..")
        check("interrupted running step normalized to failed",
              interrupted_panel.get_by_text("失败").count() > 0,
              f"failed rows={interrupted_panel.get_by_text('失败').count()}")
        check("interrupted step not stuck running",
              interrupted_panel.get_by_text("进行中").count() == 0,
              f"running rows={interrupted_panel.get_by_text('进行中').count()}")

        # 9) 晚到 thinking + done(citations/webSources)：引用角标/来源卡片与主回答渲染不丢失
        textarea.fill("请根据开放文档回答")
        textarea.press("Enter")
        page.get_by_text("文档答案").first.wait_for(timeout=8000)
        page.wait_for_timeout(600)
        check("late thinking keeps answer as main markdown",
              page.locator(".ds-assistant-message-main-content", has_text="文档答案").count() > 0)
        check("late thinking keeps citation superscript",
              page.locator(".ds-markdown-cite").count() > 0)
        check("late thinking keeps web source summary",
              page.get_by_text("网页来源 · 1").count() >= 1)

        page.screenshot(path=str(SHOTS / "agent-smoke.png"), full_page=False)
        check("no console errors", not CONSOLE_ERRORS, "; ".join(CONSOLE_ERRORS[:3]))
        browser.close()

    failed = [c for c in CHECKS if not c[1]]
    print(f"\n{len(CHECKS) - len(failed)}/{len(CHECKS)} checks passed")
    return 0 if not failed else 1


if __name__ == "__main__":
    sys.exit(main())
