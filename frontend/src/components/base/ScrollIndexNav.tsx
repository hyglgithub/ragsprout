import clsx from 'clsx'
import { useCallback, useLayoutEffect, useRef, useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import styles from './ScrollIndexNav.module.css'

export type ScrollIndexNavItem = {
  id: string
  /** 索引项文本（单行展示，超出省略） */
  text: string
  /** 存在多个分支版本时的当前序号，如 2/2 */
  branch?: string | null
}

const ITEM_HEIGHT = 30
const LIST_PADDING = 15
const MAX_HEIGHT = 300
const BOTTOM_THRESHOLD = 40
/** 中线越过相邻条目边界后需再深入这么多像素才切换，避免边界处来回闪动 */
const SWITCH_HYSTERESIS = 8

/** 条目居中时列表应有的 scrollTop */
const centeredScrollTop = (list: HTMLDivElement, item: HTMLElement) => {
  const top = item.offsetTop - (list.clientHeight - item.offsetHeight) / 2
  return Math.max(0, Math.min(top, list.scrollHeight - list.clientHeight))
}

const isVisibleInList = (list: HTMLDivElement, item: HTMLElement) => {
  const top = item.offsetTop
  return (
    top >= list.scrollTop - 1 && top + item.offsetHeight <= list.scrollTop + list.clientHeight + 1
  )
}

/**
 * 页面右侧滚动索引（对齐 DeepSeek 对话页）：收起时是竖排刻度胶囊，悬停或键盘聚焦时向左展开条目列表。
 *
 * 高亮与列表滚动的完整规则：
 * 1. 浏览滚动：以滚动视口垂直中线所在条目为当前项（相邻条目边界留 8px 滞回，滚到底部取最后一项）。
 *    处于「居中模式」时当前项始终居中于列表，收起状态下的中间刻度因此持续高亮当前项。
 * 2. 点击跳转：页面把目标条目滚到视口中间并锁定高亮为点击项，直到用户再次滚动页面。
 *    列表不滚动，被点击的那一行原地高亮，并退出居中模式。
 * 3. 点击后的滚动：列表保持不动，高亮随页面滚动逐行移动（第二条 → 第三条 → …）；
 *    到达中间行后重新进入居中模式，之后继续滚动由中间行持续代表当前项；
 *    若当前项滚出列表可视范围则直接居中并恢复居中模式。
 * 4. 面板的展开/收起、鼠标进出都不改变列表滚动位置。
 */
export const ScrollIndexNav = ({
  items,
  scrollRef,
  targetAttribute = 'data-user-message-id',
  label,
}: {
  items: ScrollIndexNavItem[]
  scrollRef: React.RefObject<HTMLDivElement>
  /** 滚动目标元素上的属性名，属性值对应 item.id */
  targetAttribute?: string
  /** 无障碍名称，缺省为问题导航 */
  label?: string
}) => {
  const t = useTranslate()
  const [activeIndex, setActiveIndex] = useState(0)
  const [overflowing, setOverflowing] = useState(false)
  const listRef = useRef<HTMLDivElement>(null)
  const itemRefs = useRef(new Map<string, HTMLButtonElement>())
  const itemsRef = useRef(items)
  const activeIndexRef = useRef(0)
  // 点击列表项跳转后锁定为点击项，直到用户再次主动滚动页面
  const jumpLockRef = useRef<{ target: number } | null>(null)
  // 居中模式：当前项居中于列表（浏览时中间行代表当前项）。
  // 点击某一行后退出，高亮停在点击行，随滚动逐行移向中间行后再恢复。
  const anchoredRef = useRef(true)
  const count = items.length
  const height = Math.min(MAX_HEIGHT, count * ITEM_HEIGHT + LIST_PADDING * 2)
  const current = Math.min(activeIndex, Math.max(0, count - 1))

  useLayoutEffect(() => {
    itemsRef.current = items
  })

  const findTarget = useCallback(
    (id: string) =>
      scrollRef.current?.querySelector<HTMLElement>(`[${targetAttribute}="${CSS.escape(id)}"]`) ??
      null,
    [scrollRef, targetAttribute]
  )

  const findNavItem = useCallback((index: number) => {
    const navItems = itemsRef.current
    const item = navItems[Math.min(Math.max(index, 0), navItems.length - 1)]
    return item ? (itemRefs.current.get(item.id) ?? null) : null
  }, [])

  // 滚动时以滚动视口垂直中线所在条目为当前项；滚到底部时高亮最后一个条目。
  // 相邻条目在边界附近留一点滞回，避免中线停在边界上时高亮来回闪动。
  useLayoutEffect(() => {
    const scroller = scrollRef.current
    if (!scroller || count < 2) {
      return
    }
    let frame = 0
    const update = () => {
      frame = 0
      const jumpLock = jumpLockRef.current
      if (jumpLock) {
        // 跳转自身产生的滚动保持点击项高亮；滚动位置变化说明用户又开始滚动页面
        if (Math.abs(scroller.scrollTop - jumpLock.target) <= 1) {
          return
        }
        jumpLockRef.current = null
      }
      const navItems = itemsRef.current
      const rects = navItems.map((item) => findTarget(item.id)?.getBoundingClientRect() ?? null)
      const anchorY = scroller.getBoundingClientRect().top + scroller.clientHeight / 2
      let next = 0
      for (const [index, rect] of rects.entries()) {
        if (rect && rect.top <= anchorY) {
          next = index
        }
      }
      const atBottom =
        navItems.length > 0 &&
        scroller.scrollHeight - scroller.scrollTop - scroller.clientHeight < BOTTOM_THRESHOLD
      if (atBottom) {
        next = navItems.length - 1
      } else if (next !== activeIndexRef.current) {
        const currentIndex = activeIndexRef.current
        const nextRect = rects[next]
        const currentRect = rects[currentIndex]
        if (
          (next === currentIndex + 1 && nextRect && anchorY - nextRect.top < SWITCH_HYSTERESIS) ||
          (next === currentIndex - 1 &&
            currentRect &&
            currentRect.top - anchorY < SWITCH_HYSTERESIS)
        ) {
          next = currentIndex
        }
      }
      if (next !== activeIndexRef.current) {
        activeIndexRef.current = next
        setActiveIndex(next)
      }
    }
    const schedule = () => {
      if (!frame) {
        frame = requestAnimationFrame(update)
      }
    }
    update()
    scroller.addEventListener('scroll', schedule, { passive: true })
    window.addEventListener('resize', schedule)
    return () => {
      if (frame) {
        cancelAnimationFrame(frame)
      }
      scroller.removeEventListener('scroll', schedule)
      window.removeEventListener('resize', schedule)
    }
  }, [count, findTarget, scrollRef])

  // 当前项变化时在绘制前同步列表滚动（layout effect 避免先高亮到别处再跳回的闪动）：
  // - 居中模式：立即把当前项滚到中间；
  // - 非居中模式（刚点击某一行）：列表不动，高亮逐行移动，到达中间行、或当前项滚出可视范围时恢复居中。
  useLayoutEffect(() => {
    const list = listRef.current
    const item = findNavItem(activeIndexRef.current)
    if (!list || !item) {
      return
    }
    const target = centeredScrollTop(list, item)
    if (!anchoredRef.current) {
      if (Math.abs(list.scrollTop - target) <= 1) {
        anchoredRef.current = true
        return
      }
      if (isVisibleInList(list, item)) {
        return
      }
      anchoredRef.current = true
    }
    if (list.scrollTop !== target) {
      list.scrollTop = target
    }
  }, [activeIndex, findNavItem])

  // 条目数量超过可见高度时显示上下渐隐与滚动条
  useLayoutEffect(() => {
    const list = listRef.current
    if (!list) {
      return
    }
    const check = () => setOverflowing(list.scrollHeight > list.clientHeight + 1)
    check()
    const observer = new ResizeObserver(check)
    observer.observe(list)
    return () => observer.disconnect()
  }, [count, height])

  const jumpTo = (index: number) => {
    const scroller = scrollRef.current
    const item = items[index]
    const el = item ? findTarget(item.id) : null
    if (!scroller || !el) {
      return
    }
    const rect = el.getBoundingClientRect()
    const maxTop = scroller.scrollHeight - scroller.clientHeight
    // 把点击的条目滚到滚动视口中间，和浏览时的中线判定一致
    const top =
      rect.top -
      scroller.getBoundingClientRect().top +
      scroller.scrollTop +
      rect.height / 2 -
      scroller.clientHeight / 2
    scroller.scrollTo({ top: Math.max(0, Math.min(top, maxTop)), behavior: 'auto' })
    jumpLockRef.current = { target: scroller.scrollTop }
    // 保持列表原地不动：点击行已在居中位置时才继续居中模式，否则退出，等待滚动逐行移向中间行
    const list = listRef.current
    const listItem = findNavItem(index)
    anchoredRef.current =
      !list || !listItem || Math.abs(list.scrollTop - centeredScrollTop(list, listItem)) <= 1
    activeIndexRef.current = index
    setActiveIndex(index)
  }

  return (
    <nav className={styles.nav} style={{ height }} aria-label={label ?? t('questionNavLabel')}>
      <div className={styles.pill} aria-hidden="true" />
      <div className={clsx(styles.panel, overflowing && styles.panelFaded)}>
        <div ref={listRef} className={styles.list}>
          {items.map((item, index) => {
            const active = index === current
            return (
              <button
                key={item.id}
                ref={(node) => {
                  if (node) {
                    itemRefs.current.set(item.id, node)
                  } else {
                    itemRefs.current.delete(item.id)
                  }
                }}
                type="button"
                className={clsx(styles.item, active && styles.itemActive)}
                aria-current={active ? 'true' : undefined}
                onClick={() => jumpTo(index)}
              >
                {item.branch ? (
                  <span className={styles.branch} aria-hidden="true">
                    {item.branch}
                  </span>
                ) : null}
                <span className={styles.title}>{item.text}</span>
                <span className={styles.tickWrap} aria-hidden="true">
                  <span className={styles.tick} />
                </span>
              </button>
            )
          })}
        </div>
      </div>
    </nav>
  )
}
