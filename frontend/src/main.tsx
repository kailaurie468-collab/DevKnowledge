import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { installVitePreloadErrorHandler } from '@/utils/lazyWithRetry'
import App from './App'
import './index.css'

installVitePreloadErrorHandler()

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <App />
  </StrictMode>,
)
