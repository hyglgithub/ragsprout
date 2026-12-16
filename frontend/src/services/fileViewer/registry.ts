import { registerFileViewerAutoRendererPreset } from '@file-viewer/core'
import { setDefaultFileViewerAssetBaseUrl } from '@file-viewer/core/assets'
import { imageRenderer } from '@file-viewer/renderer-image'
import { pdfRenderer } from '@file-viewer/renderer-pdf'
import { pptxRenderer } from '@file-viewer/renderer-pptx'
import { spreadsheetRenderer } from '@file-viewer/renderer-spreadsheet'
import { textRenderer } from '@file-viewer/renderer-text'
import { wordRenderer } from '@file-viewer/renderer-word'
// 可选能力：导入即启用（畸形 Identity CJK 字体修复、PPTX 图表）
import '@file-viewer/capability-pdf-identity-repair'
import '@file-viewer/capability-pptx-charts'

let registered = false

/** 注册知识库查看器需要的 6 组 renderer；运行时 worker/wasm/字体资源位于 /vendor */
export const setupFileViewer = () => {
  if (registered) {
    return
  }
  registered = true
  // 各 renderer 的默认资源路径已包含 vendor/ 前缀（如 vendor/pdf/pdf.worker.mjs），
  // 基地址使用站点根路径，避免拼成 /vendor/vendor/...
  setDefaultFileViewerAssetBaseUrl('/')
  registerFileViewerAutoRendererPreset(
    [wordRenderer, pdfRenderer, spreadsheetRenderer, pptxRenderer, textRenderer, imageRenderer],
    { id: 'ragsprout' }
  )
}
