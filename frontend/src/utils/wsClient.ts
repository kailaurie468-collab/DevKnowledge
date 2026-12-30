import {
  communicationApi,
  type SupportChatMessage,
  type UserEnvelope,
  type WsTicketResponse,
} from '@/api/communication'

export interface WsConnectedPayload {
  userId: string
  admin: boolean
  heartbeatIntervalSeconds?: number
}

export interface WsChatMessagePayload {
  threadId: string
  userId: string
  userEmail?: string
  userDisplayName?: string
  message: SupportChatMessage
  lastMessagePreview?: string
  lastMessageAt?: string
  userUnreadCount?: number
  adminUnreadCount?: number
}

export interface WsChatReadPayload {
  threadId: string
  userId: string
  readBy: 'USER' | 'ADMIN' | string
  readAt?: string
  userUnreadCount?: number
  adminUnreadCount?: number
}

export interface WsInboxNewPayload {
  envelope: UserEnvelope
}

export interface WsEventPayloadMap {
  connected: WsConnectedPayload
  pong: Record<string, never>
  'chat.message': WsChatMessagePayload
  'chat.read': WsChatReadPayload
  'inbox.new': WsInboxNewPayload
}

export type WsEventType = keyof WsEventPayloadMap

type EventListener<K extends WsEventType> = (payload: WsEventPayloadMap[K]) => void
type StatusListener = (connected: boolean) => void
type ReconnectSyncListener = () => void

export interface WsClientOptions {
  /** 票据获取函数（默认调用 /api/ws/ticket） */
  ticketFetcher?: () => Promise<WsTicketResponse>
  /** WebSocket 工厂（便于单元测试注入 Mock） */
  wsFactory?: (url: string) => WebSocket
  /** 心跳间隔毫秒（默认 25s，兼容 Cloudflare Tunnel 100s 空闲断连保护） */
  heartbeatIntervalMs?: number
  /** 换取 WS Ticket 请求超时毫秒（默认 15s，防 connecting 死锁） */
  ticketTimeoutMs?: number
  /** 指数退避序列毫秒 */
  backoffDelaysMs?: number[]
  /** 判断当前是否仍持有本地登录凭证 */
  hasAuthToken?: () => boolean
}

const DEFAULT_HEARTBEAT_MS = 25_000
const DEFAULT_TICKET_TIMEOUT_MS = 15_000
const DEFAULT_BACKOFF_DELAYS = [1_000, 2_000, 5_000, 15_000, 30_000]

function defaultHasAuthToken(): boolean {
  if (typeof window === 'undefined') return false
  return Boolean(
    localStorage.getItem('accessToken') ||
      sessionStorage.getItem('accessToken') ||
      localStorage.getItem('refreshToken') ||
      sessionStorage.getItem('refreshToken')
  )
}

function buildWsConnectUrl(ticket: string): string {
  const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:'
  return `${protocol}//${window.location.host}/api/ws/connect?ticket=${encodeURIComponent(ticket)}`
}

/**
 * 单例抗断连 WebSocket 客户端：
 * - 建连前先通过 Bearer JWT 换取 30s 一次性 Ticket，再连 /api/ws/connect?ticket=...；
 * - 每 25s 发送应用层 JSON ping 帧保活；
 * - 断连后按 1s -> 2s -> 5s -> 15s -> 30s 指数退避重连，并在重连成功后触发 REST 补拉回调。
 */
export class RealtimeWsClient {
  private readonly ticketFetcher: () => Promise<WsTicketResponse>
  private readonly wsFactory: (url: string) => WebSocket
  private readonly heartbeatIntervalMs: number
  private readonly ticketTimeoutMs: number
  private readonly backoffDelaysMs: number[]
  private readonly hasAuthToken: () => boolean

  private socket: WebSocket | null = null
  private connected = false
  private connecting = false
  private shouldStayConnected = false
  private hasConnectedOnce = false
  /** 上次被服务端以 4001 拒绝后，必须等待真正收到服务端 connected 确认帧才重置退避与触发重连补拉，防 1s 死循环风暴 */
  private requireServerConnectedAck = false
  private reconnectAttempt = 0
  private connectionGeneration = 0
  private lastPongAt = 0
  private missedPongs = 0

  private heartbeatTimer: ReturnType<typeof setInterval> | null = null
  private reconnectTimer: ReturnType<typeof setTimeout> | null = null

  private readonly eventListeners = new Map<WsEventType, Set<EventListener<WsEventType>>>()
  private readonly statusListeners = new Set<StatusListener>()
  private readonly reconnectListeners = new Set<ReconnectSyncListener>()

  constructor(options: WsClientOptions = {}) {
    this.ticketFetcher = options.ticketFetcher ?? (() => communicationApi.issueWsTicket())
    this.wsFactory = options.wsFactory ?? ((url: string) => new WebSocket(url))
    this.heartbeatIntervalMs = options.heartbeatIntervalMs ?? DEFAULT_HEARTBEAT_MS
    this.ticketTimeoutMs = options.ticketTimeoutMs ?? DEFAULT_TICKET_TIMEOUT_MS
    this.backoffDelaysMs = options.backoffDelaysMs ?? DEFAULT_BACKOFF_DELAYS
    this.hasAuthToken = options.hasAuthToken ?? defaultHasAuthToken
  }

  isConnected(): boolean {
    return this.connected
  }

  connect(): void {
    if (typeof window === 'undefined') return
    this.shouldStayConnected = true
    if (this.connected || this.connecting) return
    if (this.socket && (this.socket.readyState === WebSocket.OPEN || this.socket.readyState === WebSocket.CONNECTING)) {
      return
    }
    this.clearReconnectTimer()
    void this.openConnection()
  }

  disconnect(): void {
    this.shouldStayConnected = false
    this.connecting = false
    this.hasConnectedOnce = false
    this.requireServerConnectedAck = false
    this.reconnectAttempt = 0
    this.lastPongAt = 0
    this.missedPongs = 0
    this.connectionGeneration += 1
    this.clearHeartbeatTimer()
    this.clearReconnectTimer()

    if (this.socket) {
      const target = this.socket
      this.socket = null
      target.onopen = null
      target.onmessage = null
      target.onerror = null
      target.onclose = null
      try {
        if (target.readyState === WebSocket.OPEN || target.readyState === WebSocket.CONNECTING) {
          target.close(1000, 'Client disconnect')
        }
      } catch {
        // 忽略关闭异常
      }
    }
    this.setConnected(false)
  }

  on<K extends WsEventType>(type: K, listener: EventListener<K>): () => void {
    let bucket = this.eventListeners.get(type)
    if (!bucket) {
      bucket = new Set()
      this.eventListeners.set(type, bucket)
    }
    bucket.add(listener as EventListener<WsEventType>)
    return () => {
      bucket?.delete(listener as EventListener<WsEventType>)
    }
  }

  onStatusChange(listener: StatusListener): () => void {
    this.statusListeners.add(listener)
    return () => {
      this.statusListeners.delete(listener)
    }
  }

  onReconnect(listener: ReconnectSyncListener): () => void {
    this.reconnectListeners.add(listener)
    return () => {
      this.reconnectListeners.delete(listener)
    }
  }

  private async openConnection(): Promise<void> {
    if (!this.shouldStayConnected || !this.hasAuthToken()) {
      this.connecting = false
      return
    }
    const gen = ++this.connectionGeneration
    this.connecting = true

    let ticketRes: WsTicketResponse
    let ticketTimer: ReturnType<typeof setTimeout> | null = null
    try {
      ticketRes = await Promise.race([
        this.ticketFetcher(),
        new Promise<never>((_, reject) => {
          ticketTimer = setTimeout(() => {
            reject(new Error('WebSocket ticket request timed out'))
          }, this.ticketTimeoutMs)
        }),
      ])
    } catch {
      if (gen !== this.connectionGeneration) return
      this.connecting = false
      this.setConnected(false)
      this.scheduleReconnect()
      return
    } finally {
      if (ticketTimer !== null) {
        clearTimeout(ticketTimer)
      }
    }

    if (gen !== this.connectionGeneration || !this.shouldStayConnected) {
      this.connecting = false
      return
    }
    if (!ticketRes?.ticket) {
      this.connecting = false
      this.scheduleReconnect()
      return
    }

    let ws: WebSocket
    try {
      ws = this.wsFactory(buildWsConnectUrl(ticketRes.ticket))
    } catch {
      this.connecting = false
      this.scheduleReconnect()
      return
    }

    this.socket = ws

    ws.onopen = () => {
      if (gen !== this.connectionGeneration || this.socket !== ws) return
      this.connecting = false
      // 若上次连接被服务端以 4001 拒绝，必须等到服务端明确下发 connected 帧才置在线并重置退避，防止 1s 刷屏死循环
      if (this.requireServerConnectedAck) {
        return
      }
      this.markConnectionReady(ws)
    }

    ws.onmessage = (event: MessageEvent) => {
      if (gen !== this.connectionGeneration || this.socket !== ws) return
      if (typeof event.data !== 'string' || !event.data) return
      try {
        const parsed = JSON.parse(event.data) as {
          type?: string
          payload?: unknown
        }
        if (parsed && typeof parsed.type === 'string') {
          if (parsed.type === 'pong') {
            this.lastPongAt = Date.now()
            this.missedPongs = 0
          }
          if (parsed.type === 'connected') {
            this.requireServerConnectedAck = false
            if (!this.connected) {
              this.markConnectionReady(ws)
            }
          }
          this.dispatchEvent(parsed.type as WsEventType, parsed.payload)
        }
      } catch {
        // 忽略无法解析的非 JSON 帧
      }
    }

    ws.onerror = () => {
      // 错误后浏览器必然触发 onclose，统一在 onclose 处理清理与退避重连
    }

    ws.onclose = (event: CloseEvent) => {
      if (gen !== this.connectionGeneration) return
      this.clearHeartbeatTimer()
      if (this.socket === ws) {
        this.socket = null
      }
      this.connecting = false
      this.setConnected(false)

      if (!this.shouldStayConnected) return
      if (event.code === 4001) {
        if (!this.hasAuthToken()) {
          this.shouldStayConnected = false
          return
        }
        // 服务端明确拒绝（如代理或票据异常），进入确认帧门控并严格走指数退避
        this.requireServerConnectedAck = true
      }
      this.scheduleReconnect()
    }
  }

  private markConnectionReady(ws: WebSocket): void {
    const isReconnect = this.hasConnectedOnce
    this.hasConnectedOnce = true
    this.reconnectAttempt = 0
    this.lastPongAt = Date.now()
    this.missedPongs = 0
    this.setConnected(true)
    this.startHeartbeat(ws)
    if (isReconnect) {
      this.emitReconnectSync()
    }
  }

  private startHeartbeat(ws: WebSocket): void {
    this.clearHeartbeatTimer()
    this.heartbeatTimer = setInterval(() => {
      if (this.socket !== ws || ws.readyState !== WebSocket.OPEN) {
        this.clearHeartbeatTimer()
        return
      }
      // 连续 2 个心跳周期未收到 pong 视为僵尸半开连接，主动断开并触发退避重连
      const pongElapsed = this.lastPongAt > 0 ? Date.now() - this.lastPongAt : 0
      if (
        this.missedPongs >= 2 ||
        (this.missedPongs >= 1 && pongElapsed >= this.heartbeatIntervalMs * 2)
      ) {
        this.handleHeartbeatTimeout(ws)
        return
      }
      this.missedPongs += 1
      try {
        ws.send(JSON.stringify({ type: 'ping' }))
      } catch {
        // 发送失败交给 onclose 退避重连
      }
    }, this.heartbeatIntervalMs)
  }

  private handleHeartbeatTimeout(ws: WebSocket): void {
    this.clearHeartbeatTimer()
    if (this.socket === ws) {
      this.socket = null
    }
    ws.onopen = null
    ws.onmessage = null
    ws.onerror = null
    ws.onclose = null
    this.connecting = false
    this.setConnected(false)
    try {
      if (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING) {
        ws.close(4000, 'Heartbeat pong timeout')
      }
    } catch {
      // 忽略关闭异常
    }
    if (this.shouldStayConnected) {
      this.scheduleReconnect()
    }
  }

  private scheduleReconnect(): void {
    if (!this.shouldStayConnected || !this.hasAuthToken()) return
    this.clearReconnectTimer()
    const index = Math.min(this.reconnectAttempt, this.backoffDelaysMs.length - 1)
    const delay = this.backoffDelaysMs[index] ?? 30_000
    this.reconnectAttempt += 1
    this.reconnectTimer = setTimeout(() => {
      this.reconnectTimer = null
      if (this.shouldStayConnected && !this.connected && !this.connecting) {
        void this.openConnection()
      }
    }, delay)
  }

  private clearHeartbeatTimer(): void {
    if (this.heartbeatTimer !== null) {
      clearInterval(this.heartbeatTimer)
      this.heartbeatTimer = null
    }
  }

  private clearReconnectTimer(): void {
    if (this.reconnectTimer !== null) {
      clearTimeout(this.reconnectTimer)
      this.reconnectTimer = null
    }
  }

  private setConnected(next: boolean): void {
    if (this.connected === next) return
    this.connected = next
    this.statusListeners.forEach((listener) => {
      try {
        listener(next)
      } catch {
        // 避免单个监听异常阻断状态广播
      }
    })
  }

  private emitReconnectSync(): void {
    this.reconnectListeners.forEach((listener) => {
      try {
        listener()
      } catch {
        // 忽略回调异常
      }
    })
  }

  private dispatchEvent(type: WsEventType, payload: unknown): void {
    const bucket = this.eventListeners.get(type)
    if (!bucket || bucket.size === 0) return
    bucket.forEach((listener) => {
      try {
        listener(payload as never)
      } catch {
        // 避免单个业务监听器异常影响其他监听者
      }
    })
  }
}

export const wsClient = new RealtimeWsClient()
