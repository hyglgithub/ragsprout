import clsx from 'clsx'
import { useCallback, useEffect, useState } from 'react'
import { useTranslate, type TranslationKey, type TranslationParams } from '../../i18n/index.js'
import { getActuatorHealth, getAppHealth } from '../../services/api/status.js'
import { Button } from '../base/Button.js'
import { IconRefreshOutline16 } from '../base/icons.js'
import styles from './Settings.module.css'

type CheckState = 'loading' | 'ok' | 'error'
type ItemKey = 'application' | 'milvus' | 'siliconFlow' | 'database' | 'disk'

type Detail = { key: TranslationKey; params?: TranslationParams }

type Item = {
  key: ItemKey
  state: CheckState
  detail: Detail | null
}

const TITLES: Record<ItemKey, TranslationKey> = {
  application: 'statusApplication',
  milvus: 'statusMilvus',
  siliconFlow: 'statusSiliconFlow',
  database: 'statusDatabase',
  disk: 'statusDisk',
}

const INITIAL: Item[] = [
  { key: 'application', state: 'loading', detail: null },
  { key: 'milvus', state: 'loading', detail: null },
  { key: 'siliconFlow', state: 'loading', detail: null },
  { key: 'database', state: 'loading', detail: null },
  { key: 'disk', state: 'loading', detail: null },
]

const STATE_CLASS: Record<CheckState, string> = {
  loading: styles.stateLoading,
  ok: styles.stateOk,
  error: styles.stateError,
}

const formatSize = (bytes: number): string => {
  const units = ['B', 'KB', 'MB', 'GB', 'TB']
  let value = bytes
  let unit = 0
  while (value >= 1024 && unit < units.length - 1) {
    value /= 1024
    unit += 1
  }
  return `${value >= 10 ? Math.round(value) : value.toFixed(1)} ${units[unit]}`
}

/** 设置里的「服务状态」：应用、Milvus、SiliconFlow、SQLite、磁盘空间 */
export const StatusSection = () => {
  const t = useTranslate()
  const [items, setItems] = useState<Item[]>(INITIAL)
  const [checkedAt, setCheckedAt] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  const check = useCallback(async () => {
    setBusy(true)
    setItems((current) => current.map((item) => ({ ...item, state: 'loading', detail: null })))
    const [appResult, actuatorResult] = await Promise.allSettled([
      getAppHealth(),
      getActuatorHealth(),
    ])
    const app = appResult.status === 'fulfilled' ? appResult.value : null
    const actuator = actuatorResult.status === 'fulfilled' ? actuatorResult.value : null
    const components = actuator?.components ?? {}
    const componentState = (name: string): CheckState =>
      components[name]?.status === 'UP' ? 'ok' : 'error'
    const fetchFailed: Detail | null = actuator ? null : { key: 'statusFetchFailed' }

    const milvusState = componentState('milvus')
    const siliconFlowState = componentState('siliconFlow')
    const dbState = componentState('db')
    const diskState = componentState('diskSpace')
    const dbName = components.db?.details?.database
    const free = components.diskSpace?.details?.free
    const total = components.diskSpace?.details?.total

    setItems([
      {
        key: 'application',
        state: app?.status === 'OK' ? 'ok' : 'error',
        detail: app ? { key: 'statusAppDetail' } : { key: 'statusBackendUnreachable' },
      },
      {
        key: 'milvus',
        state: milvusState,
        detail:
          milvusState === 'ok'
            ? { key: 'statusMilvusDetail' }
            : fetchFailed ?? { key: 'statusMilvusError' },
      },
      {
        key: 'siliconFlow',
        state: siliconFlowState,
        detail:
          siliconFlowState === 'ok'
            ? { key: 'statusSiliconFlowDetail' }
            : fetchFailed ?? { key: 'statusSiliconFlowError' },
      },
      {
        key: 'database',
        state: dbState,
        detail:
          dbState === 'ok'
            ? {
                key: 'statusDbDetail',
                params: { database: typeof dbName === 'string' ? dbName : 'SQLite' },
              }
            : fetchFailed ?? { key: 'statusDatabaseError' },
      },
      {
        key: 'disk',
        state: diskState,
        detail:
          diskState === 'ok' && typeof free === 'number' && typeof total === 'number'
            ? { key: 'statusDiskDetail', params: { free: formatSize(free), total: formatSize(total) } }
            : fetchFailed ?? { key: 'statusDiskError' },
      },
    ])
    setCheckedAt(new Date().toLocaleTimeString())
    setBusy(false)
  }, [])

  useEffect(() => {
    void check()
  }, [check])

  return (
    <div className={styles.statusSection}>
      <div className={styles.statusToolbar}>
        <span className={styles.statusHint}>{t('statusDescription')}</span>
        <div className={styles.statusToolbarRight}>
          {checkedAt ? (
            <span className={styles.checkedAt}>{t('statusLastChecked', { time: checkedAt })}</span>
          ) : null}
          <Button
            variant="outlined"
            size="m"
            className={styles.refreshButton}
            disabled={busy}
            onClick={() => void check()}
          >
            <IconRefreshOutline16 />
            {t('statusRefresh')}
          </Button>
        </div>
      </div>
      <div className={styles.statusList}>
        {items.map((item) => (
          <div key={item.key} className={styles.statusRow}>
            <div className={styles.statusText}>
              <div className={styles.statusTitle}>{t(TITLES[item.key])}</div>
              <div className={styles.statusDetail}>
                {item.state === 'loading'
                  ? t('statusChecking')
                  : item.detail
                    ? t(item.detail.key, item.detail.params)
                    : t('statusUnknown')}
              </div>
            </div>
            <span className={clsx(styles.statusBadge, STATE_CLASS[item.state])}>
              {t(
                item.state === 'loading'
                  ? 'statusChecking'
                  : item.state === 'ok'
                    ? 'statusOk'
                    : 'statusError'
              )}
            </span>
          </div>
        ))}
      </div>
    </div>
  )
}
