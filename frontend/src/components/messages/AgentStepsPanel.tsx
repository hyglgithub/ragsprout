import { useTranslate, type TranslationKey } from '../../i18n/index.js'
import clsx from 'clsx'
import { memo, useEffect, useState } from 'react'
import type { KeyboardEvent } from 'react'
import {
  IconBrowseOutline16,
  IconChevronDownOutline14,
  IconChevronRightOutline14,
  IconDataOutline16,
  IconFileText16,
  IconLinkOutline16,
  IconSearchOutline16,
  IconThinkOutline16,
} from '../base/icons.js'
import { Markdown } from '../markdown/Markdown.js'
import type { AgentStepBlock } from '../../services/api/types.js'
import type { AssistantMessage } from '../../services/chat/types.js'
import { normalizeMarkdown } from '../../services/chat/view.js'
import { isWebUrl } from '../../utils/url.js'
import styles from './AgentStepsPanel.module.css'
import './thinking.markdown.css'

const TOOL_LABEL_KEYS: Record<string, TranslationKey> = {
  search_knowledge: 'agentToolSearchKnowledge',
  list_documents: 'agentToolListDocuments',
  read_document: 'agentToolReadDocument',
  get_chunk_context: 'agentToolGetChunkContext',
  web_search: 'agentToolWebSearch',
  fetch_url: 'agentToolFetchUrl',
  getOrderStatus: 'agentToolGetOrderStatus',
  getUserAnnualLeave: 'agentToolGetUserAnnualLeave',
  use_skill: 'agentToolUseSkill',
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

type ThinkingItem = {
  type: 'thinking'
  key: string
  text: string
  active: boolean
  startedAt?: number
  endedAt?: number
  elapsedSeconds?: number
  durationMs?: number
}

type StepItem = {
  type: 'step'
  key: string
  step: AgentStepBlock
}

type TimelineItem = ThinkingItem | StepItem

const thinkingDurationMs = (item: ThinkingItem, now: number) => {
  if (typeof item.durationMs === 'number') {
    return item.durationMs
  }
  if (typeof item.elapsedSeconds === 'number') {
    return item.elapsedSeconds * 1000
  }
  if (item.startedAt !== undefined && item.endedAt !== undefined) {
    return Math.max(0, item.endedAt - item.startedAt)
  }
  if (item.active && item.startedAt !== undefined) {
    return Math.max(0, now - item.startedAt)
  }
  return null
}

/**
 * 把消息块整理成“思考 → 工具调用 → 思考 → …”的执行时间线：
 * - 流式期间后端每轮先下发 thinking 事件，形成各轮独立的思考块；
 * - 历史消息或未流式下发思考时，中间轮 reasoning 保存在步骤上，这里还原到对应步骤之前；
 * - 若紧邻的思考块与步骤 reasoning 内容相同（重复携带），只保留思考块。
 */
const buildTimeline = (message: AssistantMessage, streaming: boolean): TimelineItem[] => {
  const items: TimelineItem[] = []
  let thinkingIndex = 0
  for (const block of message.blocks) {
    if (block.type === 'thinking') {
      const text = block.thinking ?? ''
      const active = streaming && block.startedAt !== undefined && block.endedAt === undefined
      if (!text.trim() && !active) {
        continue
      }
      items.push({
        type: 'thinking',
        key: `thinking-${thinkingIndex++}`,
        text,
        active,
        startedAt: block.startedAt,
        endedAt: block.endedAt,
        elapsedSeconds: block.elapsedSeconds,
        durationMs: block.durationMs,
      })
      continue
    }
    if (block.type !== 'agent_step') {
      continue
    }
    const reasoning = block.reasoning?.trim() ? block.reasoning : ''
    if (reasoning) {
      const last = items.at(-1)
      if (!(last?.type === 'thinking' && last.text.trim() === reasoning.trim())) {
        items.push({
          type: 'thinking',
          key: `${stepKey(block)}-reasoning`,
          text: reasoning,
          active: false,
          durationMs:
            typeof block.reasoningDurationMs === 'number' ? block.reasoningDurationMs : undefined,
        })
      }
    }
    items.push({ type: 'step', key: stepKey(block), step: block })
  }
  return items
}

/**
 * Agent 执行过程面板：所有轮次的思考正文与工具调用统一归在一个顶级“已思考”标题下，
 * 按发生顺序交错展示；思考结果默认直接展开，顶级标题可整体收起/展开。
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
  const [expanded, setExpanded] = useState<Set<string>>(() => new Set())
  const [open, setOpen] = useState(true)
  const [now, setNow] = useState(() => Date.now())

  useEffect(() => {
    if (!streaming) {
      return
    }
    const timer = setInterval(() => setNow(Date.now()), 500)
    return () => clearInterval(timer)
  }, [streaming])

  if (steps.length === 0) {
    return null
  }

  const timeline = buildTimeline(message, streaming)
  const hasThinking = timeline.some((item) => item.type === 'thinking')
  const hasActiveThinking = timeline.some((item) => item.type === 'thinking' && item.active)
  const totalThinkingMs = timeline.reduce(
    (sum, item) => (item.type === 'thinking' ? sum + (thinkingDurationMs(item, now) ?? 0) : sum),
    0
  )
  const totalThinkingSeconds = Math.max(1, Math.round(totalThinkingMs / 1000))
  const title = hasActiveThinking
    ? t('agentThinkingTotalRunning', { count: totalThinkingSeconds })
    : t(totalThinkingSeconds === 1 ? 'messageThinkDuration' : 'messageThinkDurationPlural', {
        count: totalThinkingSeconds,
      })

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
      {hasThinking ? (
        <div
          className={styles.header}
          role="button"
          tabIndex={0}
          aria-expanded={open}
          onClick={() => setOpen((value) => !value)}
          onKeyDown={(event: KeyboardEvent<HTMLDivElement>) => {
            if (event.key === 'Enter' || event.key === ' ') {
              event.preventDefault()
              setOpen((value) => !value)
            }
          }}
        >
          <span className={styles.headerIcon}>
            <IconThinkOutline16 />
          </span>
          <span className={clsx(styles.headerText, hasActiveThinking && styles.running)}>
            {title}
          </span>
          {open ? <IconChevronDownOutline14 /> : <IconChevronRightOutline14 />}
        </div>
      ) : null}
      {!hasThinking || open ? (
        <div className={styles.list}>
          {timeline.map((item, itemIndex) => {
            const nextIsThinking = timeline[itemIndex + 1]?.type === 'thinking'
            if (item.type === 'thinking') {
              return (
                <div
                  key={item.key}
                  className={clsx(styles.thinking, nextIsThinking && styles.nextThinking)}
                >
                  <div
                    className={clsx(
                      styles.thinkingBody,
                      item.active && styles.thinkingActive,
                      'ds-think-content'
                    )}
                  >
                    <Markdown
                      content={normalizeMarkdown(item.text)}
                      loading={item.active}
                      cacheKey={`${message.id}-${item.key}`}
                      disableLink
                    />
                  </div>
                </div>
              )
            }
            const { step } = item
          const key = item.key
          const isExpanded = expanded.has(key)
          const labelKey = TOOL_LABEL_KEYS[step.tool]
          const label = labelKey ? t(labelKey) : step.tool || t('agentToolUnknown')
          const duration = formatDuration(step.durationMs)
          const argsText =
            step.args && Object.keys(step.args).length > 0 ? JSON.stringify(step.args, null, 2) : null
          const results = (step.results ?? []).filter((result) => isWebUrl(result.url))
          const hitSources = step.hitSources ?? []
          const hasDetail = Boolean(
            argsText || hitSources.length > 0 || results.length > 0 || step.error
          )
          return (
            <div
              key={key}
              className={clsx(
                styles.step,
                nextIsThinking && styles.nextThinking,
                isExpanded && hasDetail && styles.stepExpanded
              )}
            >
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
                <span className={clsx(styles.toolName, step.status === 'running' && styles.running)}>
                  {label}
                </span>
                {step.argsSummary ? <span className={styles.args}>{step.argsSummary}</span> : null}
                <span className={styles.trailing}>
                  {duration ? <span>{duration}</span> : null}
                  {hasDetail ? (
                    isExpanded ? <IconChevronDownOutline14 /> : <IconChevronRightOutline14 />
                  ) : null}
                </span>
              </div>
              {isExpanded && hasDetail ? (
                <div className={styles.detail}>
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
                        {results.map((result, index) => (
                          <a
                            key={`${result.url}-${index}`}
                            className={styles.resultLink}
                            href={result.url}
                            target="_blank"
                            rel="noreferrer"
                          >
                            <span className={styles.resultTitle}>{result.title || result.url}</span>
                            {result.siteName ? (
                              <span className={styles.resultMeta}>{result.siteName}</span>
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
