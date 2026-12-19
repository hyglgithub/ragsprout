import { openDB, type DBSchema, type IDBPDatabase } from 'idb'
import {
  apiFetch,
  mapCitations,
  toKnowledgeSearchResults,
  type BackendSearchHit,
} from '../api/client.js'
import {
  toSessionSummary,
  type FileAttachment,
  type Message,
  type ReplyBlock,
  type Session,
  type SessionSummary,
} from './types.js'

/** IndexedDB 存储结构版本；新增或调整存储、索引时递增。 */
const DB_VERSION = 11

/** 文件原件按附件的本地 id 存储，所有引用同一 id 的消息共用一份；用于缩略图、打开查看。 */
export type StoredFile = {
  id: string
  blob: Blob
}

/** 文件引用留在摘要中，删除会话时通过索引判断原件是否仍被引用。 */
type StoredSessionSummary = SessionSummary & { fileIds: string[] }

interface ChatDB extends DBSchema {
  /** 历史导入的暂存与旧版本数据；当前会话以服务端为准 */
  sessions: { key: string; value: Session }
  sessionSummaries: {
    key: string
    value: StoredSessionSummary
    indexes: { fileIds: string }
  }
  /** 当前使用的文件原件 */
  files: { key: string; value: StoredFile }
  sessionsStaging: { key: string; value: Session }
  filesStaging: { key: string; value: StoredFile }
}

let dbPromise: Promise<IDBPDatabase<ChatDB>> | null = null

const storedSummary = (session: Session): StoredSessionSummary => ({
  ...toSessionSummary(session),
  fileIds: [
    ...new Set(
      session.messages.flatMap((message) =>
        message.role === 'user' ? message.files.map((file) => file.id) : []
      )
    ),
  ],
})

const abortTransaction = (tx: { abort(): void }) => {
  try {
    tx.abort()
  } catch {
    // 事务已因请求失败中止。
  }
}

const getDB = () =>
  (dbPromise ??= openDB<ChatDB>('chat-demo', DB_VERSION, {
    upgrade(db, _oldVersion, _newVersion, tx) {
      for (const name of ['sessions', 'files', 'sessionsStaging', 'filesStaging'] as const) {
        if (!db.objectStoreNames.contains(name)) {
          db.createObjectStore(name, { keyPath: 'id' })
        }
      }
      const summaries = db.objectStoreNames.contains('sessionSummaries')
        ? tx.objectStore('sessionSummaries')
        : db.createObjectStore('sessionSummaries', { keyPath: 'id' })
      if (!summaries.indexNames.contains('fileIds')) {
        summaries.createIndex('fileIds', 'fileIds', { multiEntry: true })
      }
    },
  }).catch((error: unknown) => {
    dbPromise = null
    throw error
  }))

// ---------- 会话：以 RagSprout 后端为准 ----------

type BackendSessionRow = {
  sessionId: string
  title?: string | null
  lastMessage?: string | null
  lastTime?: string | null
  createdAt?: string | null
  messageCount?: number
  pinned?: boolean | number | null
  pinnedAt?: string | null
}

type BackendCitation = {
  source?: string
  sourceUrl?: string
  chunkContent?: string
}

type BackendAgentStep = {
  stepIndex?: number
  toolCallId?: string
  tool?: string
  argsSummary?: string | null
  args?: Record<string, unknown> | null
  status?: string | null
  summary?: string | null
  hits?: number | null
  hitSources?: string[] | null
  results?: Array<{
    title?: string
    url?: string
    siteName?: string | null
    date?: string | null
    snippet?: string | null
    siteIcon?: string | null
  }> | null
  error?: string | null
  durationMs?: number | null
  reasoning?: string | null
  reasoningDurationMs?: number | null
}

type BackendMessageRow = {
  role: 'user' | 'assistant'
  content?: string | null
  timestamp?: string | null
  citations?: BackendCitation[] | null
  thinking?: string | null
  thinkingSeconds?: number | null
  thinkingDurationMs?: number | null
  searchResults?: BackendSearchHit[] | null
  agentSteps?: BackendAgentStep[] | null
  interrupted?: boolean | number | null
  attachments?: unknown[] | null
}

/** SQLite datetime('now') 是 UTC 的 "YYYY-MM-DD HH:MM:SS"，补上 T / Z 后按 UTC 解析 */
const parseTime = (value: unknown): number => {
  if (typeof value === 'number') {
    return value
  }
  if (typeof value !== 'string' || !value.trim()) {
    return Date.now()
  }
  const iso = value.trim().replace(' ', 'T')
  const zoned = /(?:Z|[+-]\d{2}:?\d{2})$/.test(iso) ? iso : `${iso}Z`
  const parsed = Date.parse(zoned)
  return Number.isNaN(parsed) ? Date.now() : parsed
}

/** 已经同步到后端的标题，避免每次流式落盘都重复 PUT */
const syncedTitles = new Map<string, string>()

export const loadSessionSummaries = async (): Promise<SessionSummary[]> => {
  const data = await apiFetch<{ sessions?: BackendSessionRow[] }>('/api/rag/sessions')
  const summaries = (data.sessions ?? []).map(
    (row): SessionSummary => ({
      id: String(row.sessionId),
      title: row.title ?? '',
      createdAt: parseTime(row.createdAt ?? row.lastTime),
      updatedAt: parseTime(row.lastTime ?? row.createdAt),
      ...(row.pinned === true || row.pinned === 1 ? { pinned: true } : {}),
      ...(row.pinnedAt ? { pinnedAt: parseTime(row.pinnedAt) } : {}),
    })
  )
  for (const summary of summaries) {
    if (summary.title) {
      syncedTitles.set(summary.id, summary.title)
    }
  }
  return summaries
}

/** 读取会话消息并还原成 chat-demo 的线性消息结构 */
export const loadSession = async (id: string): Promise<Session | undefined> => {
  const data = await apiFetch<{ messages?: BackendMessageRow[] }>(
    `/api/rag/sessions/${encodeURIComponent(id)}/messages`
  )
  const messages: Message[] = (data.messages ?? []).map((row, index) => {
    const createdAt = parseTime(row.timestamp)
    if (row.role === 'user') {
      const rawFiles = Array.isArray(row.attachments) ? row.attachments : []
      const files: FileAttachment[] = rawFiles.flatMap((item) => {
        if (!item || typeof item !== 'object') {
          return []
        }
        const meta = item as Record<string, unknown>
        const name = typeof meta.name === 'string' ? meta.name : ''
        const serverId = typeof meta.serverId === 'string' ? meta.serverId : null
        const fileId = typeof meta.id === 'string' && meta.id ? meta.id : serverId
        if (!name || !fileId) {
          return []
        }
        const isImage = meta.isImage === true
        return [
          {
            id: fileId,
            serverId,
            name,
            size: typeof meta.size === 'number' ? meta.size : 0,
            isImage,
            mimeType: typeof meta.mimeType === 'string' ? meta.mimeType : '',
            ...(isImage ? { imageSizeChecked: true } : {}),
          },
        ]
      })
      return {
        id: `${id}-${index}`,
        role: 'user',
        content: row.content ?? '',
        files,
        createdAt,
      }
    }
    const blocks: ReplyBlock[] = []
    // agent 执行步骤：刷新后恢复执行过程与网页来源
    const rawSteps = Array.isArray(row.agentSteps) ? row.agentSteps : []
    for (const step of rawSteps) {
      if (!step || typeof step.tool !== 'string') {
        continue
      }
      const rawStatus = step.status
      const status = rawStatus === 'running' ? 'error' : rawStatus === 'error' ? 'error' : 'success'
      blocks.push({
        type: 'agent_step',
        stepIndex: typeof step.stepIndex === 'number' ? step.stepIndex : 0,
        toolCallId: typeof step.toolCallId === 'string' ? step.toolCallId : '',
        tool: step.tool,
        argsSummary: step.argsSummary ?? null,
        args: step.args ?? null,
        status,
        summary: step.summary ?? null,
        hits: typeof step.hits === 'number' ? step.hits : null,
        hitSources: Array.isArray(step.hitSources)
          ? step.hitSources.filter((name): name is string => typeof name === 'string')
          : null,
        results: Array.isArray(step.results)
          ? step.results.flatMap((item) => {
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
            })
          : null,
        error: step.error ?? null,
        durationMs: typeof step.durationMs === 'number' ? step.durationMs : null,
        reasoning: step.reasoning ?? null,
        reasoningDurationMs:
          typeof step.reasoningDurationMs === 'number' ? step.reasoningDurationMs : null,
      })
    }
    // 智能搜索命中的文档：还原为搜索工具块，刷新后仍显示来源汇总与来源卡片
    const searchHits = row.searchResults ?? []
    if (searchHits.length > 0) {
      const results = toKnowledgeSearchResults(searchHits)
      if (results.length > 0) {
        const toolId = `${id}-${index}-search`
        blocks.push({
          type: 'server_tool_use',
          id: toolId,
          name: 'deepseek_web_search',
          input: { action: 'search', query: '', queries: [] },
          caller: { type: 'direct' },
          kind: 'search',
        })
        blocks.push({
          type: 'web_search_tool_result',
          tool_use_id: toolId,
          content: results,
          kind: 'search',
        })
      }
    }
    // 深度思考过程：还原为思考块，刷新后仍可展开查看
    const thinking = row.thinking?.trim()
    if (thinking) {
      blocks.push({
        type: 'thinking',
        thinking: row.thinking ?? '',
        signature: '',
        ...(typeof row.thinkingDurationMs === 'number'
          ? { durationMs: row.thinkingDurationMs }
          : typeof row.thinkingSeconds === 'number'
            ? { elapsedSeconds: row.thinkingSeconds }
            : {}),
      })
    }
    blocks.push({
      type: 'text',
      text: row.content ?? '',
      citations: mapCitations(row.citations),
    })
    // 流中断且尚无正文时后端仍会保存已完成步骤/思考；无正文的历史轮按“已停止”展示，
    // 避免执行过程面板被当作正常完成。
    const interrupted =
      row.interrupted === true ||
      (typeof row.interrupted === 'number' && row.interrupted !== 0) ||
      ((row.content ?? '').trim() === '' &&
        (rawSteps.length > 0 || (row.thinking ?? '').trim() !== ''))
    return {
      id: `${id}-${index}`,
      role: 'assistant',
      createdAt,
      model: null,
      prefix: false,
      status: interrupted ? 'stopped' : 'done',
      blocks,
    }
  })
  const createdAt = messages[0]?.createdAt ?? Date.now()
  return {
    id,
    title: '',
    createdAt,
    updatedAt: messages.at(-1)?.createdAt ?? createdAt,
    messages,
    rootMessageId: undefined,
  }
}

const syncTitle = (session: Session) => {
  const title = session.title.trim()
  if (!title || syncedTitles.get(session.id) === title) {
    return
  }
  syncedTitles.set(session.id, title)
  void apiFetch<unknown>(`/api/rag/sessions/${encodeURIComponent(session.id)}`, {
    method: 'PUT',
    body: JSON.stringify({ title }),
  }).catch((error: unknown) => {
    syncedTitles.delete(session.id)
    reportStorageError('rename session')(error)
  })
}

/** 消息由后端在流式生成时持久化；这里只保存本地附件原件并同步标题 */
export const saveSession = async (session: Session, files: StoredFile[] = []): Promise<void> => {
  await putFiles('files', files)
  syncTitle(session)
}

export const renameSession = async (id: string, title: string): Promise<void> => {
  syncedTitles.set(id, title)
  await apiFetch<unknown>(`/api/rag/sessions/${encodeURIComponent(id)}`, {
    method: 'PUT',
    body: JSON.stringify({ title }),
  })
}

/** 批量置顶或取消置顶会话 */
export const setSessionsPinned = async (sessionIds: string[], pinned: boolean): Promise<void> => {
  await apiFetch<unknown>('/api/rag/sessions/batch-pin', {
    method: 'POST',
    body: JSON.stringify({ sessionIds, pinned }),
  })
}

export const deleteSession = async (sessionId: string): Promise<void> => {
  await apiFetch<unknown>(`/api/rag/sessions/${encodeURIComponent(sessionId)}`, {
    method: 'DELETE',
  })
  syncedTitles.delete(sessionId)
}

export type SessionSearchHit = {
  sessionId: string
  title: string
  matchedPreview: string
  createdAt: string
}

/** 搜索聊天记录（后端按消息内容匹配） */
export const searchSessionMessages = async (
  query: string,
  signal?: AbortSignal
): Promise<SessionSearchHit[]> => {
  const data = await apiFetch<{
    sessions?: {
      sessionId?: string
      title?: string | null
      matchedPreview?: string | null
      createdAt?: string | null
    }[]
  }>(`/api/rag/sessions/search?q=${encodeURIComponent(query)}`, { signal })
  return (data.sessions ?? [])
    .filter((row): row is {
      sessionId: string
      title?: string | null
      matchedPreview?: string | null
      createdAt?: string | null
    } => typeof row.sessionId === 'string')
    .map((row) => ({
      sessionId: row.sessionId,
      title: row.title ?? '',
      matchedPreview: row.matchedPreview ?? '',
      createdAt: row.createdAt ?? '',
    }))
}

// ---------- 本地文件与导入暂存 ----------

const putFiles = async (store: 'files' | 'filesStaging', files: StoredFile[]) => {
  if (!files.length) {
    return
  }
  const tx = (await getDB()).transaction(store, 'readwrite')
  await Promise.all([...files.map((file) => tx.store.put(file)), tx.done])
}

export const saveFiles = (files: StoredFile[]): Promise<void> => putFiles('files', files)

export const loadFile = async (id: string): Promise<Blob | undefined> =>
  (await (await getDB()).get('files', id))?.blob

export const clearStaging = async (): Promise<void> => {
  const tx = (await getDB()).transaction(['sessionsStaging', 'filesStaging'], 'readwrite')
  await Promise.all([
    tx.objectStore('sessionsStaging').clear(),
    tx.objectStore('filesStaging').clear(),
    tx.done,
  ])
}

export const addStagingSessions = async (sessions: Session[]): Promise<void> => {
  if (!sessions.length) {
    return
  }
  const tx = (await getDB()).transaction('sessionsStaging', 'readwrite')
  await Promise.all([...sessions.map((session) => tx.store.add(session)), tx.done])
}

export const saveStagingFiles = (files: StoredFile[]): Promise<void> =>
  putFiles('filesStaging', files)

export const updateStagingFileTypes = async (
  types: ReadonlyMap<string, string>,
  sessionIds: ReadonlySet<string>
): Promise<void> => {
  if (sessionIds.size === 0) {
    return
  }
  const tx = (await getDB()).transaction('sessionsStaging', 'readwrite')
  await Promise.all([
    (async () => {
      try {
        for (const id of sessionIds) {
          const session = await tx.store.get(id)
          if (!session) {
            continue
          }
          let changed = false
          for (const message of session.messages) {
            if (message.role !== 'user') {
              continue
            }
            for (const file of message.files) {
              const type = types.get(file.id) ?? ''
              if (file.mimeType !== type) {
                file.mimeType = type
                changed = true
              }
            }
          }
          if (changed) {
            await tx.store.put(session)
          }
        }
      } catch (error) {
        abortTransaction(tx)
        throw error
      }
    })(),
    tx.done,
  ])
}

/** 导入完成后用暂存替换正式数据；当前导入入口暂未启用，保留给后续接入后端批量导入。 */
export const commitStaging = async (): Promise<SessionSummary[]> => {
  const summaries: SessionSummary[] = []
  const tx = (await getDB()).transaction(
    ['sessions', 'sessionSummaries', 'files', 'sessionsStaging', 'filesStaging'],
    'readwrite'
  )
  const move = async (from: 'sessionsStaging' | 'filesStaging', to: 'sessions' | 'files') => {
    try {
      const target = tx.objectStore(to)
      await target.clear()
      if (to === 'sessions') {
        await tx.objectStore('sessionSummaries').clear()
      }
      for (
        let cursor = await tx.objectStore(from).openCursor();
        cursor;
        cursor = await cursor.continue()
      ) {
        await target.put(cursor.value)
        if (to === 'sessions') {
          const summary = storedSummary(cursor.value as Session)
          await tx.objectStore('sessionSummaries').put(summary)
          summaries.push(toSessionSummary(summary))
        }
      }
      await tx.objectStore(from).clear()
    } catch (error) {
      abortTransaction(tx)
      throw error
    }
  }
  await Promise.all([move('sessionsStaging', 'sessions'), move('filesStaging', 'files'), tx.done])
  return summaries
}

/** 本地存储失败不打断对话，只在控制台留痕 */
export const reportStorageError = (action: string) => (error: unknown) => {
  // eslint-disable-next-line no-console
  console.error(`[storage] ${action} failed`, error)
}
