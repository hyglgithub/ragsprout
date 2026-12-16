import { useEffect, useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import { checkAuth, useAuth } from '../../services/auth.js'
import { errorMessage } from '../../services/api/errors.js'
import { fetchKnowledgeTree, type KnowledgeDoc } from '../../services/api/knowledge.js'
import { useSettings } from '../../services/settings.js'
import { LoginDialog } from '../auth/LoginDialog.js'
import { Toast } from '../base/Toast.js'
import { showToast } from '../base/toastState.js'
import { DocumentViewer } from './DocumentViewer.js'
import { findDoc } from './tree.js'
import styles from './StandaloneViewerPage.module.css'

/**
 * 新标签页独立文档查看页：整页只显示知识库 viewer（无侧边栏），
 * 由 hash 路由 `#/viewer/<docId>` 进入，从目录树获取文档元信息后挂载查看器。
 */
export const StandaloneViewerPage = ({ docId }: { docId: string }) => {
  const t = useTranslate()
  const locale = useSettings((state) => state.locale)
  const authStatus = useAuth((state) => state.status)
  const [doc, setDoc] = useState<KnowledgeDoc | null>(null)

  useEffect(() => {
    document.documentElement.lang = locale
  }, [locale])

  useEffect(() => {
    void checkAuth()
  }, [])

  useEffect(() => {
    if (authStatus === 'checking') {
      return
    }
    let cancelled = false
    setDoc(null)
    fetchKnowledgeTree()
      .then((tree) => {
        if (cancelled) {
          return
        }
        const found = findDoc(tree, docId)
        if (found) {
          setDoc(found)
        } else {
          showToast(t('knowledgeDocumentNotFound'))
        }
      })
      .catch((cause: unknown) => {
        if (!cancelled) {
          showToast(errorMessage(cause, t('knowledgeViewerLoadFailed')))
        }
      })
    return () => {
      cancelled = true
    }
  }, [docId, authStatus, t])

  useEffect(() => {
    if (doc) {
      document.title = doc.name
    }
  }, [doc])

  return (
    <div className={styles.root}>
      {doc ? <DocumentViewer doc={doc} /> : null}
      <LoginDialog />
      <Toast />
    </div>
  )
}
