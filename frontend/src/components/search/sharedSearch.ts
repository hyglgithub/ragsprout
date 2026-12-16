import { useKnowledgeStore } from '../knowledge/knowledgeStore.js'
import { useKnowledgeView } from '../knowledge/knowledgeViewState.js'
import { openSessionSearch } from '../sider/sessionSearchState.js'

/** 共享搜索入口（侧边栏搜索按钮与 Ctrl/Cmd + K）：知识库模式搜文档，聊天模式搜对话 */
export const openSharedSearch = () => {
  if (useKnowledgeView.getState().open) {
    useKnowledgeStore.getState().openSearch()
  } else {
    openSessionSearch()
  }
}
