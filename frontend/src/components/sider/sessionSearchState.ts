import { create } from 'zustand'

/** 聊天模式下的搜索弹框（Ctrl/Cmd + K 或侧边栏搜索按钮打开） */
export const useSessionSearch = create(() => ({ open: false }))

export const openSessionSearch = () => useSessionSearch.setState({ open: true })

export const closeSessionSearch = () => useSessionSearch.setState({ open: false })
