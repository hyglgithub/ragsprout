import clsx from 'clsx'
import { useRef } from 'react'
import { useIsMobile } from '../../app/viewport.js'
import { useTranslate, type TranslationKey } from '../../i18n/index.js'
import { newChat } from '../../services/chat/store.js'
import { Button } from '../base/Button.js'
import { EditableTitle } from '../base/EditableTitle.js'
import { Modal } from '../base/Modal.js'
import { IconInfoOutline16, IconLinkOutline14, IconUploadOutline14 } from '../base/icons.js'
import { MobileHeader } from '../session/MobileHeader.js'
import { closeMobileSider } from '../sider/mobileSiderState.js'
import { ChunkManager } from './ChunkManager.js'
import { DocumentViewer } from './DocumentViewer.js'
import { FolderPickerDialog } from './FolderPickerDialog.js'
import { SearchDialog } from './SearchDialog.js'
import { UrlImportDialog } from './UrlImportDialog.js'
import { ACCEPT_ATTR, splitDocName } from './formats.js'
import { useKnowledgeStore } from './knowledgeStore.js'
import { closeKnowledge } from './knowledgeViewState.js'
import { findDoc } from './tree.js'
import styles from './KnowledgePage.module.css'

/**
 * 知识库主内容区（目录树位于共享侧边栏）：右侧多格式文件查看器，
 * 以及上传 / 移动 / 复制 / 搜索 / 删除确认弹框。
 */
const formatBytes = (bytes?: number): string | null => {
  if (typeof bytes !== 'number' || !Number.isFinite(bytes) || bytes <= 0) {
    return null
  }
  if (bytes < 1024) {
    return `${bytes} B`
  }
  if (bytes < 1024 * 1024) {
    return `${(bytes / 1024).toFixed(1)} KB`
  }
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`
}

/** 把后端返回的时间（ISO 或 "YYYY-MM-DD HH:mm:ss"）统一格式化为本地 YYYY-MM-DD HH:mm */
const formatDateTime = (raw?: string | null): string => {
  if (!raw) {
    return ''
  }
  const trimmed = raw.trim()
  if (/^\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}/.test(trimmed) && !/[zZ]|[+-]\d{2}:?\d{2}$/.test(trimmed)) {
    return trimmed.slice(0, 16).replace('T', ' ')
  }
  const cleaned = trimmed.replace(/(\.\d{3})\d+/, '$1')
  const date = new Date(cleaned)
  if (Number.isNaN(date.getTime())) {
    return trimmed.slice(0, 16).replace('T', ' ')
  }
  const pad = (value: number) => String(value).padStart(2, '0')
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}`
}

const stageKey = (stage?: string): TranslationKey => {
  switch (stage) {
    case 'queued':
      return 'knowledgeStageQueued'
    case 'parsing':
      return 'knowledgeStageParsing'
    case 'chunking':
      return 'knowledgeStageChunking'
    case 'embedding':
      return 'knowledgeStageEmbedding'
    case 'indexing':
      return 'knowledgeStageIndexing'
    case 'done':
      return 'knowledgeStageDone'
    case 'timeout':
      return 'knowledgeStageTimeout'
    case 'failed':
    case 'rejected':
    case 'interrupted':
      return 'knowledgeStageFailed'
    default:
      return 'knowledgeStageQueued'
  }
}

const statusKey = (doc: { status?: string; chunkCount: number }): TranslationKey => {
  if (doc.status === 'processing') {
    return 'knowledgeStatusProcessing'
  }
  if (doc.status === 'failed') {
    return 'knowledgeStatusFailed'
  }
  if (doc.status === 'indexed' || doc.chunkCount > 0) {
    return 'knowledgeStatusIndexed'
  }
  return 'knowledgeStatusUnindexed'
}

export const KnowledgePage = ({ siderCollapsed = false }: { siderCollapsed?: boolean }) => {
  const t = useTranslate()
  const isMobile = useIsMobile()

  const tree = useKnowledgeStore((state) => state.tree)
  const loadError = useKnowledgeStore((state) => state.loadError)
  const load = useKnowledgeStore((state) => state.load)
  const activeDoc = useKnowledgeStore((state) =>
    state.tree && state.activeDocId ? findDoc(state.tree, state.activeDocId) ?? null : null
  )
  const chunkDoc = useKnowledgeStore((state) =>
    state.tree && state.chunkDocId ? findDoc(state.tree, state.chunkDocId) ?? null : null
  )
  const uploading = useKnowledgeStore((state) => state.uploading)
  const uploadDialogOpen = useKnowledgeStore((state) => state.uploadDialogOpen)
  const openUploadDialog = useKnowledgeStore((state) => state.openUploadDialog)
  const closeUploadDialog = useKnowledgeStore((state) => state.closeUploadDialog)
  const uploadPickedFiles = useKnowledgeStore((state) => state.uploadPickedFiles)
  const openUrlDialog = useKnowledgeStore((state) => state.openUrlDialog)
  const urlDialogOpen = useKnowledgeStore((state) => state.urlDialogOpen)
  const closeUrlDialog = useKnowledgeStore((state) => state.closeUrlDialog)
  const searchOpen = useKnowledgeStore((state) => state.searchOpen)
  const closeSearch = useKnowledgeStore((state) => state.closeSearch)
  const selectSearchResult = useKnowledgeStore((state) => state.selectSearchResult)
  const moveTarget = useKnowledgeStore((state) => state.moveTarget)
  const copyTarget = useKnowledgeStore((state) => state.copyTarget)
  const closeMove = useKnowledgeStore((state) => state.closeMove)
  const closeCopy = useKnowledgeStore((state) => state.closeCopy)
  const confirmMove = useKnowledgeStore((state) => state.confirmMove)
  const confirmCopy = useKnowledgeStore((state) => state.confirmCopy)
  const deleteTarget = useKnowledgeStore((state) => state.deleteTarget)
  const deleting = useKnowledgeStore((state) => state.deleting)
  const closeDelete = useKnowledgeStore((state) => state.closeDelete)
  const confirmDelete = useKnowledgeStore((state) => state.confirmDelete)
  const renameDoc = useKnowledgeStore((state) => state.renameDoc)
  const batchMoveOpen = useKnowledgeStore((state) => state.batchMoveOpen)
  const closeBatchMove = useKnowledgeStore((state) => state.closeBatchMove)
  const confirmBatchMove = useKnowledgeStore((state) => state.confirmBatchMove)

  const fileInputRef = useRef<HTMLInputElement>(null)
  const pendingUploadFolder = useRef<string | null>(null)

  const uploadToTarget = (folderId: string | null) => {
    closeUploadDialog()
    pendingUploadFolder.current = folderId
    const input = fileInputRef.current
    if (input) {
      input.value = ''
      input.click()
    }
  }

  const statusTone = activeDoc
    ? activeDoc.status === 'failed'
      ? styles.statusFailed
      : activeDoc.status === 'processing'
        ? styles.statusProcessing
        : activeDoc.status === 'indexed' || activeDoc.chunkCount > 0
          ? styles.statusIndexed
          : styles.statusUnindexed
    : ''

  const statusText = activeDoc
    ? activeDoc.status === 'processing'
      ? `${t(stageKey(activeDoc.stage))} ${activeDoc.progress ?? 0}%`
      : t(statusKey(activeDoc))
    : ''

  const activeSize = activeDoc ? formatBytes(activeDoc.fileSize) : null
  const activeTimeValue = activeDoc
    ? formatDateTime(activeDoc.importedAt ?? activeDoc.uploadTime)
    : ''
  const activeTimeLabel = activeDoc?.importedAt
    ? t('knowledgeImportTimeLabel')
    : t('knowledgeUploadTimeLabel')

  return (
    <div className={styles.page}>
      {isMobile ? (
        <MobileHeader
          title={t('knowledgeBase')}
          onNewChat={() => {
            closeKnowledge()
            newChat()
            closeMobileSider()
          }}
        />
      ) : null}
      <main className={styles.viewerArea}>
        {tree ? (
          chunkDoc ? (
            <ChunkManager key={chunkDoc.id} doc={chunkDoc} siderCollapsed={siderCollapsed} />
          ) : activeDoc ? (
            <>
              <div
                className={clsx(styles.docHeader, siderCollapsed && styles.docHeaderCollapsed)}
              >
                <div className={styles.docMeta}>
                  <EditableTitle
                    value={activeDoc.name}
                    editValue={splitDocName(activeDoc.name).base}
                    editSuffix={splitDocName(activeDoc.name).ext}
                    ariaLabel={t('knowledgeRename')}
                    onCommit={(base) =>
                      renameDoc(activeDoc.id, base + splitDocName(activeDoc.name).ext)
                    }
                  />
                </div>
                <div className={styles.headerTools}>
                  <span className={clsx(styles.statusPill, statusTone)}>{statusText}</span>
                  <span className={styles.infoWrap}>
                    <button
                      type="button"
                      className={styles.infoBtn}
                      aria-label={t('knowledgeDocInfo')}
                      aria-describedby="doc-info-popover"
                    >
                      <IconInfoOutline16 />
                    </button>
                    <div className={styles.infoPopover} id="doc-info-popover" role="tooltip">
                      <dl className={styles.infoList}>
                        <div className={styles.infoRow}>
                          <dt>{t('knowledgeChunkCountLabel')}</dt>
                          <dd>{t('knowledgeChunkCount', { count: activeDoc.chunkCount })}</dd>
                        </div>
                        {activeSize ? (
                          <div className={styles.infoRow}>
                            <dt>{t('knowledgeSizeLabel')}</dt>
                            <dd>{activeSize}</dd>
                          </div>
                        ) : null}
                        {activeTimeValue ? (
                          <div className={styles.infoRow}>
                            <dt>{activeTimeLabel}</dt>
                            <dd>{activeTimeValue}</dd>
                          </div>
                        ) : null}
                        {activeDoc.importUrl ? (
                          <div className={styles.infoRow}>
                            <dt>{t('knowledgeSourceLabel')}</dt>
                            <dd>
                              <a
                                className={styles.infoLink}
                                href={activeDoc.importUrl}
                                target="_blank"
                                rel="noreferrer"
                                title={activeDoc.importUrl}
                              >
                                {t('knowledgeImportUrlSource')}
                                <span aria-hidden="true">↗</span>
                              </a>
                            </dd>
                          </div>
                        ) : null}
                      </dl>
                    </div>
                  </span>
                </div>
              </div>
              {/* 查看器始终展示原始文件：处理状态不覆盖 viewer */}
              <DocumentViewer key={activeDoc.id} doc={activeDoc} />
            </>
          ) : (
            <section className={styles.welcome}>
              <h2 className={styles.welcomeTitle}>{t('knowledgeWelcomeTitle')}</h2>
              <div className={styles.welcomeActions}>
                <Button
                  onClick={openUploadDialog}
                  disabled={uploading}
                  className={styles.welcomeButton}
                >
                  <IconUploadOutline14 />
                  {t('knowledgeWelcomeUpload')}
                </Button>
                <Button
                  variant="outlined"
                  onClick={openUrlDialog}
                  className={styles.welcomeButton}
                >
                  <IconLinkOutline14 />
                  {t('knowledgeImportUrl')}
                </Button>
              </div>
            </section>
          )
        ) : !loadError ? (
          <div className={styles.state}>{t('loading')}</div>
        ) : (
          <div className={styles.state}>
            <span className={styles.error}>{loadError}</span>
            <Button variant="outlined" size="s" onClick={() => void load()}>
              {t('retry')}
            </Button>
          </div>
        )}
      </main>

      <input
        ref={fileInputRef}
        type="file"
        multiple
        hidden
        accept={ACCEPT_ATTR}
        onChange={(event) => {
          const files = event.target.files
          void uploadPickedFiles(files, pendingUploadFolder.current)
          event.target.value = ''
        }}
      />

      {uploadDialogOpen && tree ? (
        <FolderPickerDialog
          title={t('knowledgeUploadDialogTitle')}
          hint={t('knowledgeUploadDialogHint')}
          folders={tree.folders}
          initialFolderId={null}
          toggleable
          confirmText={t('knowledgeUploadChooseFiles')}
          onConfirm={uploadToTarget}
          onClose={closeUploadDialog}
        />
      ) : null}

      {batchMoveOpen && tree ? (
        <FolderPickerDialog
          title={t('knowledgeBatchMoveTitle')}
          hint={t('knowledgeChooseLocation')}
          folders={tree.folders}
          initialFolderId={null}
          confirmText={t('knowledgeBatchMoveConfirm')}
          onConfirm={(folderId) => void confirmBatchMove(folderId)}
          onClose={closeBatchMove}
        />
      ) : null}

      {moveTarget && tree ? (
        <FolderPickerDialog
          title={t('knowledgeMoveTitle')}
          fileName={moveTarget.name}
          hint={t('knowledgeChooseLocation')}
          folders={tree.folders}
          initialFolderId={moveTarget.folderId}
          currentFolderId={moveTarget.folderId}
          confirmText={t('knowledgeMoveConfirm')}
          onConfirm={(folderId) => void confirmMove(folderId)}
          onClose={closeMove}
        />
      ) : null}

      {copyTarget && tree ? (
        <FolderPickerDialog
          title={t('knowledgeCopyTitle')}
          fileName={copyTarget.name}
          hint={t('knowledgeChooseLocation')}
          folders={tree.folders}
          initialFolderId={copyTarget.folderId}
          confirmText={t('knowledgeCopyConfirm')}
          onConfirm={(folderId) => void confirmCopy(folderId)}
          onClose={closeCopy}
        />
      ) : null}

      {urlDialogOpen ? <UrlImportDialog onClose={closeUrlDialog} /> : null}

      {searchOpen ? <SearchDialog onClose={closeSearch} onSelect={selectSearchResult} /> : null}

      {deleteTarget ? (
        <Modal
          title={
            deleteTarget.type === 'folder'
              ? t('knowledgeDeleteFolder')
              : deleteTarget.type === 'batch'
                ? t('knowledgeBatchDeleteTitle')
                : t('deleteDocumentTitle')
          }
          onClose={() => {
            if (!deleting) {
              closeDelete()
            }
          }}
          footer={
            <div className={styles.dialogActions}>
              <Button variant="outlined" size="m" disabled={deleting} onClick={closeDelete}>
                {t('cancel')}
              </Button>
              <Button variant="danger" size="m" disabled={deleting} onClick={() => void confirmDelete()}>
                {t('delete')}
              </Button>
            </div>
          }
        >
          <span className={styles.confirmText}>
            {deleteTarget.type === 'folder'
              ? t('knowledgeDeleteFolderConfirm', { name: deleteTarget.folder.name })
              : deleteTarget.type === 'batch'
                ? t('knowledgeBatchDeleteConfirm', { count: deleteTarget.docIds.length })
                : t('knowledgeDeleteDocumentConfirm', { name: deleteTarget.doc.name })}
          </span>
        </Modal>
      ) : null}
    </div>
  )
}
