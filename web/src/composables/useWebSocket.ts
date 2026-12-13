// useWebSocket composable - WebSocket连接管理

import { reactive, ref, onBeforeUnmount } from 'vue'
import {
  connectToServer,
  disconnectFromServer,
  sendTextMessage,
  startDirectRecording,
  stopDirectRecording,
  isWebSocketConnected,
  registerMessageHandler,
  unregisterMessageHandler,
  registerStatusChangeCallback,
  unregisterStatusChangeCallback,
  registerBinaryHandler,
  unregisterBinaryHandler,
  sendBinaryFrame,
  type WebSocketConfig,
  type WebSocketMessage,
  type ConnectionStatus,
  type ConnectionStatusKey
} from '@/services/websocket'
import {
  initAudio,
  cleanupAudio,
  handleBinaryAudioMessage,
  markStreamEnd,
  stopAudioPlayback
} from '@/services/audio'
import { startMicrophoneCapture, stopMicrophoneCapture } from '@/services/audioRecorder'

/** 设备对话里的一条消息：用户说的话（识别结果）或 AI 的回复 */
export interface DeviceChatMessage {
  id: string
  content: string
  type: 'stt' | 'tts'
  isUser: boolean
  timestamp: Date
  /** 服务端下发的情绪标签，随本句 AI 回复一起展示 */
  emotion?: string
}

/** 每个字的显示间隔（毫秒） */
const TYPING_SPEED = 50

// 放在模块级：悬浮聊天关掉再打开，之前的对话还在
const messages = reactive<DeviceChatMessage[]>([])
/** 正在逐字写出的 AI 回复 */
let currentReply: DeviceChatMessage | null = null
/** 情绪报文早于 sentence_start 到达，先暂存，等回复消息建出来再挂上去 */
let pendingEmotion: string | null = null
/** 待逐字写出的句子 */
let typingQueue: string[] = []
let typingTimer: ReturnType<typeof setTimeout> | null = null
/** 本轮已收到 tts stop，句子写完就收尾 */
let replyEnding = false

function newMessageId() {
  return `msg_${Date.now()}_${Math.random().toString(36).substring(2, 9)}`
}

function typeNextSentence() {
  const text = typingQueue.shift()
  if (text === undefined) {
    typingTimer = null
    if (replyEnding) {
      currentReply = null
      replyEnding = false
    }
    return
  }
  if (!currentReply) {
    messages.push({
      id: newMessageId(),
      content: '',
      type: 'tts',
      isUser: false,
      timestamp: new Date(),
      emotion: pendingEmotion ?? undefined,
    })
    pendingEmotion = null
    // 回读数组里的响应式代理：改原始对象的 content 不会触发视图更新
    currentReply = messages[messages.length - 1]!
  }
  const reply = currentReply
  const chars = Array.from(text)
  let index = 0
  const typeNextChar = () => {
    if (index < chars.length) {
      reply.content += chars[index++]
      typingTimer = setTimeout(typeNextChar, TYPING_SPEED)
    } else {
      typeNextSentence()
    }
  }
  typeNextChar()
}

/** 本轮回复结束：还在逐字输出的写完为止，之后的情绪与句子另起一条 */
function finishReply() {
  if (typingTimer === null) {
    currentReply = null
  } else {
    replyEnding = true
  }
}

/** 停掉逐字输出，下一句另起一条回复 */
function resetReply() {
  if (typingTimer !== null) {
    clearTimeout(typingTimer)
    typingTimer = null
  }
  typingQueue = []
  currentReply = null
  pendingEmotion = null
  replyEnding = false
}

export function useWebSocket() {
  // 连接状态
  const isConnected = ref(false)
  const connectionStatus = ref<ConnectionStatusKey>('idle')
  const reconnectSeconds = ref(0)
  const connectionTime = ref<Date | null>(null)
  const sessionId = ref<string | null>(null)

  // 状态变更回调
  const handleStatusChange = (status: ConnectionStatus) => {
    isConnected.value = status.isConnected
    connectionStatus.value = status.connectionStatus
    reconnectSeconds.value = status.reconnectSeconds
    connectionTime.value = status.connectionTime
    sessionId.value = status.sessionId
  }

  // 识别结果记成用户消息；回复按句逐字写出；服务端只用 tts 的 start/stop 表达音频流边界
  const handleDialogueMessage = (data: WebSocketMessage) => {
    if (data.type === 'stt' && data.text) {
      messages.push({ id: newMessageId(), content: data.text.trim(), type: 'stt', isUser: true, timestamp: new Date() })
    } else if (data.type === 'llm' && data.emotion) {
      if (currentReply) {
        currentReply.emotion = data.emotion
      } else {
        pendingEmotion = data.emotion
      }
    } else if (data.type === 'tts') {
      if (data.state === 'start') {
        resetReply()
        // 上一轮的音频源与 streamingContext 必须整体丢弃，否则残留的 endOfStream 会让新流一开播就判结束
        stopAudioPlayback()
      } else if (data.state === 'sentence_start' && data.text) {
        typingQueue.push(data.text)
        if (typingTimer === null) {
          typeNextSentence()
        }
      } else if (data.state === 'stop') {
        finishReply()
        markStreamEnd()
      }
    }
  }

  registerStatusChangeCallback(handleStatusChange)
  registerMessageHandler(handleDialogueMessage)

  // 组件卸载时清理
  onBeforeUnmount(() => {
    unregisterStatusChangeCallback(handleStatusChange)
    unregisterMessageHandler(handleDialogueMessage)
    resetReply()
    // 录音中卸载时释放麦克风，否则浏览器录音标识会一直亮着
    void stopMicrophoneCapture()
    unregisterBinaryHandler(handleBinaryAudioMessage)
    // 释放 AudioContext 与 Opus 解码器，内部会先停掉正在播放的音频
    cleanupAudio()
    disconnectFromServer()
  })

  // 连接到服务器
  const connect = async (config: WebSocketConfig): Promise<boolean> => {
    try {
      // 初始化音频系统
      await initAudio()

      // 注册二进制数据处理函数
      registerBinaryHandler(handleBinaryAudioMessage)

      // 连接 WebSocket
      const success = await connectToServer(config)
      return success
    } catch (error) {
      console.error('连接失败:', error)
      return false
    }
  }

  // 断开连接
  const disconnect = (): boolean => {
    // 摘掉二进制处理函数，重连时由 connect 重新注册
    unregisterBinaryHandler(handleBinaryAudioMessage)
    resetReply()
    return disconnectFromServer()
  }

  // 发送文本消息
  const sendText = (text: string): boolean => {
    return sendTextMessage(text)
  }

  // 是否已通知服务端进入聆听状态。未进入时采集到的帧直接丢弃，
  // 避免音频早于 listen/start 到达导致服务端 VAD 尚未初始化而丢包。
  let listening = false
  // 用于作废「启动尚未完成就已松手」的录音请求
  let startToken = 0

  // 开始录音
  const startRecording = async (): Promise<boolean> => {
    const token = ++startToken

    try {
      // 先取得麦克风权限再通知服务端，避免用户拒绝授权后服务端空等
      await startMicrophoneCapture(frame => {
        if (listening) {
          sendBinaryFrame(frame)
        }
      })

      // 授权期间用户已松手，直接回收麦克风
      if (token !== startToken) {
        await stopMicrophoneCapture()
        return false
      }

      const started = await startDirectRecording()
      if (!started) {
        await stopMicrophoneCapture()
        return false
      }

      listening = true
      return true
    } catch (error) {
      listening = false
      await stopMicrophoneCapture()
      console.error('开始录音失败:', error)
      throw error
    }
  }

  // 停止录音
  const stopRecording = async (): Promise<boolean> => {
    // 作废可能仍在进行中的启动流程
    startToken++
    const wasListening = listening
    listening = false

    try {
      await stopMicrophoneCapture()
      // 从未通知过服务端进入聆听，就不必发结束消息
      return wasListening ? await stopDirectRecording() : true
    } catch (error) {
      console.error('停止录音失败:', error)
      throw error
    }
  }

  // 检查连接状态
  const checkConnected = (): boolean => {
    return isWebSocketConnected()
  }

  // 注册消息处理函数
  const onMessage = (handler: (data: WebSocketMessage) => void): void => {
    registerMessageHandler(handler)
  }

  // 移除消息处理函数
  const offMessage = (handler: (data: WebSocketMessage) => void): void => {
    unregisterMessageHandler(handler)
  }

  // 清空消息（连带停掉仍在缓冲/播放的音频）
  const clearAllMessages = (): boolean => {
    stopAudioPlayback()
    resetReply()
    messages.splice(0, messages.length)
    return true
  }

  return {
    // 状态
    isConnected,
    connectionStatus,
    reconnectSeconds,
    connectionTime,
    sessionId,
    messages,

    // 方法
    connect,
    disconnect,
    sendText,
    startRecording,
    stopRecording,
    checkConnected,
    onMessage,
    offMessage,
    clearAllMessages
  }
}

