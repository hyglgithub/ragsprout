/** 只包含 file-viewer 已安装的 6 组渲染器（word / pdf / spreadsheet / pptx / text / image）实际支持的格式 */
export const SUPPORTED_EXTENSIONS: readonly string[] = [
  // Word / OpenDocument
  'docx', 'docm', 'dotx', 'dotm', 'doc', 'dot', 'odt', 'odp',
  // 表格
  'xlsx', 'xltx', 'xlsm', 'xlsb', 'xls', 'xlt', 'xla', 'xlam', 'xltm',
  'csv', 'tsv', 'ods', 'fods', 'dbf',
  // 演示文稿
  'pptx', 'pptm', 'potx', 'potm', 'ppsx', 'ppsm', 'ppt', 'pot', 'pps',
  // PDF
  'pdf',
  // Markdown / 纯文本 / 代码
  'md', 'markdown', 'txt', 'lrc', 'json', 'jsonc', 'json5',
  'js', 'mjs', 'cjs', 'jsx', 'ts', 'tsx', 'css', 'html', 'htm', 'xml',
  'yaml', 'yml', 'toml', 'ini', 'log', 'sh', 'bash', 'sql',
  'py', 'go', 'rs', 'java', 'c', 'cpp', 'cc', 'h', 'hpp', 'cs',
  'php', 'rb', 'swift', 'kt', 'vue', 'react', 'diff', 'patch',
  'bundle', 'bdl', 'ipynb', 'proto', 'hcl', 'tex', 'gv', 'http',
  // 图片（HEIC/HEIF/JXL 未启用）
  'png', 'jpg', 'jpeg', 'gif', 'webp', 'svg', 'bmp', 'avif', 'ico', 'tif', 'tiff',
]

const SUPPORTED_SET = new Set(SUPPORTED_EXTENSIONS)

export const ACCEPT_ATTR = SUPPORTED_EXTENSIONS.map((ext) => `.${ext}`).join(',')

export const MAX_FILE_SIZE = 100 * 1024 * 1024

export function extOf(name: string): string {
  const index = name.lastIndexOf('.')
  return index <= 0 ? '' : name.slice(index + 1).toLowerCase()
}

/** 把文档名拆成不含后缀的主体和 ".后缀"，重命名时只编辑主体、提交时拼回后缀 */
export function splitDocName(name: string): { base: string; ext: string } {
  const dot = name.lastIndexOf('.')
  return dot > 0 ? { base: name.slice(0, dot), ext: name.slice(dot) } : { base: name, ext: '' }
}

export function isSupportedFileName(name: string): boolean {
  const ext = extOf(name)
  return ext !== '' && SUPPORTED_SET.has(ext)
}

export type UploadRejectReason = 'unsupported' | 'too-large'

export function validateUploadFile(file: File): UploadRejectReason | null {
  if (!isSupportedFileName(file.name)) {
    return 'unsupported'
  }
  if (file.size > MAX_FILE_SIZE) {
    return 'too-large'
  }
  return null
}
