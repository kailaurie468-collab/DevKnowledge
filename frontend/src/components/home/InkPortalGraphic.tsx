import { useId, useState } from 'react'

/** 顶栏、Footer 与 Closing CTA 复用的手绘墨线迷你传送门图标 */
export function InkPortalMark({ size = 26, className = '' }: { size?: number; className?: string }) {
  const filterId = useId().replace(/:/g, '')
  const showWobble = size >= 40

  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 56 56"
      fill="none"
      className={className}
      aria-hidden="true"
    >
      {showWobble && (
        <defs>
          <filter id={`lp-mark-${filterId}`} x="-12%" y="-12%" width="124%" height="124%">
            <feTurbulence
              type="fractalNoise"
              baseFrequency="0.045"
              numOctaves="2"
              seed="4"
              result="noise"
            />
            <feDisplacementMap in="SourceGraphic" in2="noise" scale="1.8" />
          </filter>
        </defs>
      )}
      <g filter={showWobble ? `url(#lp-mark-${filterId})` : undefined}>
        {/* 门洞内科技蓝微光 */}
        <path
          d="M16 46V24C16 16.5 21.4 11 28 11C34.6 11 40 16.5 40 24V46H16Z"
          fill="var(--lp-blue)"
          fillOpacity={showWobble ? '0.92' : '0.88'}
        />
        {/* 内部微缩斜向微光线 */}
        <path
          d="M23 19L23 39M28 15L28 42M33 21L33 38"
          stroke="#ffffff"
          strokeOpacity="0.45"
          strokeWidth="1.6"
          strokeLinecap="round"
        />
        {/* 微推开的墨线门扉 */}
        <path
          d="M16 46V24C16 17 20.5 11.8 26.5 11.1L23.5 47.8L16 46Z"
          fill="var(--lp-paper)"
          stroke="var(--lp-ink)"
          strokeWidth="2.8"
          strokeLinejoin="round"
        />
        {/* 外拱框 */}
        <path
          d="M11 46V23.5C11 13.6 18.6 6 28 6C37.4 6 45 13.6 45 23.5V46"
          stroke="var(--lp-ink)"
          strokeWidth="3.2"
          strokeLinecap="round"
        />
        {/* 门槛底线 */}
        <path
          d="M7 46H49"
          stroke="var(--lp-ink)"
          strokeWidth="3"
          strokeLinecap="round"
        />
        {showWobble && (
          <path
            d="M13 50H43"
            stroke="var(--lp-ink)"
            strokeOpacity="0.35"
            strokeWidth="1.8"
            strokeLinecap="round"
          />
        )}
      </g>
    </svg>
  )
}

const RAIN_COLUMNS = [
  {
    text: 'ROUTER · BM25 · PGVECTOR · WIKI · REACT · EVAL · ',
    duration: '14s',
    delay: '-2s',
  },
  {
    text: 'JIEBA · RRF · RERANK · SSE · BYOK · JTOKKIT · ',
    duration: '11.5s',
    delay: '-5.5s',
  },
  {
    text: 'HIT@5 · KAPPA · MONO · FLUX · SKILL · GRAPH · ',
    duration: '15.5s',
    delay: '-3.2s',
  },
]

/**
 * Hero 核心原创手绘墨水交互 SVG：DevKnowledge 知识实验传送门
 * 使用 feTurbulence + feDisplacementMap 营造真实钢笔手绘抖动线条，
 * 悬停或点击（及键盘 Enter/Space）丝滑推开 3D 门扉，露出蓝光与等宽技术字符雨。
 */
export function HeroInkPortal() {
  const filterId = useId().replace(/:/g, '')
  const [hovered, setHovered] = useState(false)
  const [pinnedOpen, setPinnedOpen] = useState(false)

  const isOpen = pinnedOpen || hovered

  const toggleOpen = () => {
    setPinnedOpen((prev) => !prev)
  }

  return (
    <div className="flex flex-col items-center gap-3">
      <button
        type="button"
        onClick={toggleOpen}
        onPointerEnter={(e) => {
          if (e.pointerType === 'mouse') setHovered(true)
        }}
        onPointerLeave={(e) => {
          if (e.pointerType === 'mouse') setHovered(false)
        }}
        aria-expanded={isOpen}
        aria-label={isOpen ? '合上 DevKnowledge 知识实验传送门' : '推开 DevKnowledge 知识实验传送门'}
        className={`lp-portal-trigger${isOpen ? ' is-open' : ''}`}
      >
        {/* 底层：手绘墨线门廊框架与批注细节 */}
        <svg
          viewBox="0 0 400 340"
          fill="none"
          className="absolute inset-0 w-full h-full pointer-events-none"
          aria-hidden="true"
        >
          <defs>
            <filter id={`lp-wobble-${filterId}`} x="-10%" y="-10%" width="120%" height="120%">
              <feTurbulence
                type="fractalNoise"
                baseFrequency="0.032"
                numOctaves="2"
                seed="7"
                result="noise"
              />
              <feDisplacementMap
                in="SourceGraphic"
                in2="noise"
                scale="3.5"
                xChannelSelector="R"
                yChannelSelector="G"
              />
            </filter>
          </defs>

          <g filter={`url(#lp-wobble-${filterId})`}>
            {/* 柔和地面椭圆墨影 */}
            <ellipse
              cx="200"
              cy="284"
              rx="142"
              ry="14"
              fill="var(--lp-subtle)"
              stroke="var(--lp-line-strong)"
              strokeWidth="1.2"
              strokeDasharray="4 4"
            />

            {/* 外侧拱廊墙体与砖石排线 */}
            <path
              d="M98 266V134C98 76 144 30 200 30C256 30 302 76 302 134V266"
              stroke="var(--lp-ink)"
              strokeWidth="2.8"
              strokeLinecap="round"
              strokeLinejoin="round"
            />
            <path
              d="M114 266V135C114 85 152.5 46 200 46C247.5 46 286 85 286 135V266"
              stroke="var(--lp-ink)"
              strokeWidth="1.8"
              strokeLinecap="round"
              strokeOpacity="0.65"
            />

            {/* 拱券径向分割线（经典钢笔建筑草图感） */}
            <path
              d="M126 92L112 83M156 54L148 40M200 45V30M244 54L252 40M274 92L288 83"
              stroke="var(--lp-ink)"
              strokeWidth="1.6"
              strokeLinecap="round"
              strokeOpacity="0.55"
            />

            {/* 门框左右细密排线阴影 */}
            <path
              d="M104 166L112 162M104 182L112 178M104 198L112 194M104 214L112 210M104 230L112 226M104 246L112 242"
              stroke="var(--lp-ink)"
              strokeWidth="1.2"
              strokeOpacity="0.4"
              strokeLinecap="round"
            />
            <path
              d="M288 166L296 162M288 182L296 178M288 198L296 194M288 214L296 210M288 230L296 226M288 246L296 242"
              stroke="var(--lp-ink)"
              strokeWidth="1.2"
              strokeOpacity="0.4"
              strokeLinecap="round"
            />

            {/* 门槛双层台阶 */}
            <path
              d="M78 266H322L334 278H66L78 266Z"
              fill="var(--lp-card)"
              stroke="var(--lp-ink)"
              strokeWidth="2.3"
              strokeLinejoin="round"
            />
            <path
              d="M58 278H342L350 289H50L58 278Z"
              fill="var(--lp-paper)"
              stroke="var(--lp-ink)"
              strokeWidth="2"
              strokeLinejoin="round"
            />

            {/* 门洞内框基准线 */}
            <path
              d="M130 266V134C130 95.3 161.3 64 200 64C238.7 64 270 95.3 270 134V266"
              stroke="var(--lp-ink)"
              strokeWidth="2.4"
              strokeLinecap="round"
            />

            {/* 左侧手绘星芒与小注记 */}
            <path
              d="M64 102L67 110L75 113L67 116L64 124L61 116L53 113L61 110Z"
              stroke="var(--lp-blue)"
              strokeWidth="1.5"
              strokeLinejoin="round"
              fill="var(--lp-blue-soft)"
            />
            <path
              d="M52 194C48 174 54 150 76 138"
              stroke="var(--lp-line-strong)"
              strokeWidth="1.5"
              strokeDasharray="4 4"
              strokeLinecap="round"
            />

            {/* 右侧手绘轨迹与小星点 */}
            <path
              d="M342 96C354 126 350 176 322 204"
              stroke="var(--lp-line-strong)"
              strokeWidth="1.5"
              strokeDasharray="4 4"
              strokeLinecap="round"
            />
            <circle cx="338" cy="84" r="4.5" stroke="var(--lp-ink)" strokeWidth="1.6" fill="var(--lp-paper)" />
            <path
              d="M346 218L348 224L354 226L348 228L346 234L344 228L338 226L344 224Z"
              stroke="var(--lp-ink)"
              strokeWidth="1.4"
              strokeLinejoin="round"
              strokeOpacity="0.65"
            />
            {/* 拱顶小菱形 */}
            <path
              d="M200 10L205 17L200 24L195 17Z"
              fill={isOpen ? 'var(--lp-blue)' : 'var(--lp-paper)'}
              stroke={isOpen ? 'var(--lp-blue)' : 'var(--lp-ink)'}
              strokeWidth="1.7"
              strokeLinejoin="round"
            />
          </g>

          {/* 清晰无抖动的手写感标注文字（保证字迹锐利） */}
          <text
            x="44"
            y="214"
            fill="var(--lp-muted)"
            fontSize="10"
            fontFamily="var(--lp-font-mono)"
            letterSpacing="0.06em"
          >
            PG16
          </text>
          <text
            x="324"
            y="162"
            fill="var(--lp-muted)"
            fontSize="10"
            fontFamily="var(--lp-font-mono)"
            letterSpacing="0.06em"
          >
            REACT
          </text>
          <text
            x="200"
            y="318"
            textAnchor="middle"
            fill="var(--lp-muted)"
            fontSize="10.5"
            fontFamily="var(--lp-font-mono)"
            letterSpacing="0.08em"
          >
            {isOpen ? 'PORTAL OPEN · LAB LIVE' : 'FIG. 01 — KNOWLEDGE PORTAL'}
          </text>
        </svg>

        {/* 门洞内景：科技蓝透视空间 + 字符雨 + 3D 推开门扉 */}
        <div className="lp-portal-aperture" aria-hidden="true">
          <div className="lp-portal-glow" />

          {/* 垂直流动技术字符雨 */}
          <div className="lp-portal-rain">
            {RAIN_COLUMNS.map((col, idx) => (
              <div
                key={idx}
                className="lp-rain-col"
                style={
                  {
                    '--rain-duration': col.duration,
                    '--rain-delay': col.delay,
                  } as React.CSSProperties
                }
              >
                <span>{col.text}</span>
                <span>{col.text}</span>
              </div>
            ))}
          </div>

          {/* 门内底部透视地板线 */}
          <svg
            viewBox="0 0 140 60"
            fill="none"
            className="absolute inset-x-0 bottom-0 w-full pointer-events-none"
          >
            <path
              d="M0 58L42 18H98L140 58M22 38H118M12 49H128M70 18V58"
              stroke="rgba(255,255,255,0.4)"
              strokeWidth="1.2"
            />
          </svg>

          {/* 3D 推开门扉 */}
          <div className="lp-portal-door">
            <span className="lp-mono text-[9px] tracking-[0.14em] text-[var(--lp-muted)]">
              LAB 01
            </span>
            <div className="lp-door-panel-line">
              <span className="lp-serif text-[20px] font-medium text-[var(--lp-ink)] leading-none">
                D
              </span>
              <span className="lp-mono text-[8px] tracking-[0.12em] text-[var(--lp-muted)]">
                OPEN
              </span>
            </div>
            <span className="lp-mono text-[8px] tracking-[0.12em] text-[var(--lp-muted)]">
              v24
            </span>
            <span className="lp-door-knob" />
          </div>
        </div>
      </button>

      <p className="lp-mono text-[11.5px] text-[var(--lp-muted)] tracking-[0.04em] text-center">
        {isOpen
          ? '门已推开 — 点击可合上 · 按下下方按钮直接进场'
          : '悬停或点击推开实验门 · 支持 Enter / Space'}
      </p>
    </div>
  )
}
