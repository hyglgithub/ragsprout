import clsx from 'clsx'
import {
  useEffect,
  useRef,
  useState,
  type KeyboardEvent as ReactKeyboardEvent,
} from 'react'
import { useTranslate } from '../../i18n/index.js'
import { errorMessage } from '../../services/api/errors.js'
import { searchSessionMessages } from '../../services/chat/db.js'
import { selectSession, useChatStore } from '../../services/chat/store.js'
import { useSettings } from '../../services/settings.js'
import {
  IconChatBubble20,
  IconLoadingOutline16,
  IconSearchWarningOutline16,
} from '../base/icons.js'
import { highlightMatch } from '../base/highlight.js'
import { SearchModal } from '../search/SearchModal.js'
import searchStyles from '../search/SearchModal.module.css'
import { closeKnowledge } from '../knowledge/knowledgeViewState.js'
import { closeMobileSider } from './mobileSiderState.js'
import { closeSessionSearch, useSessionSearch } from './sessionSearchState.js'

type SessionHit = { sessionId: string; title: string; snippet: string; meta: string }

/** 把本地时间戳或后端 UTC 时间字符串格式化为 月-日 时:分，便于区分同名会话 */
const formatDateTime = (raw: string | number | undefined, locale: string): string => {
  if (raw === undefined || raw === '') {
    return ''
  }
  let date: Date
  if (typeof raw === 'number') {
    date = new Date(raw)
  } else {
    const text = raw.includes('T') || /Z$|[+-]\d\d:?\d\d$/.test(raw)
      ? raw
      : `${raw.replace(' ', 'T')}Z`
    date = new Date(text)
  }
  if (Number.isNaN(date.getTime())) {
    return ''
  }
  return date.toLocaleString(locale === 'en-US' ? 'en-US' : 'zh-CN', {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  })
}

/** 聊天模式搜索弹框：本地会话标题 + 后端消息内容匹配，点击切换会话 */
export const SessionSearchDialog = () => {
  const open = useSessionSearch((state) => state.open)
  if (!open) {
    return null
  }
  return <SessionSearchDialogContent />
}

const SessionSearchDialogContent = () => {
  const t = useTranslate()
  const locale = useSettings((state) => state.locale)
  const [query, setQuery] = useState('')
  const [results, setResults] = useState<SessionHit[] | null>(null)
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
      const lower = trimmed.toLowerCase()
      const untitled = t('untitledChat')
      const titleHits: SessionHit[] = useChatStore
        .getState()
        .sessions.filter((session) => (session.title || untitled).toLowerCase().includes(lower))
        .map((session) => ({
          sessionId: session.id,
          title: session.title || untitled,
          snippet: '',
          meta: formatDateTime(session.updatedAt ?? session.createdAt, locale),
        }))
      try {
        const server = await searchSessionMessages(trimmed, controller.signal)
        if (controller.signal.aborted) {
          return
        }
        const contentHits: SessionHit[] = server
          .filter((hit) => !titleHits.some((item) => item.sessionId === hit.sessionId))
          .map((hit) => ({
            sessionId: hit.sessionId,
            title: hit.title || untitled,
            snippet: hit.matchedPreview,
            meta: formatDateTime(hit.createdAt, locale),
          }))
        setResults([...titleHits, ...contentHits])
        setActiveIndex(0)
      } catch (cause) {
        if (controller.signal.aborted) {
          return
        }
        setResults(titleHits)
        if (titleHits.length === 0) {
          setError(errorMessage(cause, t('unknownError')))
        }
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
  }, [query, t, locale])

  const choose = (item: SessionHit | undefined) => {
    if (!item) {
      return
    }
    closeSessionSearch()
    closeKnowledge()
    closeMobileSider()
    selectSession(item.sessionId)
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
      placeholder={t('sessionSearchPlaceholder')}
      query={query}
      onQueryChange={setQuery}
      onClose={closeSessionSearch}
      inputRef={inputRef}
      onKeyDown={handleKeyDown}
      showBody={query.trim().length > 0}
    >
      {results && results.length > 0 ? (
        <div className={searchStyles.scroll}>
          {results.map((item, index) => (
            <button
              key={item.sessionId}
              type="button"
              role="option"
              aria-selected={index === activeIndex}
              className={clsx(searchStyles.row, index === activeIndex && searchStyles.rowActive)}
              onMouseEnter={() => setActiveIndex(index)}
              onClick={() => choose(item)}
            >
              <span className={searchStyles.rowIcon}>
                <IconChatBubble20 />
              </span>
              <span className={searchStyles.rowBody}>
                <span className={searchStyles.rowLine}>
                  <span className={searchStyles.rowTitle}>
                    {highlightMatch(item.title, query, searchStyles.markTitle)}
                  </span>
                  {item.meta ? <span className={searchStyles.rowMeta}>{item.meta}</span> : null}
                </span>
                {item.snippet ? (
                  <span className={searchStyles.rowSnippet}>
                    {highlightMatch(item.snippet, query, searchStyles.markSnippet)}
                  </span>
                ) : null}
              </span>
            </button>
          ))}
        </div>
      ) : error ? (
        <div className={clsx(searchStyles.empty, searchStyles.emptyError)}>
          <span>{error}</span>
        </div>
      ) : results ? (
        <div className={searchStyles.empty}>
          <span className={searchStyles.emptyIcon}>
            <IconSearchWarningOutline16 />
          </span>
          <span>{t('sessionSearchNoResult')}</span>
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
