import { useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import { closeLogin, login, useAuth } from '../../services/auth.js'
import { Button } from '../base/Button.js'
import { Modal } from '../base/Modal.js'
import styles from './LoginDialog.module.css'

export const LoginDialog = () => {
  const open = useAuth((state) => state.loginOpen)
  return open ? <LoginContent /> : null
}

const LoginContent = () => {
  const t = useTranslate()
  const [token, setToken] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  const submit = async () => {
    if (busy || !token.trim()) {
      return
    }
    setBusy(true)
    setError(null)
    try {
      await login(token.trim())
    } catch {
      setError(t('loginInvalid'))
    } finally {
      setBusy(false)
    }
  }

  return (
    <Modal
      title={t('loginTitle')}
      closable
      className={styles.dialog}
      onClose={closeLogin}
      footer={
        <div className={styles.actions}>
          <Button variant="outlined" disabled={busy} onClick={closeLogin}>
            {t('later')}
          </Button>
          <Button disabled={busy || !token.trim()} onClick={() => void submit()}>
            {t(busy ? 'verifying' : 'loginButton')}
          </Button>
        </div>
      }
    >
      <div className={styles.body}>
        <p className={styles.description}>{t('loginDescription')}</p>
        <input
          className={styles.input}
          type="password"
          autoFocus
          value={token}
          placeholder={t('accessTokenPlaceholder')}
          onChange={(event) => setToken(event.target.value)}
          onKeyDown={(event) => {
            if (event.key === 'Enter' && !event.nativeEvent.isComposing) {
              event.preventDefault()
              void submit()
            }
          }}
        />
        {error ? <div className={styles.error}>{error}</div> : null}
      </div>
    </Modal>
  )
}
