import { useTranslate } from '../../i18n/index.js'
import { Button } from '../base/Button.js'
import { closeMobileSider } from '../sider/mobileSiderState.js'
import { ACCEPT_ATTR } from './formats.js'
import { KnowledgeSidebar } from './KnowledgeSidebar.js'
import { useKnowledgeStore } from './knowledgeStore.js'
import styles from './KnowledgeSidebar.module.css'

/** 共享侧边栏的知识库视图：目录树 + 加载 / 错误状态；移动端选中文件后收起抽屉 */
export const KnowledgeSidebarContainer = () => {
  const t = useTranslate()
  const tree = useKnowledgeStore((state) => state.tree)
  const loadError = useKnowledgeStore((state) => state.loadError)
  const load = useKnowledgeStore((state) => state.load)
  const activeDocId = useKnowledgeStore((state) => state.activeDocId)
  const expandedFolders = useKnowledgeStore((state) => state.expandedFolders)
  const uploading = useKnowledgeStore((state) => state.uploading)
  const reindexingDocId = useKnowledgeStore((state) => state.reindexingDocId)
  const reindexDoc = useKnowledgeStore((state) => state.reindexDoc)
  const toggleFolder = useKnowledgeStore((state) => state.toggleFolder)
  const setAllExpanded = useKnowledgeStore((state) => state.setAllExpanded)
  const expandFolder = useKnowledgeStore((state) => state.expandFolder)
  const selectDoc = useKnowledgeStore((state) => state.selectDoc)
  const openChunkManager = useKnowledgeStore((state) => state.openChunkManager)
  const openUploadDialog = useKnowledgeStore((state) => state.openUploadDialog)
  const createFolder = useKnowledgeStore((state) => state.createFolder)
  const renameFolder = useKnowledgeStore((state) => state.renameFolder)
  const renameDoc = useKnowledgeStore((state) => state.renameDoc)
  const moveDoc = useKnowledgeStore((state) => state.moveDoc)
  const moveFolder = useKnowledgeStore((state) => state.moveFolder)
  const requestMove = useKnowledgeStore((state) => state.requestMove)
  const requestCopy = useKnowledgeStore((state) => state.requestCopy)
  const requestDelete = useKnowledgeStore((state) => state.requestDelete)
  const selectionMode = useKnowledgeStore((state) => state.selectionMode)
  const selectedDocIds = useKnowledgeStore((state) => state.selectedDocIds)
  const enterSelectionMode = useKnowledgeStore((state) => state.enterSelectionMode)
  const exitSelectionMode = useKnowledgeStore((state) => state.exitSelectionMode)
  const toggleDocSelected = useKnowledgeStore((state) => state.toggleDocSelected)

  if (!tree) {
    return (
      <div className={styles.state}>
        {!loadError ? (
          <span>{t('loading')}</span>
        ) : (
          <>
            <span className={styles.stateError}>{loadError}</span>
            <Button variant="outlined" size="s" onClick={() => void load()}>
              {t('retry')}
            </Button>
          </>
        )}
      </div>
    )
  }

  return (
    <KnowledgeSidebar
      tree={tree}
      activeDocId={activeDocId}
      expandedFolders={expandedFolders}
      uploading={uploading}
      reindexingDocId={reindexingDocId}
      selectionMode={selectionMode}
      selectedDocIds={selectedDocIds}
      onToggleFolder={toggleFolder}
      onSetAllExpanded={setAllExpanded}
      onExpandFolder={expandFolder}
      onSelectDoc={(doc) => {
        selectDoc(doc)
        closeMobileSider()
      }}
      onUploadClick={openUploadDialog}
      onUploadToFolder={(folder) => {
        // 直接从该文件夹打开系统文件选择器，选中的文件上传到对应文件夹
        const input = document.createElement('input')
        input.type = 'file'
        input.multiple = true
        input.accept = ACCEPT_ATTR
        input.style.display = 'none'
        const cleanup = () => input.remove()
        input.addEventListener('cancel', cleanup)
        input.onchange = () => {
          const files = input.files
          cleanup()
          void useKnowledgeStore.getState().uploadPickedFiles(files, folder.id)
        }
        document.body.append(input)
        input.click()
      }}
      onCreateFolder={createFolder}
      onRenameFolder={renameFolder}
      onDeleteFolder={(folder) => requestDelete({ type: 'folder', folder })}
      onRenameDoc={renameDoc}
      onDeleteDoc={(doc) => requestDelete({ type: 'doc', doc })}
      onManageChunks={(doc) => {
        openChunkManager(doc)
        closeMobileSider()
      }}
      onMoveRequest={requestMove}
      onCopyRequest={requestCopy}
      onReindexDoc={(doc) => void reindexDoc(doc)}
      onEnterSelection={enterSelectionMode}
      onExitSelection={exitSelectionMode}
      onToggleDocSelected={(docId, range) => toggleDocSelected(docId, range)}
      onMoveDoc={moveDoc}
      onMoveFolder={moveFolder}
    />
  )
}
