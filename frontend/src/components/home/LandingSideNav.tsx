import { useEffect, useState, type CSSProperties } from 'react'
import { FiCompass, FiX } from 'react-icons/fi'

export interface LandingNavItem {
  id: string
  num: string
  label: string
  /** 手绘便签倾斜角度（deg） */
  tilt: number
  /** 横向微错位偏移（px） */
  shiftX: number
  /** 边框风格交替（实线 / 虚线） */
  dashed?: boolean
  /** 装饰图钉色 */
  pinColor: string
}

export const LANDING_NAV_ITEMS: LandingNavItem[] = [
  { id: 'top', num: '01', label: '开门见山', tilt: -3.2, shiftX: -4, dashed: false, pinColor: 'var(--lp-ink)' },
  { id: 'capabilities', num: '02', label: '三大设计', tilt: 2.6, shiftX: 6, dashed: true, pinColor: 'var(--lp-dot-green)' },
  { id: 'architecture', num: '03', label: '内部链路', tilt: -2.4, shiftX: -2, dashed: false, pinColor: 'var(--lp-blue)' },
  { id: 'acp-loop', num: '04', label: '自动迭代', tilt: 3.1, shiftX: 5, dashed: true, pinColor: 'var(--lp-dot-amber)' },
  { id: 'stack', num: '05', label: '技术栈', tilt: -2.9, shiftX: -5, dashed: true, pinColor: 'var(--lp-ink)' },
  { id: 'faq', num: '06', label: '技术问答', tilt: 2.2, shiftX: 4, dashed: false, pinColor: 'var(--lp-dot-red)' },
  { id: 'start', num: '07', label: '进工作台', tilt: -1.8, shiftX: -1, dashed: true, pinColor: 'var(--lp-blue)' },
]

/**
 * 独立展示页左侧「歪七扭八」手绘便签导航栏：
 * - 宽屏（>= 1280px）常驻左侧留白区，每枚标签自带错落倾斜角度与虚实墨线，悬停自动微微扶正；
 * - 中窄屏（< 1280px）自动收纳为左侧边缘手绘小书签，点开弹出同款便签目录，绝不遮挡正文；
 * - 随滚动实时高亮当前章节，点击平滑跳转至对应板块（如「几个你可能想问的技术问题」）。
 */
export function LandingSideNav() {
  const [activeId, setActiveId] = useState<string>(LANDING_NAV_ITEMS[0].id)
  const [drawerOpen, setDrawerOpen] = useState(false)

  useEffect(() => {
    const updateActiveByScroll = () => {
      // 滚到页面最底时高亮最后一节
      if (window.innerHeight + window.scrollY >= document.documentElement.scrollHeight - 24) {
        setActiveId(LANDING_NAV_ITEMS[LANDING_NAV_ITEMS.length - 1].id)
        return
      }

      const anchorLine = Math.max(120, window.innerHeight * 0.32)
      let current = LANDING_NAV_ITEMS[0].id
      for (const item of LANDING_NAV_ITEMS) {
        const el = document.getElementById(item.id)
        if (!el) continue
        const rect = el.getBoundingClientRect()
        if (rect.top <= anchorLine) {
          current = item.id
        }
      }
      setActiveId(current)
    }

    updateActiveByScroll()
    window.addEventListener('scroll', updateActiveByScroll, { passive: true })
    window.addEventListener('resize', updateActiveByScroll, { passive: true })
    return () => {
      window.removeEventListener('scroll', updateActiveByScroll)
      window.removeEventListener('resize', updateActiveByScroll)
    }
  }, [])

  useEffect(() => {
    if (!drawerOpen) return
    const handleEsc = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setDrawerOpen(false)
    }
    window.addEventListener('keydown', handleEsc)
    return () => window.removeEventListener('keydown', handleEsc)
  }, [drawerOpen])

  const jumpToSection = (id: string) => {
    setActiveId(id)
    setDrawerOpen(false)
    const target = document.getElementById(id)
    if (!target) return
    const reducedMotion = window.matchMedia?.('(prefers-reduced-motion: reduce)')?.matches
    target.scrollIntoView({
      behavior: reducedMotion ? 'auto' : 'smooth',
      block: 'start',
    })
  }

  const renderStickers = () => (
    <div className="lp-sidenav-list">
      {LANDING_NAV_ITEMS.map((item) => {
        const isActive = activeId === item.id
        const stickerStyle = {
          '--lp-tilt': `${item.tilt}deg`,
          '--lp-shift-x': `${item.shiftX}px`,
        } as CSSProperties

        return (
          <button
            key={item.id}
            type="button"
            onClick={() => jumpToSection(item.id)}
            aria-current={isActive ? 'location' : undefined}
            data-active={isActive ? 'true' : 'false'}
            data-dashed={item.dashed ? 'true' : 'false'}
            style={stickerStyle}
            className="lp-sidenav-sticker"
          >
            <span
              className="lp-dot"
              style={{ background: isActive ? 'var(--lp-blue)' : item.pinColor }}
              aria-hidden="true"
            />
            <span className="lp-mono text-[9.5px] opacity-65 shrink-0">{item.num}</span>
            <span className="truncate">{item.label}</span>
          </button>
        )
      })}
    </div>
  )

  return (
    <>
      {/* 宽屏（>= 1280px）常驻左侧留白区的歪七扭八手绘便签栏 */}
      <nav aria-label="展示页章节导航" className="lp-sidenav-desktop">
        <div className="lp-sidenav-rail" aria-hidden="true" />
        <div className="lp-sidenav-caption lp-mono" aria-hidden="true">
          目录
        </div>
        {renderStickers()}
      </nav>

      {/* 中窄屏（< 1280px）左侧悬浮手绘小书签触发器 + 抽屉 */}
      <div className="lp-sidenav-compact">
        <button
          type="button"
          onClick={() => setDrawerOpen((prev) => !prev)}
          aria-expanded={drawerOpen}
          aria-label={drawerOpen ? '收起页面目录' : '展开页面目录'}
          className="lp-sidenav-bookmark"
        >
          {drawerOpen ? (
            <FiX className="w-3.5 h-3.5 shrink-0" aria-hidden="true" />
          ) : (
            <FiCompass className="w-3.5 h-3.5 shrink-0 text-[var(--lp-blue)]" aria-hidden="true" />
          )}
          <span className="text-[11.5px] font-medium">目录</span>
        </button>

        {drawerOpen && (
          <>
            <div
              className="fixed inset-0 z-30 bg-black/15 dark:bg-black/35"
              onClick={() => setDrawerOpen(false)}
              aria-hidden="true"
            />
            <nav
              aria-label="展示页章节快捷目录"
              className="lp-sidenav-popover animate-editorial-in"
            >
              <div className="flex items-center justify-between pb-2 mb-2 border-b border-dashed border-[var(--lp-line-strong)]">
                <span className="lp-mono text-[10.5px] text-[var(--lp-muted)]">跳到哪一段</span>
                <button
                  type="button"
                  onClick={() => setDrawerOpen(false)}
                  aria-label="关闭目录"
                  className="p-0.5 text-[var(--lp-muted)] hover:text-[var(--lp-ink)] cursor-pointer"
                >
                  <FiX className="w-3.5 h-3.5" />
                </button>
              </div>
              {renderStickers()}
            </nav>
          </>
        )}
      </div>
    </>
  )
}
