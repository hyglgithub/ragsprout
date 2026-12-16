import type { KnowledgeDoc, KnowledgeFolder, KnowledgeTree } from '../../services/api/knowledge.js'

export type { KnowledgeDoc, KnowledgeFolder, KnowledgeTree }

/** 展开当前文档所在的文件夹，返回新的展开集合 */
export const expandFolderOfDoc = (
  tree: KnowledgeTree,
  docId: string | null,
  expanded: ReadonlySet<string>
): Set<string> => {
  const next = new Set(expanded)
  if (!docId) {
    return next
  }
  const folder = tree.folders.find((item) => item.documents.some((doc) => doc.id === docId))
  if (folder) {
    next.add(folder.id)
  }
  return next
}

export const findDoc = (tree: KnowledgeTree, docId: string): KnowledgeDoc | undefined => {
  for (const folder of tree.folders) {
    const hit = folder.documents.find((doc) => doc.id === docId)
    if (hit) {
      return hit
    }
  }
  return tree.rootDocuments.find((doc) => doc.id === docId)
}

/** 目录树中的第一份文档：先根目录文档，再文件夹内文档（与 litedocs 顺序一致） */
export const firstDocInTree = (tree: KnowledgeTree): KnowledgeDoc | undefined => {
  if (tree.rootDocuments.length > 0) {
    return tree.rootDocuments[0]
  }
  for (const folder of tree.folders) {
    if (folder.documents.length > 0) {
      return folder.documents[0]
    }
  }
  return undefined
}

export const allFolderIds = (tree: KnowledgeTree): string[] => tree.folders.map((f) => f.id)

export const anyFolderExpanded = (tree: KnowledgeTree, expanded: ReadonlySet<string>): boolean =>
  tree.folders.some((folder) => expanded.has(folder.id))

/** 当前文档是否位于文件夹中，返回该文件夹（根目录返回 null） */
export const folderOfDoc = (tree: KnowledgeTree, docId: string | null): string | null => {
  if (!docId) {
    return null
  }
  const folder = tree.folders.find((item) => item.documents.some((doc) => doc.id === docId))
  return folder ? folder.id : null
}

/** 没有文件的旧文档（chunkCount=0 的副本也允许预览）仍展示在树里 */
export const folderHasDocs = (folder: KnowledgeFolder): boolean => folder.documents.length > 0
