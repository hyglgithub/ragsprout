import clsx from 'clsx'
import {
  useCallback,
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
  type CSSProperties,
  type DragEvent,
  type KeyboardEvent as ReactKeyboardEvent,
  type MouseEvent as ReactMouseEvent,
} from 'react'
import { useTranslate } from '../../i18n/index.js'
import type { KnowledgeDoc, KnowledgeFolder, KnowledgeTree } from '../../services/api/knowledge.js'
import {
  IconChevronRight16,
  IconCopyOutline16,
  IconEditOutline16,
  IconEllipsisOutline16,
  IconFileText16,
  IconFolder16,
  IconFolderInput16,
  IconFolderPlus16,
  IconLayers16,
  IconListChevronsDownUp16,
  IconListChevronsUpDown16,
  IconLocateFixed16,
  IconRefreshOutline16,
  IconTrashOutline16,
  IconUploadOutline14,
} from '../base/icons.js'
import styles from './KnowledgeSidebar.module.css'
import itemStyles from '../sider/sidebarShared.module.css'
import menuStyles from '../base/Menu.module.css'
import { anyFolderExpanded, findDoc } from './tree.js'

type DragNode = { type: 'folder' | 'doc'; id: string }
type DropPos = 'before' | 'after' | 'inside'
type DropTarget = { id: string; type: 'folder' | 'doc' | 'root'; pos: DropPos }
type RenameState = { type: 'folder' | 'doc'; id: string; base: string; ext: string }
type MenuState = { type: 'folder' | 'doc'; id: string; x: number; y: number }

const splitDocName = (name: string): { base: string; ext: string } => {
  const dot = name.lastIndexOf('.')
  return dot > 0 ? { base: name.slice(0, dot), ext: name.slice(dot) } : { base: name, ext: '' }
}

/** 图片文件无法被解析成文本，不应标记为“未索引”或提供重新索引 */
const IMAGE_DOC_EXTS = new Set(['png', 'jpg', 'jpeg', 'gif', 'webp', 'svg', 'bmp', 'avif', 'ico', 'tif', 'tiff'])
const isImageDoc = (doc: KnowledgeDoc) => IMAGE_DOC_EXTS.has(splitDocName(doc.name).ext.replace('.', '').toLowerCase())

export type KnowledgeSidebarProps = {
  tree: KnowledgeTree
  activeDocId: string | null
  expandedFolders: ReadonlySet<string>
  uploading: boolean
  reindexingDocId: string | null
  onToggleFolder: (folderId: string) => void
  onSetAllExpanded: (expanded: boolean) => void
  onSelectDoc: (doc: KnowledgeDoc) => void
  onUploadClick: () => void
  onCreateFolder: (name: string) => Promise<void>
  onRenameFolder: (folderId: string, name: string) => Promise<void>
  onDeleteFolder: (folder: KnowledgeFolder) => void
  onRenameDoc: (docId: string, name: string) => Promise<void>
  onDeleteDoc: (doc: KnowledgeDoc) => void
  onManageChunks: (doc: KnowledgeDoc) => void
  onMoveRequest: (doc: KnowledgeDoc) => void
  onCopyRequest: (doc: KnowledgeDoc) => void
  onReindexDoc: (doc: KnowledgeDoc) => void
  onMoveDoc: (docId: string, folderId: string | null, position: number) => Promise<void>
  onMoveFolder: (folderId: string, position: number) => Promise<void>
}

export const KnowledgeSidebar = ({
  tree,
  activeDocId,
  expandedFolders,
  uploading,
  reindexingDocId,
  onToggleFolder,
  onSetAllExpanded,
  onSelectDoc,
  onUploadClick,
  onCreateFolder,
  onRenameFolder,
  onDeleteFolder,
  onRenameDoc,
  onDeleteDoc,
  onManageChunks,
  onMoveRequest,
  onCopyRequest,
  onReindexDoc,
  onMoveDoc,
  onMoveFolder,
}: KnowledgeSidebarProps) => {
  const t = useTranslate()
  const treeRef = useRef<HTMLElement>(null)
  const menuRef = useRef<HTMLDivElement>(null)
  const dragRef = useRef<DragNode | null>(null)
  const dropRef = useRef<DropTarget | null>(null)
  const renameDoneRef = useRef(false)
  const newFolderDoneRef = useRef(false)

  const [dragNode, setDragNode] = useState<DragNode | null>(null)
  const [dropTarget, setDropTarget] = useState<DropTarget | null>(null)
  const [addingFolder, setAddingFolder] = useState(false)
  const [newFolderName, setNewFolderName] = useState('')
  const [renaming, setRenaming] = useState<RenameState | null>(null)
  const [menu, setMenu] = useState<MenuState | null>(null)

  // ---------- 当前文档定位 ----------

  const scrollToDoc = useCallback((docId: string | null) => {
    if (!docId) {
      return
    }
    window.requestAnimationFrame(() => {
      const el = treeRef.current?.querySelector<HTMLElement>(`[data-doc-id="${docId}"]`)
      el?.scrollIntoView({ block: 'nearest' })
    })
  }, [])

  useEffect(() => {
    scrollToDoc(activeDocId)
  }, [activeDocId, scrollToDoc])

  // ---------- 弹出菜单 ----------

  // 菜单渲染后按实际高度修正位置，避免靠近窗口底部时被裁剪
  useLayoutEffect(() => {
    if (!menu || !menuRef.current) {
      return
    }
    const rect = menuRef.current.getBoundingClientRect()
    if (rect.bottom > window.innerHeight - 8) {
      setMenu((current) =>
        current
          ? { ...current, y: Math.max(8, window.innerHeight - rect.height - 8) }
          : current
      )
    } else if (rect.right > window.innerWidth - 8) {
      setMenu((current) =>
        current ? { ...current, x: Math.max(8, window.innerWidth - rect.width - 8) } : current
      )
    }
  }, [menu])

  useEffect(() => {
    if (!menu) {
      return
    }
    const closeOnOutside = (event: MouseEvent) => {
      if (menuRef.current && !menuRef.current.contains(event.target as Node)) {
        setMenu(null)
      }
    }
    const closeOnKey = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        setMenu(null)
      }
    }
    window.addEventListener('mousedown', closeOnOutside)
    window.addEventListener('keydown', closeOnKey)
    return () => {
      window.removeEventListener('mousedown', closeOnOutside)
      window.removeEventListener('keydown', closeOnKey)
    }
  }, [menu])

  const openMenu = (target: { type: 'folder' | 'doc'; id: string }, x: number, y: number) => {
    setMenu({
      ...target,
      x: Math.max(8, Math.min(x, window.innerWidth - 200)),
      y: Math.max(8, Math.min(y, window.innerHeight - 220)),
    })
  }

  const openMenuFromButton = (
    event: ReactMouseEvent<HTMLButtonElement>,
    target: { type: 'folder' | 'doc'; id: string }
  ) => {
    event.stopPropagation()
    const rect = event.currentTarget.getBoundingClientRect()
    openMenu(target, rect.left, rect.bottom + 4)
  }

  // ---------- 新建文件夹 / 行内重命名 ----------

  const startNewFolder = () => {
    newFolderDoneRef.current = false
    setRenaming(null)
    setNewFolderName('')
    setAddingFolder(true)
    setMenu(null)
  }

  const commitNewFolder = async () => {
    if (newFolderDoneRef.current) {
      return
    }
    newFolderDoneRef.current = true
    const name = newFolderName.trim()
    setAddingFolder(false)
    setNewFolderName('')
    if (!name) {
      return
    }
    await onCreateFolder(name)
  }

  const cancelNewFolder = () => {
    newFolderDoneRef.current = true
    setAddingFolder(false)
    setNewFolderName('')
  }

  const startRenameFolder = (folder: KnowledgeFolder) => {
    renameDoneRef.current = false
    setAddingFolder(false)
    setRenaming({ type: 'folder', id: folder.id, base: folder.name, ext: '' })
    setMenu(null)
  }

  const startRenameDoc = (doc: KnowledgeDoc) => {
    renameDoneRef.current = false
    setAddingFolder(false)
    const { base, ext } = splitDocName(doc.name)
    setRenaming({ type: 'doc', id: doc.id, base, ext })
    setMenu(null)
  }

  const commitRename = async () => {
    if (renameDoneRef.current) {
      return
    }
    renameDoneRef.current = true
    const current = renaming
    setRenaming(null)
    if (!current) {
      return
    }
    const base = current.base.trim()
    if (!base) {
      return
    }
    if (current.type === 'folder') {
      const folder = tree.folders.find((item) => item.id === current.id)
      if (folder && folder.name !== base) {
        await onRenameFolder(current.id, base)
      }
      return
    }
    const doc = findDoc(tree, current.id)
    if (!doc) {
      return
    }
    const nextName = base + current.ext
    if (doc.name !== nextName) {
      await onRenameDoc(current.id, nextName)
    }
  }

  const cancelRename = () => {
    renameDoneRef.current = true
    setRenaming(null)
  }

  // ---------- 拖拽移动 / 排序 ----------

  const updateDrag = (node: DragNode | null) => {
    dragRef.current = node
    setDragNode(node)
  }

  const updateDrop = (target: DropTarget | null) => {
    dropRef.current = target
    setDropTarget(target)
  }

  const handleDragStart = (event: DragEvent<HTMLDivElement>, node: DragNode) => {
    updateDrag(node)
    event.dataTransfer.setData('text/plain', node.id)
    event.dataTransfer.effectAllowed = 'move'
  }

  const handleDragEnd = () => {
    updateDrag(null)
    updateDrop(null)
  }

  const handleRowDragOver = (
    event: DragEvent<HTMLDivElement>,
    target: { type: 'folder' | 'doc'; id: string }
  ) => {
    const dragged = dragRef.current
    if (!dragged || dragged.id === target.id) {
      return
    }
    if (dragged.type === 'folder' && target.type !== 'folder') {
      return
    }
    const rect = event.currentTarget.getBoundingClientRect()
    const y = event.clientY - rect.top
    let pos: DropPos
    if (dragged.type === 'folder') {
      pos = y < rect.height / 2 ? 'before' : 'after'
    } else if (target.type === 'folder') {
      pos =
        y > rect.height * 0.28 && y < rect.height * 0.72
          ? 'inside'
          : y < rect.height / 2
            ? 'before'
            : 'after'
    } else {
      pos = y < rect.height / 2 ? 'before' : 'after'
    }
    event.preventDefault()
    event.stopPropagation()
    event.dataTransfer.dropEffect = 'move'
    updateDrop({ id: target.id, type: target.type, pos })
  }

  const handleRootDragOver = (event: DragEvent<HTMLElement>) => {
    if (!dragRef.current || event.target !== event.currentTarget) {
      return
    }
    event.preventDefault()
    updateDrop({ id: '__root__', type: 'root', pos: 'after' })
  }

  const handleRootDrop = (event: DragEvent<HTMLElement>) => {
    event.preventDefault()
    void performDrop()
  }

  const handleRowDrop = (event: DragEvent<HTMLDivElement>) => {
    event.preventDefault()
    event.stopPropagation()
    void performDrop()
  }

  const performDrop = async () => {
    const dragged = dragRef.current
    const target = dropRef.current
    updateDrag(null)
    updateDrop(null)
    if (!dragged || !target) {
      return
    }
    if (dragged.type === 'folder') {
      const folderIds = tree.folders.map((folder) => folder.id)
      const originalIndex = folderIds.indexOf(dragged.id)
      if (originalIndex < 0) {
        return
      }
      folderIds.splice(originalIndex, 1)
      let position: number
      if (target.type === 'folder') {
        const targetIndex = folderIds.indexOf(target.id)
        if (targetIndex < 0) {
          return
        }
        position = target.pos === 'before' ? targetIndex : targetIndex + 1
      } else if (target.type === 'root') {
        position = folderIds.length
      } else {
        return
      }
      if (position !== originalIndex) {
        await onMoveFolder(dragged.id, position)
      }
      return
    }
    // 拖拽文档
    if (target.type === 'folder') {
      if (target.pos === 'inside') {
        await onMoveDoc(dragged.id, target.id, 0)
      } else {
        const rootDocs = tree.rootDocuments.filter((doc) => doc.id !== dragged.id)
        await onMoveDoc(dragged.id, null, target.pos === 'before' ? 0 : rootDocs.length)
      }
      return
    }
    if (target.type === 'doc') {
      const folder = tree.folders.find((item) =>
        item.documents.some((doc) => doc.id === target.id)
      )
      const targetFolderId = folder?.id ?? null
      const siblings = (folder ? folder.documents : tree.rootDocuments).filter(
        (doc) => doc.id !== dragged.id
      )
      const targetIndex = siblings.findIndex((doc) => doc.id === target.id)
      if (targetIndex < 0) {
        return
      }
      const position = target.pos === 'before' ? targetIndex : targetIndex + 1
      await onMoveDoc(dragged.id, targetFolderId, position)
      return
    }
    const rootDocs = tree.rootDocuments.filter((doc) => doc.id !== dragged.id)
    await onMoveDoc(dragged.id, null, rootDocs.length)
  }

  // ---------- 键盘导航 ----------

  const focusSiblingRow = (current: HTMLElement, delta: number) => {
    const rows = Array.from(treeRef.current?.querySelectorAll<HTMLElement>('[data-tree-row]') ?? [])
    const index = rows.indexOf(current)
    rows[Math.max(0, Math.min(rows.length - 1, index + delta))]?.focus()
  }

  const handleFolderKeyDown = (
    event: ReactKeyboardEvent<HTMLDivElement>,
    folder: KnowledgeFolder
  ) => {
    if (event.target !== event.currentTarget) {
      return
    }
    const expanded = expandedFolders.has(folder.id)
    if (event.key === 'Enter' || event.key === ' ') {
      event.preventDefault()
      onToggleFolder(folder.id)
    } else if (event.key === 'ArrowRight' && !expanded) {
      event.preventDefault()
      onToggleFolder(folder.id)
    } else if (event.key === 'ArrowLeft' && expanded) {
      event.preventDefault()
      onToggleFolder(folder.id)
    } else if (event.key === 'ArrowDown') {
      event.preventDefault()
      focusSiblingRow(event.currentTarget, 1)
    } else if (event.key === 'ArrowUp') {
      event.preventDefault()
      focusSiblingRow(event.currentTarget, -1)
    }
  }

  const handleDocKeyDown = (event: ReactKeyboardEvent<HTMLDivElement>, doc: KnowledgeDoc) => {
    if (event.target !== event.currentTarget) {
      return
    }
    if (event.key === 'Enter' || event.key === ' ') {
      event.preventDefault()
      onSelectDoc(doc)
    } else if (event.key === 'ArrowDown') {
      event.preventDefault()
      focusSiblingRow(event.currentTarget, 1)
    } else if (event.key === 'ArrowUp') {
      event.preventDefault()
      focusSiblingRow(event.currentTarget, -1)
    }
  }

  // ---------- 渲染 ----------

  const dropClassFor = (target: { type: 'folder' | 'doc'; id: string }) => {
    if (!dropTarget || dropTarget.id !== target.id) {
      return undefined
    }
    if (dropTarget.pos === 'before') {
      return styles.dropBefore
    }
    if (dropTarget.pos === 'after') {
      return styles.dropAfter
    }
    return styles.dropInside
  }

  /** 整个行替换为输入框，与聊天会话重命名完全一致；文件后缀不展示，提交时自动保留 */
  const renderRenameInput = (current: RenameState) => (
    <input
      className={itemStyles.renameInput}
      value={current.base}
      autoFocus
      onFocus={(event) => event.currentTarget.select()}
      onChange={(event) =>
        setRenaming((state) => (state ? { ...state, base: event.target.value } : state))
      }
      onClick={(event) => event.stopPropagation()}
      onMouseDown={(event) => event.stopPropagation()}
      onKeyDown={(event) => {
        if (event.key === 'Enter') {
          event.preventDefault()
          void commitRename()
        } else if (event.key === 'Escape') {
          event.preventDefault()
          cancelRename()
        }
      }}
      onBlur={() => void commitRename()}
    />
  )

  const renderDocRow = (doc: KnowledgeDoc, depth: number) => {
    if (renaming?.type === 'doc' && renaming.id === doc.id) {
      return <div key={doc.id}>{renderRenameInput(renaming)}</div>
    }
    const active = doc.id === activeDocId
    const dragging = dragNode?.type === 'doc' && dragNode.id === doc.id
    return (
      <div
        key={doc.id}
        className={clsx(
          itemStyles.item,
          active && itemStyles.itemActive,
          active && styles.treeRowActive,
          styles.treeRow,
          dragging && styles.treeRowDragging,
          dropClassFor({ type: 'doc', id: doc.id })
        )}
        style={{ '--depth': depth } as CSSProperties}
        data-tree-row=""
        data-doc-id={doc.id}
        role="treeitem"
        aria-selected={active}
        tabIndex={0}
        draggable
        onClick={() => onSelectDoc(doc)}
        onKeyDown={(event) => handleDocKeyDown(event, doc)}
        onContextMenu={(event) => {
          event.preventDefault()
          openMenu({ type: 'doc', id: doc.id }, event.clientX, event.clientY)
        }}
        onDragStart={(event) => handleDragStart(event, { type: 'doc', id: doc.id })}
        onDragEnd={handleDragEnd}
        onDragOver={(event) => handleRowDragOver(event, { type: 'doc', id: doc.id })}
        onDrop={handleRowDrop}
      >
        <span className={styles.nodeIcon}>
          <IconFileText16 />
        </span>
        <span className={styles.rowTitle}>
          <span className={styles.nodeLabel} title={doc.name}>
            {doc.name}
          </span>
          {doc.chunkCount === 0 && !isImageDoc(doc) ? (
            <span className={styles.unindexedBadge} title={t('knowledgeNotIndexedHint')}>
              {t('knowledgeNotIndexed')}
            </span>
          ) : null}
        </span>
        <button
          type="button"
          className={clsx(itemStyles.rowAction, styles.rowMore)}
          title={t('knowledgeMoreActions')}
          aria-label={t('knowledgeMoreActions')}
          draggable={false}
          onClick={(event) => openMenuFromButton(event, { type: 'doc', id: doc.id })}
        >
          <IconEllipsisOutline16 />
        </button>
      </div>
    )
  }

  const renderFolderNode = (folder: KnowledgeFolder) => {
    const expanded = expandedFolders.has(folder.id)
    const isRenaming = renaming?.type === 'folder' && renaming.id === folder.id
    const dragging = dragNode?.type === 'folder' && dragNode.id === folder.id
    return (
      <div key={folder.id} className={styles.treeFolder}>
        {isRenaming && renaming ? (
          renderRenameInput(renaming)
        ) : (
          <div
            className={clsx(
              itemStyles.item,
              styles.treeRow,
              dragging && styles.treeRowDragging,
              dropClassFor({ type: 'folder', id: folder.id })
            )}
            style={{ '--depth': 0 } as CSSProperties}
            data-tree-row=""
            data-folder-id={folder.id}
            role="treeitem"
            aria-expanded={expanded}
            tabIndex={0}
            draggable
            onClick={() => onToggleFolder(folder.id)}
            onKeyDown={(event) => handleFolderKeyDown(event, folder)}
            onContextMenu={(event) => {
              event.preventDefault()
              openMenu({ type: 'folder', id: folder.id }, event.clientX, event.clientY)
            }}
            onDragStart={(event) => handleDragStart(event, { type: 'folder', id: folder.id })}
            onDragEnd={handleDragEnd}
            onDragOver={(event) => handleRowDragOver(event, { type: 'folder', id: folder.id })}
            onDrop={handleRowDrop}
          >
            <span className={styles.nodeIcon}>
              <IconFolder16 />
            </span>
            <span className={styles.rowTitle}>
              <span className={styles.nodeLabel} title={folder.name}>
                {folder.name}
              </span>
              {!expanded ? (
                <span className={styles.rowChevron}>
                  <IconChevronRight16 />
                </span>
              ) : null}
            </span>
            <button
              type="button"
              className={clsx(itemStyles.rowAction, styles.rowMore)}
              title={t('knowledgeMoreActions')}
              aria-label={t('knowledgeMoreActions')}
              draggable={false}
              onClick={(event) => openMenuFromButton(event, { type: 'folder', id: folder.id })}
            >
              <IconEllipsisOutline16 />
            </button>
          </div>
        )}
        {expanded ? (
          <div className={styles.treeChildren} role="group">
            {folder.documents.length === 0 ? (
              <div className={styles.treeEmpty}>{t('knowledgeEmptyFolder')}</div>
            ) : (
              folder.documents.map((doc) => renderDocRow(doc, 1))
            )}
          </div>
        ) : null}
      </div>
    )
  }

  const hasFolders = tree.folders.length > 0
  const expandedAny = anyFolderExpanded(tree, expandedFolders)
  const menuFolder =
    menu?.type === 'folder' ? tree.folders.find((folder) => folder.id === menu.id) : undefined
  const menuDoc = menu?.type === 'doc' ? findDoc(tree, menu.id) : undefined

  return (
    <div className={styles.content}>
      <button
        type="button"
        className={itemStyles.actionButton}
        disabled={uploading}
        onClick={onUploadClick}
      >
        <span className={itemStyles.actionButtonIcon}>
          <IconUploadOutline14 />
        </span>
        {t(uploading ? 'uploading' : 'uploadDocument')}
      </button>

      <div className={clsx(itemStyles.sectionHeader, styles.sectionHead)}>
        <span>{t('knowledgeDirectory')}</span>
        <div className={styles.sectionActions}>
          <button
            type="button"
            className={styles.iconBtn}
            disabled={!hasFolders}
            title={t(expandedAny ? 'knowledgeCollapseAll' : 'knowledgeExpandAll')}
            aria-label={t(expandedAny ? 'knowledgeCollapseAll' : 'knowledgeExpandAll')}
            onClick={() => onSetAllExpanded(!expandedAny)}
          >
            {expandedAny ? <IconListChevronsDownUp16 /> : <IconListChevronsUpDown16 />}
          </button>
          <button
            type="button"
            className={styles.iconBtn}
            title={t('knowledgeLocateCurrent')}
            aria-label={t('knowledgeLocateCurrent')}
            disabled={!activeDocId}
            onClick={() => scrollToDoc(activeDocId)}
          >
            <IconLocateFixed16 />
          </button>
          <button
            type="button"
            className={styles.iconBtn}
            title={t('knowledgeNewFolder')}
            aria-label={t('knowledgeNewFolder')}
            onClick={startNewFolder}
          >
            <IconFolderPlus16 />
          </button>
        </div>
      </div>

      <nav
        ref={treeRef}
        className={clsx(itemStyles.scrollArea, styles.tree)}
        role="tree"
        aria-label={t('knowledgeDirectory')}
        onDragOver={handleRootDragOver}
        onDrop={handleRootDrop}
      >
        {addingFolder ? (
          <input
            className={itemStyles.renameInput}
            value={newFolderName}
            autoFocus
            placeholder={t('knowledgeNewFolderPlaceholder')}
            onChange={(event) => setNewFolderName(event.target.value)}
            onKeyDown={(event) => {
              if (event.key === 'Enter') {
                event.preventDefault()
                void commitNewFolder()
              } else if (event.key === 'Escape') {
                event.preventDefault()
                cancelNewFolder()
              }
            }}
            onBlur={() => void commitNewFolder()}
          />
        ) : null}

        {tree.folders.map(renderFolderNode)}
        {tree.rootDocuments.map((doc) => renderDocRow(doc, 0))}
      </nav>

      {menu && (menuFolder || menuDoc) ? (
        <div
          ref={menuRef}
          className={clsx(menuStyles.menu, styles.menu)}
          style={{ left: menu.x, top: menu.y }}
          role="menu"
        >
          {menuDoc ? (
            <button
              type="button"
              role="menuitem"
              className={menuStyles.option}
              onClick={() => {
                setMenu(null)
                onManageChunks(menuDoc)
              }}
            >
              <span className={menuStyles.icon}>
                <IconLayers16 />
              </span>
              {t('manageChunks')}
            </button>
          ) : null}
          <button
            type="button"
            role="menuitem"
            className={menuStyles.option}
            onClick={() => {
              if (menuFolder) {
                startRenameFolder(menuFolder)
              } else if (menuDoc) {
                startRenameDoc(menuDoc)
              }
            }}
          >
            <span className={menuStyles.icon}>
              <IconEditOutline16 />
            </span>
            {t('knowledgeRename')}
          </button>
          {menuDoc && !isImageDoc(menuDoc) ? (
            <button
              type="button"
              role="menuitem"
              className={menuStyles.option}
              disabled={reindexingDocId === menuDoc.id}
              onClick={() => {
                setMenu(null)
                onReindexDoc(menuDoc)
              }}
            >
              <span className={menuStyles.icon}>
                <IconRefreshOutline16 />
              </span>
              {reindexingDocId === menuDoc.id ? t('knowledgeReindexing') : t('knowledgeReindex')}
            </button>
          ) : null}
          {menuDoc ? (
            <button
              type="button"
              role="menuitem"
              className={menuStyles.option}
              onClick={() => {
                setMenu(null)
                onMoveRequest(menuDoc)
              }}
            >
              <span className={menuStyles.icon}>
                <IconFolderInput16 />
              </span>
              {t('knowledgeMove')}
            </button>
          ) : null}
          {menuDoc ? (
            <button
              type="button"
              role="menuitem"
              className={menuStyles.option}
              onClick={() => {
                setMenu(null)
                onCopyRequest(menuDoc)
              }}
            >
              <span className={menuStyles.icon}>
                <IconCopyOutline16 />
              </span>
              {t('knowledgeCopy')}
            </button>
          ) : null}
          <button
            type="button"
            role="menuitem"
            className={clsx(menuStyles.option, menuStyles.danger)}
            onClick={() => {
              setMenu(null)
              if (menuFolder) {
                onDeleteFolder(menuFolder)
              } else if (menuDoc) {
                onDeleteDoc(menuDoc)
              }
            }}
          >
            <span className={menuStyles.icon}>
              <IconTrashOutline16 />
            </span>
            {t('delete')}
          </button>
        </div>
      ) : null}
    </div>
  )
}
