import clsx from 'clsx'
import {
  useEffect,
  useRef,
  useState,
  type KeyboardEvent as ReactKeyboardEvent,
} from 'react'
import { useTranslate } from '../../i18n/index.js'
import { searchKnowledgeDocuments, type KnowledgeSearchHit } from '../../services/api/knowledge.js'
import { errorMessage } from '../../services/api/errors.js'
import { IconFileText16, IconLoadingOutline16, IconSearchWarningOutline16 } from '../base/icons.js'
import { highlightMatch } from '../base/highlight.js'
import { SearchModal } from '../search/SearchModal.js'
import searchStyles from '../search/SearchModal.module.css'

/** 搜索命中预览来自分块原文，去掉 Markdown 标记后再展示 */
const cleanSnippet = (text: string) =>
  text
    .replace(/#{1,6}\s+/g, '')
    .replace(/\|/g, ' ')
    .replace(/-{4,}/g, ' ')
    .replace(/(^|\s)[-*+]\s+/gm, '$1')
    .replace(/[`*_~]/g, '')
    .replace(/\s+/g, ' ')
    .trim()

/** Ctrl/Cmd + K 搜索弹框：标题 + 正文搜索，防抖 250ms，回车 / 点击定位文档 */
export const SearchDialog = ({
  onClose,
  onSelect,
}: {
  onClose: () => void
  onSelect: (docId: string) => void
}) => {
  const t = useTranslate()
  const [query, setQuery] = useState('')
  const [results, setResults] = useState<KnowledgeSearchHit[] | null>(null)
  const [, setLoading] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [activeIndex, setActiveIndex] = useState(0)
  const inputRef = useRef<HTMLInputElement>(null)

  useEffect(() => {
    inputRef.current?.focus()
  }, [])

  useEffect(() => {
    const trimmed = query.trim()
    if (!trimmed) {
      setResults(null)
      setLoading(false)
      setError(null)
      return
    }
    const controller = new AbortController()
    const timer = window.setTimeout(async () => {
      setLoading(true)
      setError(null)
      try {
        const data = await searchKnowledgeDocuments(trimmed, controller.signal)
        if (controller.signal.aborted) {
          return
        }
        setResults(data.results)
        setActiveIndex(0)
      } catch (cause) {
        if (controller.signal.aborted) {
          return
        }
        setError(errorMessage(cause, t('knowledgeUnknownError')))
        setResults([])
      } finally {
        if (!controller.signal.aborted) {
          setLoading(false)
        }
      }
    }, 250)
    return () => {
      window.clearTimeout(timer)
      controller.abort()
    }
  }, [query, t])

  const choose = (item: KnowledgeSearchHit | undefined) => {
    if (!item) {
      return
    }
    onSelect(item.docId)
    onClose()
  }

  const handleKeyDown = (event: ReactKeyboardEvent<HTMLDivElement>) => {
    if (!results || results.length === 0) {
      return
    }
    if (event.key === 'ArrowDown') {
      event.preventDefault()
      setActiveIndex((index) => Math.min(index + 1, results.length - 1))
    } else if (event.key === 'ArrowUp') {
      event.preventDefault()
      setActiveIndex((index) => Math.max(index - 1, 0))
    } else if (event.key === 'Enter') {
      event.preventDefault()
      choose(results[Math.min(activeIndex, results.length - 1)])
    }
  }

  return (
    <SearchModal
      placeholder={t('knowledgeSearchPlaceholder')}
      query={query}
      onQueryChange={setQuery}
      onClose={onClose}
      inputRef={inputRef}
      onKeyDown={handleKeyDown}
      showBody={query.trim().length > 0}
    >
      {error ? (
        <div className={clsx(searchStyles.empty, searchStyles.emptyError)}>
          <span>{error}</span>
        </div>
      ) : results && results.length === 0 ? (
        <div className={searchStyles.empty}>
          <span className={searchStyles.emptyIcon}>
            <IconSearchWarningOutline16 />
          </span>
          <span>{t('knowledgeSearchNoResult')}</span>
        </div>
      ) : results ? (
        <div className={searchStyles.scroll}>
          {results.map((item, index) => (
            <button
              key={item.docId}
              type="button"
              role="option"
              aria-selected={index === activeIndex}
              className={clsx(
                searchStyles.row,
                index === activeIndex && searchStyles.rowActive
              )}
              onMouseEnter={() => setActiveIndex(index)}
              onClick={() => choose(item)}
            >
              <span className={searchStyles.rowIcon}>
                <IconFileText16 />
              </span>
              <span className={searchStyles.rowBody}>
                <span className={searchStyles.rowLine}>
                  <span className={searchStyles.rowTitle}>
                    {highlightMatch(item.name, query, searchStyles.markTitle)}
                  </span>
                  <span className={searchStyles.rowMeta}>
                    {item.matchedIn === 'title'
                      ? t('knowledgeSearchTitleHit')
                      : t('knowledgeSearchContentHit')}
                  </span>
                </span>
                {cleanSnippet(item.snippet) ? (
                  <span className={searchStyles.rowSnippet}>
                    {highlightMatch(cleanSnippet(item.snippet), query, searchStyles.markSnippet)}
                  </span>
                ) : null}
              </span>
            </button>
          ))}
        </div>
      ) : (
        <div className={searchStyles.empty}>
          <span className={searchStyles.spinner}>
            <IconLoadingOutline16 />
          </span>
        </div>
      )}
    </SearchModal>
  )
}
