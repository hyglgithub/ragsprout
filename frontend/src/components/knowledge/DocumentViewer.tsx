import { useEffect, useRef } from 'react'
import { fileViewerCoreRendererRegistry } from '@file-viewer/core'
import { mountViewer, type ViewerController } from '@file-viewer/core/browser'
import { useTheme } from '../../app/theme.js'
import { useTranslate } from '../../i18n/index.js'
import {
  fetchKnowledgeFile,
  fetchKnowledgeTree,
  type KnowledgeDoc,
} from '../../services/api/knowledge.js'
import { useSettings } from '../../services/settings.js'
import { showToast } from '../base/toastState.js'
import { useKnowledgeStore } from './knowledgeStore.js'
import styles from './DocumentViewer.module.css'

/**
 * 统一注入样式（工具条与内容位于 viewer 的 Shadow DOM 内）：
 * - 工具条精简：回车提交搜索由查看器表单处理，点击输入框原生 ✕ 清空时同步调用
 *   clearDocumentSearch 取消搜索（见挂载 effect 内的 input 监听），因此隐藏「搜索」
 *   提交按钮与「清除搜索」按钮；未输入时隐藏翻页按钮与计数；1:1 还原比例按钮仅用
 *   样式隐藏，保留可点击还原的缩放百分比读数。
 * - 搜索当前命中项高亮：库只给命中项添加 mark 类名，这里补上当前项与普通命中项的
 *   区分样式（PDF 由渲染器自带高亮样式，不受影响）。
 * - Markdown 图片不超出容器宽度。
 * - 工具条强调色（悬停 / 聚焦）、打印 → 遮罩设计器工具条以及 PDF 渲染器内置工具条的
 *   深色强调色，均由库默认的绿色 / 青色改为项目主题蓝。
 */
const VIEWER_STYLE = `
.file-viewer-web-shell[data-viewer-theme='light'] .file-viewer-web-toolbar {
  --file-viewer-button-hover-bg: rgba(57, 100, 254, 0.1);
  --file-viewer-button-hover-color: rgb(57, 100, 254);
  --file-viewer-focus-ring: rgba(57, 100, 254, 0.22);
}
.file-viewer-web-shell[data-viewer-theme='dark'] .file-viewer-web-toolbar {
  --file-viewer-button-hover-bg: rgba(86, 134, 254, 0.18);
  --file-viewer-button-hover-color: rgb(103, 158, 254);
  --file-viewer-focus-ring: rgba(103, 158, 254, 0.32);
}
.file-viewer-web-shell .fv-print-mask-toolbar button:hover,
.file-viewer-web-shell .fv-print-mask-toolbar button.is-active {
  background: rgba(57, 100, 254, 0.1);
  color: rgb(57, 100, 254);
}
.file-viewer-web-shell .fv-print-mask-toolbar button.primary {
  background: rgb(57, 100, 254);
  color: #fff;
}
.file-viewer-web-shell .fv-print-mask-toolbar button.primary:hover {
  background: rgb(46, 82, 214);
}
.file-viewer-web-shell .fv-print-stamp {
  border-color: rgba(57, 100, 254, 0.7);
}
.file-viewer-web-shell .fv-print-stamp-resize {
  background: rgb(57, 100, 254);
}
.file-viewer-web-shell[data-viewer-theme='dark'] .pdf-icon-button:hover:not(:disabled),
.file-viewer-web-shell[data-viewer-theme='dark'] .pdf-scale-button:hover,
.file-viewer-web-shell[data-viewer-theme='dark'] .pdf-icon-button--active,
.file-viewer-web-shell[data-viewer-theme='dark'] .pdf-nav-tabs button:hover,
.file-viewer-web-shell[data-viewer-theme='dark'] .pdf-nav-tabs button.active,
.file-viewer-web-shell[data-viewer-theme='dark'] .pdf-page-button:hover,
.file-viewer-web-shell[data-viewer-theme='dark'] .pdf-page-button--active,
.file-viewer-web-shell[data-viewer-theme='dark'] .pdf-outline-button:hover {
  border-color: rgba(86, 134, 254, 0.4);
  background: rgba(86, 134, 254, 0.16);
  color: rgb(103, 158, 254);
}
.file-viewer-web-shell .file-viewer-web-toolbar button[data-viewer-toolbar-key='zoom-reset'],
.file-viewer-web-shell .file-viewer-web-search button[data-viewer-toolbar-key='search-submit'],
.file-viewer-web-shell .file-viewer-web-search button[data-viewer-toolbar-key='search-clear'] {
  display: none !important;
}
.file-viewer-web-shell
  .file-viewer-web-search:not(:has(input:not(:placeholder-shown)))
  .file-viewer-web-search-count,
.file-viewer-web-shell
  .file-viewer-web-search:not(:has(input:not(:placeholder-shown)))
  button.file-viewer-web-icon-button {
  display: none !important;
}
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
.file-viewer-web-shell .markdown-body img,
.file-viewer-web-shell .markdown-viewer img {
  max-width: 100%;
  height: auto;
}
`

const styleViewer = (container: HTMLElement) => {
  const root = container.shadowRoot ?? container
  if (root.querySelector('style[data-ragsprout-viewer]')) {
    return
  }
  const style = document.createElement('style')
  style.dataset.ragsproutViewer = ''
  style.textContent = VIEWER_STYLE
  root.append(style)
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

export const DocumentViewer = ({ doc }: { doc: KnowledgeDoc }) => {
  const t = useTranslate()
  // 跟随全局主题设置变化重新挂载；查看器内切换主题只作用于自身，不影响全局设置
  const theme = useTheme()
  const locale = useSettings((state) => state.locale)
  const containerRef = useRef<HTMLDivElement>(null)
  const { id, name } = doc
  const isPdf = /\.pdf$/i.test(name)
  const isPresentation = /\.(pptx?|pptm|potx|ppsx)$/i.test(name)
  const isImage = /\.(png|jpe?g|webp|gif|bmp|tiff?)$/i.test(name)
  // 默认按容器自适应：PDF/演示文稿适应宽度，图片完整显示，避免 100% 时内容被裁切
  const fitMode: 'width' | 'contain' | undefined =
    isPdf || isPresentation ? 'width' : isImage ? 'contain' : undefined

  useEffect(() => {
    const container = containerRef.current
    if (!container) {
      return
    }
    container.innerHTML = ''

    let cancelled = false
    let controller: ViewerController | null = null
    let searchRoot: ShadowRoot | HTMLElement | null = null

    // 输入框原生 ✕ 清空文字后同步取消搜索，清除高亮与计数
    const handleSearchInput = (event: Event) => {
      const target = event.composedPath()[0]
      if (
        !(target instanceof HTMLInputElement) ||
        target.dataset.viewerToolbarKey !== 'search-input'
      ) {
        return
      }
      if (target.value === '' && controller?.getSearchState()?.query) {
        void controller.clearDocumentSearch()
      }
    }

    const notifyError = (cause: unknown) => {
      showToast(
        cause instanceof Error && cause.message ? cause.message : t('knowledgeUnknownError')
      )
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
              // 工具条位置使用库默认 auto：PDF 为右下角悬浮条，其余格式为顶部整宽条
              toolbar: { position: 'auto' },
              search: { enabled: true },
            },
            onStateChange: (state) => {
              if (!cancelled && state.ready) {
                styleViewer(container)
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
        searchRoot = container.shadowRoot ?? container
        searchRoot.addEventListener('input', handleSearchInput)
        styleViewer(container)
      } catch (cause) {
        if (!cancelled) {
          notifyError(cause)
        }
      }
    }
    void mount()

    return () => {
      cancelled = true
      searchRoot?.removeEventListener('input', handleSearchInput)
      searchRoot = null
      controller?.destroy()
      controller = null
      container.innerHTML = ''
    }
  }, [id, name, theme, t, locale, fitMode])

  return (
    <div className={styles.root}>
      <div ref={containerRef} className={styles.viewer} />
    </div>
  )
}
