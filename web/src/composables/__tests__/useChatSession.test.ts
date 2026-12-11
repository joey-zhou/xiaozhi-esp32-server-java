import { defineComponent, h } from 'vue'
import { mount, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

const chatMock = vi.hoisted(() => ({
  openChatSession: vi.fn(),
  closeChatSession: vi.fn(),
  closeChatSessionOnUnload: vi.fn(),
  chatStream: vi.fn(),
}))
const messageServiceMock = vi.hoisted(() => ({ queryMessages: vi.fn() }))
const conversationServiceMock = vi.hoisted(() => ({
  queryConversations: vi.fn(),
  renameConversation: vi.fn(),
  deleteConversations: vi.fn(),
}))
const antMessageMock = vi.hoisted(() => ({
  error: vi.fn(),
  warning: vi.fn(),
  success: vi.fn(),
  info: vi.fn(),
}))

// t 不展开参数，断言只看 key；createI18n 要给，useRequest 经 store/loading 会拉进 locales
vi.mock('vue-i18n', () => ({
  useI18n: () => ({ t: (key: string) => key }),
  createI18n: () => ({ global: { t: (key: string) => key, locale: { value: 'zh-CN' }, setLocaleMessage: vi.fn() } }),
}))
vi.mock('ant-design-vue', () => ({ message: antMessageMock }))
vi.mock('@/services/chat', () => chatMock)
vi.mock('@/services/message', () => messageServiceMock)
vi.mock('@/services/conversation', () => conversationServiceMock)

import { useChatSession } from '../useChatSession'
import type { Conversation } from '@/types/chat'

const otherConversation: Conversation = {
  sessionId: 'other',
  roleId: 2,
  roleName: '另一个角色',
  title: '历史会话',
  updateTime: '2026-01-01 00:00:00',
}

let wrappers: VueWrapper[] = []

function mountSession() {
  let session!: ReturnType<typeof useChatSession>
  wrappers.push(mount(defineComponent({
    setup() {
      session = useChatSession()
      return () => h('div')
    },
  })))
  return session
}

function streamOf(...tokens: { type: string; text: string }[]) {
  return async function* () {
    for (const token of tokens) yield token
  }
}

function stubRaf() {
  const callbacks: FrameRequestCallback[] = []
  const rafSpy = vi.spyOn(globalThis, 'requestAnimationFrame').mockImplementation((cb) => {
    callbacks.push(cb)
    return callbacks.length
  })
  const cafSpy = vi.spyOn(globalThis, 'cancelAnimationFrame').mockImplementation(() => {})
  return {
    callbacks,
    runNextFrame() { callbacks.shift()?.(0) },
    restore() {
      rafSpy.mockRestore()
      cafSpy.mockRestore()
    },
  }
}

describe('useChatSession', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    chatMock.openChatSession.mockResolvedValue({ code: 200, message: '', data: { sessionId: 's-1' } })
    chatMock.closeChatSession.mockResolvedValue({ code: 200, message: '', data: { status: 'ok' } })
  })

  afterEach(() => {
    wrappers.forEach((w) => w.unmount())
    wrappers = []
  })

  it('流式回复消费：处理带图附件、error token、流异常中断、AbortError 与建连失败', async () => {
    chatMock.chatStream.mockImplementationOnce(streamOf({ type: 'content', text: '是月季' }))
    const session = mountSession()
    const okRes = await session.sendMessage('这是什么花', 1, undefined, [
      { localId: 1, name: '花.png', previewUrl: 'blob:1', status: 'ready', attachmentId: 'a-1' },
    ])
    expect(okRes).toEqual({ openedNow: true, success: true })
    expect(chatMock.chatStream).toHaveBeenCalledWith('s-1', '这是什么花', ['a-1'], expect.anything())
    expect(session.messages.value[0]?.attachments).toEqual([{ kind: 'image', name: '花.png', url: 'blob:1' }])
    expect(session.messages.value[1]?.content).toBe('是月季')

    chatMock.chatStream.mockImplementationOnce(
      streamOf({ type: 'content', text: '半句' }, { type: 'error', text: 'HTTP 401 invalid' }),
    )
    expect((await session.sendMessage('再来', 1)).success).toBe(false)
    expect(session.messages.value[3]?.content).toBe('半句\n\nchat.replyInterrupted')

    chatMock.chatStream.mockImplementationOnce(async function* () {
      yield { type: 'content', text: '半截' }
      throw new DOMException('aborted', 'AbortError')
    })
    expect((await session.sendMessage('停', 1)).success).toBe(true)
    expect(session.messages.value[5]?.content).toBe('半截')

    chatMock.openChatSession.mockResolvedValueOnce({ code: 403, message: '无权使用该角色', data: null })
    const denied = mountSession()
    expect(await denied.sendMessage('hi', 1)).toEqual({ openedNow: false, success: false })
    expect(antMessageMock.error).toHaveBeenCalledWith('无权使用该角色')
    expect(denied.connecting.value).toBe(false)
  })

  it('页面生命周期与流互斥：pagehide 关会话、卸载解绑监听、流输出中禁止切会话或删当前会话', async () => {
    let release!: () => void
    chatMock.chatStream.mockImplementationOnce(async function* () {
      await new Promise<void>((r) => { release = r })
      yield { type: 'content', text: 'done' }
    })

    const session = mountSession()
    const pending = session.sendMessage('hi', 1)
    await vi.waitUntil(() => session.sending.value)

    expect(await session.selectConversation(otherConversation)).toBe(false)
    expect(antMessageMock.warning).toHaveBeenCalledWith('chat.chatInProgress')
    expect(await session.removeConversations(['s-1'])).toBe(false)
    expect(conversationServiceMock.deleteConversations).not.toHaveBeenCalled()
    release()
    await pending

    window.dispatchEvent(new Event('pagehide'))
    // 关页时普通请求会被浏览器掐掉，走 keepalive 的那个
    expect(chatMock.closeChatSessionOnUnload).toHaveBeenCalledWith('s-1')
    expect(chatMock.closeChatSession).not.toHaveBeenCalled()
    expect(session.activeSessionId.value).toBe('')

    wrappers.forEach((w) => w.unmount())
    wrappers = []
    chatMock.closeChatSessionOnUnload.mockClear()
    window.dispatchEvent(new Event('pagehide'))
    expect(chatMock.closeChatSessionOnUnload).not.toHaveBeenCalled()
  })

  it('历史会话加载与管理：按时间还原附件，支持重命名，删除当前会话清空视图且拒删时保留列表', async () => {
    messageServiceMock.queryMessages.mockResolvedValue({
      code: 200,
      message: '',
      data: {
        list: [
          {
            sender: 'user', message: '这是什么花', createTime: '2026-01-01 00:00:01',
            attachments: [{ kind: 'image', name: '花.png', url: 'uploads/chat/a.png?sig=1' }],
          },
        ],
        total: 1,
      },
    })
    conversationServiceMock.renameConversation.mockResolvedValue({ code: 200, data: null, message: '' })
    conversationServiceMock.deleteConversations
      .mockResolvedValueOnce({ code: 500, data: null, message: '删除失败了' })
      .mockResolvedValueOnce({ code: 200, data: 1, message: '' })

    const session = mountSession()
    session.conversations.value = [{ ...otherConversation }]
    await session.selectConversation(otherConversation)
    expect(session.messages.value[0]?.attachments).toEqual([
      { kind: 'image', name: '花.png', url: '/uploads/chat/a.png?sig=1' },
    ])

    expect(await session.renameConversation(session.conversations.value[0]!, '周末计划')).toBe(true)
    expect(session.conversations.value[0]?.title).toBe('周末计划')

    expect(await session.removeConversations(['other'])).toBe(false)
    expect(antMessageMock.error).toHaveBeenCalledWith('删除失败了')
    expect(session.conversations.value).toHaveLength(1)

    expect(await session.removeConversations(['other'])).toBe(true)
    expect(session.messages.value).toEqual([])
    expect(session.sessionId.value).toBe('')
  })

  it('按 rAF 帧合并多 token 落盘、异常中断前同步刷净缓冲、思考耗时按实际到达时刻计算', async () => {
    const raf = stubRaf()
    let now = 1_000
    const nowSpy = vi.spyOn(Date, 'now').mockImplementation(() => now)
    let release!: () => void

    chatMock.chatStream.mockImplementationOnce(async function* () {
      yield { type: 'thinking', text: '思考' }
      now = 1_300
      yield { type: 'content', text: 'A' }
      yield { type: 'content', text: 'B' }
      await new Promise<void>((r) => { release = r })
      yield { type: 'content', text: 'C' }
    })

    const session = mountSession()
    const pending = session.sendMessage('hi', 1)
    await vi.waitUntil(() => raf.callbacks.length > 0)
    expect(raf.callbacks).toHaveLength(1)
    expect(session.messages.value[1]?.content).toBe('')

    now = 5_000
    raf.runNextFrame()
    expect(session.messages.value[1]?.content).toBe('AB')
    expect(session.messages.value[1]?.thinkingDurationMs).toBe(300)

    release()
    await pending
    expect(session.messages.value[1]?.content).toBe('ABC')

    let rejectStream: (() => void) | undefined
    raf.callbacks.length = 0
    chatMock.chatStream.mockImplementationOnce(async function* () {
      yield { type: 'content', text: '半句' }
      await new Promise<void>((_, rej) => { rejectStream = () => rej(new Error('网络断了')) })
    })
    const broken = session.sendMessage('next', 1)
    await vi.waitUntil(() => rejectStream !== undefined)
    rejectStream!()
    expect((await broken).success).toBe(false)
    expect(session.messages.value[3]?.content).toMatch(/^半句[\s\S]*chat\.replyInterrupted/)

    nowSpy.mockRestore()
    raf.restore()
  })
})
