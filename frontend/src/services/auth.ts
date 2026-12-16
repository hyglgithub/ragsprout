import { create } from 'zustand'
import { setApiKey, useSettings } from './settings.js'

type AuthStatus = 'checking' | 'ok' | 'required'

type AuthState = {
  status: AuthStatus
  /** 后端是否启用了令牌校验（prod 默认开启，dev 关闭） */
  authEnabled: boolean
  loginOpen: boolean
}

export const useAuth = create<AuthState>(() => ({
  status: 'checking',
  authEnabled: false,
  loginOpen: false,
}))

const authHeaders = (): Record<string, string> => {
  const key = useSettings.getState().apiKey
  return key ? { 'X-API-Key': key } : {}
}

/** 启动时检查访问令牌；后端未开启鉴权时直接放行 */
export const checkAuth = async () => {
  try {
    const response = await fetch('/api/auth/status', { headers: authHeaders() })
    const body = (await response.json().catch(() => ({}))) as {
      authenticated?: boolean
      authEnabled?: boolean
    }
    if (response.ok && body.authenticated) {
      useAuth.setState({ status: 'ok', authEnabled: body.authEnabled === true, loginOpen: false })
      return
    }
    useAuth.setState({ status: 'required', authEnabled: true, loginOpen: true })
  } catch {
    // 后端未启动或网络异常：仍允许进入界面，请求时再提示
    useAuth.setState({ status: 'required', authEnabled: true, loginOpen: true })
  }
}

export const login = async (token: string) => {
  const response = await fetch('/api/auth/login', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ token }),
  })
  if (!response.ok) {
    throw new Error('invalid token')
  }
  setApiKey(token)
  useAuth.setState({ status: 'ok', authEnabled: true, loginOpen: false })
}

export const openLogin = () => useAuth.setState({ loginOpen: true })

export const closeLogin = () => useAuth.setState({ loginOpen: false })

/** 请求鉴权失败时由 API 层调用，弹出登录框 */
export const requireLogin = () => {
  useAuth.setState({ status: 'required', authEnabled: true, loginOpen: true })
}

export const ensureAuth = () => {
  if (useAuth.getState().status === 'required' && useAuth.getState().authEnabled) {
    useAuth.setState({ loginOpen: true })
    return false
  }
  return true
}
