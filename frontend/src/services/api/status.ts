import { useSettings } from '../settings.js'
import { apiFetch } from './client.js'

/** /api/rag/health 的基础响应 */
export type AppHealth = {
  status?: string
  service?: string
}

/** /actuator/health 的组件结构（只取界面用到的部分） */
export type ActuatorComponent = {
  status?: string
  details?: Record<string, unknown>
}

export type ActuatorHealth = {
  status?: string
  components?: Record<string, ActuatorComponent>
}

export const getAppHealth = () => apiFetch<AppHealth>('/api/rag/health')

/**
 * 依赖异常时 Actuator 会以 503 返回带 components 的响应体，
 * 因此这里不按 HTTP 状态直接抛错，而是尽量解析出各组件状态。
 */
export const getActuatorHealth = async (): Promise<ActuatorHealth> => {
  const apiKey = useSettings.getState().apiKey
  const response = await fetch('/actuator/health', {
    headers: {
      Accept: 'application/json',
      ...(apiKey ? { 'X-API-Key': apiKey } : {}),
    },
  })
  const body = (await response.json().catch(() => null)) as ActuatorHealth | null
  if (!body) {
    throw new Error(`HTTP ${response.status}`)
  }
  return body
}
