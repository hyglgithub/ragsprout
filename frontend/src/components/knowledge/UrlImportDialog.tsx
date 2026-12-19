import { useEffect, useRef, useState, type FormEvent } from 'react'
import { useTranslate } from '../../i18n/index.js'
import { Modal } from '../base/Modal.js'
import { Button } from '../base/Button.js'
import { Select } from '../base/Select.js'
import { useKnowledgeStore } from './knowledgeStore.js'
import styles from './UrlImportDialog.module.css'

/**
 * 网页链接导入弹框：粘贴单篇文章 URL，选择目标文件夹后由后端抓取正文并入库。
 */
export const UrlImportDialog = ({ onClose }: { onClose: () => void }) => {
  const t = useTranslate()
  const tree = useKnowledgeStore((state) => state.tree)
  const importing = useKnowledgeStore((state) => state.importingUrl)
  const importUrl = useKnowledgeStore((state) => state.importUrl)
  const [url, setUrl] = useState('')
  const [folderId, setFolderId] = useState('')
  const [error, setError] = useState<string | null>(null)
  const inputRef = useRef<HTMLInputElement>(null)

  useEffect(() => {
    inputRef.current?.focus()
  }, [])

  const submit = async (event: FormEvent) => {
    event.preventDefault()
    if (importing) {
      return
    }
    const trimmed = url.trim()
    if (!/^https?:\/\/\S+$/i.test(trimmed)) {
      setError(t('knowledgeImportUrlInvalid'))
      return
    }
    setError(null)
    const ok = await importUrl(trimmed, folderId || null)
    if (ok) {
      onClose()
    }
  }

  return (
    <Modal
      title={t('knowledgeImportUrlTitle')}
      className={styles.dialog}
      onClose={() => {
        if (!importing) {
          onClose()
        }
      }}
      footer={
        <div className={styles.actions}>
          <Button variant="outlined" size="m" disabled={importing} onClick={onClose}>
            {t('cancel')}
          </Button>
          <Button
            variant="primary"
            size="m"
            disabled={importing || url.trim().length === 0}
            onClick={(event) => void submit(event as unknown as FormEvent)}
          >
            {importing ? t('knowledgeImporting') : t('knowledgeImportUrlSubmit')}
          </Button>
        </div>
      }
    >
      <form className={styles.form} onSubmit={(event) => void submit(event)}>
        <p className={styles.hint}>{t('knowledgeImportUrlHint')}</p>
        <label className={styles.label}>
          <span>{t('knowledgeImportUrlLabel')}</span>
          <input
            ref={inputRef}
            type="url"
            className={styles.input}
            placeholder={t('knowledgeImportUrlPlaceholder')}
            value={url}
            disabled={importing}
            onChange={(event) => {
              setUrl(event.target.value)
              if (error) {
                setError(null)
              }
            }}
          />
        </label>
        {error ? <span className={styles.error}>{error}</span> : null}
        <div className={styles.label}>
          <span>{t('knowledgeImportFolderLabel')}</span>
          <Select
            value={folderId}
            disabled={importing}
            ariaLabel={t('knowledgeImportFolderLabel')}
            className={styles.selectTrigger}
            options={[
              { value: '', label: t('knowledgeImportFolderRoot') },
              ...(tree?.folders ?? []).map((folder) => ({
                value: folder.id,
                label: folder.name,
              })),
            ]}
            onChange={setFolderId}
          />
        </div>
        <button type="submit" hidden aria-hidden="true" tabIndex={-1} />
      </form>
    </Modal>
  )
}
