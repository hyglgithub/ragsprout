import { create } from 'zustand'
import { translate, type TranslationKey } from '../../i18n/index.js'
import {
  batchDeleteKnowledgeDocuments,
  batchMoveKnowledgeDocuments,
  batchReindexKnowledgeDocuments,
  copyKnowledgeDocument,
  createFolder as createFolderApi,
  deleteFolder as deleteFolderApi,
  deleteKnowledgeDocument,
  fetchKnowledgeDocStatus,
  fetchKnowledgeTree,
  importKnowledgeUrl,
  moveKnowledgeDocument,
  reindexKnowledgeDocument,
  renameKnowledgeDocument,
  updateFolder,
  uploadKnowledgeDocument,
  type KnowledgeDoc,
  type KnowledgeFolder,
  type KnowledgeTree,
  type UploadResult,
} from '../../services/api/knowledge.js'
import { errorMessage } from '../../services/api/errors.js'
import { showToast } from '../base/toastState.js'
import { validateUploadFile } from './formats.js'
import { allFolderIds, expandFolderOfDoc, findDoc, firstDocInTree } from './tree.js'

const ACTIVE_KEY = 'ragsprout:knowledge:active-doc'

export type DeleteTarget =
  | { type: 'doc'; doc: KnowledgeDoc }
  | { type: 'folder'; folder: KnowledgeFolder }
  | { type: 'batch'; docIds: string[] }

const patchTreeDocs = (
  tree: KnowledgeTree,
  patches: Map<string, Partial<KnowledgeDoc>>
): KnowledgeTree => ({
  folders: tree.folders.map((folder) => ({
    ...folder,
    documents: folder.documents.map((doc) => {
      const patch = patches.get(doc.id)
      return patch ? { ...doc, ...patch } : doc
    }),
  })),
  rootDocuments: tree.rootDocuments.map((doc) => {
    const patch = patches.get(doc.id)
    return patch ? { ...doc, ...patch } : doc
  }),
})

const collectDocs = (tree: KnowledgeTree): KnowledgeDoc[] => [
  ...tree.rootDocuments,
  ...tree.folders.flatMap((folder) => folder.documents),
]

const toastError = (key: TranslationKey, cause: unknown) => {
  showToast({
    type: 'error',
    key,
    params: { message: errorMessage(cause) || translate('knowledgeUnknownError') },
  })
}

type KnowledgeState = {
  loading: boolean
  loadError: string | null
  tree: KnowledgeTree | null
  initialized: boolean
  activeDocId: string | null
  /** 正在查看切片管理的文档；null 表示查看器显示文档预览 */
  chunkDocId: string | null
  expandedFolders: Set<string>
  uploading: boolean
  uploadDialogOpen: boolean
  urlDialogOpen: boolean
  importingUrl: boolean
  searchOpen: boolean
  moveTarget: KnowledgeDoc | null
  copyTarget: KnowledgeDoc | null
  deleteTarget: DeleteTarget | null
  deleting: boolean
  reindexingDocId: string | null
  selectionMode: boolean
  selectedDocIds: Set<string>
  selectionAnchorId: string | null
  batchMoveOpen: boolean

  load: () => Promise<void>
  refresh: () => Promise<void>
  expandFolder: (folderId: string | null | undefined) => void
  toggleFolder: (folderId: string) => void
  setAllExpanded: (expanded: boolean) => void
  selectDoc: (doc: KnowledgeDoc) => void
  openChunkManager: (doc: KnowledgeDoc) => void
  closeChunkManager: () => void
  openUploadDialog: () => void
  closeUploadDialog: () => void
  openUrlDialog: () => void
  closeUrlDialog: () => void
  uploadPickedFiles: (list: FileList | File[] | null, folderId: string | null) => Promise<void>
  importUrl: (url: string, folderId: string | null) => Promise<boolean>
  openSearch: () => void
  closeSearch: () => void
  selectSearchResult: (docId: string) => void
  createFolder: (name: string) => Promise<void>
  renameFolder: (folderId: string, name: string) => Promise<void>
  renameDoc: (docId: string, name: string) => Promise<void>
  moveFolder: (folderId: string, position: number) => Promise<void>
  moveDoc: (docId: string, folderId: string | null, position: number) => Promise<void>
  requestMove: (doc: KnowledgeDoc) => void
  requestCopy: (doc: KnowledgeDoc) => void
  closeMove: () => void
  closeCopy: () => void
  confirmMove: (folderId: string | null) => Promise<void>
  confirmCopy: (folderId: string | null) => Promise<void>
  requestDelete: (target: DeleteTarget) => void
  closeDelete: () => void
  confirmDelete: () => Promise<void>
  reindexDoc: (doc: KnowledgeDoc) => Promise<void>
  enterSelectionMode: (initialDocId?: string) => void
  exitSelectionMode: () => void
  toggleDocSelected: (docId: string, range?: boolean) => void
  requestBatchDelete: () => void
  openBatchMove: () => void
  closeBatchMove: () => void
  confirmBatchMove: (folderId: string | null) => Promise<void>
  batchReindexDocs: () => Promise<void>
}

/** 知识库目录树、当前文档、弹框状态：侧边栏（目录树）与主区域（查看器）共享 */
export const useKnowledgeStore = create<KnowledgeState>((set, get) => {
  const setActiveDoc = (docId: string | null) => {
    if (docId) {
      window.localStorage.setItem(ACTIVE_KEY, docId)
    } else {
      window.localStorage.removeItem(ACTIVE_KEY)
    }
    set({ activeDocId: docId })
  }

  const applyTree = (tree: KnowledgeTree) => {
    const state = get()
    let expanded = state.expandedFolders
    if (!state.initialized) {
      expanded = new Set()
    }
    let activeId = state.activeDocId
    if (!activeId || !findDoc(tree, activeId)) {
      const saved = window.localStorage.getItem(ACTIVE_KEY)
      if (saved && findDoc(tree, saved)) {
        activeId = saved
      } else {
        activeId = firstDocInTree(tree)?.id ?? null
      }
    }
    if (activeId) {
      window.localStorage.setItem(ACTIVE_KEY, activeId)
    } else {
      window.localStorage.removeItem(ACTIVE_KEY)
    }
    let chunkDocId = state.chunkDocId
    if (chunkDocId && !findDoc(tree, chunkDocId)) {
      chunkDocId = null
    }
    let selectedDocIds = state.selectedDocIds
    if (selectedDocIds.size > 0) {
      const existing = new Set(collectDocs(tree).map((doc) => doc.id))
      const pruned = new Set([...selectedDocIds].filter((id) => existing.has(id)))
      if (pruned.size !== selectedDocIds.size) {
        selectedDocIds = pruned
      }
    }
    let selectionAnchorId = state.selectionAnchorId
    if (selectionAnchorId && !findDoc(tree, selectionAnchorId)) {
      selectionAnchorId = null
    }
    set({
      tree,
      initialized: true,
      expandedFolders: expanded,
      activeDocId: activeId,
      chunkDocId,
      selectedDocIds,
      selectionAnchorId,
    })
  }

  let pollTimer: ReturnType<typeof setTimeout> | null = null
  let pollInFlight = false

  function schedulePoll(delay = 1200) {
    if (pollTimer !== null) {
      return
    }
    pollTimer = setTimeout(() => {
      pollTimer = null
      void pollTick()
    }, delay)
  }

  async function pollTick() {
    if (pollInFlight) {
      return
    }
    const state = get()
    if (!state.tree) {
      return
    }
    const processing = collectDocs(state.tree).filter((doc) => doc.status === 'processing')
    if (processing.length === 0) {
      return
    }
    pollInFlight = true
    const patches = new Map<string, Partial<KnowledgeDoc>>()
    const finished: { doc: KnowledgeDoc; status: string; error?: string }[] = []
    let needsRefresh = false
    try {
      const results = await Promise.all(
        processing.map(async (doc) => {
          try {
            return { doc, status: await fetchKnowledgeDocStatus(doc.id) }
          } catch {
            return { doc, status: null }
          }
        })
      )
      for (const { doc, status } of results) {
        if (!status) {
          needsRefresh = true
          continue
        }
        patches.set(doc.id, {
          status: status.status,
          stage: status.stage,
          progress: status.progress,
          error: status.error,
          chunkCount: status.chunkCount,
          name: status.name,
          fileSize: status.fileSize,
          importedAt: status.importedAt,
          importUrl: status.importUrl,
        })
        if (status.status !== 'processing') {
          finished.push({ doc, status: status.status || 'indexed', error: status.error })
        }
      }
      if (patches.size > 0) {
        const current = get().tree
        if (current) {
          set({ tree: patchTreeDocs(current, patches) })
        }
      }
      for (const item of finished) {
        if (item.status === 'failed') {
          showToast({
            type: 'error',
            key: 'knowledgeDocProcessFailed',
            params: { name: item.doc.name, message: item.error || '' },
          })
        } else if (item.status === 'indexed') {
          showToast({
            key: 'knowledgeProcessDone',
            params: { name: item.doc.name },
          })
        }
      }
      if (finished.length > 0 || needsRefresh) {
        await refresh()
      }
    } finally {
      pollInFlight = false
      if (needsRefresh) {
        schedulePoll(2500)
      } else {
        const current = get().tree
        if (current && collectDocs(current).some((doc) => doc.status === 'processing')) {
          schedulePoll()
        }
      }
    }
  }

  const refresh = async () => {
    const next = await fetchKnowledgeTree()
    applyTree(next)
    set({ loadError: null })
    if (collectDocs(next).some((doc) => doc.status === 'processing')) {
      schedulePoll()
    }
  }

  return {
    loading: false,
    loadError: null,
    tree: null,
    initialized: false,
    activeDocId: null,
    chunkDocId: null,
    expandedFolders: new Set(),
    uploading: false,
    uploadDialogOpen: false,
    urlDialogOpen: false,
    importingUrl: false,
    searchOpen: false,
    moveTarget: null,
    copyTarget: null,
    deleteTarget: null,
    deleting: false,
    reindexingDocId: null,
    selectionMode: false,
    selectedDocIds: new Set(),
    selectionAnchorId: null,
    batchMoveOpen: false,

    load: async () => {
      set({ loading: true, loadError: null })
      try {
        await refresh()
      } catch (cause) {
        set({ loadError: errorMessage(cause) || translate('loadDocumentsFailed') })
      } finally {
        set({ loading: false })
      }
    },

    refresh,

    expandFolder: (folderId) => {
      if (!folderId) {
        return
      }
      const current = get().expandedFolders
      if (current.has(folderId)) {
        return
      }
      set({ expandedFolders: new Set(current).add(folderId) })
    },

    toggleFolder: (folderId) => {
      set((state) => {
        const next = new Set(state.expandedFolders)
        if (next.has(folderId)) {
          next.delete(folderId)
        } else {
          next.add(folderId)
        }
        return { expandedFolders: next }
      })
    },

    setAllExpanded: (expanded) => {
      const tree = get().tree
      if (!tree) {
        return
      }
      set({ expandedFolders: expanded ? new Set(allFolderIds(tree)) : new Set() })
    },

    selectDoc: (doc) => {
      get().expandFolder(doc.folderId)
      set({ chunkDocId: null })
      setActiveDoc(doc.id)
    },

    openChunkManager: (doc) => {
      get().expandFolder(doc.folderId)
      setActiveDoc(doc.id)
      set({ chunkDocId: doc.id })
    },

    closeChunkManager: () => set({ chunkDocId: null }),

    openUploadDialog: () => set({ uploadDialogOpen: true }),
    closeUploadDialog: () => set({ uploadDialogOpen: false }),
    openUrlDialog: () => set({ urlDialogOpen: true }),
    closeUrlDialog: () => {
      if (!get().importingUrl) {
        set({ urlDialogOpen: false })
      }
    },

    uploadPickedFiles: async (list, folderId) => {
      const files = list === null ? [] : Array.isArray(list) ? list : Array.from(list)
      if (files.length === 0) {
        return
      }
      const accepted: File[] = []
      const unsupported: string[] = []
      const tooLarge: string[] = []
      for (const file of files) {
        const reason = validateUploadFile(file)
        if (reason === 'unsupported') {
          unsupported.push(file.name)
        } else if (reason === 'too-large') {
          tooLarge.push(file.name)
        } else {
          accepted.push(file)
        }
      }
      if (unsupported.length > 0) {
        showToast({
          type: 'error',
          key: 'knowledgeUploadSkipped',
          params: { names: unsupported.join(', ') },
        })
      }
      if (tooLarge.length > 0) {
        showToast({
          type: 'error',
          key: 'knowledgeUploadTooLarge',
          params: { names: tooLarge.join(', ') },
        })
      }
      if (accepted.length === 0) {
        return
      }
      set({ uploading: true })
      try {
        const uploaded: UploadResult[] = []
        const failed: { file: File; message: string }[] = []
        for (const file of accepted) {
          try {
            uploaded.push(await uploadKnowledgeDocument(file, folderId))
          } catch (cause) {
            failed.push({ file, message: errorMessage(cause) })
          }
        }
        await get().refresh()
        const first = uploaded[0]
        if (first) {
          get().expandFolder(first.folderId)
          setActiveDoc(first.id)
          if (first.duplicate) {
            showToast(translate('knowledgeUploadDuplicate'))
          } else if (first.status === 'processing') {
            showToast({ key: 'knowledgeUploadProcessing', params: { name: first.name } })
            schedulePoll()
          } else if (!first.indexed) {
            showToast(translate('knowledgeUploadNotIndexed'))
          } else if (first.autoRenamed) {
            showToast(translate('knowledgeUploadAutoRenamed', { name: first.name }))
          } else {
            showToast(translate('uploadSuccess'))
          }
        }
        if (failed.length > 0) {
          const detail = failed.map((item) => `${item.file.name} (${item.message})`).join('; ')
          showToast({ type: 'error', key: 'uploadFailed', params: { message: detail } })
        }
      } catch (cause) {
        toastError('uploadFailed', cause)
      } finally {
        set({ uploading: false })
      }
    },

    importUrl: async (url, folderId) => {
      if (get().importingUrl) {
        return false
      }
      set({ importingUrl: true })
      try {
        const result = await importKnowledgeUrl(url, folderId)
        await get().refresh()
        get().expandFolder(result.folderId)
        setActiveDoc(result.id)
        if (result.duplicate) {
          showToast(translate('knowledgeImportUrlDuplicate'))
        } else {
          showToast(translate('knowledgeImportUrlSuccess'))
        }
        return true
      } catch (cause) {
        toastError('knowledgeImportUrlFailed', cause)
        return false
      } finally {
        set({ importingUrl: false })
      }
    },

    openSearch: () => set({ searchOpen: true }),
    closeSearch: () => set({ searchOpen: false }),

    selectSearchResult: (docId) => {
      const tree = get().tree
      if (!tree) {
        return
      }
      const expanded = expandFolderOfDoc(tree, docId, get().expandedFolders)
      set({ expandedFolders: expanded, chunkDocId: null })
      setActiveDoc(docId)
    },

    createFolder: async (name) => {
      try {
        await createFolderApi(name)
        await get().refresh()
      } catch (cause) {
        toastError('knowledgeCreateFolderFailed', cause)
      }
    },

    renameFolder: async (folderId, name) => {
      try {
        await updateFolder(folderId, { name })
        await get().refresh()
      } catch (cause) {
        toastError('knowledgeRenameFailed', cause)
      }
    },

    renameDoc: async (docId, name) => {
      try {
        await renameKnowledgeDocument(docId, name)
        await get().refresh()
      } catch (cause) {
        toastError('knowledgeRenameFailed', cause)
      }
    },

    moveFolder: async (folderId, position) => {
      try {
        await updateFolder(folderId, { position })
        await get().refresh()
      } catch (cause) {
        toastError('knowledgeMoveFailed', cause)
      }
    },

    moveDoc: async (docId, folderId, position) => {
      try {
        await moveKnowledgeDocument(docId, folderId, position)
        await get().refresh()
        get().expandFolder(folderId)
      } catch (cause) {
        toastError('knowledgeMoveFailed', cause)
      }
    },

    requestMove: (doc) => set({ moveTarget: doc }),
    requestCopy: (doc) => set({ copyTarget: doc }),
    closeMove: () => set({ moveTarget: null }),
    closeCopy: () => set({ copyTarget: null }),

    confirmMove: async (folderId) => {
      const target = get().moveTarget
      set({ moveTarget: null })
      if (!target) {
        return
      }
      try {
        await moveKnowledgeDocument(target.id, folderId, 0)
        await get().refresh()
        get().expandFolder(folderId)
      } catch (cause) {
        toastError('knowledgeMoveFailed', cause)
      }
    },

    confirmCopy: async (folderId) => {
      const target = get().copyTarget
      set({ copyTarget: null })
      if (!target) {
        return
      }
      try {
        const copy = await copyKnowledgeDocument(target.id, folderId, 0)
        await get().refresh()
        get().expandFolder(folderId)
        set({ chunkDocId: null })
        setActiveDoc(copy.id)
      } catch (cause) {
        toastError('knowledgeCopyFailed', cause)
      }
    },

    requestDelete: (target) => set({ deleteTarget: target }),
    closeDelete: () => set({ deleteTarget: null }),

    confirmDelete: async () => {
      const state = get()
      const target = state.deleteTarget
      if (!target || state.deleting) {
        return
      }
      set({ deleting: true })
      try {
        if (target.type === 'folder') {
          const folderId = target.folder.id
          const result = await deleteFolderApi(folderId)
          set({ deleteTarget: null })
          const expanded = new Set(get().expandedFolders)
          const removeIds = new Set(target.folder.documents.map((doc) => doc.id))
          const nextSelected = new Set([...get().selectedDocIds].filter((id) => !removeIds.has(id)))
          const anchor = get().selectionAnchorId
          set({
            expandedFolders: expanded,
            selectedDocIds: nextSelected,
            selectionAnchorId: anchor && removeIds.has(anchor) ? null : anchor,
          })
          await get().refresh()
          if (result.failedDocuments && result.failedDocuments.length > 0) {
            showToast({ type: 'error', key: 'knowledgeDeletePartial' })
          } else {
            showToast(translate('deleteSuccess'))
          }
        } else if (target.type === 'batch') {
          const ids = target.docIds
          const result = await batchDeleteKnowledgeDocuments(ids)
          set({
            deleteTarget: null,
            selectionMode: false,
            selectedDocIds: new Set(),
            selectionAnchorId: null,
          })
          if (get().chunkDocId && ids.includes(get().chunkDocId as string)) {
            set({ chunkDocId: null })
          }
          await get().refresh()
          if (result.failedDocuments && result.failedDocuments.length > 0) {
            showToast({ type: 'error', key: 'knowledgeBatchDeleteFailed' })
          } else {
            showToast({
              key: 'knowledgeBatchDeleteSuccess',
              params: { count: result.deleted ?? ids.length },
            })
          }
        } else {
          const docId = target.doc.id
          await deleteKnowledgeDocument(docId)
          set({ deleteTarget: null })
          if (get().chunkDocId === docId) {
            set({ chunkDocId: null })
          }
          if (get().activeDocId === docId) {
            setActiveDoc(null)
          }
          await get().refresh()
          showToast(translate('deleteSuccess'))
        }
      } catch (cause) {
        toastError(
          target.type === 'folder'
            ? 'knowledgeDeleteFolderFailed'
            : target.type === 'batch'
              ? 'knowledgeBatchDeleteFailed'
              : 'deleteFailed',
          cause
        )
      } finally {
        set({ deleting: false })
      }
    },

    enterSelectionMode: (initialDocId?: string) =>
      set({
        selectionMode: true,
        selectedDocIds: initialDocId ? new Set([initialDocId]) : new Set(),
        selectionAnchorId: initialDocId ?? null,
      }),

    exitSelectionMode: () =>
      set({ selectionMode: false, selectedDocIds: new Set(), selectionAnchorId: null }),

    toggleDocSelected: (docId, range = false) => {
      const state = get()
      const tree = state.tree
      if (!tree) {
        return
      }
      // Shift + 点击：按当前可见顺序把锚点与目标之间的文档全部加入选中
      if (range && state.selectionAnchorId && state.selectionAnchorId !== docId) {
        const order: string[] = []
        for (const folder of tree.folders) {
          if (state.expandedFolders.has(folder.id)) {
            order.push(...folder.documents.map((doc) => doc.id))
          }
        }
        order.push(...tree.rootDocuments.map((doc) => doc.id))
        const start = order.indexOf(state.selectionAnchorId)
        const end = order.indexOf(docId)
        if (start >= 0 && end >= 0) {
          const [lo, hi] = start < end ? [start, end] : [end, start]
          const next = new Set(state.selectedDocIds)
          for (let index = lo; index <= hi; index += 1) {
            next.add(order[index])
          }
          set({ selectedDocIds: next })
          return
        }
      }
      set((current) => {
        const next = new Set(current.selectedDocIds)
        if (next.has(docId)) {
          next.delete(docId)
        } else {
          next.add(docId)
        }
        return { selectedDocIds: next, selectionAnchorId: docId }
      })
    },

    requestBatchDelete: () => {
      const ids = [...get().selectedDocIds]
      if (ids.length === 0) {
        return
      }
      set({ deleteTarget: { type: 'batch', docIds: ids } })
    },

    openBatchMove: () => {
      if (get().selectedDocIds.size === 0) {
        return
      }
      set({ batchMoveOpen: true })
    },

    closeBatchMove: () => set({ batchMoveOpen: false }),

    confirmBatchMove: async (folderId) => {
      const ids = [...get().selectedDocIds]
      set({ batchMoveOpen: false })
      if (ids.length === 0) {
        return
      }
      try {
        const result = await batchMoveKnowledgeDocuments(ids, folderId)
        await get().refresh()
        get().expandFolder(folderId)
        set({ selectionMode: false, selectedDocIds: new Set(), selectionAnchorId: null })
        showToast({
          key: 'knowledgeBatchMoveSuccess',
          params: { count: result.moved ?? ids.length },
        })
      } catch (cause) {
        toastError('knowledgeBatchMoveFailed', cause)
      }
    },

    batchReindexDocs: async () => {
      const ids = [...get().selectedDocIds]
      if (ids.length === 0) {
        return
      }
      try {
        const result = await batchReindexKnowledgeDocuments(ids)
        const started = result.started?.length ?? 0
        const skipped = result.skipped?.length ?? 0
        await get().refresh()
        set({ selectionMode: false, selectedDocIds: new Set(), selectionAnchorId: null })
        if (skipped > 0) {
          showToast({
            key: 'knowledgeBatchReindexSkipped',
            params: { started, skipped },
          })
        } else {
          showToast({
            key: 'knowledgeBatchReindexStarted',
            params: { count: started },
          })
        }
        schedulePoll()
      } catch (cause) {
        toastError('knowledgeBatchReindexFailed', cause)
      }
    },

    reindexDoc: async (doc) => {
      if (get().reindexingDocId || doc.status === 'processing') {
        return
      }
      set({ reindexingDocId: doc.id })
      try {
        const result = await reindexKnowledgeDocument(doc.id)
        await get().refresh()
        if (result.status === 'processing') {
          showToast(translate('knowledgeReindexStarted'))
          schedulePoll()
        } else {
          showToast({
            key: 'knowledgeReindexSuccess',
            params: { count: result.chunkCount },
          })
        }
      } catch (cause) {
        toastError('knowledgeReindexFailed', cause)
      } finally {
        set({ reindexingDocId: null })
      }
    },
  }
})
