import { useEffect, useRef } from 'react'
import { fileViewerCoreRendererRegistry } from '@file-viewer/core'
import { mountViewer, type ViewerController } from '@file-viewer/core/browser'
import { useTheme } from '../../app/theme.js'
import { useIsMobile } from '../../app/viewport.js'
import { useTranslate } from '../../i18n/index.js'
import { fetchKnowledgeFile, type KnowledgeDoc } from '../../services/api/knowledge.js'
import { useSettings } from '../../services/settings.js'
import { showToast } from '../base/toastState.js'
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

export const DocumentViewer = ({ doc }: { doc: KnowledgeDoc }) => {
  const t = useTranslate()
  const theme = useTheme()
  const locale = useSettings((state) => state.locale)
  const isMobile = useIsMobile()
  const containerRef = useRef<HTMLDivElement>(null)
  const { id, name } = doc
  const isPdf = /\.pdf$/i.test(name)

  useEffect(() => {
    const container = containerRef.current
    if (!container) {
      return
    }
    container.innerHTML = ''

    let cancelled = false
    let controller: ViewerController | null = null

    const notifyError = (cause: unknown) => {
      showToast(cause instanceof Error && cause.message ? cause.message : t('knowledgeUnknownError'))
    }

    const mount = async () => {
      let file: File
      try {
        file = await fetchKnowledgeFile({ id, name })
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
              // 所有格式统一只保留一个顶部工具条（搜索/缩放/下载/打印）；PDF 关闭自带的第二条工具条与页面导航面板
              toolbar: {
                position: 'top',
                theme: false,
                exportHtml: false,
                ...(isMobile ? { print: false } : {}),
              },
              ...(isPdf
                ? {
                    pdf: {
                      toolbar: false,
                      zoomToolbar: false,
                      navigation: false,
                      defaultNavigationVisible: false,
                    },
                  }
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
      } catch (cause) {
        if (!cancelled) {
          notifyError(cause)
        }
      }
    }
    void mount()

    return () => {
      cancelled = true
      controller?.destroy()
      controller = null
      container.innerHTML = ''
    }
  }, [id, name, theme, t, locale, isMobile, isPdf])

  return (
    <div className={styles.root}>
      <div ref={containerRef} className={styles.viewer} />
    </div>
  )
}
