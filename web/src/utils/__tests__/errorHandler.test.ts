import { createApp } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { message } from 'ant-design-vue'
import { setupErrorHandler } from '../errorHandler'

/** jsdom 没有 PromiseRejectionEvent，用普通事件挂上 reason */
function rejectUnhandled(reason: unknown) {
  const event = Object.assign(new Event('unhandledrejection', { cancelable: true }), { reason })
  window.dispatchEvent(event)
}

describe('全局兜底的未处理 Promise 拒绝', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    vi.clearAllMocks()
    sessionStorage.clear()
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  // 监听挂在 window 上，只装一次，各用例共用
  setupErrorHandler(createApp({}))

  it('切页取消与登录失效和执行器同一个判定，不提示', () => {
    rejectUnhandled(Object.assign(new Error('canceled'), { isRequestCanceled: true }))
    rejectUnhandled(Object.assign(new Error('expired'), { isAuthExpired: true }))

    expect(message.error).not.toHaveBeenCalled()
  })

  it('chunk 加载失败走带熔断的刷新，不当成普通错误提示', () => {
    rejectUnhandled(new Error('Failed to fetch dynamically imported module: /assets/RoleView.js'))

    expect(sessionStorage.getItem('chunk-reload-at')).not.toBeNull()
    expect(message.warning).toHaveBeenCalledWith(expect.objectContaining({ content: 'error.pageUpdated' }))
    expect(message.error).not.toHaveBeenCalled()
  })

  it('其余的拒绝弹一条固定 key 的提示', () => {
    rejectUnhandled(new Error('boom'))

    expect(message.error).toHaveBeenCalledWith(expect.objectContaining({ key: 'promise-error' }))
  })
})
