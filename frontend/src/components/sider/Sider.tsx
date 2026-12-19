import clsx from 'clsx'
import { useEffect, useMemo, useRef, useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import {
  IconCircleArrowLeft16,
  IconCloseOutline16,
  IconDataOutline16,
  IconDownloadOutline16,
  IconFolderInput16,
  IconMultiSelect16,
  IconPanelLeftOutline16,
  IconPinOutline16,
  IconRefreshOutline16,
  IconSearchOutline16,
  IconSettingsOutline16,
  IconTrashOutline16,
  NewChatIcon,
} from '../base/icons.js'
import { setSiderCollapsed } from '../../services/settings.js'
import { groupSessions } from '../../services/chat/sessionGroups.js'
import { exportSessions } from '../../services/chat/backup.js'
import { newChat, pinSessions, removeSession, useChatStore } from '../../services/chat/store.js'
import type { SessionSummary } from '../../services/chat/types.js'
import { Button } from '../base/Button.js'
import { IconButton } from '../base/IconButton.js'
import { Modal } from '../base/Modal.js'
import { Tooltip } from '../base/Tooltip.js'
import { showToast } from '../base/toastState.js'
import { openSettings } from '../settings/settingsDialogState.js'
import { openSharedSearch } from '../search/sharedSearch.js'
import { KnowledgeSidebarContainer } from '../knowledge/KnowledgeSidebarContainer.js'
import { useKnowledgeStore } from '../knowledge/knowledgeStore.js'
import {
  closeKnowledge,
  openKnowledge,
  useKnowledgeView,
} from '../knowledge/knowledgeViewState.js'
import { closeMobileSider, useMobileSider } from './mobileSiderState.js'
import { SessionItem } from './SessionItem.js'
import styles from './Sider.module.css'
import shared from './sidebarShared.module.css'

/**
 * 共享侧边栏：顶部名称 / 搜索 / 收起按钮与底部设置常驻；
 * 聊天模式显示开启新对话 + 会话列表，知识库模式切换为目录树内容。
 * 移动端放在抽屉里，收起按钮关闭抽屉。
 * 聊天与知识库均支持 DeepSeek 风多选模式：列表行整行切换、Shift 连选、
 * 底部操作栏替换底部导航、Esc 或 × 退出。
 */
export const Sider = ({ mobile = false }: { mobile?: boolean }) => {
  const t = useTranslate()
  const sessions = useChatStore((state) => state.sessions)
  const activeId = useChatStore((state) => state.activeId)
  const knowledgeOpen = useKnowledgeView((state) => state.open)
  const [now, setNow] = useState(Date.now)
  const groups = useMemo(() => groupSessions(sessions, now, t), [sessions, now, t])
  const orderedSessions = useMemo(
    () => groups.flatMap((group) => group.sessions),
    [groups]
  )
  const [deleting, setDeleting] = useState<SessionSummary | null>(null)
  const [deletePending, setDeletePending] = useState(false)
  const chatListRef = useRef<HTMLDivElement>(null)
  const [activeGroupKey, setActiveGroupKey] = useState<string | null>(null)

  // ---------- 聊天多选 ----------
  const [selectionMode, setSelectionMode] = useState(false)
  const [selectedSessionIds, setSelectedSessionIds] = useState<Set<string>>(new Set())
  const sessionAnchorRef = useRef<string | null>(null)
  const [batchDeleteOpen, setBatchDeleteOpen] = useState(false)
  const [batchDeletePending, setBatchDeletePending] = useState(false)
  const [batchExporting, setBatchExporting] = useState(false)
  const [batchPinPending, setBatchPinPending] = useState(false)
  const selectedSessionCount = selectedSessionIds.size
  const selectedSessions = orderedSessions.filter((session) => selectedSessionIds.has(session.id))
  const allSelectedPinned =
    selectedSessions.length > 0 && selectedSessions.every((session) => session.pinned)

  // ---------- 知识库多选（由 knowledgeStore 管理，作用于共享顶栏与底部操作栏） ----------
  const docSelectionMode = useKnowledgeStore((state) => state.selectionMode)
  const docSelectedIds = useKnowledgeStore((state) => state.selectedDocIds)
  const exitDocSelection = useKnowledgeStore((state) => state.exitSelectionMode)
  const openDocBatchMove = useKnowledgeStore((state) => state.openBatchMove)
  const batchReindexDocs = useKnowledgeStore((state) => state.batchReindexDocs)
  const requestDocBatchDelete = useKnowledgeStore((state) => state.requestBatchDelete)

  const selecting = knowledgeOpen ? docSelectionMode : selectionMode
  const selectedCount = knowledgeOpen ? docSelectedIds.size : selectedSessionCount
  const selectionTitle = selecting
    ? selectedCount > 0
      ? t(knowledgeOpen ? 'selectedDocsCount' : 'selectedChatsCount', { count: selectedCount })
      : t(knowledgeOpen ? 'selectDocsTitle' : 'selectChatsTitle')
    : ''

  const exitChatSelection = () => {
    setSelectionMode(false)
    setSelectedSessionIds(new Set())
    sessionAnchorRef.current = null
  }

  const enterChatSelection = (initialSessionId?: string) => {
    setSelectionMode(true)
    setSelectedSessionIds(initialSessionId ? new Set([initialSessionId]) : new Set())
    sessionAnchorRef.current = initialSessionId ?? null
  }

  const toggleSessionSelected = (id: string, range: boolean) => {
    if (range && sessionAnchorRef.current && sessionAnchorRef.current !== id) {
      const start = orderedSessions.findIndex((session) => session.id === sessionAnchorRef.current)
      const end = orderedSessions.findIndex((session) => session.id === id)
      if (start >= 0 && end >= 0) {
        const [lo, hi] = start < end ? [start, end] : [end, start]
        setSelectedSessionIds((prev) => {
          const next = new Set(prev)
          for (let index = lo; index <= hi; index += 1) {
            next.add(orderedSessions[index].id)
          }
          return next
        })
        return
      }
    }
    setSelectedSessionIds((prev) => {
      const next = new Set(prev)
      if (next.has(id)) {
        next.delete(id)
      } else {
        next.add(id)
      }
      return next
    })
    sessionAnchorRef.current = id
  }

  // 进入 / 退出知识库模式时清空另一侧的选择状态
  useEffect(() => {
    setSelectionMode(false)
    setSelectedSessionIds(new Set())
    sessionAnchorRef.current = null
    if (!knowledgeOpen) {
      useKnowledgeStore.getState().exitSelectionMode()
    }
  }, [knowledgeOpen])

  // 多选入口跟随当前吸顶在最上方的分组标题（滚动到「7 天内」就出现在「7 天内」旁边）
  useEffect(() => {
    const container = chatListRef.current
    if (knowledgeOpen || !container) {
      return
    }
    const update = () => {
      const top = container.getBoundingClientRect().top
      const sections = container.querySelectorAll<HTMLElement>('[data-group-key]')
      let current: string | null = null
      for (const section of sections) {
        if (section.getBoundingClientRect().top <= top + 1) {
          current = section.dataset.groupKey ?? null
        } else {
          break
        }
      }
      if (!current && sections.length > 0) {
        current = sections[0].dataset.groupKey ?? null
      }
      setActiveGroupKey(current)
    }
    update()
    container.addEventListener('scroll', update, { passive: true })
    window.addEventListener('resize', update)
    return () => {
      container.removeEventListener('scroll', update)
      window.removeEventListener('resize', update)
    }
  }, [groups, knowledgeOpen])

  // 会话列表变化后清理已不存在的选中项（如批量删除成功）
  useEffect(() => {
    setSelectedSessionIds((prev) => {
      if (prev.size === 0) {
        return prev
      }
      const existing = new Set(sessions.map((session) => session.id))
      const next = new Set([...prev].filter((id) => existing.has(id)))
      return next.size === prev.size ? prev : next
    })
    if (sessionAnchorRef.current && !sessions.some((session) => session.id === sessionAnchorRef.current)) {
      sessionAnchorRef.current = null
    }
  }, [sessions])

  // Esc 退出多选（有弹窗打开时让弹窗先处理）
  useEffect(() => {
    if (!selecting) {
      return
    }
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key !== 'Escape') {
        return
      }
      if (document.querySelector('[role="dialog"]')) {
        return
      }
      if (knowledgeOpen) {
        exitDocSelection()
      } else {
        setSelectionMode(false)
        setSelectedSessionIds(new Set())
        sessionAnchorRef.current = null
      }
    }
    document.addEventListener('keydown', onKeyDown)
    return () => document.removeEventListener('keydown', onKeyDown)
  }, [selecting, knowledgeOpen, exitDocSelection])

  const exportSelectedSessions = async () => {
    if (batchExporting || selectedSessionIds.size === 0) {
      return
    }
    setBatchExporting(true)
    try {
      const ids = orderedSessions
        .filter((session) => selectedSessionIds.has(session.id))
        .map((session) => session.id)
      const { name, blob } = await exportSessions(ids)
      const url = URL.createObjectURL(blob)
      const link = document.createElement('a')
      link.href = url
      link.download = name
      link.click()
      setTimeout(() => URL.revokeObjectURL(url), 10_000)
    } catch {
      showToast({ key: 'sessionExportFailed', type: 'error' })
    } finally {
      setBatchExporting(false)
    }
  }

  const pinSelectedSessions = async () => {
    if (batchPinPending || selectedSessions.length === 0) {
      return
    }
    setBatchPinPending(true)
    const ids = selectedSessions.map((session) => session.id)
    const ok = await pinSessions(ids, !allSelectedPinned)
    setBatchPinPending(false)
    if (ok) {
      exitChatSelection()
      if (mobile) {
        closeMobileSider()
      }
    } else {
      showToast({ key: 'sessionPinFailed', type: 'error' })
    }
  }

  const confirmBatchDelete = async () => {
    if (batchDeletePending) {
      return
    }
    setBatchDeletePending(true)
    const ids = orderedSessions
      .filter((session) => selectedSessionIds.has(session.id))
      .map((session) => session.id)
    let failed = false
    for (const id of ids) {
      const ok = await removeSession(id)
      if (!ok) {
        failed = true
      }
    }
    setBatchDeletePending(false)
    setBatchDeleteOpen(false)
    if (failed) {
      showToast({ key: 'sessionBatchDeleteFailed', type: 'error' })
    } else {
      exitChatSelection()
      if (mobile) {
        closeMobileSider()
      }
    }
  }

  useEffect(() => {
    let timer: ReturnType<typeof setTimeout>
    const refresh = () => {
      clearTimeout(timer)
      const time = Date.now()
      setNow(time)
      const midnight = new Date(time).setHours(24, 0, 0, 0)
      timer = setTimeout(refresh, midnight - time)
    }
    const onVisibilityChange = () => {
      if (document.visibilityState === 'visible') {
        refresh()
      }
    }
    refresh()
    document.addEventListener('visibilitychange', onVisibilityChange)
    window.addEventListener('focus', refresh)
    return () => {
      clearTimeout(timer)
      document.removeEventListener('visibilitychange', onVisibilityChange)
      window.removeEventListener('focus', refresh)
    }
  }, [])

  return (
    <div className={clsx(styles.sider, mobile && styles.mobile)}>
      <div className={styles.top}>
        <div className={styles.brand}>
          <img className={styles.appIcon} src="/favicon.png" alt="" aria-hidden="true" />
          <div className={styles.appName}>{t('appName')}</div>
        </div>
        <div className={styles.topActions}>
          {!selecting ? (
            <IconButton
              size="m"
              icon={<IconSearchOutline16 />}
              tooltip={t('searchTooltip')}
              tooltipPlacement="bottom"
              onClick={openSharedSearch}
            />
          ) : null}
          <IconButton
            size="m"
            icon={<IconPanelLeftOutline16 />}
            tooltip={t('collapseSiderbarButton')}
            tooltipPlacement="bottom"
            onClick={() => {
              if (selecting) {
                if (knowledgeOpen) {
                  exitDocSelection()
                } else {
                  exitChatSelection()
                }
              }
              mobile ? closeMobileSider() : setSiderCollapsed(true)
            }}
          />
        </div>
      </div>
      {knowledgeOpen ? (
        <KnowledgeSidebarContainer />
      ) : (
        <>
          {selectionMode ? (
            <div className={shared.selectionBar}>
              <span className={shared.selectionTitle}>{selectionTitle}</span>
              <Tooltip content={t('exitMultiSelect')} placement="bottom">
                <button
                  type="button"
                  className={shared.selectionClose}
                  aria-label={t('exitMultiSelect')}
                  aria-keyshortcuts="Escape"
                  onClick={exitChatSelection}
                >
                  <IconCloseOutline16 />
                </button>
              </Tooltip>
            </div>
          ) : (
            <button
              type="button"
              className={shared.actionButton}
              onClick={() => {
                newChat()
                closeMobileSider()
              }}
            >
              <span className={shared.actionButtonIcon}>
                <NewChatIcon />
              </span>
              {t('newChat')}
            </button>
          )}
          <div className={styles.listWrap}>
            <div ref={chatListRef} className={shared.scrollArea}>
              {groups.map((group) => {
                const effectiveActiveKey = activeGroupKey ?? groups[0]?.key ?? null
                const isTopGroup = group.key === effectiveActiveKey
                return (
                  <div
                    key={group.key}
                    className={clsx(styles.section, group.key === 'pinned' && styles.sectionPinned)}
                    data-group-key={group.key}
                  >
                  <div className={shared.sectionHeader}>
                    <span>{group.label}</span>
                    {isTopGroup && !selectionMode && sessions.length > 0 ? (
                      <Tooltip content={t('multiSelectAction')} placement="bottom">
                        <button
                          type="button"
                          className={shared.selectEntryBtn}
                          aria-label={t('multiSelectAction')}
                          onClick={() => enterChatSelection()}
                        >
                          <IconMultiSelect16 />
                        </button>
                      </Tooltip>
                    ) : null}
                  </div>
                  {group.sessions.map((session) => (
                    <SessionItem
                      key={session.id}
                      session={session}
                      active={session.id === activeId}
                      selectionMode={selectionMode}
                      selected={selectedSessionIds.has(session.id)}
                      onToggleSelected={(range) => toggleSessionSelected(session.id, range)}
                      onEnterSelection={() => enterChatSelection(session.id)}
                      onDelete={() => setDeleting(session)}
                    />
                  ))}
                  </div>
                )
              })}
            </div>
          </div>
        </>
      )}
      {selecting ? (
        knowledgeOpen ? (
          <div className={shared.actionFooter}>
            <button
              type="button"
              className={shared.actionFooterBtn}
              disabled={selectedCount === 0}
              onClick={openDocBatchMove}
            >
              <IconFolderInput16 />
              <span>{t('knowledgeBatchMove')}</span>
            </button>
            <Tooltip content={t('knowledgeBatchReindex')}>
              <button
                type="button"
                className={shared.actionFooterBtn}
                disabled={selectedCount === 0}
                aria-label={t('knowledgeBatchReindex')}
                onClick={() => void batchReindexDocs()}
              >
                <IconRefreshOutline16 />
                <span>{t('knowledgeBatchReindexShort')}</span>
              </button>
            </Tooltip>
            <button
              type="button"
              className={clsx(shared.actionFooterBtn, shared.actionFooterDanger)}
              disabled={selectedCount === 0}
              onClick={requestDocBatchDelete}
            >
              <IconTrashOutline16 />
              <span>{t('knowledgeBatchDelete')}</span>
            </button>
          </div>
        ) : (
          <div className={shared.actionFooter}>
            <Tooltip content={t(allSelectedPinned ? 'sessionUnpinOption' : 'sessionPinOption')}>
              <button
                type="button"
                className={shared.actionFooterBtn}
                disabled={selectedCount === 0 || batchPinPending}
                aria-label={t(allSelectedPinned ? 'sessionUnpinOption' : 'sessionPinOption')}
                onClick={() => void pinSelectedSessions()}
              >
                <IconPinOutline16 />
                <span>{t(allSelectedPinned ? 'sessionUnpinOption' : 'sessionPinOption')}</span>
              </button>
            </Tooltip>
            <button
              type="button"
              className={shared.actionFooterBtn}
              disabled={selectedCount === 0 || batchExporting}
              onClick={() => void exportSelectedSessions()}
            >
              <IconDownloadOutline16 />
              <span>{t('batchExportChats')}</span>
            </button>
            <button
              type="button"
              className={clsx(shared.actionFooterBtn, shared.actionFooterDanger)}
              disabled={selectedCount === 0}
              onClick={() => setBatchDeleteOpen(true)}
            >
              <IconTrashOutline16 />
              <span>{t('delete')}</span>
            </button>
          </div>
        )
      ) : (
        <div className={styles.bottom}>
          {knowledgeOpen ? (
            <button
              type="button"
              className={styles.settings}
              onClick={() => {
                closeKnowledge()
                closeMobileSider()
              }}
            >
              <span className={styles.settingsIcon}>
                <IconCircleArrowLeft16 />
              </span>
              <span className={styles.settingsLabel}>{t('backToChat')}</span>
            </button>
          ) : null}
          {!knowledgeOpen ? (
            <button
              type="button"
              className={styles.settings}
              onClick={() => {
                openKnowledge()
              }}
            >
              <span className={styles.settingsIcon}>
                <IconDataOutline16 />
              </span>
              <span className={styles.settingsLabel}>{t('knowledgeBase')}</span>
            </button>
          ) : null}
          <button
            type="button"
            className={styles.settings}
            onClick={() => {
              openSettings('general')
              closeMobileSider()
            }}
          >
            <span className={styles.settingsIcon}>
              <IconSettingsOutline16 />
            </span>
            <span className={styles.settingsLabel}>{t('settings')}</span>
          </button>
        </div>
      )}
      {deleting ? (
        <Modal
          title={t('deleteSessionModalContentTitle')}
          onClose={() => {
            if (!deletePending) {
              setDeleting(null)
            }
          }}
          footer={
            <>
              <Button variant="outlined" disabled={deletePending} onClick={() => setDeleting(null)}>
                {t('cancel')}
              </Button>
              <Button
                variant="danger"
                disabled={deletePending}
                onClick={async () => {
                  setDeletePending(true)
                  try {
                    if (await removeSession(deleting.id)) {
                      setDeleting(null)
                    } else {
                      showToast({ key: 'sessionDeleteFailed', type: 'error' })
                    }
                  } finally {
                    setDeletePending(false)
                  }
                }}
              >
                {t('delete')}
              </Button>
            </>
          }
        >
          {t('deleteSessionWithFilesDescription')}
        </Modal>
      ) : null}
      {batchDeleteOpen ? (
        <Modal
          title={t('deleteChatsModalTitle')}
          onClose={() => {
            if (!batchDeletePending) {
              setBatchDeleteOpen(false)
            }
          }}
          footer={
            <>
              <Button
                variant="outlined"
                disabled={batchDeletePending}
                onClick={() => setBatchDeleteOpen(false)}
              >
                {t('cancel')}
              </Button>
              <Button
                variant="danger"
                disabled={batchDeletePending || selectedSessionCount === 0}
                onClick={() => void confirmBatchDelete()}
              >
                {t('delete')}
              </Button>
            </>
          }
        >
          {t('deleteChatsConfirmDescription', { count: selectedSessionCount })}
        </Modal>
      ) : null}
    </div>
  )
}

/** 移动端抽屉：浮在页面上方，点空白区域关闭。 */
export const MobileSider = () => {
  const open = useMobileSider((state) => state.open)
  if (!open) {
    return null
  }
  return (
    <>
      <div className={styles.drawerMask} onClick={closeMobileSider} />
      <div className={styles.drawer}>
        <Sider mobile />
      </div>
    </>
  )
}
