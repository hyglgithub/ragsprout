import clsx from 'clsx'
import { useRef, useState } from 'react'
import styles from './EditableTitle.module.css'

/**
 * 可点击进入重命名的标题（聊天会话 / 知识库文档 / 切片管理顶栏共用）。
 * 展示态沿用聊天顶栏标题样式；编辑态输入框沿用侧边栏重命名样式，宽度随文字自适应。
 */
export const EditableTitle = ({
  value,
  editValue = value,
  editSuffix = '',
  ariaLabel,
  className,
  onCommit,
}: {
  /** 展示的完整标题 */
  value: string
  /** 进入编辑时输入框里的初始值（文档可传去掉后缀的主体名） */
  editValue?: string
  /** 编辑时不可修改、固定显示在输入框末尾的后缀（如 ".pdf"），用于保持胶囊宽度与展示态一致 */
  editSuffix?: string
  ariaLabel: string
  className?: string
  /** 提交新的非空、且与初始值不同的标题 */
  onCommit: (next: string) => void | Promise<void>
}) => {
  const [editing, setEditing] = useState(false)
  const [draft, setDraft] = useState('')
  const doneRef = useRef(false)

  const startEdit = () => {
    doneRef.current = false
    setDraft(editValue)
    setEditing(true)
  }

  const cancel = () => {
    doneRef.current = true
    setEditing(false)
  }

  const commit = (raw: string) => {
    if (doneRef.current) {
      return
    }
    doneRef.current = true
    setEditing(false)
    const next = raw.trim()
    if (next && next !== editValue) {
      void onCommit(next)
    }
  }

  if (editing) {
    return (
      <span className={clsx(styles.editWrap, className)}>
        <span className={styles.field}>
          <span className={styles.mirror} aria-hidden="true">
            {draft || ' '}
          </span>
          <input
            className={styles.input}
            aria-label={ariaLabel}
            value={draft}
            size={1}
            autoFocus
            onFocus={(event) => {
              const input = event.currentTarget
              const end = input.value.length
              input.setSelectionRange(end, end)
            }}
            onChange={(event) => setDraft(event.target.value)}
            onKeyDown={(event) => {
              if (event.nativeEvent.isComposing) {
                return
              }
              if (event.key === 'Enter') {
                event.preventDefault()
                commit(event.currentTarget.value)
              } else if (event.key === 'Escape') {
                event.preventDefault()
                cancel()
              }
            }}
            onBlur={(event) => commit(event.currentTarget.value)}
          />
        </span>
        {editSuffix ? (
          <span className={styles.suffix} aria-hidden="true">
            {editSuffix}
          </span>
        ) : null}
      </span>
    )
  }

  return (
    <button
      type="button"
      className={clsx(styles.trigger, className)}
      title={value}
      aria-label={`${ariaLabel}: ${value}`}
      onClick={startEdit}
    >
      {value}
    </button>
  )
}
