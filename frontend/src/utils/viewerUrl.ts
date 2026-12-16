/** 独立文档查看页的 hash 路由：`#/viewer/<docId>`（整页只显示 viewer，无侧边栏） */
const VIEWER_HASH = /^#\/viewer\/([^/?#]+)$/

/** 从当前 URL 的 hash 解析独立查看页的文档 ID */
export const viewerDocIdFromHash = (hash: string): string | null => {
  const match = VIEWER_HASH.exec(hash)
  if (!match) {
    return null
  }
  try {
    return decodeURIComponent(match[1])
  } catch {
    return null
  }
}

/** 新标签页打开的独立查看器地址 */
export const knowledgeViewerUrl = (docId: string): string => {
  const url = new URL(window.location.href)
  url.hash = `/viewer/${encodeURIComponent(docId)}`
  return url.toString()
}
