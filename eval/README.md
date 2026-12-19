# 知识库评测（可复现）

评分卡与满分标准见 [`docs/quality/kb-scorecard.md`](../docs/quality/kb-scorecard.md)。

## 目录

- `tools/build_real_corpus.py`：从本机微信文件 / Downloads 分层抽样真实文档到 `eval/local/corpus/real/`（本地，不入 git）
- `tools/build_synthetic_corpus.py`：生成确定性合成语料（扫描 PDF、混合 PDF、PPTX、DOCX、XLSX、CSV、Markdown、TXT、图片、URL HTML 夹具、边界文件）
- `tools/build_parsing_manifest.py`：合并合成清单 + 真实文档独立提取器（PyMuPDF / python-docx / openpyxl / xlrd / python-pptx / antiword）生成的 gold 短语，输出 `eval/local/manifest/parsing.json`
- `tools/build_retrieval_manifest.py`：生成检索/回答 QA 清单（44 题 = 41 可答 + 3 无证据拒答，另含 10 条多轮追问改写用例）`eval/local/manifest/retrieval.json`
- `tools/build_perf_fixtures.py`：生成性能夹具（15 页文本 PDF、10 页扫描 PDF、Office 文档）
- `tools/ui_audit.py`：Playwright UI 巡检（C1–C5），输出截图到 `eval/reports/ui/`
- `tools/ui_agent_smoke.py`：Agent UI smoke（route mock）：执行过程面板、步骤展开、网页来源卡片、联网搜索开关、中断步骤状态，输出 `eval/reports/ui/agent-smoke.png`
- `agent/`：Agentic RAG 评测固定语料（`corpus/` 5 篇 Markdown）与 10 题清单（`manifest.json`：多跳/对比/汇总/跨来源 + 知识库与业务工具组合）

`eval/local/` 与 `eval/reports/` 均被 `.gitignore` 忽略，真实文档与评测报告不会进入仓库。

## 一键重跑

```bash
# 0) 准备本地语料（一次即可；真实语料依赖本机目录）
python eval/tools/build_real_corpus.py --seed 42
python eval/tools/build_synthetic_corpus.py
python eval/tools/build_parsing_manifest.py
python eval/tools/build_retrieval_manifest.py
python eval/tools/build_perf_fixtures.py

# 所有 Maven 评测都需要在已加载 .env 的同一终端内执行（图片/OCR 兜底/embedding/LLM）
set -a; source .env; set +a

# 1) 解析 + 切片（A1-A5 / B1；需要 SILICONFLOW_API_KEY）
mvn -q -Dtest=ParsingEvalTest test

# 2) 网页链接导入（A4）
mvn -q -Dtest=UrlImportEvalTest test

# 3) 检索 / 追问改写 / 回答与引用（B2-B4；-Deval.answers=true 追加回答评测）
mvn -q -Dtest=RetrievalEvalTest -Deval.answers=true test

# 4) 检索鲁棒性（B5）
mvn -q -Dtest=RobustnessEvalTest test

# 5) 文档管理 API（C1-C4）
mvn -q -Dtest=ManagementEvalTest test

# 6) 性能 / 可观测性（D1/D2/D5）与失败处理/一致性（D3/D4）
mvn -q -Dtest=PerformanceEvalTest test
mvn -q -Dtest=ReliabilityEvalTest test

# 7) UI 巡检（需前端 :8090、后端 :8080，且后端开启本地 URL 夹具访问）
#    URL_IMPORT_ALLOW_PRIVATE_HOSTS=true java -jar target/*.jar
python eval/tools/ui_audit.py
```

# 8) Agentic RAG 多跳评测（隔离 SQLite `target/kb-agent-eval.db` 与 Milvus 集合 `kb_eval_agent`）
#    使用仓库自带的 5 篇固定语料（eval/agent/corpus/）与 10 道题（eval/agent/manifest.json），
#    需要 SILICONFLOW_API_KEY；校验多跳工具调用次数、事实命中、引用映射、工具组合与延迟
mvn -q -Dtest=AgentEvalTest -Deval.agent=true test

各测试会写入 `eval/reports/<suite>.json` 与 `.md`（`parsing/chunking/url-import/retrieval/answers/management/performance/reliability/robustness/ui-audit/agent`）。
评测使用独立 SQLite 文件与独立 Milvus collection（`application-test.yml` 与测试内 properties），不会污染运行中的个人知识库数据。
注意：`PerformanceEvalTest` 的 D5 会读取最近一次 `eval/reports/parsing.json` 计算 OCR 本地路由占比，建议先跑 `ParsingEvalTest` 再跑 `PerformanceEvalTest`。
达标结果与逐项对照见 [`docs/quality/kb-scorecard.md`](../docs/quality/kb-scorecard.md)。
