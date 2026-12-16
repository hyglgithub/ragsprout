import type { ReactNode } from 'react'

/** 将文本中命中的关键词用 <mark> 包裹（大小写不敏感） */
export const highlightMatch = (
  text: string,
  keyword: string,
  markClassName?: string
): ReactNode => {
  const query = keyword.trim()
  if (!query) {
    return text
  }
  const lower = text.toLowerCase()
  const lowerQuery = query.toLowerCase()
  const parts: ReactNode[] = []
  let index = 0
  let key = 0
  let found = lower.indexOf(lowerQuery, index)
  while (found >= 0) {
    if (found > index) {
      parts.push(text.slice(index, found))
    }
    parts.push(
      <mark key={key++} className={markClassName}>
        {text.slice(found, found + query.length)}
      </mark>
    )
    index = found + query.length
    found = lower.indexOf(lowerQuery, index)
  }
  if (index < text.length) {
    parts.push(text.slice(index))
  }
  return parts
}
