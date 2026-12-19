import { useEffect, useRef, useState } from 'react'
import {
  fileViewerCoreRendererRegistry,
  type FileViewerWatermarkOptions,
} from '@file-viewer/core'
import { mountViewer, type ViewerController } from '@file-viewer/core/browser'
import { useTheme } from '../../app/theme.js'
import { useTranslate } from '../../i18n/index.js'
import { listChunks } from '../../services/api/documents.js'
import {
  fetchKnowledgeFile,
  fetchKnowledgeTree,
  type KnowledgeDoc,
} from '../../services/api/knowledge.js'
import { useSettings } from '../../services/settings.js'
import { showToast } from '../base/toastState.js'
import { useKnowledgeStore } from './knowledgeStore.js'
import styles from './DocumentViewer.module.css'

const SHELL_CLASS = 'litedocs-shell'

/**
 * viewer 工具条位于 Shadow DOM 内，通过 CSS 变量把工具条样式对齐到应用主题
 * （浅色 / 深色两套变量，与 LiteDocs 保持一致）。
 */
const SHELL_STYLE = `
.file-viewer-web-shell.litedocs-shell[data-viewer-theme] {
  --file-viewer-toolbar-gap: 8px;
  --file-viewer-toolbar-min-height: 52px;
  --file-viewer-toolbar-padding: 10px 16px;
  --file-viewer-group-gap: 2px;
  --file-viewer-group-padding: 2px;
  --file-viewer-button-radius: 4096px;
  --file-viewer-button-min-width: 44px;
  --file-viewer-button-height: 32px;
  --file-viewer-button-padding: 0 12px;
  --file-viewer-icon-button-size: 32px;
  --file-viewer-zoom-meter-min-width: 52px;
  --file-viewer-zoom-meter-padding: 0 10px;
  --file-viewer-search-input-height: 32px;
  --file-viewer-search-input-padding: 0 12px;
  --file-viewer-search-button-min-width: 34px;
  --file-viewer-search-button-padding: 0 8px;
  --file-viewer-search-count-min-width: 44px;
}
.file-viewer-web-shell.litedocs-shell[data-viewer-theme='light'] {
  --file-viewer-toolbar-bg: var(--dsw-alias-bg-base);
  --file-viewer-toolbar-border: var(--dsw-alias-border-l1);
  --file-viewer-toolbar-shadow: 0 0 1px 0 rgba(0, 0, 0, 0.2), 0 12px 32px 0 rgba(0, 0, 0, 0.08);
  --file-viewer-group-bg: var(--dsw-alias-interactive-bg-hover);
  --file-viewer-group-border: rgba(0, 0, 0, 0.05);
  --file-viewer-button-color: var(--dsw-alias-label-secondary);
  --file-viewer-button-hover-bg: var(--dsw-alias-button-ghost-active-fill);
  --file-viewer-button-hover-color: var(--dsw-alias-brand-primary);
  --file-viewer-button-disabled-color: var(--dsw-alias-label-caption);
  --file-viewer-input-bg: var(--dsw-alias-bg-base);
  --file-viewer-input-color: var(--dsw-alias-label-primary);
  --file-viewer-focus-ring: rgba(57, 100, 254, 0.22);
  --file-viewer-border: var(--dsw-alias-border-l2);
  --file-viewer-muted: var(--dsw-alias-label-tertiary);
}
.file-viewer-web-shell.litedocs-shell[data-viewer-theme='dark'] {
  --file-viewer-toolbar-bg: rgba(33, 33, 36, 0.96);
  --file-viewer-toolbar-border: rgba(255, 255, 255, 0.1);
  --file-viewer-toolbar-shadow: 0 12px 32px rgba(0, 0, 0, 0.35);
  --file-viewer-group-bg: rgba(255, 255, 255, 0.08);
  --file-viewer-group-border: rgba(255, 255, 255, 0.08);
  --file-viewer-button-color: #c9ccd1;
  --file-viewer-button-hover-bg: rgba(255, 255, 255, 0.14);
  --file-viewer-button-hover-color: #ffffff;
  --file-viewer-button-disabled-color: #6b6f76;
  --file-viewer-input-bg: rgba(33, 33, 36, 0.88);
  --file-viewer-input-color: #f2f3f5;
  --file-viewer-focus-ring: rgba(255, 255, 255, 0.25);
  --file-viewer-border: rgba(255, 255, 255, 0.12);
  --file-viewer-muted: #a1a4aa;
}
.file-viewer-web-shell.litedocs-shell .file-viewer-web-toolbar button,
.file-viewer-web-shell.litedocs-shell .file-viewer-web-toolbar .file-viewer-web-zoom-meter {
  font-size: 13px;
  font-weight: 500;
  transition: background 0.15s ease, color 0.15s ease;
}
.file-viewer-web-shell.litedocs-shell .file-viewer-web-toolbar .file-viewer-web-search input {
  font-size: 13px;
}
.file-viewer-web-shell.litedocs-shell .file-viewer-web-toolbar .file-viewer-web-search-count {
  font-size: 12px;
  font-weight: 500;
}
.file-viewer-web-shell.litedocs-shell .file-viewer-web-toolbar button:focus-visible {
  outline: 2px solid var(--dsw-alias-brand-primary);
  outline-offset: 1px;
}
.file-viewer-web-shell.litedocs-shell .file-viewer-web-toolbar button[data-viewer-toolbar-key='watermark'][aria-pressed='true'] {
  background: var(--file-viewer-button-hover-bg);
  color: var(--file-viewer-button-hover-color);
}
.file-viewer-web-shell .markdown-body img,
.file-viewer-web-shell .markdown-viewer img {
  max-width: 100%;
  height: auto;
}
.file-viewer-web-shell .file-viewer-web-search:not(:has(input:not(:placeholder-shown))) .file-viewer-web-search-count,
.file-viewer-web-shell .file-viewer-web-search:not(:has(input:not(:placeholder-shown))) button.file-viewer-web-icon-button {
  display: none !important;
}
`

const styleViewerShell = (container: HTMLElement) => {
  const root = container.shadowRoot ?? container
  const shell = root.querySelector<HTMLElement>('.file-viewer-web-shell')
  if (!shell) {
    return
  }
  shell.classList.add(SHELL_CLASS)
  if (root.querySelector('style[data-ragsprout-shell]')) {
    return
  }
  const style = document.createElement('style')
  style.dataset.ragsproutShell = ''
  style.textContent = SHELL_STYLE
  root.append(style)
}

const WATERMARK_BUTTON_KEY = 'watermark'
const WATERMARK_TEXT = '知芽'

const getWatermarkOptions = (theme: string): FileViewerWatermarkOptions => ({
  text: WATERMARK_TEXT,
  opacity: 0.16,
  rotate: -24,
  gapX: 180,
  gapY: 140,
  width: 120,
  height: 56,
  fontSize: 18,
  color: theme === 'dark' ? '#9db8ff' : '#3964fe',
})

interface WatermarkLabels {
  label: string
  add: string
  remove: string
}

/**
 * 核心查看器的工具条只识别内置按钮，这里在 Shadow DOM 的顶部工具条里补一个「水印」开关，
 * 通过实例的 updateOptions 实时挂载 / 移除水印（打印与导出 HTML 也会带上水印）。
 * 工具条在缩放、搜索等状态变化时会重绘，用 MutationObserver 保证按钮始终存在。
 */
const installWatermarkToggle = (
  container: HTMLElement,
  controller: ViewerController,
  isOn: () => boolean,
  setOn: (on: boolean) => void,
  theme: string,
  labels: WatermarkLabels
) => {
  const root = container.shadowRoot
  const toolbar = root?.querySelector<HTMLElement>('.file-viewer-web-toolbar')
  if (!root || !toolbar) {
    return () => undefined
  }
  const doc = container.ownerDocument
  const apply = () => {
    const api = controller.getApi()
    if (api && 'updateOptions' in api) {
      api.updateOptions({ watermark: isOn() ? getWatermarkOptions(theme) : false })
    }
  }
  const sync = (button: HTMLButtonElement) => {
    const on = isOn()
    button.textContent = labels.label
    button.title = on ? labels.remove : labels.add
    button.setAttribute('aria-label', labels.label)
    button.setAttribute('aria-pressed', String(on))
  }
  const ensure = () => {
    const existing = toolbar.querySelector<HTMLButtonElement>(
      `button[data-viewer-toolbar-key='${WATERMARK_BUTTON_KEY}']`
    )
    if (existing) {
      sync(existing)
      return
    }
    const button = doc.createElement('button')
    button.type = 'button'
    button.setAttribute('part', 'button')
    button.dataset.viewerToolbarKey = WATERMARK_BUTTON_KEY
    sync(button)
    button.addEventListener('click', () => {
      const next = !isOn()
      setOn(next)
      apply()
      sync(button)
    })
    const themeButton = toolbar.querySelector(`[data-viewer-toolbar-key='theme']`)
    if (themeButton) {
      toolbar.insertBefore(button, themeButton)
    } else {
      toolbar.appendChild(button)
    }
  }
  ensure()
  const observer = new MutationObserver(ensure)
  observer.observe(toolbar, { childList: true })
  return () => observer.disconnect()
}

const IMAGE_MD_PATTERN = /!\[([^\]]*)\]\(([^)\s]+)(\s+"[^"]*")?\)/g

/**
 * Markdown 中的相对图片路径（如 README 里的 ![](./页面图.png)）在查看器里会按站点根解析导致 404。
 * 这里按文件名在知识库中查找对应文档，并改写为文档预览地址（/api/documents/{id}/preview）。
 */
const resolveRelativeMarkdownImages = async (file: File, name: string): Promise<File> => {
  if (!/\.(md|markdown)$/i.test(name)) {
    return file
  }
  let text: string
  try {
    text = await file.text()
  } catch {
    return file
  }
  const targets = new Set<string>()
  for (const match of text.matchAll(IMAGE_MD_PATTERN)) {
    const target = match[2]
    if (target && !/^(?:[a-z][a-z0-9+.-]*:|\/\/|\/|#)/i.test(target)) {
      targets.add(target)
    }
  }
  if (targets.size === 0) {
    return file
  }
  let tree = useKnowledgeStore.getState().tree
  if (!tree) {
    try {
      tree = await fetchKnowledgeTree()
    } catch {
      return file
    }
  }
  if (!tree) {
    return file
  }
  const docs = [...tree.folders.flatMap((folder) => folder.documents), ...tree.rootDocuments]
  const replacements = new Map<string, string>()
  for (const target of targets) {
    const clean = decodeURIComponent(target.split('#')[0].split('?')[0] ?? '')
    const base = clean.slice(clean.lastIndexOf('/') + 1)
    const match =
      docs.find((item) => item.name === base || item.name === clean) ??
      docs.find((item) => item.name.toLowerCase() === base.toLowerCase())
    if (!match) {
      continue
    }
    // 查看器的 markdown 净化器会移除 blob:/data: 协议，只保留相对路径与 http(s)；
    // 指向知识库文档的预览地址（浏览器同源加载，生产环境由鉴权 Cookie 覆盖）
    replacements.set(target, `/api/documents/${encodeURIComponent(match.id)}/preview`)
  }
  if (replacements.size === 0) {
    return file
  }
  const rewritten = text.replace(
    IMAGE_MD_PATTERN,
    (whole, alt: string, target: string, title?: string) => {
      const url = replacements.get(target)
      return url ? `![${alt}](${url}${title ?? ''})` : whole
    }
  )
  return new File([rewritten], name, { type: file.type || 'text/markdown' })
}

/** 查看器渲染器未覆盖的旧版格式：直接以解析后的切片纯文本/Markdown 呈现 */
const TEXT_FALLBACK_PATTERN = /\.(ppt|pot|pps|odp)$/i

/**
 * 查看器在 Shadow DOM 内为搜索命中添加 mark 类名，但库本身没有给“当前命中项”提供样式；
 * 注入一小段样式让当前项与其余命中项区分开（PDF 由渲染器自带高亮样式，不受影响）。
 */
const SEARCH_HIGHLIGHT_STYLE = `
mark.flyfish-search-match.flyfish-search-match {
  border-radius: 2px;
  background-color: #ffe58f;
  color: #1f2328;
}
mark.flyfish-search-match.flyfish-search-match--active {
  background-color: #ff9c2a;
  color: #1f2328;
}
[data-viewer-theme='dark'] mark.flyfish-search-match.flyfish-search-match {
  background-color: rgba(255, 213, 79, 0.35);
  color: #f8fafc;
}
[data-viewer-theme='dark'] mark.flyfish-search-match.flyfish-search-match--active {
  background-color: #f59e0b;
  color: #111827;
}
`

const styleSearchHighlight = (container: HTMLElement) => {
  const root = container.shadowRoot ?? container
  if (root.querySelector('style[data-ragsprout-search-highlight]')) {
    return
  }
  const style = document.createElement('style')
  style.dataset.ragsproutSearchHighlight = ''
  style.textContent = SEARCH_HIGHLIGHT_STYLE
  root.append(style)
}

export const DocumentViewer = ({ doc }: { doc: KnowledgeDoc }) => {
  const t = useTranslate()
  const theme = useTheme()
  const locale = useSettings((state) => state.locale)
  const containerRef = useRef<HTMLDivElement>(null)
  const [fallbackText, setFallbackText] = useState<string | null>(null)
  const [fallbackLoading, setFallbackLoading] = useState(false)
  const watermarkOnRef = useRef(false)
  const { id, name } = doc
  const isPdf = /\.pdf$/i.test(name)
  const isPresentation = /\.(pptx?|pptm|potx|ppsx)$/i.test(name)
  const isImage = /\.(png|jpe?g|webp|gif|bmp|tiff?)$/i.test(name)
  // 默认按容器自适应：PDF/演示文稿适应宽度，图片完整显示，避免 100% 时内容被裁切
  const fitMode: 'width' | 'contain' | undefined =
    isPdf || isPresentation ? 'width' : isImage ? 'contain' : undefined

  // 切换文档时重置水印开关；主题/语言切换会重建查看器，但保留当前开关状态
  useEffect(() => {
    watermarkOnRef.current = false
  }, [id])

  useEffect(() => {
    const container = containerRef.current
    if (!container) {
      return
    }
    container.innerHTML = ''

    let cancelled = false
    let controller: ViewerController | null = null
    let stopWatermark: (() => void) | null = null
    const useTextFallback = TEXT_FALLBACK_PATTERN.test(name)
    setFallbackText(null)
    setFallbackLoading(useTextFallback)

    const loadTextFallback = async () => {
      setFallbackLoading(true)
      try {
        const chunks = await listChunks(id)
        if (cancelled) {
          return
        }
        const body = chunks
          .map((chunk) => chunk.chunkText)
          .filter((text) => text && text.trim())
          .join('\n\n')
        setFallbackText(body || t('knowledgePreviewEmpty'))
      } catch (cause) {
        if (!cancelled) {
          setFallbackText(null)
          notifyError(cause)
        }
      } finally {
        if (!cancelled) {
          setFallbackLoading(false)
        }
      }
    }

    const notifyError = (cause: unknown) => {
      showToast(cause instanceof Error && cause.message ? cause.message : t('knowledgeUnknownError'))
    }

    const mount = async () => {
      let file: File
      try {
        file = await fetchKnowledgeFile({ id, name })
        file = await resolveRelativeMarkdownImages(file, name)
      } catch (cause) {
        if (!cancelled) {
          notifyError(cause)
        }
        return
      }
      if (cancelled) {
        return
      }
      if (TEXT_FALLBACK_PATTERN.test(name)) {
        void loadTextFallback()
        return
      }
      try {
        controller = mountViewer(
          container,
          {
            name,
            filename: name,
            file,
            options: {
              theme,
              styleIsolation: 'shadow',
              locale: locale === 'en-US' ? 'en-US' : 'zh-CN',
              ...(fitMode ? { fit: { mode: fitMode, padding: 16 } } : {}),
              // 保留查看器自带全部按钮，仅隐藏明暗主题切换（主题跟随应用）
              toolbar: {
                position: 'top',
                theme: false,
              },
              ...(watermarkOnRef.current
                ? { watermark: getWatermarkOptions(theme) }
                : {}),
              search: { enabled: true },
            },
            onStateChange: (state) => {
              if (!cancelled && state.ready) {
                styleViewerShell(container)
              }
            },
          },
          { registry: fileViewerCoreRendererRegistry }
        )
        if (cancelled) {
          controller.destroy()
          controller = null
          return
        }
        styleViewerShell(container)
        styleSearchHighlight(container)
        stopWatermark = installWatermarkToggle(
          container,
          controller,
          () => watermarkOnRef.current,
          (on) => {
            watermarkOnRef.current = on
          },
          theme,
          {
            label: t('knowledgeViewerWatermark'),
            add: t('knowledgeViewerWatermarkAdd'),
            remove: t('knowledgeViewerWatermarkRemove'),
          }
        )
      } catch (cause) {
        if (!cancelled) {
          notifyError(cause)
          void loadTextFallback()
        }
      }
    }
    void mount()

    return () => {
      cancelled = true
      stopWatermark?.()
      stopWatermark = null
      controller?.destroy()
      controller = null
      container.innerHTML = ''
    }
  }, [id, name, theme, t, locale, fitMode])

  return (
    <div className={styles.root}>
      {fallbackLoading ? (
        <div className={styles.fallbackState}>{t('loading')}</div>
      ) : fallbackText !== null ? (
        <div className={styles.textFallback} role="article" aria-label={name}>
          {fallbackText}
        </div>
      ) : (
        <div ref={containerRef} className={styles.viewer} />
      )}
    </div>
  )
}
