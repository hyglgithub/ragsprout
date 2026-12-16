import clsx from 'clsx'
import { useCallback, useEffect, useMemo, useState } from 'react'
import { useTranslate, type TranslationKey } from '../../i18n/index.js'
import { errorMessage } from '../../services/api/errors.js'
import {
  addChunk,
  deleteChunk,
  listChunks,
  updateChunk,
  type ChunkInfo,
} from '../../services/api/documents.js'
import type { KnowledgeDoc } from '../../services/api/knowledge.js'
import { Button } from '../base/Button.js'
import { IconButton } from '../base/IconButton.js'
import { Modal } from '../base/Modal.js'
import {
  IconArrowLeft16,
  IconCircleAlert16,
  IconLayers16,
  IconLoadingOutline16,
  IconPencil16,
  IconPlus16,
  IconSearchOutline16,
  IconTrashOutline16,
} from '../base/icons.js'
import { showToast } from '../base/toastState.js'
import { useKnowledgeStore } from './knowledgeStore.js'
import styles from './ChunkManager.module.css'

type ChunkDialog = { mode: 'add' } | { mode: 'edit'; chunk: ChunkInfo }

/** Milvus 中 chunk_text 字段上限 8192 */
const MAX_CHUNK_LENGTH = 8192

/**
 * 切片管理页：展示文档的所有切片，支持搜索、新增、编辑（重新向量化）、删除。
 * 在知识库主区域替换文档查看器显示。
 */
export const ChunkManager = ({ doc, onBack }: { doc: KnowledgeDoc; onBack: () => void }) => {
  const t = useTranslate()
  const [chunks, setChunks] = useState<ChunkInfo[] | null>(null)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [query, setQuery] = useState('')
  const [dialog, setDialog] = useState<ChunkDialog | null>(null)
  const [draft, setDraft] = useState('')
  const [saving, setSaving] = useState(false)
  const [deleteTarget, setDeleteTarget] = useState<ChunkInfo | null>(null)
  const [deleting, setDeleting] = useState(false)

  const refreshTree = () => {
    void useKnowledgeStore
      .getState()
      .refresh()
      .catch(() => {})
  }

  const toastError = useCallback(
    (key: TranslationKey, cause: unknown) => {
      showToast({
        type: 'error',
        key,
        params: { message: errorMessage(cause) || t('knowledgeUnknownError') },
      })
    },
    [t]
  )

  const loadChunks = useCallback(async () => {
    setChunks(null)
    setLoadError(null)
    try {
      setChunks(await listChunks(doc.id))
    } catch (cause) {
      setLoadError(errorMessage(cause, t('knowledgeUnknownError')))
    }
  }, [doc.id, t])

  useEffect(() => {
    void loadChunks()
  }, [loadChunks])

  const filtered = useMemo(() => {
    if (!chunks) {
      return []
    }
    const keyword = query.trim().toLowerCase()
    if (!keyword) {
      return chunks
    }
    return chunks.filter((chunk) => chunk.chunkText.toLowerCase().includes(keyword))
  }, [chunks, query])

  const openAddDialog = () => {
    setDraft('')
    setDialog({ mode: 'add' })
  }

  const openEditDialog = (chunk: ChunkInfo) => {
    setDraft(chunk.chunkText)
    setDialog({ mode: 'edit', chunk })
  }

  const closeDialog = () => {
    if (saving) {
      return
    }
    setDialog(null)
    setDraft('')
  }

  const saveDialog = async () => {
    if (!dialog || saving) {
      return
    }
    const text = draft.trim()
    if (!text) {
      return
    }
    setSaving(true)
    try {
      if (dialog.mode === 'edit') {
        const updated = await updateChunk(dialog.chunk.milvusId, text)
        const nextMilvusId = updated?.milvusId ?? dialog.chunk.milvusId
        setChunks((prev) =>
          prev
            ? prev.map((chunk) =>
                chunk.milvusId === dialog.chunk.milvusId
                  ? { ...chunk, milvusId: nextMilvusId, chunkText: text }
                  : chunk
              )
            : prev
        )
        showToast(t('chunkUpdated'))
      } else {
        await addChunk(doc.id, text)
        setChunks(await listChunks(doc.id))
        showToast(t('chunkAdded'))
      }
      setDialog(null)
      setDraft('')
      refreshTree()
    } catch (cause) {
      toastError('chunkSaveFailed', cause)
    } finally {
      setSaving(false)
    }
  }

  const confirmDelete = async () => {
    if (!deleteTarget || deleting) {
      return
    }
    setDeleting(true)
    try {
      await deleteChunk(deleteTarget.milvusId, doc.id)
      setChunks((prev) =>
        prev ? prev.filter((chunk) => chunk.milvusId !== deleteTarget.milvusId) : prev
      )
      setDeleteTarget(null)
      showToast(t('deleteSuccess'))
      refreshTree()
    } catch (cause) {
      toastError('deleteFailed', cause)
    } finally {
      setDeleting(false)
    }
  }

  const total = chunks?.length ?? 0

  return (
    <div className={styles.root}>
      <header className={styles.header}>
        <IconButton
          size="m"
          tone="primary"
          icon={<IconArrowLeft16 />}
          tooltip={t('backToPreview')}
          onClick={onBack}
          className={styles.backButton}
        />
        <span className={styles.headerIcon} aria-hidden="true">
          <IconLayers16 />
        </span>
        <h2 className={styles.title} title={doc.name}>
          {doc.name}
        </h2>
        {chunks ? (
          <span className={styles.badge}>{t('chunkCount', { count: total })}</span>
        ) : null}
        <div className={styles.headerSpacer} />
        <Button
          size="s"
          className={styles.addButton}
          disabled={chunks === null}
          onClick={openAddDialog}
        >
          <IconPlus16 />
          {t('addChunk')}
        </Button>
      </header>

      <div className={styles.scroll}>
        <div className={styles.container}>
          <div className={styles.toolbar}>
            <div className={styles.searchBar}>
              <IconSearchOutline16 />
              <input
                className={styles.searchInput}
                type="search"
                value={query}
                placeholder={t('searchChunks')}
                disabled={chunks === null || total === 0}
                onChange={(event) => setQuery(event.target.value)}
              />
            </div>
          </div>

          {loadError ? (
            <div className={styles.state}>
              <span className={styles.stateIcon}>
                <IconCircleAlert16 />
              </span>
              <span className={styles.stateError}>{loadError}</span>
              <Button variant="outlined" size="s" onClick={() => void loadChunks()}>
                {t('retry')}
              </Button>
            </div>
          ) : chunks === null ? (
            <div className={styles.state}>
              <span className={styles.spinner}>
                <IconLoadingOutline16 />
              </span>
              <span>{t('loading')}</span>
            </div>
          ) : total === 0 ? (
            <div className={styles.state}>
              <span className={styles.stateIcon}>
                <IconLayers16 />
              </span>
              <span>{t('noChunks')}</span>
              <Button variant="outlined" size="s" onClick={openAddDialog}>
                <IconPlus16 />
                {t('addChunk')}
              </Button>
            </div>
          ) : filtered.length === 0 ? (
            <div className={styles.state}>
              <span>{t('noMatchingChunks')}</span>
            </div>
          ) : (
            <ol className={styles.chunkList}>
              {filtered.map((chunk) => (
                <li key={chunk.milvusId} className={styles.chunkCard}>
                  <div className={styles.chunkHeader}>
                    <span className={styles.chunkIndex}>#{chunk.chunkIndex + 1}</span>
                    <span className={styles.chunkChars}>
                      {t('chunkChars', { count: chunk.chunkText.length })}
                    </span>
                    <div className={styles.chunkActions}>
                      <button
                        type="button"
                        className={styles.textButton}
                        onClick={() => openEditDialog(chunk)}
                      >
                        <IconPencil16 />
                        {t('edit')}
                      </button>
                      <button
                        type="button"
                        className={clsx(styles.textButton, styles.dangerButton)}
                        onClick={() => setDeleteTarget(chunk)}
                      >
                        <IconTrashOutline16 />
                        {t('delete')}
                      </button>
                    </div>
                  </div>
                  <p className={styles.chunkText}>{chunk.chunkText}</p>
                </li>
              ))}
            </ol>
          )}
        </div>
      </div>

      {dialog ? (
        <Modal
          title={dialog.mode === 'edit' ? t('editChunk') : t('addChunk')}
          className={styles.dialog}
          onClose={closeDialog}
          footer={
            <div className={styles.dialogActions}>
              <Button variant="outlined" size="m" disabled={saving} onClick={closeDialog}>
                {t('cancel')}
              </Button>
              <Button
                size="m"
                disabled={saving || !draft.trim()}
                onClick={() => void saveDialog()}
              >
                {dialog.mode === 'edit' ? t('save') : t('addChunk')}
              </Button>
            </div>
          }
        >
          <textarea
            className={styles.textarea}
            value={draft}
            rows={14}
            maxLength={MAX_CHUNK_LENGTH}
            autoFocus
            placeholder={t('chunkPlaceholder')}
            onChange={(event) => setDraft(event.target.value)}
          />
        </Modal>
      ) : null}

      {deleteTarget ? (
        <Modal
          title={t('deleteChunkTitle')}
          onClose={() => {
            if (!deleting) {
              setDeleteTarget(null)
            }
          }}
          footer={
            <div className={styles.dialogActions}>
              <Button
                variant="outlined"
                size="m"
                disabled={deleting}
                onClick={() => setDeleteTarget(null)}
              >
                {t('cancel')}
              </Button>
              <Button variant="danger" size="m" disabled={deleting} onClick={() => void confirmDelete()}>
                {t('delete')}
              </Button>
            </div>
          }
        >
          <span className={styles.confirmText}>{t('deleteChunkDescription')}</span>
        </Modal>
      ) : null}
    </div>
  )
}
