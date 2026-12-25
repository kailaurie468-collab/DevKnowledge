import { useMemo, useCallback, useEffect } from 'react'
import { Canvas } from '@react-three/fiber'
import { OrbitControls } from '@react-three/drei'
import { useThemeStore } from '@/stores/themeStore'
import { GraphNode, GRAPH_NODE_COLORS } from './GraphNode'
import type { WikiGraphData } from '@/types/wiki'

export interface WikiGraph3DProps {
  data: WikiGraphData
  onNodeClick?: (entityId: string, pagePath?: string) => void
}

const LEGEND_ITEMS = [
  { key: 'framework', label: '框架' },
  { key: 'concept', label: '概念' },
  { key: 'api', label: 'API' },
  { key: 'tool', label: '工具' },
] as const

// 环形波浪布局算法：保持节点分布舒展不重叠
function calculateLayout(data: WikiGraphData): Map<string, [number, number, number]> {
  const positions = new Map<string, [number, number, number]>()
  const entityCount = data.entities.length
  if (entityCount === 0) return positions

  data.entities.forEach((entity, index) => {
    const angle = (index / entityCount) * Math.PI * 2
    const radius = Math.max(5.2, Math.min(18, entityCount * 0.78))
    const x = Math.cos(angle) * radius
    const z = Math.sin(angle) * radius
    const y = Math.sin(index * 1.45) * 2.1
    positions.set(entity.id, [x, y, z])
  })

  return positions
}

export function WikiGraph3D({ data, onNodeClick }: WikiGraph3DProps) {
  const theme = useThemeStore((s) => s.theme)
  const isDark = theme === 'dark'

  // 组件卸载时复位光标，防止鼠标在悬停节点时切换页签卡在 pointer
  useEffect(() => {
    return () => {
      document.body.style.cursor = 'auto'
    }
  }, [])

  const positions = useMemo(() => calculateLayout(data), [data])

  // 根据关系度计算节点半径
  const nodeSizes = useMemo(() => {
    const sizes = new Map<string, number>()
    const relationCounts = new Map<string, number>()

    data.relations.forEach((rel) => {
      relationCounts.set(rel.sourceId, (relationCounts.get(rel.sourceId) || 0) + 1)
      relationCounts.set(rel.targetId, (relationCounts.get(rel.targetId) || 0) + 1)
    })

    data.entities.forEach((entity) => {
      const count = relationCounts.get(entity.id) || 0
      sizes.set(entity.id, Math.min(0.95, 0.34 + count * 0.09))
    })

    return sizes
  }, [data])

  const handleNodeClick = useCallback(
    (entityId: string) => {
      const entity = data.entities.find((e) => e.id === entityId)
      if (entity) {
        onNodeClick?.(entityId, entity.pagePath)
      }
    },
    [data, onNodeClick]
  )

  // 构建边几何顶点缓冲
  const edgePositions = useMemo(() => {
    const positionsArray: number[] = []
    data.relations.forEach((rel) => {
      const sourcePos = positions.get(rel.sourceId)
      const targetPos = positions.get(rel.targetId)
      if (sourcePos && targetPos) {
        positionsArray.push(...sourcePos, ...targetPos)
      }
    })
    return new Float32Array(positionsArray)
  }, [data, positions])

  // 亮暗双主题画布底色与连线颜色（彻底修复白底白线隐身）
  const canvasBg = isDark ? '#161513' : '#f4f1ea'
  const edgeColor = isDark ? '#c4b08e' : '#8a6f5e'
  const edgeOpacity = isDark ? 0.42 : 0.52
  const palette = isDark ? GRAPH_NODE_COLORS.dark : GRAPH_NODE_COLORS.light
  const showPersistentLabels = data.entities.length <= 60

  return (
    <div
      className="relative w-full h-full overflow-hidden"
      style={{ backgroundColor: canvasBg }}
    >
      <Canvas
        camera={{ position: [0, 5.5, 16], fov: 56 }}
        dpr={[1, 2]}
      >
        <color attach="background" args={[canvasBg]} />
        <ambientLight intensity={isDark ? 0.65 : 0.88} />
        <directionalLight
          position={[12, 14, 10]}
          intensity={isDark ? 0.95 : 1.05}
          color={isDark ? '#fff7eb' : '#ffffff'}
        />
        <pointLight
          position={[-10, -8, -10]}
          intensity={isDark ? 0.5 : 0.45}
          color={isDark ? '#d97a5a' : '#f5ebe0'}
        />

        {/* 实体关系连线 */}
        {edgePositions.length > 0 && (
          <lineSegments key={`edges-${edgePositions.length}`}>
            <bufferGeometry>
              <bufferAttribute
                attach="attributes-position"
                args={[edgePositions, 3]}
              />
            </bufferGeometry>
            <lineBasicMaterial
              color={edgeColor}
              opacity={edgeOpacity}
              transparent
            />
          </lineSegments>
        )}

        {/* 实体节点 */}
        {data.entities.map((entity) => {
          const pos = positions.get(entity.id)
          if (!pos) return null

          return (
            <GraphNode
              key={entity.id}
              position={pos}
              name={entity.name}
              type={entity.type}
              description={entity.description}
              size={nodeSizes.get(entity.id)}
              isDark={isDark}
              showLabel={showPersistentLabels}
              onClick={() => handleNodeClick(entity.id)}
            />
          )
        })}

        <OrbitControls enableDamping dampingFactor={0.06} minDistance={4} maxDistance={40} />
      </Canvas>

      {/* 左下角图例与交互提示浮层 */}
      <div className="pointer-events-none absolute bottom-4 left-4 right-4 flex flex-wrap items-center justify-between gap-2">
        <div className="inline-flex flex-wrap items-center gap-3 px-3.5 py-2 rounded-xl bg-[var(--surface-card)]/90 backdrop-blur-sm border border-[var(--border-default)] shadow-[var(--shadow-card)] text-xs text-[var(--text-secondary)]">
          {LEGEND_ITEMS.map((item) => (
            <span key={item.key} className="inline-flex items-center gap-1.5">
              <span
                className="w-2.5 h-2.5 rounded-full shrink-0"
                style={{ backgroundColor: palette[item.key] }}
              />
              <span>{item.label}</span>
            </span>
          ))}
          <span className="text-[var(--border-strong)]">|</span>
          <span className="font-mono tabular-nums text-[var(--text-muted)]">
            {data.entities.length} 实体 · {data.relations.length} 关系
          </span>
        </div>

        <div className="px-3 py-1.5 rounded-xl bg-[var(--surface-card)]/85 backdrop-blur-sm border border-[var(--border-subtle)] text-[11px] text-[var(--text-muted)]">
          拖拽旋转 · 滚轮缩放 · 点击节点打开文档
        </div>
      </div>
    </div>
  )
}
