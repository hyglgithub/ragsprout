import clsx from 'clsx'
import { useEffect, type KeyboardEvent as ReactKeyboardEvent, type ReactNode, type RefObject } from 'react'
import { createPortal } from 'react-dom'
import { useTranslate } from '../../i18n/index.js'
import { IconCloseOutline16, IconSearchOutline16 } from '../base/icons.js'
import styles from './SearchModal.module.css'

/**
 * DeepSeek 风搜索弹框外壳（聊天会话搜索与知识库文档搜索共用）：
 * 顶部居中、660px 宽、20px 圆角、60px 搜索栏（放大镜 + 无边框 16px 输入框 + 竖分隔线 + 圆形关闭），
 * 输入关键词后卡片展开至 72vh 显示结果列表；空关键词时只有搜索栏。
 */
export const SearchModal = ({
  placeholder,
  query,
  onQueryChange,
  onClose,
  inputRef,
  onKeyDown,
  showBody,
  children,
}: {
  placeholder: string
  query: string
  onQueryChange: (value: string) => void
  onClose: () => void
  inputRef: RefObject<HTMLInputElement>
  onKeyDown?: (event: ReactKeyboardEvent<HTMLDivElement>) => void
  showBody: boolean
  children?: ReactNode
}) => {
  const t = useTranslate()

  useEffect(() => {
    inputRef.current?.focus()
  }, [inputRef])

  useEffect(() => {
    const onKeyDownDoc = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        onClose()
      }
    }
    document.addEventListener('keydown', onKeyDownDoc)
    return () => document.removeEventListener('keydown', onKeyDownDoc)
  }, [onClose])

  return createPortal(
    <div
      className={styles.overlay}
      onMouseDown={(event) => {
        if (event.target === event.currentTarget) {
          onClose()
        }
      }}
    >
      <div
        className={clsx(styles.dialog, showBody && styles.dialogExpanded)}
        role="dialog"
        aria-modal="true"
        aria-label={placeholder}
        onKeyDown={onKeyDown}
      >
        <div className={styles.header}>
          <span className={styles.searchIcon} aria-hidden="true">
            <IconSearchOutline16 />
          </span>
          <input
            ref={inputRef}
            className={styles.input}
            type="search"
            role="searchbox"
            value={query}
            placeholder={placeholder}
            autoComplete="off"
            spellCheck={false}
            onChange={(event) => onQueryChange(event.target.value)}
          />
          <span className={styles.divider} aria-hidden="true" />
          <button
            type="button"
            className={styles.closeButton}
            aria-label={t('close')}
            aria-keyshortcuts="Escape"
            onClick={onClose}
          >
            <IconCloseOutline16 />
          </button>
        </div>
        {showBody ? (
          <div className={styles.body} role="listbox">
            {children}
          </div>
        ) : null}
      </div>
    </div>,
    document.body
  )
}
