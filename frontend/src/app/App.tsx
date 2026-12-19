import { useEffect } from 'react'
import { useTranslate } from '../i18n/index.js'
import { useSettings } from '../services/settings.js'
import { useIsMobile, useMobileViewport, usePreventPageScroll } from './viewport.js'
import {
  bindChatPersistence,
  initChat,
  retrySaveSessions,
  selectSession,
  useChatStore,
} from '../services/chat/store.js'
import { SearchPanel } from '../components/search/SearchPanel.js'
import { closeSearchPanel } from '../components/search/searchPanelState.js'
import { openSharedSearch } from '../components/search/sharedSearch.js'
import { SessionView } from '../components/session/SessionView.js'
import { MobileHeader } from '../components/session/MobileHeader.js'
import { Welcome } from '../components/session/Welcome.js'
import { SettingsDialog } from '../components/settings/SettingsDialog.js'
import { Toast } from '../components/base/Toast.js'
import { showToast } from '../components/base/toastState.js'
import { onUploadNotice } from '../services/attachments.js'
import { Button } from '../components/base/Button.js'
import { stopReadAloud } from '../services/speech/readAloud.js'
import { CollapsedSider } from '../components/sider/CollapsedSider.js'
import { closeMobileSider } from '../components/sider/mobileSiderState.js'
import { SessionSearchDialog } from '../components/sider/SessionSearchDialog.js'
import { MobileSider, Sider } from '../components/sider/Sider.js'
import { checkAuth, useAuth } from '../services/auth.js'
import { LoginDialog } from '../components/auth/LoginDialog.js'
import { KnowledgePage } from '../components/knowledge/KnowledgePage.js'
import { useKnowledgeStore } from '../components/knowledge/knowledgeStore.js'
import { useKnowledgeView } from '../components/knowledge/knowledgeViewState.js'
import styles from './App.module.css'

export const App = () => {
  const t = useTranslate()
  const isMobile = useIsMobile()
  const locale = useSettings((state) => state.locale)
  // 移动端侧边栏以独立抽屉管理开合状态
  const siderCollapsed = useSettings((state) => state.siderCollapsed) && !isMobile
  const ready = useChatStore((state) => state.ready)
  const initError = useChatStore((state) => state.initError)
  const saveError = useChatStore((state) => Object.values(state.sessionSaveErrors).some(Boolean))
  const importingHistory = useChatStore((state) => state.importingHistory)
  const session = useChatStore((state) =>
    state.activeId !== null && Object.hasOwn(state.sessionCache, state.activeId)
      ? state.sessionCache[state.activeId]
      : undefined
  )
  const sessionLoadError = useChatStore((state) =>
    state.activeId === null ? false : state.sessionLoadErrors[state.activeId] === true
  )
  const frameRef = useMobileViewport(isMobile)
  const streaming = useChatStore((state) =>
    state.activeId === null ? false : Object.hasOwn(state.streaming, state.activeId)
  )
  const activeId = useChatStore((state) => state.activeId)
  const authStatus = useAuth((state) => state.status)
  const knowledgeOpen = useKnowledgeView((state) => state.open)

  usePreventPageScroll(isMobile)

  useEffect(() => {
    document.documentElement.lang = locale
  }, [locale])

  // 文件数、存储空间达到上限时，附件上只显示「上传失败」，原因用 toast 说明
  useEffect(() => onUploadNotice(showToast), [])
  useEffect(bindChatPersistence, [])

  // 搜索结果面板只属于当前会话
  useEffect(closeSearchPanel, [activeId])
  // 切换会话时停止朗读
  useEffect(stopReadAloud, [activeId])
  // 移动端选中会话、切换布局后收起抽屉
  useEffect(closeMobileSider, [activeId, isMobile])

  // 进入知识库页面时关闭搜索结果面板并停止朗读，同时加载 / 刷新目录树
  useEffect(() => {
    if (knowledgeOpen) {
      closeSearchPanel()
      stopReadAloud()
      const store = useKnowledgeStore.getState()
      if (!store.loading) {
        void store.load()
      }
    }
  }, [knowledgeOpen])

  // 共享搜索快捷键：知识库模式搜文档，聊天模式搜对话
  useEffect(() => {
    const onKeyDown = (event: KeyboardEvent) => {
      if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 'k') {
        event.preventDefault()
        openSharedSearch()
      }
    }
    window.addEventListener('keydown', onKeyDown)
    return () => window.removeEventListener('keydown', onKeyDown)
  }, [])

  // 先确认访问令牌，再加载会话列表；未开启鉴权时直接进入
  useEffect(() => {
    void (async () => {
      await checkAuth()
      void initChat()
    })()
  }, [])

  // 登录成功后重新加载会话列表（登录前的请求会因 401 失败）
  useEffect(() => {
    if (authStatus === 'ok' && !useChatStore.getState().ready) {
      void initChat()
    }
  }, [authStatus])

  return (
    <>
      <div ref={frameRef} className={styles.frame}>
        {isMobile ? <MobileSider /> : siderCollapsed ? null : <Sider />}
        <main className={styles.main}>
          {knowledgeOpen ? (
            <>
              {siderCollapsed ? <CollapsedSider /> : null}
              <KnowledgePage siderCollapsed={siderCollapsed} />
            </>
          ) : (
            <>
              {saveError ? (
                <div className={styles.saveError} role="alert">
                  <span>{t('sessionSaveFailed')}</span>
                  <Button
                    variant="outlined"
                    size="s"
                    disabled={importingHistory}
                    onClick={retrySaveSessions}
                  >
                    {t('retry')}
                  </Button>
                </div>
              ) : null}
              <div className={styles.content}>
                {siderCollapsed ? <CollapsedSider /> : null}
                {!ready || (activeId !== null && !session) ? (
                  <div className={styles.loadingView}>
                    {isMobile ? <MobileHeader /> : null}
                    <div className={styles.loadingState} role="status" aria-live="polite">
                      <span>
                        {(!ready ? initError : sessionLoadError)
                          ? t(!ready ? 'sessionListLoadFailed' : 'sessionLoadFailed')
                          : t('sessionLoading')}
                      </span>
                      {(!ready ? initError : sessionLoadError) ? (
                        <Button
                          variant="outlined"
                          size="m"
                          onClick={() => {
                            if (!ready) {
                              void initChat()
                            } else if (activeId !== null) {
                              selectSession(activeId)
                            }
                          }}
                        >
                          {t('retry')}
                        </Button>
                      ) : null}
                    </div>
                  </div>
                ) : session ? (
                  <SessionView
                    session={session}
                    streaming={streaming}
                    siderCollapsed={siderCollapsed}
                  />
                ) : (
                  <Welcome />
                )}
              </div>
            </>
          )}
        </main>
        <SearchPanel />
      </div>
      <SettingsDialog />
      <LoginDialog />
      <SessionSearchDialog />
      <Toast />
    </>
  )
}
