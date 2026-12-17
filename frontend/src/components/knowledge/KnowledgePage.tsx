import { useRef } from 'react'
import { useIsMobile } from '../../app/viewport.js'
import { useTranslate } from '../../i18n/index.js'
import { newChat } from '../../services/chat/store.js'
import { Button } from '../base/Button.js'
import { Modal } from '../base/Modal.js'
import { IconLayers16, IconUploadOutline14 } from '../base/icons.js'
import { MobileHeader } from '../session/MobileHeader.js'
import { closeMobileSider } from '../sider/mobileSiderState.js'
import { ChunkManager } from './ChunkManager.js'
import { DocumentViewer } from './DocumentViewer.js'
import { FolderPickerDialog } from './FolderPickerDialog.js'
import { SearchDialog } from './SearchDialog.js'
import { ACCEPT_ATTR } from './formats.js'
import { useKnowledgeStore } from './knowledgeStore.js'
import { closeKnowledge } from './knowledgeViewState.js'
import { findDoc } from './tree.js'
import styles from './KnowledgePage.module.css'

/** 图片文档无法解析文本，不展示切片管理入口 */
const IMAGE_FILE_PATTERN = /\.(png|jpe?g|gif|webp|svg|bmp|avif|ico|tiff?)$/i
const isImageDocName = (name: string) => IMAGE_FILE_PATTERN.test(name)

/**
 * 知识库主内容区（目录树位于共享侧边栏）：右侧多格式文件查看器，
 * 以及上传 / 移动 / 复制 / 搜索 / 删除确认弹框。
 */
export const KnowledgePage = () => {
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
  const closeChunkManager = useKnowledgeStore((state) => state.closeChunkManager)
  const openChunkManager = useKnowledgeStore((state) => state.openChunkManager)
  const uploading = useKnowledgeStore((state) => state.uploading)
  const uploadDialogOpen = useKnowledgeStore((state) => state.uploadDialogOpen)
  const openUploadDialog = useKnowledgeStore((state) => state.openUploadDialog)
  const closeUploadDialog = useKnowledgeStore((state) => state.closeUploadDialog)
  const uploadPickedFiles = useKnowledgeStore((state) => state.uploadPickedFiles)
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
            <ChunkManager key={chunkDoc.id} doc={chunkDoc} onBack={closeChunkManager} />
          ) : activeDoc ? (
            <>
              <div className={styles.docHeader}>
                <div className={styles.docMeta}>
                  <span className={styles.docName} title={activeDoc.name}>
                    {activeDoc.name}
                  </span>
                  <span className={styles.docSub}>
                    {isImageDocName(activeDoc.name)
                      ? activeDoc.uploadTime ?? ''
                      : t('knowledgeChunkCount', { count: activeDoc.chunkCount }) +
                        (activeDoc.uploadTime ? ` · ${activeDoc.uploadTime}` : '')}
                  </span>
                </div>
                {!isImageDocName(activeDoc.name) ? (
                  <Button
                    variant="outlined"
                    size="s"
                    className={styles.docAction}
                    onClick={() => openChunkManager(activeDoc)}
                  >
                    <IconLayers16 />
                    {t('manageChunks')}
                  </Button>
                ) : null}
              </div>
              <DocumentViewer doc={activeDoc} />
            </>
          ) : (
            <section className={styles.welcome}>
              <h2 className={styles.welcomeTitle}>{t('knowledgeWelcomeTitle')}</h2>
              <Button
                onClick={openUploadDialog}
                disabled={uploading}
                className={styles.welcomeButton}
              >
                <IconUploadOutline14 />
                {t('knowledgeWelcomeUpload')}
              </Button>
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
          confirmText={t('uploadDocument')}
          onConfirm={uploadToTarget}
          onClose={closeUploadDialog}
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

      {searchOpen ? <SearchDialog onClose={closeSearch} onSelect={selectSearchResult} /> : null}

      {deleteTarget ? (
        <Modal
          title={
            deleteTarget.type === 'folder' ? t('knowledgeDeleteFolder') : t('deleteDocumentTitle')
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
              : t('knowledgeDeleteDocumentConfirm', { name: deleteTarget.doc.name })}
          </span>
        </Modal>
      ) : null}
    </div>
  )
}
