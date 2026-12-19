import { useTranslate, type TranslationKey } from '../../i18n/index.js'
import clsx from 'clsx'
import { memo, useEffect, useState } from 'react'
import type { KeyboardEvent } from 'react'
import {
  IconBrowseOutline16,
  IconCheckedOutline14,
  IconChevronDownOutline14,
  IconChevronRightOutline14,
  IconDataOutline16,
  IconFileText16,
  IconLinkOutline16,
  IconSearchOutline16,
  IconThinkOutline16,
  IconWarningOutline16,
} from '../base/icons.js'
import { Markdown } from '../markdown/Markdown.js'
import type { AgentStepBlock } from '../../services/api/types.js'
import type { AssistantMessage } from '../../services/chat/types.js'
import { normalizeMarkdown } from '../../services/chat/view.js'
import { isWebUrl } from '../../utils/url.js'
import styles from './AgentStepsPanel.module.css'

const TOOL_LABEL_KEYS: Record<string, TranslationKey> = {
  search_knowledge: 'agentToolSearchKnowledge',
  list_documents: 'agentToolListDocuments',
  read_document: 'agentToolReadDocument',
  get_chunk_context: 'agentToolGetChunkContext',
  web_search: 'agentToolWebSearch',
  fetch_url: 'agentToolFetchUrl',
  getOrderStatus: 'agentToolGetOrderStatus',
  getUserAnnualLeave: 'agentToolGetUserAnnualLeave',
}

const WEB_TOOLS = new Set(['web_search', 'fetch_url'])
const BUSINESS_TOOLS = new Set(['getOrderStatus', 'getUserAnnualLeave'])

const formatDuration = (ms: number | null | undefined) => {
  if (typeof ms !== 'number' || !Number.isFinite(ms) || ms < 0) {
    return null
  }
  if (ms < 1000) {
    return `${Math.round(ms)}ms`
  }
  return `${(ms / 1000).toFixed(2)}s`
}

const stepKey = (step: AgentStepBlock) => `${step.toolCallId || step.stepIndex}-${step.stepIndex}`

const ToolIcon = ({ tool }: { tool: string }) => {
  if (WEB_TOOLS.has(tool)) {
    return tool === 'fetch_url' ? <IconLinkOutline16 /> : <IconBrowseOutline16 />
  }
  if (BUSINESS_TOOLS.has(tool)) {
    return <IconDataOutline16 />
  }
  if (tool === 'read_document' || tool === 'list_documents') {
    return <IconFileText16 />
  }
  return <IconSearchOutline16 />
}

/**
 * Agent 执行过程面板：默认展示工具调用步骤，执行中展开、完成后自动折叠。
 * 每步可展开查看完整参数、中间思考过程、网页结果或错误信息。
 */
export const AgentStepsPanel = memo(function AgentStepsPanel({
  message,
  streaming,
}: {
  message: AssistantMessage
  streaming: boolean
}) {
  const t = useTranslate()
  const steps = message.blocks.filter(
    (block): block is AgentStepBlock => block.type === 'agent_step'
  )
  const [open, setOpen] = useState(streaming)
  const [expanded, setExpanded] = useState<Set<string>>(() => new Set())

  useEffect(() => {
    setOpen(streaming)
  }, [streaming])

  if (steps.length === 0) {
    return null
  }

  const hasRunning = steps.some((step) => step.status === 'running')
  const failed = message.status === 'stopped' || message.status === 'error'
  const statusText = streaming
    ? hasRunning
      ? t('agentStepsRunning', { count: steps.length })
      : t('agentStepsDone', { count: steps.length })
    : failed
      ? t('agentStepsStopped')
      : t('agentStepsDone', { count: steps.length })
  const title = `${t('agentStepsTitle')} · ${statusText}`

  const toggleStep = (key: string) => {
    setExpanded((current) => {
      const next = new Set(current)
      if (next.has(key)) {
        next.delete(key)
      } else {
        next.add(key)
      }
      return next
    })
  }

  return (
    <div className={styles.panel}>
      <div
        className={styles.header}
        role="button"
        tabIndex={0}
        aria-expanded={open}
        onClick={() => setOpen((value) => !value)}
        onKeyDown={(event) => {
          if (event.key === 'Enter' || event.key === ' ') {
            event.preventDefault()
            setOpen((value) => !value)
          }
        }}
      >
        <span className={styles.headerIcon}>
          <IconThinkOutline16 />
        </span>
        <span className={clsx(styles.headerText, streaming && hasRunning && styles.running)}>
          {title}
        </span>
        {open ? <IconChevronDownOutline14 /> : <IconChevronRightOutline14 />}
      </div>
      {open ? (
        <div className={styles.list}>
          {steps.map((step) => {
            const key = stepKey(step)
            const isExpanded = expanded.has(key)
            const labelKey = TOOL_LABEL_KEYS[step.tool]
            const label = labelKey ? t(labelKey) : step.tool || t('agentToolUnknown')
            const duration = formatDuration(step.durationMs)
            const argsText =
              step.args && Object.keys(step.args).length > 0 ? JSON.stringify(step.args, null, 2) : null
            const results = (step.results ?? []).filter((item) => isWebUrl(item.url))
            const hitSources = step.hitSources ?? []
            const hasDetail = Boolean(
              step.reasoning || argsText || hitSources.length > 0 || results.length > 0 || step.error
            )
            return (
              <div key={key} className={styles.step}>
                <div
                  className={clsx(styles.stepHeader, hasDetail && styles.stepHeaderInteractive)}
                  {...(hasDetail
                    ? {
                        role: 'button',
                        tabIndex: 0,
                        'aria-expanded': isExpanded,
                        onKeyDown: (event: KeyboardEvent<HTMLDivElement>) => {
                          if (event.key === 'Enter' || event.key === ' ') {
                            event.preventDefault()
                            toggleStep(key)
                          }
                        },
                      }
                    : {})}
                  onClick={() => hasDetail && toggleStep(key)}
                >
                  <span className={styles.stepIcon}>
                    <ToolIcon tool={step.tool} />
                  </span>
                  <span className={styles.toolName}>{label}</span>
                  {step.argsSummary ? <span className={styles.args}>{step.argsSummary}</span> : null}
                  <span
                    className={clsx(
                      styles.status,
                      step.status === 'success' && styles.statusSuccess,
                      step.status === 'error' && styles.statusError
                    )}
                  >
                    {step.status === 'running' ? (
                      <>
                        <span className={styles.runningDot} />
                        <span>{t('agentStepRunning')}</span>
                      </>
                    ) : step.status === 'error' ? (
                      <>
                        <IconWarningOutline16 />
                        <span>{t('agentStepError')}</span>
                      </>
                    ) : (
                      <>
                        <IconCheckedOutline14 />
                        <span>{t('agentStepSuccess')}</span>
                      </>
                    )}
                  </span>
                  {step.summary ? <span className={styles.summary}>{step.summary}</span> : null}
                  {duration ? <span className={styles.duration}>{duration}</span> : null}
                  {hasDetail ? (
                    <span className={styles.chevron}>
                      {isExpanded ? <IconChevronDownOutline14 /> : <IconChevronRightOutline14 />}
                    </span>
                  ) : null}
                </div>
                {isExpanded && hasDetail ? (
                  <div className={styles.detail}>
                    {step.reasoning ? (
                      <div className={styles.section}>
                        <div className={styles.detailLabel}>{t('agentStepReasoning')}</div>
                        <Markdown
                          content={normalizeMarkdown(step.reasoning)}
                          loading={false}
                          cacheKey={`${message.id}-${key}-reasoning`}
                          disableLink
                        />
                      </div>
                    ) : null}
                    {step.summary ? (
                      <div className={styles.section}>
                        <div className={styles.detailLabel}>{t('agentStepSummary')}</div>
                        <div>{step.summary}</div>
                      </div>
                    ) : null}
                    {argsText ? (
                      <div className={styles.section}>
                        <div className={styles.detailLabel}>{t('agentStepArgs')}</div>
                        <pre className={styles.code}>{argsText}</pre>
                      </div>
                    ) : null}
                    {hitSources.length > 0 ? (
                      <div className={styles.section}>
                        <div className={styles.detailLabel}>{t('agentStepHitSources')}</div>
                        <div className={styles.results}>
                          {hitSources.map((name, index) => (
                            <span key={`${name}-${index}`} className={styles.resultTitle}>
                              {name}
                            </span>
                          ))}
                        </div>
                      </div>
                    ) : null}
                    {results.length > 0 ? (
                      <div className={styles.section}>
                        <div className={styles.detailLabel}>{t('agentStepResults')}</div>
                        <div className={styles.results}>
                          {results.map((item, index) => (
                            <a
                              key={`${item.url}-${index}`}
                              className={styles.resultLink}
                              href={item.url}
                              target="_blank"
                              rel="noreferrer"
                            >
                              <span className={styles.resultTitle}>{item.title || item.url}</span>
                              {item.siteName ? (
                                <span className={styles.resultMeta}>{item.siteName}</span>
                              ) : null}
                            </a>
                          ))}
                        </div>
                      </div>
                    ) : null}
                    {step.error ? (
                      <div className={styles.section}>
                        <div className={styles.detailLabel}>{t('agentStepErrorLabel')}</div>
                        <div className={styles.errorText}>{step.error}</div>
                      </div>
                    ) : null}
                  </div>
                ) : null}
              </div>
            )
          })}
        </div>
      ) : null}
    </div>
  )
})
