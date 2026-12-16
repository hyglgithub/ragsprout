import { ApiError, request } from './client.js'

/** 朗读音色选项（浏览器 SpeechSynthesis 使用，保存在设置中） */
export type TtsVoice = 'stella' | 'tide'

/**
 * 语音识别：录音（WAV，单声道 16-bit PCM，≤120 秒 / 8 MiB）经后端
 * /api/speech/transcribe 转发到 SiliconFlow ASR，一次返回全文。
 */
export const transcribe = async (
  apiKey: string,
  audio: Blob,
  signal?: AbortSignal
): Promise<string> => {
  void apiKey
  const form = new FormData()
  form.append('file', audio, 'recording.wav')
  const response = await request('/api/speech/transcribe', {
    method: 'POST',
    body: form,
    signal,
  })
  const raw = await response.text()
  let body: unknown
  try {
    body = JSON.parse(raw)
  } catch {
    throw new ApiError('protocol', raw)
  }
  if (
    typeof body !== 'object' ||
    body === null ||
    !('text' in body) ||
    typeof body.text !== 'string'
  ) {
    throw new ApiError('protocol', raw)
  }
  return body.text
}
