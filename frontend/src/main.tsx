import { createRoot } from 'react-dom/client'
import { App } from './app/App.js'
import { StandaloneViewerPage } from './components/knowledge/StandaloneViewerPage.js'
import { viewerDocIdFromHash } from './utils/viewerUrl.js'
import { setupTheme } from './app/theme.js'
import { ensureKatex } from './services/markdown/katex.js'
import { setupFileViewer } from './services/fileViewer/registry.js'
import './app/theme.css'
import './app/global.css'

ensureKatex()
setupTheme()
setupFileViewer()

const viewerDocId = viewerDocIdFromHash(window.location.hash)

createRoot(document.getElementById('root') as HTMLElement).render(
  viewerDocId ? <StandaloneViewerPage docId={viewerDocId} /> : <App />
)
