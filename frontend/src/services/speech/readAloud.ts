import { create } from 'zustand'
import type { TranslationMessage } from '../../i18n/index.js'
import { useSettings } from '../settings.js'

/**
 * 朗读：同一时间只读一条回复。
 * 使用浏览器内置的 SpeechSynthesis，不依赖后端 TTS 接口；服务端接入语音后可直接替换实现。
 * 状态：loading（已请求、未出声）→ playing → 结束回到 idle。
 */
export type ReadAloudStatus = 'idle' | 'loading' | 'playing'

type ReadAloudState = {
  /** 正在朗读的回复 id */
  messageId: string | null
  status: ReadAloudStatus
}

export const useReadAloud = create<ReadAloudState>(() => ({ messageId: null, status: 'idle' }))

let current: SpeechSynthesisUtterance | null = null

const finish = (utterance: SpeechSynthesisUtterance) => {
  if (current !== utterance) {
    return
  }
  current = null
  useReadAloud.setState({ messageId: null, status: 'idle' })
}

/** 停止当前朗读（发送、停止生成、切换会话等场景调用） */
export const stopReadAloud = () => {
  if (current) {
    current = null
    if (typeof window !== 'undefined' && 'speechSynthesis' in window) {
      window.speechSynthesis.cancel()
    }
    useReadAloud.setState({ messageId: null, status: 'idle' })
  }
}

export const describeReadAloudError = (error: unknown): TranslationMessage | string => {
  void error
  return { key: 'ttsFailed' }
}

/**
 * 开始朗读一条回复的正文；同一条正在朗读时调用等于停止。
 * 语音合成由浏览器提供，离线环境同样可用。
 */
export const toggleReadAloud = (
  messageId: string,
  text: string,
  onError: (error: unknown) => void
) => {
  const reading = useReadAloud.getState().messageId
  stopReadAloud()
  if (reading === messageId) {
    return
  }
  if (typeof window === 'undefined' || !('speechSynthesis' in window)) {
    onError(new Error('speech synthesis is not supported'))
    return
  }
  const utterance = new SpeechSynthesisUtterance(text)
  utterance.lang = useSettings.getState().locale === 'en-US' ? 'en-US' : 'zh-CN'
  utterance.onstart = () => {
    if (current === utterance) {
      useReadAloud.setState({ status: 'playing' })
    }
  }
  utterance.onend = () => finish(utterance)
  utterance.onerror = (event) => {
    if (current !== utterance) {
      return
    }
    finish(utterance)
    onError(event.error)
  }
  current = utterance
  useReadAloud.setState({ messageId, status: 'loading' })
  window.speechSynthesis.cancel()
  window.speechSynthesis.speak(utterance)
}
