import clsx from 'clsx'
import { memo, useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import {
  IconCheckOutline16,
  IconEditOutline16,
  IconEllipsisOutline16,
  IconMultiSelect16,
  IconPinOutline16,
  IconTrashOutline16,
} from '../base/icons.js'
import { pinSessions, renameSession, selectSession } from '../../services/chat/store.js'
import type { SessionSummary } from '../../services/chat/types.js'
import { IconButton } from '../base/IconButton.js'
import { Menu } from '../base/Menu.js'
import { showToast } from '../base/toastState.js'
import { closeMobileSider } from './mobileSiderState.js'
import { closeKnowledge } from '../knowledge/knowledgeViewState.js'
import styles from './SessionItem.module.css'
import itemStyles from './sidebarShared.module.css'

export const SessionItem = memo(function SessionItem({
  session,
  active,
  selectionMode = false,
  selected = false,
  onToggleSelected,
  onEnterSelection,
  onDelete,
}: {
  session: SessionSummary
  active: boolean
  selectionMode?: boolean
  selected?: boolean
  onToggleSelected?: (range: boolean) => void
  onEnterSelection?: () => void
  onDelete: () => void
}) {
  const t = useTranslate()
  const [editing, setEditing] = useState(false)
  const displayTitle = session.title || t('untitledChat')

  // 多选模式：整行作为选择按钮（role=button + aria-pressed），不触发会话跳转
  if (selectionMode) {
    return (
      <div
        role="button"
        tabIndex={0}
        aria-pressed={selected}
        className={itemStyles.item}
        title={new Date(session.updatedAt ?? session.createdAt).toLocaleString()}
        onClick={(event) => onToggleSelected?.(event.shiftKey)}
        onKeyDown={(event) => {
          if (event.key === 'Enter' || event.key === ' ') {
            event.preventDefault()
            onToggleSelected?.(event.shiftKey)
          }
        }}
      >
        <span className={itemStyles.checkSlot} aria-hidden="true">
          <span
            className={clsx(itemStyles.checkbox, selected && itemStyles.checkboxActive)}
          >
            {selected ? <IconCheckOutline16 /> : null}
          </span>
        </span>
        <div className={styles.title}>{displayTitle}</div>
      </div>
    )
  }

  if (editing) {
    const finish = (title: string) => {
      setEditing(false)
      if (title.trim() && title.trim() !== displayTitle) {
        renameSession(session.id, title.trim())
      }
    }
    return (
      <input
        className={itemStyles.renameInput}
        defaultValue={displayTitle}
        autoFocus
        onFocus={(event) => {
          const input = event.currentTarget
          const end = input.value.length
          input.setSelectionRange(end, end)
        }}
        onBlur={(event) => finish(event.target.value)}
        onKeyDown={(event) => {
          if (event.key === 'Enter' && !event.nativeEvent.isComposing) {
            finish(event.currentTarget.value)
          } else if (event.key === 'Escape') {
            setEditing(false)
          }
        }}
      />
    )
  }

  return (
    <div
      className={clsx(itemStyles.item, active && itemStyles.itemActive)}
      title={new Date(session.updatedAt ?? session.createdAt).toLocaleString()}
      onClick={() => {
        closeKnowledge()
        selectSession(session.id)
        closeMobileSider()
      }}
    >
      <div className={styles.title}>{displayTitle}</div>
      <div className={itemStyles.rowActions} onClick={(event) => event.stopPropagation()}>
        <Menu
          options={[
            {
              key: 'rename',
              label: t('sessionItemMenuRenameOption'),
              icon: <IconEditOutline16 />,
              onSelect: () => setEditing(true),
            },
            {
              key: 'pin',
              label: session.pinned ? t('sessionUnpinOption') : t('sessionPinOption'),
              icon: <IconPinOutline16 />,
              onSelect: () => {
                void pinSessions([session.id], !session.pinned).then((ok) => {
                  if (!ok) {
                    showToast({ key: 'sessionPinFailed', type: 'error' })
                  }
                })
              },
            },
            {
              key: 'select',
              label: t('multiSelectAction'),
              icon: <IconMultiSelect16 />,
              onSelect: () => onEnterSelection?.(),
            },
            {
              key: 'delete',
              label: t('delete'),
              icon: <IconTrashOutline16 />,
              danger: true,
              onSelect: onDelete,
            },
          ]}
        >
          {({ toggle }) => (
            <IconButton icon={<IconEllipsisOutline16 />} tooltip={t('more')} onClick={toggle} />
          )}
        </Menu>
      </div>
    </div>
  )
})
