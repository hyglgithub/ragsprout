import { apiFetch, request } from './client.js'

export type KnowledgeDoc = {
  id: string
  name: string
  source: string
  uploadTime: string
  chunkCount: number
  folderId: string | null
  sortOrder: number
  /** 网页导入文档的原始链接与抓取时间 */
  importUrl?: string
  importedAt?: string
  /** 后台处理状态：processing | indexed | unindexed | failed */
  status?: KnowledgeDocStatus
  stage?: string
  progress?: number
  error?: string
  fileSize?: number
  startedAt?: string
  finishedAt?: string
}

export type KnowledgeDocStatus = 'processing' | 'indexed' | 'unindexed' | 'failed' | string

export type DocStatusResult = KnowledgeDoc & {
  indexed: boolean
}

export type KnowledgeFolder = {
  id: string
  name: string
  sortOrder: number
  documents: KnowledgeDoc[]
}

export type KnowledgeTree = {
  folders: KnowledgeFolder[]
  rootDocuments: KnowledgeDoc[]
}

export type KnowledgeSearchHit = {
  docId: string
  name: string
  folderId: string | null
  snippet: string
  matchedIn: 'title' | 'content'
  score: number
}

export type UploadResult = KnowledgeDoc & {
  indexed: boolean
  warning?: string
  duplicate?: boolean
  status?: KnowledgeDocStatus
  stage?: string
  progress?: number
  error?: string
  /** 默认文件名（IMG_xxx、新建文档等）被自动替换为解析出的标题 */
  autoRenamed?: boolean
  originalName?: string
  /** 网页导入返回的标题与元数据 */
  title?: string
  author?: string
  publishTime?: string
}

export type DeleteFolderResult = {
  status: string
  deletedDocuments: number
  failedDocuments: string[]
}

export type ReindexResult = {
  id: string
  name: string
  indexed: boolean
  chunkCount: number
  status?: KnowledgeDocStatus
  stage?: string
  progress?: number
}

export const fetchKnowledgeTree = (): Promise<KnowledgeTree> =>
  apiFetch<KnowledgeTree>('/api/knowledge/tree')

export const createFolder = (name: string): Promise<KnowledgeFolder> =>
  apiFetch<KnowledgeFolder>('/api/folders', {
    method: 'POST',
    body: JSON.stringify({ name }),
  })

export const updateFolder = (
  folderId: string,
  patch: { name?: string; position?: number }
): Promise<KnowledgeFolder> =>
  apiFetch<KnowledgeFolder>(`/api/folders/${encodeURIComponent(folderId)}`, {
    method: 'PATCH',
    body: JSON.stringify(patch),
  })

export const deleteFolder = (folderId: string): Promise<DeleteFolderResult> =>
  apiFetch<DeleteFolderResult>(`/api/folders/${encodeURIComponent(folderId)}`, {
    method: 'DELETE',
  })

export const uploadKnowledgeDocument = (
  file: File,
  folderId: string | null
): Promise<UploadResult> => {
  const body = new FormData()
  body.append('file', file)
  if (folderId) {
    body.append('folderId', folderId)
  }
  return apiFetch<UploadResult>('/api/documents/upload-async', { method: 'POST', body })
}

export const importKnowledgeUrl = (
  url: string,
  folderId: string | null
): Promise<UploadResult> =>
  apiFetch<UploadResult>('/api/documents/import-url', {
    method: 'POST',
    body: JSON.stringify({ url, folderId }),
  })

export const renameKnowledgeDocument = (docId: string, name: string): Promise<KnowledgeDoc> =>
  apiFetch<KnowledgeDoc>(`/api/documents/${encodeURIComponent(docId)}`, {
    method: 'PATCH',
    body: JSON.stringify({ name }),
  })

export const moveKnowledgeDocument = (
  docId: string,
  folderId: string | null,
  position: number
): Promise<KnowledgeDoc> =>
  apiFetch<KnowledgeDoc>(`/api/documents/${encodeURIComponent(docId)}/location`, {
    method: 'PUT',
    body: JSON.stringify({ folderId, position }),
  })

export const copyKnowledgeDocument = (
  docId: string,
  folderId: string | null,
  position: number
): Promise<KnowledgeDoc> =>
  apiFetch<KnowledgeDoc>(`/api/documents/${encodeURIComponent(docId)}/copy`, {
    method: 'POST',
    body: JSON.stringify({ folderId, position }),
  })

export const searchKnowledgeDocuments = (
  query: string,
  signal?: AbortSignal
): Promise<{ results: KnowledgeSearchHit[]; total: number }> =>
  apiFetch<{ results: KnowledgeSearchHit[]; total: number }>(
    `/api/documents/search?q=${encodeURIComponent(query)}&limit=20`,
    { signal }
  )

export const deleteKnowledgeDocument = (docId: string): Promise<unknown> =>
  apiFetch<unknown>(`/api/documents/${encodeURIComponent(docId)}`, { method: 'DELETE' })

export type BatchOperationResult = {
  status: string
  deleted?: number
  moved?: number
  ids?: string[]
  failedDocuments?: string[]
  started?: string[]
  skipped?: { id: string; reason: string }[]
}

export const batchDeleteKnowledgeDocuments = (docIds: string[]): Promise<BatchOperationResult> =>
  apiFetch<BatchOperationResult>('/api/documents/batch-delete', {
    method: 'POST',
    body: JSON.stringify({ docIds }),
  })

export const batchMoveKnowledgeDocuments = (
  docIds: string[],
  folderId: string | null
): Promise<BatchOperationResult> =>
  apiFetch<BatchOperationResult>('/api/documents/batch-move', {
    method: 'POST',
    body: JSON.stringify({ docIds, folderId }),
  })

export const batchReindexKnowledgeDocuments = (docIds: string[]): Promise<BatchOperationResult> =>
  apiFetch<BatchOperationResult>('/api/documents/batch-reindex', {
    method: 'POST',
    body: JSON.stringify({ docIds }),
  })

export const reindexKnowledgeDocument = (docId: string): Promise<ReindexResult> =>
  apiFetch<ReindexResult>(`/api/documents/${encodeURIComponent(docId)}/reindex-async`, {
    method: 'POST',
  })

export const fetchKnowledgeDocStatus = (docId: string): Promise<DocStatusResult> =>
  apiFetch<DocStatusResult>(`/api/documents/${encodeURIComponent(docId)}/status`)

/** 获取文档原始文件（带鉴权头），供 @file-viewer 预览 */
export const fetchKnowledgeFile = async (doc: Pick<KnowledgeDoc, 'id' | 'name'>): Promise<File> => {
  const response = await request(`/api/documents/${encodeURIComponent(doc.id)}/preview`, {
    method: 'GET',
  })
  const blob = await response.blob()
  return new File([blob], doc.name, { type: blob.type || 'application/octet-stream' })
}
