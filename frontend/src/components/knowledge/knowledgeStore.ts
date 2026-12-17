import { create } from 'zustand'
import { translate, type TranslationKey } from '../../i18n/index.js'
import {
  copyKnowledgeDocument,
  createFolder as createFolderApi,
  deleteFolder as deleteFolderApi,
  deleteKnowledgeDocument,
  fetchKnowledgeTree,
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
  searchOpen: boolean
  moveTarget: KnowledgeDoc | null
  copyTarget: KnowledgeDoc | null
  deleteTarget: DeleteTarget | null
  deleting: boolean
  reindexingDocId: string | null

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
  uploadPickedFiles: (list: FileList | File[] | null, folderId: string | null) => Promise<void>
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
    set({ tree, initialized: true, expandedFolders: expanded, activeDocId: activeId, chunkDocId })
  }

  const refresh = async () => {
    const next = await fetchKnowledgeTree()
    applyTree(next)
    set({ loadError: null })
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
    searchOpen: false,
    moveTarget: null,
    copyTarget: null,
    deleteTarget: null,
    deleting: false,
    reindexingDocId: null,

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
          if (!first.indexed) {
            showToast(translate('knowledgeUploadNotIndexed'))
          } else if (first.duplicate) {
            showToast(translate('knowledgeUploadDuplicate'))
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
          expanded.delete(folderId)
          set({ expandedFolders: expanded })
          await get().refresh()
          if (result.failedDocuments && result.failedDocuments.length > 0) {
            showToast({ type: 'error', key: 'knowledgeDeletePartial' })
          } else {
            showToast(translate('deleteSuccess'))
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
          target.type === 'folder' ? 'knowledgeDeleteFolderFailed' : 'deleteFailed',
          cause
        )
      } finally {
        set({ deleting: false })
      }
    },

    reindexDoc: async (doc) => {
      if (get().reindexingDocId) {
        return
      }
      set({ reindexingDocId: doc.id })
      try {
        const result = await reindexKnowledgeDocument(doc.id)
        await get().refresh()
        showToast({
          key: 'knowledgeReindexSuccess',
          params: { count: result.chunkCount },
        })
      } catch (cause) {
        toastError('knowledgeReindexFailed', cause)
      } finally {
        set({ reindexingDocId: null })
      }
    },
  }
})
