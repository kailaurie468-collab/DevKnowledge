import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import tailwindcss from '@tailwindcss/vite'

export default defineConfig({
  plugins: [react(), tailwindcss()],
  resolve: {
    alias: {
      '@': '/src',
    },
  },
  build: {
    rollupOptions: {
      output: {
        // 将 Vite preload-helper、CommonJS 助手与 React 运行时独立于 sandpack 之外，
        // 确保仅 SandpackPreview 懒加载时才下载 sandpack chunk（严禁添加 COOP/COEP 头，零影响 Three.js 与首页首屏体积）
        manualChunks(id) {
          if (
            id.includes('vite/preload-helper') ||
            id.includes('commonjsHelpers') ||
            id.includes('/node_modules/react/') ||
            id.includes('/node_modules/react-dom/') ||
            id.includes('/node_modules/scheduler/')
          ) {
            return 'react-vendor'
          }
          if (id.includes('/node_modules/@codesandbox/sandpack')) {
            return 'sandpack'
          }
        },
      },
    },
  },
  server: {
    port: 5173,
    proxy: {
      '/api': {
        target: 'http://localhost:8080',
        changeOrigin: true,
        ws: true,
        // 禁用代理超时与 SSE 压缩缓冲，防止长思考/多轮流式输出被 Vite 开发代理静默中断或攒包卡死
        timeout: 0,
        proxyTimeout: 0,
        configure: (proxy) => {
          proxy.on('proxyReq', (proxyReq, req) => {
            const accept = String(req.headers.accept || '')
            const url = req.url || ''
            if (
              accept.includes('text/event-stream') ||
              url.includes('/messages') ||
              url.includes('/generate')
            ) {
              proxyReq.setHeader('Accept-Encoding', 'identity')
            }
          })
          proxy.on('proxyRes', (proxyRes) => {
            const contentType = String(proxyRes.headers['content-type'] || '')
            if (contentType.includes('text/event-stream')) {
              proxyRes.headers['cache-control'] = 'no-cache'
              proxyRes.headers['x-accel-buffering'] = 'no'
            }
          })
        },
      },
    },
  },
})
