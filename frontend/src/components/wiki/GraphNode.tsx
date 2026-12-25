import { useMemo, useRef, useState } from 'react'
import { useFrame } from '@react-three/fiber'
import { Html } from '@react-three/drei'
import * as THREE from 'three'

export interface GraphNodeProps {
  position: [number, number, number]
  name: string
  type: string
  description?: string
  size?: number
  isDark: boolean
  showLabel?: boolean
  onClick?: () => void
}

/** 温暖克制双主题节点配色（亮色沉稳清晰，暗色温润柔和） */
export const GRAPH_NODE_COLORS: Record<'light' | 'dark', Record<string, string>> = {
  light: {
    framework: '#4f6478', // 克制蓝灰
    concept: '#4d7052',   // 鼠尾草绿
    api: '#c06040',       // 赤陶暖棕
    tool: '#a16207',      // 暖琥珀
    default: '#6b675f',   // 暖石灰
  },
  dark: {
    framework: '#89a3bb',
    concept: '#86ad8b',
    api: '#d97a5a',
    tool: '#d4a353',
    default: '#aca79c',
  },
}

const TYPE_LABELS: Record<string, string> = {
  framework: '框架',
  concept: '概念',
  api: 'API',
  tool: '工具',
}

export function GraphNode({
  position,
  name,
  type,
  description,
  size = 0.5,
  isDark,
  showLabel = true,
  onClick,
}: GraphNodeProps) {
  const meshRef = useRef<THREE.Mesh>(null)
  const [hovered, setHovered] = useState(false)
  const scaleTarget = useMemo(() => new THREE.Vector3(1, 1, 1), [])

  const palette = isDark ? GRAPH_NODE_COLORS.dark : GRAPH_NODE_COLORS.light
  const color = palette[type] || palette.default
  const typeLabel = TYPE_LABELS[type] || type

  // 轻柔悬浮与自转（复用 Vector3 避免逐帧分配）
  useFrame(() => {
    if (!meshRef.current) return
    meshRef.current.rotation.y += hovered ? 0.016 : 0.006
    const target = hovered ? 1.28 : 1
    scaleTarget.set(target, target, target)
    meshRef.current.scale.lerp(scaleTarget, 0.12)
  })

  return (
    <group position={position}>
      <mesh
        ref={meshRef}
        onPointerOver={(e) => {
          e.stopPropagation()
          setHovered(true)
          document.body.style.cursor = 'pointer'
        }}
        onPointerOut={() => {
          setHovered(false)
          document.body.style.cursor = 'auto'
        }}
        onClick={(e) => {
          e.stopPropagation()
          onClick?.()
        }}
      >
        <icosahedronGeometry args={[size, 1]} />
        <meshStandardMaterial
          color={color}
          emissive={hovered ? color : isDark ? '#1a1917' : '#2a241f'}
          emissiveIntensity={hovered ? 0.45 : isDark ? 0.14 : 0.06}
          roughness={isDark ? 0.35 : 0.48}
          metalness={isDark ? 0.32 : 0.18}
        />
      </mesh>

      {/* 常驻精简标签（亮色用深炭黑清晰可读，暗色用暖白） */}
      {showLabel && !hovered && (
        <Html
          center
          distanceFactor={14}
          position={[0, -(size + 0.38), 0]}
          style={{ pointerEvents: 'none' }}
        >
          <div
            style={{
              background: isDark ? 'rgba(34, 32, 29, 0.84)' : 'rgba(255, 255, 255, 0.9)',
              color: isDark ? '#ece9e1' : '#1f1e1b',
              border: `1px solid ${isDark ? '#3a362f' : '#e0dcd1'}`,
              boxShadow: isDark
                ? '0 2px 8px rgba(0, 0, 0, 0.35)'
                : '0 2px 6px rgba(31, 30, 27, 0.08)',
            }}
            className="px-2 py-0.5 rounded-md text-[11px] font-medium whitespace-nowrap select-none max-w-[140px] truncate"
          >
            {name}
          </div>
        </Html>
      )}

      {/* 悬停详细浮卡 */}
      {hovered && (
        <Html
          center
          distanceFactor={11}
          position={[0, size + 0.65, 0]}
          style={{ pointerEvents: 'none' }}
        >
          <div
            style={{
              background: isDark ? 'rgba(38, 36, 32, 0.96)' : 'rgba(255, 255, 255, 0.98)',
              color: isDark ? '#ece9e1' : '#1f1e1b',
              border: `1px solid ${isDark ? '#4a463e' : '#d3cec0'}`,
              boxShadow: isDark
                ? '0 10px 26px rgba(0, 0, 0, 0.5)'
                : '0 8px 22px rgba(31, 30, 27, 0.12)',
            }}
            className="px-3 py-2 rounded-xl whitespace-nowrap select-none min-w-[140px] max-w-[240px]"
          >
            <div className="flex items-center justify-between gap-2">
              <span className="font-semibold text-[13px] truncate">{name}</span>
              <span
                style={{
                  color,
                  background: isDark ? 'rgba(255,255,255,0.06)' : 'rgba(31,30,27,0.05)',
                }}
                className="text-[10px] font-medium px-1.5 py-0.5 rounded shrink-0"
              >
                {typeLabel}
              </span>
            </div>
            {description && (
              <div
                style={{ color: isDark ? '#aca79c' : '#5c5951' }}
                className="text-[11px] mt-1 whitespace-normal line-clamp-2 leading-relaxed"
              >
                {description}
              </div>
            )}
            <div
              style={{ color: isDark ? '#d97a5a' : '#c06040' }}
              className="text-[10px] mt-1.5 font-medium"
            >
              点击打开对应 Wiki 页面 →
            </div>
          </div>
        </Html>
      )}
    </group>
  )
}
