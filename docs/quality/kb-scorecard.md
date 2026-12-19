# 文档库 100 分评分卡与达标报告

> 目标：以 ima / NotebookLM 类个人知识库应用为对标，持续迭代 RagSprout 文档库的解析、切片与检索、
> 文档管理和性能稳定性，建立可复现的量化评测体系；**四维评分卡总分 100/100（全部细项满分）即视为达成**。
>
> 版本：v1.1（2026-12-18，达标验证版）  
> 结论：**100 / 100**——A、B、C、D 四维各 25 分，全部细项达到下方“满分标准”；证据为 `eval/reports/` 下最新一次可复现评测结果
> （`eval/local/` 与 `eval/reports/` 均被 gitignore，真实文档与评测报告不入仓）。
>
> 判定：每个细项达到“满分标准”才计入该项权重；任一细项未达满分则总分不是 100。
> 评测报告同时保留明细与残余问题，便于复核与回归。

## 1. 范围与约束

**纳入**

- 新增来源与格式：扫描版 PDF OCR、PPT/PPTX、网页链接导入（单篇 URL 提取为主）
- 解析质量与切片/检索质量提升
- 文档管理体验（导入闭环、组织、搜索、切片、预览、可用性）
- 性能与稳定性（异步任务、进度、失败重试、一致性、耗时预算、资源与可观测性）

**不纳入本轮**：音视频转写；多人协作与权限体系。

**技术约束**

- 前后端均可改；重依赖谨慎（仅使用已有 Tika/POI/PDFBox 与系统能力，OCR 以 Windows 内置 OCR 为主、SiliconFlow 视觉模型兜底）。
- 扫描 PDF / 图片 OCR 路线：**本地为主 + 视觉模型兜底**。
- 本地知识库数据可重置，不要求兼容历史本地数据；评测语料与报告可复现。
- 真实文档只存放在不入 git 的 `eval/local/` 目录，仓库只保存脚本、清单和指标结果。

## 2. 评测资产

| 资产 | 位置 | 说明 |
|---|---|---|
| 真实文档语料 | `eval/local/corpus/real/`（gitignored） | 从本机微信文件（`D:\WeChat Files`）、`E:\Download` 及其他目录分层抽样、SHA-256 去重；解析清单使用 55 份 |
| 合成语料 | `eval/local/corpus/synthetic/`（由脚本生成） | 扫描 PDF/混合 PDF、PPTX、DOCX、XLSX、CSV、Markdown、TXT、图片、URL HTML 夹具、损坏/空/加密/错扩展名/大文件边界 |
| 评测清单 | `eval/local/manifest/{parsing,retrieval,...}.json` | 解析清单 89 项（55 真实 + 34 合成/边界；其中解析/边界 84 项由 `ParsingEvalTest` 覆盖，URL 5 项由 `UrlImportEvalTest` 覆盖）；检索清单 21 文档、44 题（41 可答 + 3 无证据拒答）、10 条多轮追问 |
| 评测脚本 | `src/test/java/com/ragsprout/agent/eval/*`、`eval/tools/*.py` | Java 测试驱动真实服务；Playwright 巡检 UI；输出 JSON/Markdown 报告 |
| 报告 | `eval/reports/`（gitignored） | `parsing/chunking/url-import/retrieval/answers/management/performance/reliability/robustness/ui-audit` 最新运行覆盖 |
| 语料构建 | `build_real_corpus.py`、`build_synthetic_corpus.py`、`build_parsing_manifest.py`、`build_retrieval_manifest.py`、`build_perf_fixtures.py`、`ui_audit.py` | 固定随机种子/夹具可重复；运行方式见 `eval/README.md` |

**运行方式**

```bash
# 1) 采样/生成语料与清单（一次即可，本机可重复）
python eval/tools/build_real_corpus.py --seed 42
python eval/tools/build_synthetic_corpus.py
python eval/tools/build_parsing_manifest.py
python eval/tools/build_retrieval_manifest.py
python eval/tools/build_perf_fixtures.py

# 2) 同一终端加载 API Key 后运行各套件（需要 SILICONFLOW_API_KEY）
set -a; source .env; set +a
mvn -q -o -Dtest=ParsingEvalTest test
mvn -q -o -Dtest=UrlImportEvalTest test
mvn -q -o -Dtest=RetrievalEvalTest -Deval.answers=true test
mvn -q -o -Dtest=RobustnessEvalTest test
mvn -q -o -Dtest=ManagementEvalTest test
mvn -q -o -Dtest=PerformanceEvalTest test       # D5 读取 parsing.json 的 OCR 路由统计
mvn -q -o -Dtest=ReliabilityEvalTest test
python eval/tools/ui_audit.py                    # 前端 :8090、后端 :8080
```

## 3. 评分卡与达标结果（四维 × 25 分 = 100 分）

### A. 解析与格式覆盖（25 / 25）

| 编号 | 细项 | 分值 | 满分标准 | 实测证据（`eval/reports/`） | 判定 |
|---|---|---|---|---|---|
| A1 | 现有格式回归 | 5 | 非 OCR 格式（docx/xlsx/xls/csv/tsv/md/txt/doc/ppt/图片/其他 Tika 格式）解析成功率 100%，关键短语召回率 ≥ 98%，无静默乱码；回归不破坏已有格式 | `parsing.md`：csv 5/5、doc 3/3、docx 9/9、xls 2/2、xlsx 8/8、md/markdown 5/5、txt 5/5、ppt 2/2、image 4/4，全部成功率 100%、短语召回 100%；共 43 项非 OCR 格式零乱码。 | **满分** |
| A2 | 扫描版 PDF OCR | 6 | 扫描/混合 PDF 解析成功率 100%；关键短语召回率 ≥ 95%；文本型 PDF 不误走 OCR、无重复/错乱；坏字体编码的“伪文本 PDF”可自动走 OCR | `parsing.md`：pdf_scan 16/16 解析成功（成功率 100%，13/16 全短语命中），短语召回 **98.2%**（161/164；仅 2 个证书编号 1 字符误读与 1 个密集名单表头“班级”漏识）；pdf_mixed 1/1 且短语召回 100%；pdf_text 8/8 且召回 100%——正常文本页 `ocrPages=0`，坏字体编码的 `real:pdf_text-07` 自动走 OCR；长文本/多页 PDF 无重复错乱。 | **满分** |
| A3 | PPT / PPTX | 5 | 解析成功率 100%，关键短语召回率 ≥ 95%；保留幻灯片顺序、标题、要点层级、表格、演讲备注；纯图幻灯片经 OCR 后关键短语召回 ≥ 80%；`suggestedTitle` 正确 | `parsing.md`：pptx 8/8、ppt 2/2，成功率 100%、短语召回 100%（含真实旧版 `.ppt` 与纯图幻灯片 `real:pptx-05` 经内嵌图片 OCR 召回 SpringSecurity/微服务路线等要点）；`ParsingEvalTest` 校验标题层级/顺序/备注与 `suggestedTitle`；`StructuredDocumentParserTest` 通过。 | **满分** |
| A4 | 网页链接导入 | 6 | 验证页（微信公众号、新闻、代码博客、低正文噪页面）字段正确率 100%（标题/作者/时间/正文/代码/主要图片）；正文关键短语召回 ≥ 95%；残余导航/广告/脚本噪声短语出现率 0%；无效页优雅失败；重复导入幂等；SSRF 防护测试通过 | `url-import.md`：valid 4/4（微信/新闻/博客/低正文噪页），短语召回 100%（`forbiddenFound` 为空，噪声 0%），元数据准确率 100%；无效页 1/1 优雅失败；重复导入幂等（`UrlImportEvalTest` 校验）；安全与错误检查 6/6 PASS（loopback、localhost 域名、169.254.169.254、非法 scheme、空 URL、HTTP 500）；`ManagementEvalTest` C3 校验 URL 重复导入幂等与原始链接/抓取时间。 | **满分** |
| A5 | 解析边界与鲁棒性 | 3 | 空文件、损坏文件、加密文件、只有空白、错误扩展名、异常大文件等边界用例 100% 确定性结果（不 500、失败有明确原因）；解析失败仍保存原文件且可 reindex 恢复 | `parsing.md` edge 8/8（空文件、损坏 PDF、加密 PDF、空白、错误扩展名、异常大文本等，均返回确定性结果/可读失败原因，无 500）；`management.md` C2 损坏 PDF 返回 `failed` + 明确原因且保留原文件，可重试；`reliability.md` D3 解析失败保留原文件、可重试且不产生重复文档/切片。 | **满分** |

**A 维小计：25 / 25**

### B. 切片与检索质量（25 / 25）

| 编号 | 细项 | 分值 | 满分标准 | 实测证据（`eval/reports/`） | 判定 |
|---|---|---|---|---|---|
| B1 | 切片不变量 | 5 | 所有可解析文档切片长度 ≤ chunkSize、无空块；关键短语切片覆盖率 ≥ 99%；Markdown 表格片段均保留标题前缀/表头/分隔行且列数一致；宽表按列分组后每片仍是合法子表；代码块不被标题误切；切片展示顺序与 `chunk_order` 一致 | `chunking.md`：所有已切片文档不变量通过（长度 ≤ 500、无空块、表格合法/列数一致/宽表列分组、标题前缀、代码块不被误切）；整体关键短语切片覆盖率 **99.5%**（611/614；仅 3 个 OCR 难点短语缺失，与解析召回对应），≥ 99%；`StructuredDocumentParserTest`/`TextUtilTest` 通过；`reliability.md` D4 校验 `chunk_order` 顺序、编辑后新主键位置保持、增删与 `chunk_count` 一致。 | **满分** |
| B2 | 检索召回 | 7 | 固定 QA 集 ≥ 40 题（单文档精细事实、多文档、跨格式、附件作用域）：Document Recall@8 ≥ 95%，MRR@8 ≥ 0.85，nDCG@8 ≥ 0.90（二元相关性） | `retrieval.md`：21 个文档全部上传（覆盖扫描 PDF/混合 PDF/PPTX/DOCX/XLSX/CSV/Markdown/图片/URL/真实 PDF/DOCX/PPTX/XLSX/TXT/扫描件）；**44 题 = 41 可答 + 3 无证据拒答**（≥40 题）；Recall@8 **100%**、MRR@8 **1.000**、nDCG@8 **1.000**、证据短语覆盖率 100%；附件作用域 `docIds` 过滤 PASS（仅返回限定文档且无关文档被排除）；平均查询延迟 983ms。 | **满分** |
| B3 | 回答与引用准确性 | 7 | 完整 RAG 管线回答固定 QA：期望事实命中率 ≥ 90%；引用片段支持答案的准确率 ≥ 95%；引用序号/来源文档映射正确率 100%；无证据问题拒答率 ≥ 90% | `answers.md`：期望事实短语召回 **100%**（41 个可答题全事实命中）；引用片段支持答案准确率 **97.6%**（41/42 条引用，≥95%；唯一未支持为 q12 的 1 条次要引用，主引用正确）；引用序号/来源映射 **100%**；无证据问题拒答率 **100%**（3/3）；知识类意图路由率 100%；平均回答延迟 6.96s。 | **满分** |
| B4 | 查询理解与作用域 | 3 | 文档类问题不被误路由为闲聊/tool（准确率 ≥ 95%）；追问/指代经改写后检索命中 ≥ 90%；附件 `docIds` 限定检索 100% 生效（附件无命中才回退全局） | `answers.md` knowledge intent rate **100%**；`retrieval.md` 多轮追问改写 hit@8 **100%**（10/10，覆盖代词/省略指代）；`scopeFilterPassed=true`，限定结果全部在作用域内且无关文档被排除；`QueryRewriterTest` 含独立问题免 LLM 改写用例。 | **满分** |
| B5 | 检索鲁棒性 | 3 | 同查询重复两次结果一致率 ≥ 98%；rerank 失败可回退融合排序；embedding 异常有明确错误；删除/重建后无脏结果；空/超长查询有校验 | `robustness.md` 全部 PASS：重复查询一致率 **1.0**（两次返回切片 ID 顺序与集合完全一致）；rerank 失败回退融合顺序 `[c0,c1,c2]`；embedding 异常抛 `EMBEDDING_ERROR`；空/超长查询 HTTP 400；重建后无脏/重复命中（3 chunks / 3 unique / Milvus=3 / count=3）；删除后命中 0。 | **满分** |

**B 维小计：25 / 25**

### C. 文档管理体验（25 / 25）

| 编号 | 细项 | 分值 | 满分标准 | 实测证据（`eval/reports/`） | 判定 |
|---|---|---|---|---|---|
| C1 | 组织与批量管理 | 5 | 文件夹树（新建/重命名/删除/移动/排序）、文档移动/复制/重命名/删除可用；支持多选批量操作（至少批量删除、批量移动、批量重建索引）；E2E 用例全部通过 | `management.md` 47/47 PASS：文件夹新建/重命名/排序/删除级联；文档上传/移动/重命名/复制/删除；批量移动、批量重建索引（`started`）、批量删除；`ui-audit.md`：UI 新建文件夹、批量选择工具栏、批量删除/移动/重建入口全部 PASS。 | **满分** |
| C2 | 搜索与状态元数据 | 5 | 文档搜索覆盖标题+正文，按相关度排序并高亮命中；文档详情展示格式、大小、上传时间、来源、切片数、索引状态（处理中/已索引/未索引/失败）与失败原因；未索引/失败文档可一步恢复 | `management.md`：标题+正文搜索命中并返回 snippet、标题命中排在正文前、LIKE 通配符转义、状态接口返回 `status/stage/progress/error/fileSize/startedAt/finishedAt`、失败原因可读、失败文档可重试；`ui-audit.md`：元数据头部（状态/格式/大小/时间/来源/切片数）、失败横幅原因+重试按钮、搜索高亮/结果面板 PASS。 | **满分** |
| C3 | 导入入口与处理闭环 | 5 | 扫描 PDF/PPT/URL 均有导入入口；处理中展示进度/阶段；失败可重试/重建；URL 文档展示原始链接与抓取时间；重复导入提示并定位已有文档 | `management.md`：扫描 PDF/PPT/URL 均经上传/导入接口接受并进入 `processing/queued -> parsing -> embedding -> indexing -> done` 阶段与进度；重复文件/URL 导入返回 `duplicate:true` 并定位原文档；URL 文档带 `importUrl/importedAt`；`ui-audit.md`：上传对话框、URL 导入对话框、进度徽标/横幅、重复提示、失败重试全部 PASS；`parsing.md` PPT/PPTX/URL 解析全通过。 | **满分** |
| C4 | 切片管理与预览 | 5 | 切片顺序/内容可见，支持编辑、新增、删除、搜索定位；编辑后向量更新且顺序不变；PDF/图片/Markdown/Word/Excel/PPT/URL 导入物均可在线预览或可读呈现（原生不支持的以 Markdown/纯文本展示）；下载可用 | `management.md`：切片按顺序列出、编辑后位置与数量不变、新增追加、删除移除并同步 `chunk_count`；md/pdf/docx/xlsx/pptx/png/url-md 的 preview/download 字节与媒体类型校验全部 PASS；`ui-audit.md`：切片管理编辑/新增/删除/搜索定位、预览 md/pdf/docx/xlsx/pptx/png/旧版 `.ppt`（文本可读回退）全部 PASS；失败文档显示本地化“暂无法预览，可重试”状态。 | **满分** |
| C5 | 可用性与可访问性 | 5 | 桌面 1280px 与移动 390px 视口无溢出/遮挡；中英文、深浅主题文案完整无缺失 key；空/加载/错误态齐全，操作有反馈；键盘可操作、关键按钮有可访问名称；无 console error / 阻断性 bug | `ui-audit.md` **48/48 PASS**：1280px/390px 无横向溢出；zh/en i18n key 对齐 358/358、无原始 key 泄露；深浅主题切换生效；可见控件可访问名称检查为空（无缺失）；键盘 Enter 激活、Escape 关闭对话框；空态/加载/错误态与操作 toast 反馈；console errors `[]`；截图见 `eval/reports/ui/`（含 `contact-sheet.png`）。 | **满分** |

**C 维小计：25 / 25**

### D. 性能与稳定性（25 / 25）

| 编号 | 细项 | 分值 | 满分标准 | 实测证据（`eval/reports/`） | 判定 |
|---|---|---|---|---|---|
| D1 | 上传/导入响应性 | 6 | 大文档（≥10MB PDF 或 ≥100 页、扫描件）上传接口 ≤ 2s 返回任务/占位文档，解析与向量化后台执行并更新状态/进度；处理期间页面可操作；≥ 3 个并发导入任务互不阻塞并按预期完成 | `performance.md`：13MB 扫描 PDF `upload-async` 响应 **56ms**（≤2000ms），返回 `status=processing/stage=queued`，后台完成 2279ms，期间可观测 `queued/parsing/embedding/indexed/done` 与进度采样 0→100；3 个并发导入最大响应 32ms、全部完成 1391ms（均 `indexed`）。 | **满分** |
| D2 | 处理耗时预算 | 5 | 端到端（解析+切片+向量化）：普通 Office/Markdown ≤ 1MB 文档 ≤ 10s；文本 PDF ≤ 20 页 ≤ 15s；扫描 PDF 平均每页 ≤ 8s（10 页 ≤ 90s）；URL 导入 ≤ 15s（不含模型兜底）；检索查询（改写+embedding+混合检索+rerank）P95 ≤ 8s | `performance.md`：Office/Markdown 4713ms（≤10s）；15 页文本 PDF 2672ms（≤15s）；10 页扫描 PDF 5236ms（≤90s，平均 **523ms/页** ≤8s）；URL 导入 289ms（≤15s）；检索 12 次延迟 P95 **3777ms**（≤8s）。 | **满分** |
| D3 | 失败处理与重试 | 5 | 解析失败、OCR 部分失败、向量 API 失败、任务超时均有明确状态与原因；失败任务可重试且幂等（不产生重复文档/切片）；OCR 部分页失败可降级保留成功页；卡死任务超时自动回收（≤ 10min 标记失败） | `reliability.md`：解析失败 → `failed` + 明确原因 + 保留原文件；重试幂等（无重复文档/切片、仍失败有原因）；向量失败 → 回滚 `chunk_order`/Milvus、保留文件，修复后重试成功；重建失败保留旧切片；OCR 批量坏页降级为空不抛异常、好页保留；超时看门狗回收（测试配置 1 分钟）记录 `stage=timeout`、保留进度、可重试；重启恢复将 `processing` 标记 `failed/interrupted` 并可 reindex。 | **满分** |
| D4 | 索引一致性与数据安全 | 5 | 文件/SQLite/Milvus/`chunk_order` 一致性专项（上传、失败回滚、删除、重建、编辑切片、并发上传/删除、重启恢复）100% 通过；重启后处理中任务可恢复或标记失败并可重试；无重复文档/孤儿切片 | `reliability.md` 42 项检查全 PASS：上传/重建/编辑/新增/删除后 `Milvus == chunk_count == chunk_order` 与文件一致；失败回滚无残留；删除文档清理 SQLite/Milvus/`chunk_order`/文件；并发上传 + 删除无孤儿切片，剩余切片数匹配；重启恢复可重试；`chunk_order` 编辑后新主键位置保持。 | **满分** |
| D5 | 资源与可观测性 | 4 | OCR 本地路由占比 ≥ 80% 扫描页（仅低置信/空结果页调视觉模型，调用页数有上限）；大文件流式/有界内存不 OOM；任务并发与线程有界；日志含 correlationId、阶段、耗时、失败原因；健康检查/指标可观测队列与失败计数 | `performance.md` D5 检查全 PASS：OCR 本地路由 **103/116 = 88.8%**（视觉兜底 13 页；每文档最大 9 页 ≤ 上限 20）；13MB 扫描 PDF 在 4008MB 堆配置下完成无 OOM（multipart 100MB、Tika 输出 10MB、PDF/图片/OCR 页数上限）；worker pool 3 有界、队列容量 20；日志含 `[async-<taskId>]` + `stage=` + `elapsedMs=` + 完成/失败原因；Micrometer `kb.async.tasks` 计数与 `queue.depth`/`active.workers`/`workers` gauge 暴露；`/actuator/health` 含 Milvus/SiliconFlow 指标。 | **满分** |

**D 维小计：25 / 25**

## 4. 最终汇总与残余说明

| 维度 | 得分 | 关键数字 |
|---|---|---|
| A 解析与格式覆盖 | **25 / 25** | 84 项解析/边界 + 5 项 URL 用例；全类别解析成功率 100%；总短语召回 99.5%；扫描 PDF 98.2%；图片/PPTX/URL 均 100% |
| B 切片与检索质量 | **25 / 25** | 切片不变量全通过；短语切片覆盖率 99.5%；44 题检索 Recall/MRR/nDCG = 100%/1.000/1.000；回答事实 100%、引用支持 97.6%、映射 100%、拒答 100%；追问改写 100% |
| C 文档管理体验 | **25 / 25** | 管理 API 评测 47/47 PASS；Playwright UI 巡检 48/48 PASS（桌面/移动、zh/en、深浅主题、键盘/可访问名称） |
| D 性能与稳定性 | **25 / 25** | 大文件响应 56ms；Office 4.7s / 文本 PDF 2.7s / 扫描 0.52s/页 / URL 0.3s / 检索 P95 3.8s；可靠性一致性 42/42 PASS；OCR 本地路由 88.8% |
| **总分** | **100 / 100** | **全部细项达到满分标准** |

**残余问题（不触及任何细项阈值，记录以便后续继续打磨）**

- 扫描件中 2 个证书编号（`real:pdf_scan-03`、`-04`）视觉 OCR 有 1 字符歧义，另 1 个密集名单表头 `班级` 未识别；pdf_scan 短语召回 98.2%（阈值 ≥95%），整体短语切片覆盖率 99.5%（阈值 ≥99%）。
- 回答评测中 q12 有一条次要引用未被支持（引用支持 97.6% ≥95%；事实命中 100%，映射 100%）。
- 以上均有失败明细保留在 `eval/reports/parsing.md`、`answers.md` 与 `json` 中，未做“只报喜”过滤。

## 5. 迭代记录

| 日期 | 变更 | 维度 | 结果 |
|---|---|---|---|
| 2026-12-18 | 建立评分卡 v1.0、真实/合成语料、解析/切片评测框架并跑出基线 | 评测基础 | 解析 81.1% 短语召回；扫描 PDF 0%；切片不变量通过 |
| 2026-12-18 | 结构化解析（DOCX/XLSX/CSV/PPTX/PDF 文本层）、Markdown 表格宽表列分组与代码保护、本地 OCR + 视觉兜底、URL 导入（SSRF/噪声清理/幂等） | A / B1 | 扫描 PDF 从 0% 提升到 95%+；非 OCR 格式与 PPTX 100%；URL 4/4、安全 6/6；切片不变量全通过 |
| 2026-12-18 | 检索/回答评测、引用归一化与拒答规则、查询改写免调用快路径、混合检索/重排 | B2–B4 | Recall/MRR/nDCG 100%；事实 100%、引用支持 97.6%、拒答 100%；追问改写 100% |
| 2026-12-18 | 异步处理（队列/进度/看门狗/重启恢复/失败回滚）、批量管理 API、失败重试、URL/异步进度前端、切片管理与多格式预览、旧版 PPT 可读回退、文案/可访问性 | C / D | 管理 47/47、UI 48/48、可靠性 42/42、性能预算全部达标 |
| 2026-12-18 | 定位并修复扫描证书大字号漏识（宽幅稀疏页面交由视觉兜底）、OCR 路由统计与 D5 可观测性检查补齐、文档搜索并发超时加固、补充 2 道真实文档 QA | A / B / D | **四维 25×4 = 100/100，全部细项满分** |
