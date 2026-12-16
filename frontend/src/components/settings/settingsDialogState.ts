import { create } from 'zustand'

/** 设置弹窗的分组：通用设置 / 数据管理 / 服务状态 */
export type SettingsSection = 'general' | 'data' | 'status'

/** 设置弹窗：侧边栏底部与 401 提示都可以打开；section 为打开时选中的分组 */
export const useSettingsDialog = create(() => ({
  open: false,
  section: 'general' as SettingsSection,
}))

export const openSettings = (section: SettingsSection) =>
  useSettingsDialog.setState({ open: true, section })

export const closeSettings = () => useSettingsDialog.setState({ open: false })

/**
 * 访问令牌由启动检查和请求层统一处理（401 时弹登录框），
 * 这里不再强制打开设置；保留函数签名供输入框与发送流程调用。
 */
export const ensureApiKey = () => true
