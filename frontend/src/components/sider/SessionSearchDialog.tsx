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
import { Modal } from '../base/Modal.js'
import { IconCloseOutline16, IconListOutline16, IconSearchOutline16 } from '../base/icons.js'
import { highlightMatch } from '../base/highlight.js'
import { closeKnowledge } from '../knowledge/knowledgeViewState.js'
import dialogStyles from '../knowledge/SearchDialog.module.css'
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
  const [loading, setLoading] = useState(false)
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
    <Modal
      title={t('sessionSearchTitle')}
      className={dialogStyles.dialog}
      closable
      onClose={closeSessionSearch}
    >
      <div className={dialogStyles.searchBar} onKeyDown={handleKeyDown}>
        <IconSearchOutline16 />
        <input
          ref={inputRef}
          className={dialogStyles.searchInput}
          type="search"
          value={query}
          placeholder={t('sessionSearchPlaceholder')}
          autoComplete="off"
          onChange={(event) => setQuery(event.target.value)}
        />
        {query ? (
          <button
            type="button"
            className={dialogStyles.searchClear}
            aria-label={t('close')}
            onClick={() => {
              setQuery('')
              inputRef.current?.focus()
            }}
          >
            <IconCloseOutline16 />
          </button>
        ) : null}
      </div>
      <div className={dialogStyles.results} role="listbox">
        {!query.trim() ? (
          <div className={dialogStyles.placeholder}>{t('sessionSearchHint')}</div>
        ) : loading && results === null ? (
          <div className={dialogStyles.placeholder}>{t('loading')}</div>
        ) : results && results.length > 0 ? (
          results.map((item, index) => (
            <button
              key={item.sessionId}
              type="button"
              role="option"
              aria-selected={index === activeIndex}
              className={clsx(
                dialogStyles.result,
                index === activeIndex && dialogStyles.resultActive
              )}
              onMouseEnter={() => setActiveIndex(index)}
              onClick={() => choose(item)}
            >
              <span className={dialogStyles.resultIcon}>
                <IconListOutline16 />
              </span>
              <span className={dialogStyles.resultBody}>
                <span className={dialogStyles.resultName}>
                  <span className={dialogStyles.resultTitleText}>
                    {highlightMatch(item.title, query, dialogStyles.mark)}
                  </span>
                  {item.meta ? <span className={dialogStyles.resultMeta}>{item.meta}</span> : null}
                </span>
                {item.snippet ? (
                  <span className={dialogStyles.resultSnippet}>
                    {highlightMatch(item.snippet, query, dialogStyles.mark)}
                  </span>
                ) : null}
              </span>
            </button>
          ))
        ) : error ? (
          <div className={dialogStyles.error}>{error}</div>
        ) : results ? (
          <div className={dialogStyles.placeholder}>{t('sessionSearchNoResult')}</div>
        ) : null}
      </div>
    </Modal>
  )
}
