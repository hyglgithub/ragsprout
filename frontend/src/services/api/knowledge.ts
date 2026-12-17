import { apiFetch, request } from './client.js'

export type KnowledgeDoc = {
  id: string
  name: string
  source: string
  uploadTime: string
  chunkCount: number
  folderId: string | null
  sortOrder: number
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
  /** 默认文件名（IMG_xxx、新建文档等）被自动替换为解析出的标题 */
  autoRenamed?: boolean
  originalName?: string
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
  return apiFetch<UploadResult>('/api/documents/upload', { method: 'POST', body })
}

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

export const reindexKnowledgeDocument = (docId: string): Promise<ReindexResult> =>
  apiFetch<ReindexResult>(`/api/documents/${encodeURIComponent(docId)}/reindex`, {
    method: 'POST',
  })

/** 获取文档原始文件（带鉴权头），供 @file-viewer 预览 */
export const fetchKnowledgeFile = async (doc: Pick<KnowledgeDoc, 'id' | 'name'>): Promise<File> => {
  const response = await request(`/api/documents/${encodeURIComponent(doc.id)}/preview`, {
    method: 'GET',
  })
  const blob = await response.blob()
  return new File([blob], doc.name, { type: blob.type || 'application/octet-stream' })
}
