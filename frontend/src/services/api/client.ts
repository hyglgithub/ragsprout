import { translate, type TranslationMessage } from '../../i18n/index.js'
import { requireLogin } from '../auth.js'
import { showToast } from '../../components/base/toastState.js'
import { useSettings } from '../settings.js'
import { knowledgeViewerUrl } from '../../utils/viewerUrl.js'
import { readServerSentEvents } from './sse.js'
import type {
  AgentStepBlock,
  ApiErrorBody,
  CreateMessageRequest,
  FileObject,
  FilePurpose,
  MessageStreamEvent,
  TextCitation,
  WebSearchResult,
} from './types.js'

/**
 * 与 RagSprout 后端通信：使用相对路径，开发环境由 rspack dev server 代理到 8080，
 * 生产环境与后端同源。保留 chat-demo 原有的请求 / 流式事件类型，界面层无需改动。
 */
export const API_ORIGIN = ''
const BASE_URL = '/api'

export type ApiErrorKind =
  /** 非 2xx 响应 */
  | 'http'
  /** 流中返回的错误帧（如等待生成超时），随后连接关闭 */
  | 'stream'
  /** 请求没有到达服务端（断网、跨域被拦截等） */
  | 'network'
  /** 流在 message_stop 之前结束 */
  | 'interrupted'
  /** 响应不符合协议（如非 SSE 响应） */
  | 'protocol'

export class ApiError extends Error {
  readonly localMessage?: TranslationMessage

  constructor(
    readonly kind: ApiErrorKind,
    message: string | TranslationMessage,
    readonly status?: number
  ) {
    super(typeof message === 'string' ? message : translate(message.key, message.params))
    this.name = 'ApiError'
    this.localMessage = typeof message === 'string' ? undefined : message
  }
}

/** 访问令牌由设置保存；后端开启鉴权时以 X-API-Key 发送 */
const authHeaders = (): Record<string, string> => {
  const key = useSettings.getState().apiKey
  return key ? { 'X-API-Key': key } : {}
}

const isErrorBody = (value: unknown): value is ApiErrorBody =>
  typeof value === 'object' &&
  value !== null &&
  'error' in value &&
  typeof (value as ApiErrorBody).error?.message === 'string'

const readErrorResponse = async (
  response: Response,
  kind: 'http' | 'protocol' = 'http',
  fallback = response.statusText
): Promise<ApiError> => {
  const text = await response.text().catch(() => '')
  let message = text || fallback
  try {
    const body = JSON.parse(text) as {
      error?: { message?: string }
      errorMessage?: string
      message?: string
    }
    if (isErrorBody(body)) {
      message = body.error.message
    } else if (typeof body.errorMessage === 'string') {
      message = body.errorMessage
    } else if (typeof body.message === 'string') {
      message = body.message
    }
  } catch {
    // 非 JSON 响应体直接展示原文
  }
  return new ApiError(kind, message, response.status)
}

export const request = async (url: string, init: RequestInit): Promise<Response> => {
  let response: Response
  try {
    response = await fetch(url, {
      ...init,
      headers: {
        ...authHeaders(),
        ...(init.headers as Record<string, string> | undefined),
      },
    })
  } catch (error) {
    if (init.signal?.aborted) {
      throw error
    }
    throw new ApiError('network', error instanceof Error ? error.message : String(error))
  }
  if (response.status === 401 || response.status === 403) {
    requireLogin()
  }
  if (!response.ok) {
    throw await readErrorResponse(response)
  }
  return response
}

/** 普通 JSON 接口：附带访问令牌，401 / 403 时唤起登录框 */
export async function apiFetch<T>(path: string, options: RequestInit = {}): Promise<T> {
  const response = await fetch(path, {
    ...options,
    headers: {
      ...authHeaders(),
      ...(options.body instanceof FormData ? {} : { 'Content-Type': 'application/json' }),
      ...(options.headers as Record<string, string>),
    },
  })

  if (response.status === 401 || response.status === 403) {
    requireLogin()
    throw new ApiError('http', 'Unauthorized', response.status)
  }
  if (!response.ok) {
    throw await readErrorResponse(response)
  }
  if (response.status === 204) {
    return undefined as T
  }
  return response.json() as Promise<T>
}

/** 校验访问令牌：后端未开启鉴权时任何值都通过，开启时与自动生成的 Token 比对 */
export const verifyApiKey = async (apiKey: string, signal?: AbortSignal): Promise<void> => {
  const response = await fetch(`${BASE_URL}/auth/status`, {
    method: 'GET',
    headers: apiKey ? { 'X-API-Key': apiKey } : {},
    signal,
  })
  if (!response.ok) {
    throw await readErrorResponse(response)
  }
  const body = (await response.json().catch(() => ({}))) as { authenticated?: boolean }
  if (!body.authenticated) {
    throw new ApiError('http', 'Invalid token', 401)
  }
}

/**
 * 附件上传：普通文档直接上传到知识库（返回文档 ID，发送消息时作为 docIds 优先检索）；
 * 图片暂不进入知识库（后端无法从图片提取文本），仅在本地登记用于消息内展示。
 */
const createdAttachmentDocs = new Set<string>()

/** 移除草稿附件时删除由此附件新上传的知识库文档（复用已有文档时不删） */
export const releaseAttachmentDoc = async (docId: string): Promise<boolean> => {
  if (!createdAttachmentDocs.delete(docId)) {
    return false
  }
  try {
    await apiFetch<unknown>(`/api/documents/${encodeURIComponent(docId)}`, { method: 'DELETE' })
    return true
  } catch {
    return false
  }
}

export const uploadFile = async (
  apiKey: string,
  file: File,
  purpose: FilePurpose | null,
  signal?: AbortSignal
): Promise<FileObject> => {
  void apiKey
  if (purpose === null) {
    return {
      id: `local-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`,
      type: 'file',
      size_bytes: file.size,
      created_at: new Date().toISOString(),
      filename: file.name,
      mime_type: file.type,
    }
  }
  const body = new FormData()
  body.append('file', file)
  const uploaded = await apiFetch<{
    id: string
    name?: string
    indexed?: boolean
    duplicate?: boolean
  }>('/api/documents/upload', { method: 'POST', body, signal })
  if (uploaded.duplicate) {
    showToast({ key: 'attachmentReusedInKnowledge' })
  } else {
    createdAttachmentDocs.add(uploaded.id)
    if (uploaded.indexed === false) {
      showToast({ key: 'knowledgeUploadNotIndexed' })
    } else {
      showToast({ key: 'attachmentAddedToKnowledge' })
    }
  }
  return {
    id: uploaded.id,
    type: 'file',
    size_bytes: file.size,
    created_at: new Date().toISOString(),
    filename: uploaded.name || file.name,
    mime_type: file.type,
  }
}

/** 本地附件没有远端文件可删，保留接口供现有调用方使用 */
export const deleteFile = async (apiKey: string, fileId: string): Promise<void> => {
  void apiKey
  void fileId
}

type BackendCitation = {
  index?: number
  source?: string
  sourceUrl?: string
  chunkContent?: string
}

type BackendRagResponse = {
  answer?: string
  sessionId?: string
  citations?: BackendCitation[] | null
  steps?: Omit<AgentStepBlock, 'type'>[] | null
  webSources?: Array<{
    title?: string
    url?: string
    siteName?: string | null
    date?: string | null
    snippet?: string | null
    siteIcon?: string | null
  }> | null
}

/**
 * 知识库分段的 source_url 形如 /knowledge/{docId}/chunks，
 * 转成独立查看页地址（新标签页整页显示 viewer）。
 */
const citationUrl = (raw: string | undefined): string => {
  if (!raw) {
    return ''
  }
  if (/^https?:\/\//i.test(raw)) {
    return raw
  }
  const knowledge = /^\/knowledge\/([^/]+)\/chunks$/.exec(raw)
  if (knowledge) {
    try {
      return knowledgeViewerUrl(decodeURIComponent(knowledge[1]))
    } catch {
      return knowledgeViewerUrl(knowledge[1])
    }
  }
  if (!raw.startsWith('/')) {
    return ''
  }
  try {
    return new URL(raw, window.location.origin).toString()
  } catch {
    return ''
  }
}

/** 后端引用转成 chat-demo 的正文引用结构；没有可打开地址的引用不展示 */
export const toTextCitation = (citation: BackendCitation): TextCitation | null => {
  const url = citationUrl(citation.sourceUrl)
  if (!url) {
    return null
  }
  return {
    type: 'web_search_result_location',
    url,
    title: citation.source?.trim() || null,
    cited_text: citation.chunkContent ?? '',
    encrypted_index: '',
    markerIndex: typeof citation.index === 'number' ? citation.index : undefined,
  }
}

/** 历史消息里的引用 JSON 与流式 done 事件使用同一结构 */
export const mapCitations = (citations: BackendCitation[] | null | undefined): TextCitation[] =>
  (citations ?? []).flatMap((citation) => {
    const mapped = toTextCitation(citation)
    return mapped ? [mapped] : []
  })

export type BackendSearchHit = {
  docId?: string
  chunkId?: string
  name?: string
  sourceUrl?: string
  chunkText?: string
  score?: number
  uploadTime?: string | null
}

type BackendSearchPayload = {
  query?: string
  results?: BackendSearchHit[]
}

/** SQLite datetime('now') 转 RFC 3339，供来源卡片展示日期 */
const rfc3339 = (value: string | null | undefined): string | null => {
  if (!value) {
    return null
  }
  const text = value.trim()
  if (!text) {
    return null
  }
  return /^\d{4}-\d{2}-\d{2}T/.test(text) ? text : `${text.replace(' ', 'T')}Z`
}

/** 文档命中跳转地址；同一文档的多个分段按 URL 去重成一张卡片 */
const documentUrl = (hit: BackendSearchHit): string => {
  const bySource = citationUrl(hit.sourceUrl)
  if (bySource) {
    return bySource
  }
  if (hit.docId) {
    return knowledgeViewerUrl(hit.docId)
  }
  return ''
}

/** 后端文档命中转成 chat-demo 搜索结果卡片所需的字段 */
const toWebSearchResult = (hit: BackendSearchHit, url: string): WebSearchResult => ({
  type: 'web_search_result',
  title: hit.name?.trim() || '知识库文档',
  url,
  snippet: hit.chunkText ?? '',
  site_icon: null,
  site_name: '知识库',
  encrypted_content: '',
  page_age: rfc3339(hit.uploadTime),
})

/** 后端命中的分段按文档 URL 去重后转成来源卡片（流式事件与历史消息共用） */
export const toKnowledgeSearchResults = (hits: BackendSearchHit[]): WebSearchResult[] => {
  const seen = new Set<string>()
  const results: WebSearchResult[] = []
  for (const hit of hits) {
    const url = documentUrl(hit)
    if (!url || seen.has(url)) {
      continue
    }
    seen.add(url)
    results.push(toWebSearchResult(hit, url))
  }
  return results
}

const ZERO_USAGE = {
  input_tokens: 0,
  cache_creation_input_tokens: 0,
  cache_read_input_tokens: 0,
  output_tokens: 0,
}

/** 从请求消息里取出本轮问题文本；附件块不发送给 RAG 后端 */
const extractQuestion = (body: CreateMessageRequest): string => {
  for (let i = body.messages.length - 1; i >= 0; i -= 1) {
    const message = body.messages[i]
    if (message.role !== 'user') {
      continue
    }
    if (typeof message.content === 'string') {
      return message.content
    }
    return message.content
      .flatMap((block) => (block.type === 'text' ? [block.text] : []))
      .join('\n')
  }
  return ''
}

const titleFromQuestion = (question: string): string => {
  const clean = question.replace(/\s+/g, ' ').trim()
  return clean.length > 30 ? `${clean.slice(0, 30)}…` : clean
}

/** token / thinking 事件以 JSON 对象传输（`{"token":" word"}`），兼容旧的纯文本格式 */
const decodeTextDelta = (data: string, field: 'token' | 'thinking'): string => {
  if (!data) {
    return ''
  }
  if (data.startsWith('{')) {
    try {
      const payload = JSON.parse(data) as Record<string, unknown>
      const value = payload[field]
      if (typeof value === 'string') {
        return value
      }
    } catch {
      // 解析失败时按纯文本处理
    }
  }
  return data
}

/** 收集本轮用户消息里附带的文档 ID（图片附件为本地 id，不参与知识库过滤） */
const extractAttachedDocIds = (body: CreateMessageRequest): string[] => {
  const messages = body.messages
  if (!Array.isArray(messages)) {
    return []
  }
  for (let i = messages.length - 1; i >= 0; i--) {
    const message = messages[i]
    if (!message || message.role !== 'user' || !Array.isArray(message.content)) {
      continue
    }
    return message.content.flatMap((block) =>
      block.type === 'document' && block.source?.type === 'file' && block.source.file_id
        ? [block.source.file_id]
        : []
    )
  }
  return []
}

/**
 * POST /api/rag/stream，把后端的 token / done / error 事件翻译成 chat-demo 的
 * Anthropic 兼容流式事件，界面层（思考区、引用角标、续写）无需感知后端协议。
 */
export async function* streamMessage(
  apiKey: string,
  body: CreateMessageRequest,
  signal: AbortSignal,
  sessionId?: string
): AsyncGenerator<MessageStreamEvent> {
  void apiKey
  const question = extractQuestion(body)
  const search = body.tools.some((tool) => tool.type === 'deepseek_web_search')
  const docIds = extractAttachedDocIds(body)
  const response = await fetch(`${BASE_URL}/rag/stream`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'text/event-stream',
      ...authHeaders(),
    },
    body: JSON.stringify({
      question,
      sessionId,
      thinking: body.thinking.type === 'enabled',
      search,
      ...(docIds.length > 0 ? { docIds } : {}),
      ...(body.replaceLastTurn ? { replaceLastTurn: true } : {}),
      ...(body.attachments && body.attachments.length > 0
        ? { attachments: body.attachments }
        : {}),
    }),
    signal,
  })

  if (response.status === 401 || response.status === 403) {
    requireLogin()
    throw new ApiError('http', 'Unauthorized', response.status)
  }
  if (!response.ok) {
    throw await readErrorResponse(response)
  }
  const contentType = response.headers.get('Content-Type') ?? ''
  if (!response.body || !contentType.includes('text/event-stream')) {
    throw await readErrorResponse(response, 'protocol', '')
  }

  yield {
    type: 'message_start',
    message: { id: sessionId ?? 'ragsprout', model: body.model, usage: ZERO_USAGE },
  }

  // 后端每轮先发 thinking（启用思考时），再发 step / token；对应到各轮的思考块、步骤块与正文块
  let nextIndex = 0
  let blockIndex = -1
  let blockKind: 'none' | 'thinking' | 'text' = 'none'
  let lastTextBlockIndex = -1
  let answerLength = 0
  // 本轮思考已通过 thinking 事件流式下发：工具步骤不再重复携带 reasoning
  let sawThinkingThisRound = false

  for await (const { event, data } of readServerSentEvents(response.body, signal)) {
    if (event === 'search') {
      let payload: BackendSearchPayload
      try {
        payload = JSON.parse(data) as BackendSearchPayload
      } catch {
        throw new ApiError('protocol', data)
      }
      // 文档命中按 URL 去重（同一文档的多个分段只保留一张卡片）
      const results = toKnowledgeSearchResults(payload.results ?? [])
      if (blockKind !== 'none') {
        yield { type: 'content_block_stop', index: blockIndex }
        blockKind = 'none'
      }
      const query = payload.query || question
      const toolId = `doc-search-${nextIndex}`
      const toolIndex = nextIndex++
      yield {
        type: 'content_block_start',
        index: toolIndex,
        content_block: {
          type: 'server_tool_use',
          id: toolId,
          name: 'deepseek_web_search',
          input: { action: 'search', query, queries: [query] },
          caller: { type: 'direct' },
          kind: 'search',
        },
      }
      yield { type: 'content_block_stop', index: toolIndex }
      const resultIndex = nextIndex++
      yield {
        type: 'content_block_start',
        index: resultIndex,
        content_block: {
          type: 'web_search_tool_result',
          tool_use_id: toolId,
          content: results,
          kind: 'search',
        },
      }
      yield { type: 'content_block_stop', index: resultIndex }
      continue
    }
    if (event === 'step') {
      let payload: Partial<AgentStepBlock>
      try {
        payload = JSON.parse(data) as Partial<AgentStepBlock>
      } catch {
        throw new ApiError('protocol', data)
      }
      if (payload && typeof payload.tool === 'string') {
        // 第二轮思考开始前，先结束本轮思考块，让思考与工具步骤在同一条时间线上按顺序排列
        const streamedReasoning = sawThinkingThisRound
        sawThinkingThisRound = false
        if (blockKind === 'thinking') {
          yield { type: 'content_block_stop', index: blockIndex }
          blockKind = 'none'
        }
        yield {
          type: 'agent_step',
          step: {
            type: 'agent_step',
            stepIndex: typeof payload.stepIndex === 'number' ? payload.stepIndex : 0,
            toolCallId: typeof payload.toolCallId === 'string' ? payload.toolCallId : '',
            tool: payload.tool,
            argsSummary: payload.argsSummary ?? null,
            args: payload.args ?? null,
            status:
              payload.status === 'running' || payload.status === 'error'
                ? payload.status
                : 'success',
            summary: payload.summary ?? null,
            hits: typeof payload.hits === 'number' ? payload.hits : null,
            hitSources: Array.isArray(payload.hitSources)
              ? payload.hitSources.filter((name): name is string => typeof name === 'string')
              : null,
            results: Array.isArray(payload.results) ? payload.results : null,
            error: payload.error ?? null,
            durationMs: typeof payload.durationMs === 'number' ? payload.durationMs : null,
            reasoning: streamedReasoning ? null : (payload.reasoning ?? null),
            reasoningDurationMs:
              typeof payload.reasoningDurationMs === 'number' ? payload.reasoningDurationMs : null,
          },
        }
      }
      continue
    }
    if (event === 'thinking') {
      const thinking = decodeTextDelta(data, 'thinking')
      if (!thinking) {
        continue
      }
      if (blockKind !== 'thinking') {
        if (blockKind === 'text') {
          yield { type: 'content_block_stop', index: blockIndex }
        }
        blockIndex = nextIndex++
        blockKind = 'thinking'
        yield {
          type: 'content_block_start',
          index: blockIndex,
          content_block: { type: 'thinking', thinking: '', signature: '' },
        }
      }
      sawThinkingThisRound = true
      yield {
        type: 'content_block_delta',
        index: blockIndex,
        delta: { type: 'thinking_delta', thinking },
      }
      continue
    }
    if (event === 'token') {
      const token = decodeTextDelta(data, 'token')
      if (!token) {
        continue
      }
      if (blockKind !== 'text') {
        if (blockKind === 'thinking') {
          yield { type: 'content_block_stop', index: blockIndex }
          sawThinkingThisRound = false
        }
        blockIndex = nextIndex++
        lastTextBlockIndex = blockIndex
        blockKind = 'text'
        yield {
          type: 'content_block_start',
          index: blockIndex,
          content_block: { type: 'text', text: '' },
        }
      }
      answerLength += token.length
      yield {
        type: 'content_block_delta',
        index: blockIndex,
        delta: { type: 'text_delta', text: token },
      }
      continue
    }
    if (event === 'done') {
      let payload: BackendRagResponse
      try {
        payload = JSON.parse(data) as BackendRagResponse
      } catch {
        throw new ApiError('protocol', data)
      }
      // 工具路径在未触发工具调用时只发 done，正文需要在这里补发
      if (answerLength === 0 && payload.answer) {
        if (blockKind !== 'text') {
          if (blockKind === 'thinking') {
            yield { type: 'content_block_stop', index: blockIndex }
          }
          blockIndex = nextIndex++
          lastTextBlockIndex = blockIndex
          blockKind = 'text'
          yield {
            type: 'content_block_start',
            index: blockIndex,
            content_block: { type: 'text', text: '' },
          }
        }
        answerLength = payload.answer.length
        yield {
          type: 'content_block_delta',
          index: blockIndex,
          delta: { type: 'text_delta', text: payload.answer },
        }
      }
      if (Array.isArray(payload.webSources) && payload.webSources.length > 0) {
        yield {
          type: 'agent_web_sources',
          sources: payload.webSources.flatMap((item) => {
            if (!item || typeof item.url !== 'string' || !item.url) {
              return []
            }
            return [
              {
                title: typeof item.title === 'string' ? item.title : item.url,
                url: item.url,
                siteName: item.siteName ?? null,
                date: item.date ?? null,
                snippet: item.snippet ?? null,
                siteIcon: item.siteIcon ?? null,
              },
            ]
          }),
        }
      }
      if (blockKind === 'none') {
        blockIndex = nextIndex++
        lastTextBlockIndex = blockIndex
        blockKind = 'text'
        yield {
          type: 'content_block_start',
          index: blockIndex,
          content_block: { type: 'text', text: '' },
        }
      }
      // 最终 thinking 可能晚于正文 token 到达，此时正文块已 stop，但仍需把 citations 挂回正文块
      if (lastTextBlockIndex >= 0) {
        for (const citation of mapCitations(payload.citations)) {
          yield {
            type: 'content_block_delta',
            index: lastTextBlockIndex,
            delta: { type: 'citations_delta', citation },
          }
        }
      }
      yield { type: 'content_block_stop', index: blockIndex }
      yield {
        type: 'message_delta',
        delta: {
          stop_reason: 'end_turn',
          stop_sequence: null,
          title: titleFromQuestion(question),
        },
        usage: ZERO_USAGE,
      }
      yield { type: 'message_stop' }
      return
    }
    if (event === 'error') {
      let message = data
      try {
        const payload = JSON.parse(data) as { message?: string; errorMessage?: string }
        message = payload.message || payload.errorMessage || message
      } catch {
        // 非 JSON 错误帧直接使用原文
      }
      throw new ApiError('stream', message)
    }
  }
  // 服务端没有提供错误内容时保持为空，不推测断流原因。
  throw new ApiError('interrupted', '')
}
