import clsx from 'clsx'
import { useId, useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import type { KnowledgeFolder } from '../../services/api/knowledge.js'
import { Button } from '../base/Button.js'
import { Modal } from '../base/Modal.js'
import { IconFolder16, IconFolderInput16 } from '../base/icons.js'
import styles from './KnowledgePage.module.css'

/**
 * 选择目标文件夹弹框（根目录 + 一级文件夹），复用于上传、移动、复制：
 * - 上传：默认不选（根目录），点击文件夹选中、再次点击取消（toggleable）
 * - 移动：当前所在位置禁用，不可选
 * - 复制：默认当前所在文件夹，可改选其他位置
 */
export const FolderPickerDialog = ({
  title,
  hint,
  fileName,
  folders,
  initialFolderId,
  toggleable = false,
  currentFolderId,
  confirmText,
  onConfirm,
  onClose,
}: {
  title: string
  hint?: string
  fileName?: string
  folders: KnowledgeFolder[]
  initialFolderId: string | null
  toggleable?: boolean
  /** 当前位置（禁用选择），仅移动时传入 */
  currentFolderId?: string | null
  confirmText: string
  onConfirm: (folderId: string | null) => void
  onClose: () => void
}) => {
  const t = useTranslate()
  const [selected, setSelected] = useState<string | null>(initialFolderId)
  const groupName = useId()
  const lockCurrent = currentFolderId !== undefined

  const choose = (folderId: string | null) => {
    if (lockCurrent && folderId === currentFolderId) {
      return
    }
    if (toggleable && folderId !== null && selected === folderId) {
      setSelected(null)
      return
    }
    setSelected(folderId)
  }

  const rootChecked = selected === null
  const rootCurrent = lockCurrent && currentFolderId === null

  return (
    <Modal
      title={title}
      className={styles.dialogWide}
      onClose={onClose}
      footer={
        <div className={styles.dialogActions}>
          <Button variant="outlined" size="m" onClick={onClose}>
            {t('cancel')}
          </Button>
          <Button size="m" onClick={() => onConfirm(selected)}>
            {confirmText}
          </Button>
        </div>
      }
    >
      {fileName ? <div className={styles.actionFile}>{fileName}</div> : null}
      {hint ? <div className={styles.actionHint}>{hint}</div> : null}
      <div className={styles.actionLocations} role="group" aria-label={title}>
        <label
          className={clsx(
            styles.actionLocation,
            rootChecked && styles.actionLocationSelected,
            rootCurrent && styles.actionLocationDisabled
          )}
        >
          <input
            type="checkbox"
            name={groupName}
            className={styles.actionLocationToggle}
            checked={rootChecked}
            disabled={rootCurrent}
            onChange={() => choose(null)}
          />
          <span className={styles.actionLocationIcon}>
            <IconFolderInput16 />
          </span>
          <span className={styles.actionLocationName}>{t('knowledgeRootFolder')}</span>
          {rootCurrent ? (
            <span className={styles.actionLocationTag}>{t('knowledgeCurrentLocation')}</span>
          ) : null}
        </label>
        {folders.map((folder) => {
          const checked = selected === folder.id
          const isCurrent = lockCurrent && currentFolderId === folder.id
          return (
            <label
              key={folder.id}
              className={clsx(
                styles.actionLocation,
                checked && styles.actionLocationSelected,
                isCurrent && styles.actionLocationDisabled
              )}
            >
              <input
                type="checkbox"
                name={groupName}
                className={styles.actionLocationToggle}
                checked={checked}
                disabled={isCurrent}
                onChange={() => choose(folder.id)}
              />
              <span className={styles.actionLocationIcon}>
                <IconFolder16 />
              </span>
              <span className={styles.actionLocationName}>{folder.name}</span>
              {isCurrent ? (
                <span className={styles.actionLocationTag}>{t('knowledgeCurrentLocation')}</span>
              ) : null}
            </label>
          )
        })}
      </div>
    </Modal>
  )
}
