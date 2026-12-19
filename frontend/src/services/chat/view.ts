import { translate } from '../../i18n/index.js'
import { isWebUrl } from '../../utils/url.js'
import type {
  ServerToolKind,
  TextCitation,
  WebFetchToolResultBlock,
  WebSearchResult,
  WebSearchToolResultBlock,
} from '../api/types.js'
import type { AssistantMessage, ReplyBlock, ThinkingPart } from './types.js'

/**
 * 由回复的内容块推导界面需要的结构：思考与工具步骤的时间线、带引用角标的正文、可引用的来源列表。
 * 只做纯计算，不改动内容块（内容块要原样回传）。
 */

export type Source = {
  url: string
  title: string
  /** 优先使用服务端站点名，没有时使用域名（去掉 www.） */
  siteName: string
  /** 搜索结果为 RFC 3339，阅读链接为爬虫提取的原始日期 */
  publishedAt: string | null
  /** 明文摘要与站点图标；缺少元数据时为 null */
  snippet: string | null
  siteIcon: string | null
  /** 引用角标与搜索结果列表上的编号，从 1 开始 */
  index: number
}

export type ToolStatus = 'wip' | 'done' | 'failed'

export const isDeepSearchKind = (kind: ServerToolKind) =>
  kind === 'deep_search' || kind === 'deep_image_search'

export const isImageSearchKind = (kind: ServerToolKind) =>
  kind === 'image_search' || kind === 'deep_image_search'

export type SearchStep = {
  type: 'search'
  /** 该步骤首次调用的 ID，空查询的图搜也有稳定标识 */
  key: string
  kind: ServerToolKind
  queries: string[]
  results: Source[]
  status: ToolStatus
}

export type PageItem = {
  id: string
  url?: string
  title: string
  status: ToolStatus
}

export type OpenStep = { type: 'open'; pages: PageItem[] }

export type FindStep = {
  type: 'find'
  patterns: { id: string; pattern: string; status: ToolStatus }[]
}

export type ReadLinkStep = { type: 'read_link'; links: PageItem[] }

export type ThinkingStep = { type: 'thinking'; key: string; blocks: ThinkingPart[] }

/** 工具调用前输出的说明文字 */
export type PreambleStep = { type: 'text'; key: string; markdown: string }

export type Step = SearchStep | OpenStep | FindStep | ReadLinkStep | ThinkingStep | PreambleStep

export type ReplyView = {
  steps: Step[]
  /** 最后一个思考或工具块之后的正文；markdown 里在引用处插入了 [citation:N] */
  answer: { markdown: string; text: string } | null
  /** 正文引用可指向的全部来源，按编号排列 */
  sources: Source[]
  /** 搜索到的网页（去重），用于底部汇总与搜索结果列表 */
  searchResults: Source[]
  /** agent 联网搜索/抓取得到的网页来源（独立于知识库 [n] 引用） */
  webSources: Source[]
}

export const getSiteName = (url: string) => {
  try {
    const parsed = new URL(url)
    const path = parsed.pathname || ''
    // 知识库文档的预览/引用地址属于本应用，不显示 localhost/域名，统一标注“知识库”
    if (path.startsWith('/api/documents/') || path.startsWith('/knowledge/')) {
      return translate('knowledgeBase')
    }
    return parsed.hostname.replace(/^www\./, '')
  } catch {
    return ''
  }
}

const getStatus = (
  result: WebSearchToolResultBlock | WebFetchToolResultBlock | undefined,
  streaming: boolean
): ToolStatus => {
  if (!result) {
    return streaming ? 'wip' : 'failed'
  }
  if (result.type === 'web_search_tool_result') {
    return result.content.some((item) => item.type === 'web_search_tool_result_error')
      ? 'failed'
      : 'done'
  }
  return result.content.type === 'web_fetch_result' ? 'done' : 'failed'
}

const mergeStatus = (statuses: ToolStatus[]): ToolStatus =>
  statuses.includes('wip') ? 'wip' : statuses.every((s) => s === 'failed') ? 'failed' : 'done'

/** 来源登记：同一 URL 只编号一次，编号按首次出现的顺序 */
class SourceRegistry {
  readonly list: Source[] = []
  private byUrl = new Map<string, Source>()

  add(
    url: string,
    title: string | null,
    publishedAt: string | null,
    metadata?: Pick<WebSearchResult, 'snippet' | 'site_icon' | 'site_name'>
  ): Source | null {
    if (!isWebUrl(url)) {
      return null
    }
    const siteName = metadata?.site_name?.trim() || getSiteName(url)
    const snippet = metadata?.snippet?.trim() || null
    const siteIcon = metadata?.site_icon?.trim() || null
    const existing = this.byUrl.get(url)
    if (existing) {
      // 同一网页可能先被打开，或先返回不完整元数据；后续结果补齐，不覆盖已有正文信息。
      if (existing.title === url && title) {
        existing.title = title
      }
      if (existing.siteName === getSiteName(url)) {
        existing.siteName = siteName
      }
      existing.publishedAt ||= publishedAt
      existing.snippet ||= snippet
      existing.siteIcon ||= siteIcon
      return existing
    }
    const source: Source = {
      url,
      title: title || url,
      siteName,
      publishedAt,
      snippet,
      siteIcon,
      index: this.list.length + 1,
    }
    this.list.push(source)
    this.byUrl.set(url, source)
    return source
  }
}

/**
 * Qwen 输出的 Markdown 常省略标记后的空格（如 ###结论、1.内容、-内容），
 * CommonMark 会把这些当成普通文本。这里只补齐行首标题、数字序号和短横线列表后的空格，
 * 不改变正文内容；历史消息与流式回答渲染前都会经过这里。
 */
export const normalizeMarkdown = (markdown: string): string =>
  markdown
    .replace(/(^|\n)(#{1,6})(?=[^\s#])/g, '$1$2 ')
    .replace(/(^|\n)([ \t]*)(\d{1,2}\.)(?![\s\d.])/g, '$1$2$3 ')
    .replace(/(^|\n)([ \t]*)([-+])(?=\S)/g, '$1$2$3 ')

/**
 * 文本块拼成一份 markdown：服务端在挂过引用的块之后另起新块，引用位置即块尾。
 * 引用之后的空白（含换行）仍留在被引用的块里，所以 [citation:N] 插在块尾空白之前。
 */
const joinTextBlocks = (
  blocks: { text: string; citations?: TextCitation[] }[],
  registry: SourceRegistry,
  streamMarkerIndexes: Map<number, number>
) => {
  let markdown = ''
  let text = ''
  for (const block of blocks) {
    text += block.text
    const indexes = new Set<number>()
    // 后端引用序号 → 去重后的来源编号（同一文档的多个分段共用一张来源卡片）
    const markerIndexes = new Map<number, number>(streamMarkerIndexes)
    for (const citation of block.citations ?? []) {
      const source = registry.add(citation.url, citation.title, null)
      if (source) {
        indexes.add(source.index)
        if (typeof citation.markerIndex === 'number') {
          markerIndexes.set(citation.markerIndex, source.index)
        }
      }
    }
    // 后端在正文里用 [n] 标注引用；替换成 [citation:n] 以复用角标与来源卡片。
    // 流式阶段引用列表尚未下发，先用检索到的文档编号映射，让角标边输出边渲染。
    const trimmed = indexes.size > 0 ? block.text.trimEnd() : block.text
    const trailing = indexes.size > 0 ? block.text.slice(trimmed.length) : ''
    let body = normalizeMarkdown(trimmed)
    body = body.replace(/\[(\d+)\]/g, (_match, value: string) => {
      const marker = Number(value)
      const index = markerIndexes.get(marker) ?? (indexes.has(marker) ? marker : undefined)
      return index !== undefined ? `[citation:${index}]` : ''
    })
    markdown += body
    for (const index of indexes) {
      if (!body.includes(`[citation:${index}]`)) {
        markdown += `[citation:${index}]`
      }
    }
    markdown += trailing
  }
  // 同一文档的多个分段被连续引用时只保留一个角标
  const deduped = markdown.replace(/(\[citation:(\d+)\])(?:[ \t]*\[citation:\2\])+/g, '$1')
  // 引用角标保留在句末标点之前（GB/T 7714 习惯）；标点由解析器并入角标的 nowrap 容器
  return {
    markdown: deduped,
    text,
  }
}

/**
 * Agent 最终轮的 thinking 事件可能晚于正文 token 到达（后端需确认本轮没有 tool_calls 才会下发）；
 * done 阶段的 agent_web_sources 等非可视块也可能追加在 thinking 之后。
 * 渲染时把这些尾部思考块归位到正文之前，保持“思考在上、回答在下”的阅读顺序。
 */
const orderBlocksForView = (blocks: ReplyBlock[]): ReplyBlock[] => {
  const trailingThinkingIndexes = new Set<number>()
  for (let i = blocks.length - 1; i >= 0; i--) {
    const block = blocks[i]
    if (block.type === 'agent_web_sources') {
      continue
    }
    if (block.type === 'thinking') {
      trailingThinkingIndexes.add(i)
      continue
    }
    break
  }
  if (trailingThinkingIndexes.size === 0) {
    return blocks
  }
  const trailing = blocks.filter((_, index) => trailingThinkingIndexes.has(index))
  const rest = blocks.filter((_, index) => !trailingThinkingIndexes.has(index))
  // 归位到末尾连续正文（忽略非可视块）之前
  let insertAt = rest.length
  while (
    insertAt > 0 &&
    (rest[insertAt - 1].type === 'text' || rest[insertAt - 1].type === 'agent_web_sources')
  ) {
    insertAt--
  }
  return [...rest.slice(0, insertAt), ...trailing, ...rest.slice(insertAt)]
}

export const buildReplyView = (reply: AssistantMessage, streaming: boolean): ReplyView => {
  const orderedBlocks = orderBlocksForView(reply.blocks)
  const results = new Map<string, WebSearchToolResultBlock | WebFetchToolResultBlock>()
  for (const block of reply.blocks) {
    if (block.type === 'web_search_tool_result' || block.type === 'web_fetch_tool_result') {
      results.set(block.tool_use_id, block)
    }
  }

  const registry = new SourceRegistry()
  const webRegistry = new SourceRegistry()
  const searchResults: Source[] = []
  const steps: Step[] = []
  const mergedSearch = new Map<ServerToolKind, SearchStep>()
  const streamMarkerIndexes = new Map<number, number>()
  let mergedThinking: ThinkingStep | null = null
  let pendingText: { index: number; text: string; citations?: TextCitation[] }[] = []

  // 来源编号按搜索结果、打开的网页在回复中出现的顺序，与正文引用无关
  for (const block of reply.blocks) {
    if (block.type !== 'server_tool_use') {
      continue
    }
    const result = results.get(block.id)
    if (result?.type === 'web_search_tool_result') {
      for (const item of result.content) {
        if (item.type === 'web_search_result') {
          const source = registry.add(item.url, item.title, item.page_age, item)
          if (source && !searchResults.includes(source)) {
            searchResults.push(source)
            // 后端参考资料按文档去重编号（[1]、[2]…），与来源卡片编号一致
            streamMarkerIndexes.set(searchResults.length, source.index)
          }
        }
      }
    } else if (
      result?.type === 'web_fetch_tool_result' &&
      result.content.type === 'web_fetch_result' &&
      block.kind === 'deep_search'
    ) {
      registry.add(result.content.url, result.content.content.title, result.content.published_at)
    }
  }

  const flushPreamble = () => {
    if (pendingText.length === 0) {
      return
    }
    const { markdown } = joinTextBlocks(pendingText, registry, streamMarkerIndexes)
    if (markdown.trim()) {
      steps.push({ type: 'text', key: `text-${pendingText[0].index}`, markdown })
    }
    pendingText = []
  }

  orderedBlocks.forEach((block, index) => {
    // 模板统一由 describeReply 展示，不能混入模型正文或工具步骤前的说明文字。
    if (block.type === 'text' && block.isTemplate) {
      return
    }
    if (block.type !== 'thinking') {
      mergedThinking = null
    }
    if (block.type === 'text') {
      pendingText.push({ index, text: block.text, citations: block.citations })
      return
    }
    if (block.type === 'agent_step') {
      // agent 步骤块由独立的执行过程面板渲染；网页结果单独进入“网页来源”分组
      for (const item of block.results ?? []) {
        if (!item.url) {
          continue
        }
        webRegistry.add(item.url, item.title || item.url, item.date ?? null, {
          snippet: item.snippet ?? '',
          site_icon: item.siteIcon ?? null,
          site_name: item.siteName ?? null,
        })
      }
      return
    }
    if (block.type === 'agent_web_sources') {
      // done.webSources 合并去重后的网页来源（与步骤内 results 等价，兜底补全）
      for (const item of block.sources) {
        if (!item.url) {
          continue
        }
        webRegistry.add(item.url, item.title || item.url, item.date ?? null, {
          snippet: item.snippet ?? '',
          site_icon: item.siteIcon ?? null,
          site_name: item.siteName ?? null,
        })
      }
      return
    }
    if (block.type === 'thinking') {
      // 相邻思考块沿用同一个圆点和 Markdown；原始块与签名不变。
      if (mergedThinking) {
        mergedThinking.blocks.push(block)
      } else if (block.thinking) {
        flushPreamble()
        mergedThinking = { type: 'thinking', key: `thinking-${index}`, blocks: [block] }
        steps.push(mergedThinking)
      }
      return
    }
    if (block.type !== 'server_tool_use') {
      return
    }
    const result = results.get(block.id)
    // 只有签名、没有明文 URL 的网页仍用于请求，但没有可展示的链接。
    if (
      block.input.action === 'read_link' &&
      !block.input.url &&
      !(
        result?.type === 'web_fetch_tool_result' &&
        result.content.type === 'web_fetch_result' &&
        result.content.url
      )
    ) {
      return
    }
    flushPreamble()
    const { kind, input } = block
    const status = getStatus(result, streaming)
    const last = steps.at(-1)

    if (input.action === 'search') {
      const { queries } = input
      const found = [
        ...new Set(
          result?.type === 'web_search_tool_result'
            ? result.content.flatMap((item) =>
                item.type === 'web_search_result'
                  ? (registry.add(item.url, item.title, item.page_age, item) ?? [])
                  : []
              )
            : []
        ),
      ]
      // 普通搜索按种类聚合到首次出现的位置；边想边搜只合并相邻、同种类的调用。
      const target = isDeepSearchKind(kind)
        ? last?.type === 'search' && last.kind === kind
          ? last
          : null
        : mergedSearch.get(kind)
      if (target) {
        target.queries.push(...queries)
        target.results.push(...found.filter((source) => !target.results.includes(source)))
        target.status = mergeStatus([target.status, status])
      } else {
        const step: SearchStep = {
          type: 'search',
          key: block.id,
          kind,
          queries: [...queries],
          results: found,
          status,
        }
        steps.push(step)
        if (!isDeepSearchKind(kind)) {
          mergedSearch.set(kind, step)
        }
      }
      return
    }

    const fetched = result?.type === 'web_fetch_tool_result' ? result.content : null
    const url = input.url || (fetched?.type === 'web_fetch_result' ? fetched.url : '')
    const page: PageItem = {
      id: block.id,
      url: isWebUrl(url) ? url : undefined,
      title: (fetched?.type === 'web_fetch_result' ? fetched.content.title : null) || input.url,
      status,
    }
    if (input.action === 'read_link') {
      // 阅读链接仅展示进行态；成功、失败或中止后隐藏，原始结果仍保留用于后续请求。
      if (status !== 'wip') {
        return
      }
      if (last?.type === 'read_link') {
        last.links.push(page)
      } else {
        steps.push({ type: 'read_link', links: [page] })
      }
    } else if (input.action === 'open_page') {
      if (last?.type === 'open') {
        last.pages.push(page)
      } else {
        steps.push({ type: 'open', pages: [page] })
      }
    } else {
      const item = { id: block.id, pattern: input.pattern, status }
      if (last?.type === 'find') {
        last.patterns.push(item)
      } else {
        steps.push({ type: 'find', patterns: [item] })
      }
    }
  })

  const answer = pendingText.length > 0 ? joinTextBlocks(pendingText, registry, streamMarkerIndexes) : null
  if (answer && streaming) {
    // 打字机输出到一半的引用编号（如 "[1"）：先隐藏，闭合后再渲染成角标
    answer.markdown = answer.markdown.replace(/\[\d*$/, '')
  }
  return {
    steps,
    answer: answer && answer.text ? answer : null,
    sources: registry.list,
    searchResults,
    webSources: webRegistry.list,
  }
}

/** 思考总用时（秒）：各思考块用时之和，至少 1 秒；有块缺少用时时返回 null。 */
export const getTotalThinkingSeconds = (steps: Step[], now: number) => {
  let total = 0
  for (const step of steps) {
    if (step.type === 'thinking') {
      for (const block of step.blocks) {
        if (block.elapsedSeconds !== undefined) {
          total += block.elapsedSeconds * 1000
          continue
        }
        if (block.startedAt === undefined) {
          return null
        }
        total += (block.endedAt ?? now) - block.startedAt
      }
    }
  }
  return Math.max(1, Math.round(total / 1000))
}

/** 折叠区标题 */
export const getAreaTitle = (
  view: ReplyView,
  streaming: boolean,
  now: number,
  hasResponse = view.answer !== null
) => {
  if (hasResponse) {
    const count = getTotalThinkingSeconds(view.steps, now)
    if (count === null) {
      return translate('thinkingSwitch')
    }
    return translate(count === 1 ? 'messageThinkDuration' : 'messageThinkDurationPlural', { count })
  }
  if (!streaming) {
    return translate('messageThinkStopped')
  }
  const last = view.steps.at(-1)
  if (last?.type === 'search' && last.status === 'wip') {
    return translate(isImageSearchKind(last.kind) ? 'imageSearching' : 'deepSearchSearching')
  }
  if (
    (last?.type === 'open' && last.pages.some((page) => page.status === 'wip')) ||
    (last?.type === 'find' && last.patterns.some((item) => item.status === 'wip'))
  ) {
    return translate('groupTitleToolOpen')
  }
  if (last?.type === 'read_link' && last.links.some((link) => link.status === 'wip')) {
    return translate('readingLink')
  }
  return translate('messageThinking')
}
