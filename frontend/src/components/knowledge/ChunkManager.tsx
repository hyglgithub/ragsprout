import clsx from 'clsx'
import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { useIsMobile } from '../../app/viewport.js'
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
import { EditableTitle } from '../base/EditableTitle.js'
import { IconButton } from '../base/IconButton.js'
import { Modal } from '../base/Modal.js'
import { ScrollIndexNav, type ScrollIndexNavItem } from '../base/ScrollIndexNav.js'
import {
  IconAddFill16,
  IconCircleAlert16,
  IconEditOutline16,
  IconLayers16,
  IconLoadingOutline16,
  IconRefreshOutline16,
  IconTrashOutline16,
} from '../base/icons.js'
import { showToast } from '../base/toastState.js'
import { Markdown } from '../markdown/Markdown.js'
import { CopyButton } from '../messages/CopyButton.js'
import { splitDocName } from './formats.js'
import { useKnowledgeStore } from './knowledgeStore.js'
import styles from './ChunkManager.module.css'

/** Milvus 中 chunk_text 字段上限 8192 */
const MAX_CHUNK_LENGTH = 8192

/** 编辑框最大高度，与聊天页编辑消息一致（超出后在框内滚动） */
const EDITOR_MAX_HEIGHT = 202

const TABLE_SEPARATOR = /^\s*\|?\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)+\|?\s*$/

/** 右侧索引里的切片标题：取切片开头一段内容并去掉 Markdown 语法噪音 */
const chunkNavText = (chunk: ChunkInfo): string => {
  const parts: string[] = []
  let inFence = false
  for (const raw of chunk.chunkText.replace(/\r\n?/g, '\n').split('\n')) {
    const trimmed = raw.trim()
    if (/^(```|~~~)/.test(trimmed)) {
      inFence = !inFence
      continue
    }
    if (!trimmed || TABLE_SEPARATOR.test(trimmed)) {
      continue
    }
    const clean = inFence
      ? trimmed
      : trimmed
          .replace(/^\s{0,3}#{1,6}\s+/, '')
          .replace(/^\s{0,3}>\s?/, '')
          .replace(/^[-*+]\s+/, '')
          .replace(/\|/g, ' ')
          .replace(/[*_`~]/g, '')
          .replace(/\s+/g, ' ')
          .trim()
    if (clean) {
      parts.push(clean)
    }
    if (parts.join(' ').length >= 40) {
      break
    }
  }
  return parts.join(' ').slice(0, 80)
}

/**
 * 切片管理页（沿用聊天页的版式）：切片按 Markdown 渲染，
 * 每条切片带复制 / 编辑 / 删除按钮与字数；底部输入框直接添加新切片，右侧索引可跳转。
 */
export const ChunkManager = ({
  doc,
  siderCollapsed = false,
}: {
  doc: KnowledgeDoc
  siderCollapsed?: boolean
}) => {
  const t = useTranslate()
  const isMobile = useIsMobile()
  const reindexDoc = useKnowledgeStore((state) => state.reindexDoc)
  const reindexingDocId = useKnowledgeStore((state) => state.reindexingDocId)
  const renameDoc = useKnowledgeStore((state) => state.renameDoc)
  const [chunks, setChunks] = useState<ChunkInfo[] | null>(null)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [draft, setDraft] = useState('')
  const [adding, setAdding] = useState(false)
  const [editingId, setEditingId] = useState<string | null>(null)
  const [editDraft, setEditDraft] = useState('')
  const [savingEdit, setSavingEdit] = useState(false)
  const [deleteTarget, setDeleteTarget] = useState<ChunkInfo | null>(null)
  const [deleting, setDeleting] = useState(false)
  const scrollRef = useRef<HTMLDivElement>(null)
  const composerRef = useRef<HTMLTextAreaElement>(null)
  const editRef = useRef<HTMLTextAreaElement>(null)
  const editAnchorRef = useRef<number | null>(null)
  const scrollToBottomRef = useRef(false)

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

  // 编辑框随内容自动增高（与聊天页一致，上限后框内滚动）；
  // 进入编辑时以原切片底部为锚点保持滚动位置，编辑框出现在刚点击的按钮上方，页面不跳动
  useLayoutEffect(() => {
    const textarea = editRef.current
    if (!textarea || editingId === null) {
      return
    }
    textarea.style.height = 'auto'
    textarea.style.height = `${Math.min(textarea.scrollHeight, EDITOR_MAX_HEIGHT)}px`
    const anchor = editAnchorRef.current
    if (anchor === null) {
      return
    }
    editAnchorRef.current = null
    // 手动聚焦并禁止滚动，避免浏览器把编辑框顶部滚入视口导致页面跳动
    textarea.focus({ preventScroll: true })
    const end = textarea.value.length
    textarea.setSelectionRange(end, end)
    const scroller = scrollRef.current
    const chunkEl = textarea.closest<HTMLElement>('[data-chunk-id]')
    if (scroller && chunkEl) {
      const delta = chunkEl.getBoundingClientRect().bottom - anchor
      if (delta !== 0) {
        scroller.scrollTop += delta
      }
    }
  }, [editingId, editDraft])

  // 添加切片后滚动到底部显示新切片
  useLayoutEffect(() => {
    if (!scrollToBottomRef.current || !chunks) {
      return
    }
    scrollToBottomRef.current = false
    const scroller = scrollRef.current
    if (scroller) {
      scroller.scrollTop = scroller.scrollHeight
    }
  }, [chunks])

  const navItems = useMemo<ScrollIndexNavItem[]>(
    () =>
      (chunks ?? []).map((chunk) => ({
        id: chunk.milvusId,
        text: chunkNavText(chunk) || t('questionNavEmpty'),
      })),
    [chunks, t]
  )

  const submitAdd = async () => {
    const text = draft.trim()
    if (!text || adding) {
      return
    }
    setAdding(true)
    try {
      await addChunk(doc.id, text)
      setDraft('')
      const next = await listChunks(doc.id)
      scrollToBottomRef.current = true
      setChunks(next)
      showToast(t('chunkAdded'))
      refreshTree()
      composerRef.current?.focus()
    } catch (cause) {
      toastError('chunkSaveFailed', cause)
    } finally {
      setAdding(false)
    }
  }

  const startEdit = (chunk: ChunkInfo) => {
    const li = scrollRef.current?.querySelector<HTMLElement>(
      `[data-chunk-id="${CSS.escape(chunk.milvusId)}"]`
    )
    editAnchorRef.current = li ? li.getBoundingClientRect().bottom : null
    setEditingId(chunk.milvusId)
    setEditDraft(chunk.chunkText)
  }

  const cancelEdit = () => {
    if (savingEdit) {
      return
    }
    setEditingId(null)
    setEditDraft('')
  }

  const saveEdit = async () => {
    const text = editDraft.trim()
    if (!text || savingEdit || editingId === null) {
      return
    }
    setSavingEdit(true)
    try {
      const updated = await updateChunk(editingId, text)
      const nextMilvusId = updated?.milvusId ?? editingId
      setChunks((prev) =>
        prev
          ? prev.map((chunk) =>
              chunk.milvusId === editingId
                ? { ...chunk, milvusId: nextMilvusId, chunkText: text }
                : chunk
            )
          : prev
      )
      setEditingId(null)
      setEditDraft('')
      showToast(t('chunkUpdated'))
      refreshTree()
    } catch (cause) {
      toastError('chunkSaveFailed', cause)
    } finally {
      setSavingEdit(false)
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
      if (editingId === deleteTarget.milvusId) {
        setEditingId(null)
        setEditDraft('')
      }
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
  const canAdd = chunks !== null && (total > 0 || doc.status !== 'failed')
  const canSubmitAdd = !adding && draft.trim().length > 0

  return (
    <div className={styles.root}>
      <header className={clsx(styles.header, siderCollapsed && styles.headerCollapsed)}>
        <EditableTitle
          value={doc.name}
          editValue={splitDocName(doc.name).base}
          editSuffix={splitDocName(doc.name).ext}
          ariaLabel={t('knowledgeRename')}
          onCommit={(base) => renameDoc(doc.id, base + splitDocName(doc.name).ext)}
        />
        {chunks ? <span className={styles.badge}>{t('chunkCount', { count: total })}</span> : null}
        <div className={styles.headerSpacer} />
      </header>

      <div ref={scrollRef} className={styles.scroller}>
        <div className={styles.column}>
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
          ) : total === 0 && doc.status === 'failed' ? (
            <div className={styles.state}>
              <span className={styles.stateIcon}>
                <IconCircleAlert16 />
              </span>
              <span className={styles.stateError}>{t('knowledgeFailedStateTitle')}</span>
              <span className={styles.stateHint}>{t('chunkFailedHint')}</span>
              <Button
                size="s"
                disabled={reindexingDocId === doc.id}
                onClick={() => void reindexDoc(doc)}
              >
                <IconRefreshOutline16 />
                {reindexingDocId === doc.id ? t('knowledgeReindexing') : t('knowledgeRetryProcess')}
              </Button>
            </div>
          ) : total === 0 ? (
            <div className={styles.state}>
              <span className={styles.stateIcon}>
                <IconLayers16 />
              </span>
              <span>{t('noChunks')}</span>
              <span className={styles.stateHint}>{t('chunkEmptyHint')}</span>
            </div>
          ) : (
            <ol className={styles.chunkList}>
              {chunks.map((chunk, index) => {
                const editing = editingId === chunk.milvusId
                return (
                  <li key={chunk.milvusId} className={styles.chunk} data-chunk-id={chunk.milvusId}>
                    {editing ? (
                      <>
                        <div className={styles.editor}>
                          <textarea
                            ref={editRef}
                            className={styles.editorTextarea}
                            value={editDraft}
                            rows={1}
                            maxLength={MAX_CHUNK_LENGTH}
                            disabled={savingEdit}
                            onChange={(event) => setEditDraft(event.target.value)}
                            onKeyDown={(event) => {
                              if (event.nativeEvent.isComposing) {
                                return
                              }
                              if (event.key === 'Escape') {
                                event.preventDefault()
                                cancelEdit()
                              }
                            }}
                          />
                          <div className={styles.editorActions}>
                            <Button
                              size="s"
                              variant="outlined"
                              disabled={savingEdit}
                              onClick={cancelEdit}
                            >
                              {t('cancel')}
                            </Button>
                            <Button
                              size="s"
                              disabled={savingEdit || !editDraft.trim()}
                              onClick={() => void saveEdit()}
                            >
                              {t('save')}
                            </Button>
                          </div>
                        </div>
                      </>
                    ) : (
                      <>
                        <div className={styles.bubble}>
                          <Markdown
                            className="ds-assistant-message-main-content"
                            content={chunk.chunkText}
                            loading={false}
                            cacheKey={chunk.milvusId}
                            disableLink={false}
                          />
                        </div>
                        <div
                          className={clsx(
                            styles.bottom,
                            index === chunks.length - 1 && styles.bottomAlwaysShow
                          )}
                        >
                          <div className={styles.actions}>
                            <CopyButton text={chunk.chunkText} />
                            <IconButton
                              icon={<IconEditOutline16 />}
                              tooltip={t('edit')}
                              tooltipPlacement="bottom"
                              disabled={savingEdit}
                              onClick={() => startEdit(chunk)}
                            />
                            <IconButton
                              icon={<IconTrashOutline16 />}
                              tooltip={t('delete')}
                              tooltipPlacement="bottom"
                              onClick={() => setDeleteTarget(chunk)}
                            />
                          </div>
                          <span className={styles.chunkChars}>
                            {t('chunkChars', { count: chunk.chunkText.length })}
                          </span>
                        </div>
                      </>
                    )}
                  </li>
                )
              })}
            </ol>
          )}
        </div>

        {canAdd ? (
          <div
            className={styles.composerContainer}
            onClick={(event) => {
              if (event.target === event.currentTarget) {
                composerRef.current?.focus({ preventScroll: true })
              }
            }}
          >
            <div
              className={styles.composer}
              onClick={(event) => {
                if (event.target === event.currentTarget) {
                  composerRef.current?.focus({ preventScroll: true })
                }
              }}
            >
              <div className={styles.textareaWrapper}>
                <textarea
                  ref={composerRef}
                  className={styles.textarea}
                  value={draft}
                  maxLength={MAX_CHUNK_LENGTH}
                  rows={2}
                  placeholder={t('chunkPlaceholder')}
                  disabled={adding}
                  onChange={(event) => setDraft(event.target.value)}
                  onKeyDown={(event) => {
                    if (event.nativeEvent.isComposing) {
                      return
                    }
                    if (event.key === 'Enter' && !event.shiftKey) {
                      event.preventDefault()
                      void submitAdd()
                    }
                  }}
                />
                <div className={styles.mirror} aria-hidden="true">
                  {`${draft}\n`}
                </div>
              </div>
              <div className={styles.composerRow}>
                {draft.length > 0 ? (
                  <span className={styles.composerCount}>
                    {draft.length}/{MAX_CHUNK_LENGTH}
                  </span>
                ) : null}
                <button
                  type="button"
                  className={clsx(
                    styles.addButton,
                    !canSubmitAdd && styles.addDisabled,
                    adding && styles.adding
                  )}
                  aria-label={t('addChunk')}
                  disabled={!canSubmitAdd}
                  onClick={() => void submitAdd()}
                >
                  {adding ? (
                    <span className={styles.spinner}>
                      <IconLoadingOutline16 />
                    </span>
                  ) : (
                    <IconAddFill16 />
                  )}
                </button>
              </div>
            </div>
            <div className={styles.composerCaveat}>{t('chunkComposerHint')}</div>
          </div>
        ) : null}
      </div>

      {!isMobile && chunks && chunks.length > 1 ? (
        <ScrollIndexNav
          items={navItems}
          scrollRef={scrollRef}
          targetAttribute="data-chunk-id"
          label={t('chunkIndexLabel')}
        />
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
              <Button
                variant="danger"
                size="m"
                disabled={deleting}
                onClick={() => void confirmDelete()}
              >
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
