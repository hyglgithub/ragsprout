import { create } from 'zustand'

/** 知识库模式：侧边栏切换为目录树，主内容区显示文件查看器；聊天会话保持原状态 */
export const useKnowledgeView = create(() => ({ open: false }))

export const openKnowledge = () => useKnowledgeView.setState({ open: true })

export const closeKnowledge = () => useKnowledgeView.setState({ open: false })
