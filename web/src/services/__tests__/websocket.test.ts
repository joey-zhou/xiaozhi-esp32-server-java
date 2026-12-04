import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

class FakeWebSocket {
  static instances: FakeWebSocket[] = []
  static readonly CONNECTING = 0
  static readonly OPEN = 1
  static readonly CLOSING = 2
  static readonly CLOSED = 3

  readyState = FakeWebSocket.CONNECTING
  binaryType = 'blob'
  onopen: (() => void) | null = null
  onclose: ((event: { wasClean: boolean; code: number; reason: string }) => void) | null = null
  onerror: (() => void) | null = null
  onmessage: ((event: { data: unknown }) => void) | null = null
  send = vi.fn()
  close = vi.fn(() => {
    this.readyState = FakeWebSocket.CLOSED
  })

  constructor(public url: string) {
    FakeWebSocket.instances.push(this)
  }

  static get last() {
    return FakeWebSocket.instances[FakeWebSocket.instances.length - 1]!
  }

  emitOpen() {
    this.readyState = FakeWebSocket.OPEN
    this.onopen?.()
  }

  emitError() {
    this.onerror?.()
  }

  emitMessage(data: unknown) {
    this.onmessage?.({ data })
  }

  emitDrop() {
    this.readyState = FakeWebSocket.CLOSED
    this.onclose?.({ wasClean: false, code: 1006, reason: '' })
  }
}

const config = { url: 'ws://localhost:8092/ws', deviceId: 'dev-1', token: 't' }
type WsModule = typeof import('../websocket')

async function loadModule(): Promise<WsModule> {
  vi.resetModules()
  return import('../websocket')
}

async function connected(ws: WsModule) {
  const pending = ws.connectToServer(config)
  FakeWebSocket.last.emitOpen()
  await vi.advanceTimersByTimeAsync(200)
  await pending
  return FakeWebSocket.last
}

const sentJson = (socket: FakeWebSocket) => socket.send.mock.calls.map(call => JSON.parse(call[0] as string))

beforeEach(() => {
  FakeWebSocket.instances = []
  vi.useFakeTimers()
  vi.stubGlobal('WebSocket', FakeWebSocket)
  vi.spyOn(console, 'log').mockImplementation(() => {})
  vi.spyOn(console, 'warn').mockImplementation(() => {})
  vi.spyOn(console, 'error').mockImplementation(() => {})
  vi.spyOn(console, 'debug').mockImplementation(() => {})
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
  vi.unstubAllEnvs()
  vi.restoreAllMocks()
})

describe('resolveWsUrl 与日志级别', () => {
  it('优先使用 VITE_WS_URL，未配置时按当前页面协议推导且不写存储', async () => {
    const ws = await loadModule()
    localStorage.clear()
    vi.stubEnv('VITE_WS_URL', 'ws://10.0.0.2:8092/ws/xiaozhi/v1')
    expect(ws.resolveWsUrl({ protocol: 'https:', host: 'chat.example.com' })).toBe('ws://10.0.0.2:8092/ws/xiaozhi/v1')

    vi.stubEnv('VITE_WS_URL', '')
    expect(ws.resolveWsUrl({ protocol: 'https:', host: 'chat.example.com' })).toBe('wss://chat.example.com/ws/xiaozhi/v1/')
    expect(ws.resolveWsUrl({ protocol: 'http:', host: '192.168.1.5:8084' })).toBe('ws://192.168.1.5:8084/ws/xiaozhi/v1/')
    expect(localStorage.length).toBe(0)
  })

  it('日志按当前级别过滤，环形缓存保留最近 500 条并返回副本', async () => {
    const ws = await loadModule()
    ws.setLogLevel('warning')
    ws.log('每帧音频', 'debug')
    ws.log('普通信息', 'info')
    ws.log('告警', 'warning')
    expect(console.debug).not.toHaveBeenCalled()
    expect(console.warn).toHaveBeenCalledWith('告警')
    expect(ws.getLogs()).toHaveLength(1)

    ws.setLogLevel('debug')
    ws.clearLogs()
    for (let i = 0; i < 520; i++) ws.log(`m${i}`, 'debug')
    const logs = ws.getLogs()
    expect(logs).toHaveLength(500)
    expect(logs[0]?.message).toBe('m20')
    logs.length = 0
    expect(ws.getLogs()).toHaveLength(500)
  })
})

describe('连接成败与重连状态机', () => {
  it('连接成功带上设备号与令牌，出错或超时返回 false', async () => {
    const ws = await loadModule()
    await expect(connected(ws)).resolves.toBeDefined()
    expect(FakeWebSocket.last.url).toBe('ws://localhost:8092/ws/?device-id=dev-1&token=t')
    expect(FakeWebSocket.last.binaryType).toBe('arraybuffer')
    ws.disconnectFromServer()

    const errPending = ws.connectToServer(config)
    FakeWebSocket.last.emitError()
    await vi.advanceTimersByTimeAsync(300)
    await expect(errPending).resolves.toBe(false)

    const timeoutPending = ws.connectToServer(config)
    await vi.advanceTimersByTimeAsync(5200)
    await expect(timeoutPending).resolves.toBe(false)
  })

  it('意外断开按退避间隔重连、支持停止重连、超过 5 次置 reconnectFailed，主动断开不重连', async () => {
    const ws = await loadModule()
    await connected(ws)

    FakeWebSocket.last.emitDrop()
    expect(ws.getConnectionStatus()).toMatchObject({ connectionStatus: 'reconnecting', reconnectSeconds: 2 })
    expect(ws.stopAutoReconnect()).toBe(true)
    expect(ws.getConnectionStatus().connectionStatus).toBe('reconnectStopped')

    await connected(ws)
    FakeWebSocket.last.emitDrop()
    await vi.advanceTimersByTimeAsync(2100)
    FakeWebSocket.last.emitDrop()
    expect(ws.getConnectionStatus().reconnectSeconds).toBe(3)

    for (let i = 0; i < 4; i++) {
      await vi.advanceTimersByTimeAsync(20000)
      FakeWebSocket.last.emitDrop()
    }
    expect(ws.getConnectionStatus().connectionStatus).toBe('reconnectFailed')

    const socket = await connected(ws)
    ws.disconnectFromServer()
    expect(socket.close).toHaveBeenCalledWith(1000, expect.any(String))
    expect(ws.getConnectionStatus()).toMatchObject({ isConnected: false, connectionStatus: 'closed', sessionId: null })
  })
})

describe('上下行消息与二进制帧分发', () => {
  it('校验连接状态发送文本与二进制音频帧', async () => {
    const ws = await loadModule()
    const frame = new Uint8Array([1, 2, 3])
    expect(ws.sendTextMessage('你好')).toBe(false)
    expect(ws.sendBinaryFrame(frame)).toBe(false)

    const socket = await connected(ws)
    expect(ws.sendTextMessage('')).toBe(false)
    expect(ws.sendTextMessage('你好')).toBe(true)
    expect(sentJson(socket)).toEqual([{ type: 'listen', state: 'text', text: '你好' }])
    expect(ws.sendBinaryFrame(frame)).toBe(true)
    expect(socket.send).toHaveBeenCalledWith(frame)
  })

  it('隔离处理函数异常，同步 sessionId，并将二进制帧或 Blob 统一转为 ArrayBuffer 分发', async () => {
    const ws = await loadModule()
    const bad = vi.fn(() => { throw new Error('boom') })
    const good = vi.fn()
    const binary = vi.fn()
    const statuses: (string | null)[] = []
    ws.registerMessageHandler(bad)
    ws.registerMessageHandler(good)
    ws.registerBinaryHandler(binary)
    ws.registerStatusChangeCallback(status => statuses.push(status.sessionId))

    const socket = await connected(ws)
    socket.emitMessage(JSON.stringify({ type: 'tts', state: 'start', session_id: 's1' }))
    expect(good).toHaveBeenCalledWith({ type: 'tts', state: 'start', session_id: 's1' })
    expect(statuses).toContain('s1')

    const buffer = new Uint8Array([9, 8, 7]).buffer
    socket.emitMessage(buffer)
    socket.emitMessage(new Blob([new Uint8Array([1, 2])]))
    await vi.advanceTimersByTimeAsync(10)
    expect(binary).toHaveBeenCalledTimes(2)
    expect(new Uint8Array(binary.mock.calls[1]![0] as ArrayBuffer)).toEqual(new Uint8Array([1, 2]))

    expect(ws.unregisterBinaryHandler(vi.fn())).toBe(false)
    expect(ws.unregisterBinaryHandler(binary)).toBe(true)
  })
})
