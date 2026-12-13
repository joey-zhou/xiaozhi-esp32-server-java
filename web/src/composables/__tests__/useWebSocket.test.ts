import { defineComponent } from 'vue'
import { mount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { WebSocketMessage } from '@/services/websocket'

const socket = vi.hoisted(() => ({
  handlers: new Set<(data: WebSocketMessage) => void>(),
}))

const audioMock = vi.hoisted(() => ({
  initAudio: vi.fn(),
  cleanupAudio: vi.fn(),
  handleBinaryAudioMessage: vi.fn(),
  markStreamEnd: vi.fn(),
  stopAudioPlayback: vi.fn(),
}))

vi.mock('@/services/websocket', () => ({
  connectToServer: vi.fn(),
  disconnectFromServer: vi.fn(),
  sendTextMessage: vi.fn(),
  startDirectRecording: vi.fn(),
  stopDirectRecording: vi.fn(),
  isWebSocketConnected: vi.fn(),
  registerMessageHandler: (handler: (data: WebSocketMessage) => void) => socket.handlers.add(handler),
  unregisterMessageHandler: (handler: (data: WebSocketMessage) => void) => socket.handlers.delete(handler),
  registerStatusChangeCallback: vi.fn(),
  unregisterStatusChangeCallback: vi.fn(),
  registerBinaryHandler: vi.fn(),
  unregisterBinaryHandler: vi.fn(),
  sendBinaryFrame: vi.fn(),
}))
vi.mock('@/services/audio', () => audioMock)
vi.mock('@/services/audioRecorder', () => ({
  startMicrophoneCapture: vi.fn(),
  stopMicrophoneCapture: vi.fn(),
}))

import { useWebSocket } from '../useWebSocket'

function receive(data: WebSocketMessage) {
  socket.handlers.forEach(handler => handler(data))
}

function mountSocket() {
  let state!: ReturnType<typeof useWebSocket>
  const wrapper = mount(defineComponent({
    setup() {
      state = useWebSocket()
      return () => null
    },
  }))
  return { state, wrapper }
}

describe('useWebSocket 的对话消息', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    vi.clearAllMocks()
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  it('识别结果记成用户消息，回复按句逐字写进同一条', async () => {
    const { state, wrapper } = mountSocket()
    state.clearAllMessages()

    receive({ type: 'stt', text: '今天天气怎么样' })
    receive({ type: 'tts', state: 'start' })
    receive({ type: 'llm', emotion: 'happy' })
    receive({ type: 'tts', state: 'sentence_start', text: '晴天。' })
    receive({ type: 'tts', state: 'sentence_start', text: '适合出门。' })
    await vi.runAllTimersAsync()

    expect(state.messages.map(m => [m.isUser, m.content, m.emotion])).toEqual([
      [true, '今天天气怎么样', undefined],
      [false, '晴天。适合出门。', 'happy'],
    ])
    expect(audioMock.stopAudioPlayback).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  it('一轮结束后下一轮的回复另起一条，音频流随 stop 收尾', async () => {
    const { state, wrapper } = mountSocket()
    state.clearAllMessages()

    receive({ type: 'tts', state: 'start' })
    receive({ type: 'tts', state: 'sentence_start', text: '好的' })
    receive({ type: 'tts', state: 'stop' })
    await vi.runAllTimersAsync()
    receive({ type: 'tts', state: 'sentence_start', text: '再见' })
    await vi.runAllTimersAsync()

    expect(state.messages.map(m => m.content)).toEqual(['好的', '再见'])
    expect(audioMock.markStreamEnd).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('卸载后不再处理报文', () => {
    const { state, wrapper } = mountSocket()
    state.clearAllMessages()
    wrapper.unmount()

    receive({ type: 'stt', text: '还在吗' })

    expect(state.messages).toEqual([])
  })
})
