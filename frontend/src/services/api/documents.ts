import { apiFetch } from './client.js'

export type DocumentInfo = {
  id: string
  name: string
  source: string
  uploadTime: string
  chunkCount: number
}

export type ChunkInfo = {
  milvusId: string
  chunkText: string
  chunkIndex: number
  source: string
}

export const listDocuments = async (): Promise<DocumentInfo[]> => {
  const data = await apiFetch<{ documents: DocumentInfo[] }>('/api/documents')
  return data.documents
}

export const uploadDocument = (file: File): Promise<DocumentInfo> => {
  const body = new FormData()
  body.append('file', file)
  return apiFetch<DocumentInfo>('/api/documents/upload', { method: 'POST', body })
}

export const deleteDocument = (docId: string) =>
  apiFetch<unknown>(`/api/documents/${encodeURIComponent(docId)}`, { method: 'DELETE' })

export const listChunks = async (docId: string): Promise<ChunkInfo[]> => {
  const data = await apiFetch<{ chunks: ChunkInfo[] }>(
    `/api/documents/${encodeURIComponent(docId)}/chunks`
  )
  return data.chunks
}

export const deleteChunk = (milvusId: string, docId: string) =>
  apiFetch<unknown>(
    `/api/documents/chunks/${encodeURIComponent(milvusId)}?docId=${encodeURIComponent(docId)}`,
    { method: 'DELETE' }
  )

export const addChunk = (docId: string, text: string) =>
  apiFetch<unknown>(`/api/documents/${encodeURIComponent(docId)}/chunks`, {
    method: 'POST',
    body: JSON.stringify({ text }),
  })

export const updateChunk = (
  milvusId: string,
  text: string
): Promise<{ status?: string; milvusId?: string }> =>
  apiFetch<{ status?: string; milvusId?: string }>(
    `/api/documents/chunks/${encodeURIComponent(milvusId)}`,
    {
      method: 'PUT',
      body: JSON.stringify({ text }),
    }
  )

export const documentDownloadUrl = (docId: string) =>
  `/api/documents/${encodeURIComponent(docId)}/download`

export const documentPreviewUrl = (docId: string) =>
  `/api/documents/${encodeURIComponent(docId)}/preview`
