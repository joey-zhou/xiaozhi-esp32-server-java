import { describe, it, expect, vi, beforeEach } from 'vitest'
import { effectScope, ref } from 'vue'
import { message } from 'ant-design-vue'
import type { ApiResponse } from '@/types/api'

const loadingMock = vi.hoisted(() => {
  const store = { showLoading: vi.fn(), hideLoading: vi.fn() }
  return { store, useLoadingStore: vi.fn(() => store) }
})
vi.mock('@/store/loading', () => ({ useLoadingStore: loadingMock.useLoadingStore }))

import { useRequest, runSafely, runWithGlobalMask } from '../useRequest'

const ok = <T>(data: T, msg = 'success'): ApiResponse<T> => ({ code: 200, data, message: msg })
const fail = <T = null>(text: string, code = 500): ApiResponse<T> => ({ code, data: null as unknown as T, message: text })
const httpFailure = (body: ApiResponse<null>) =>
  Object.assign(new Error(`Request failed with status code ${body.code}`), { apiResponse: body })

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason?: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

async function runInScope<T>(fn: () => Promise<T>): Promise<T> {
  const scope = effectScope()
  try {
    return await scope.run(fn)!
  } finally {
    scope.stop()
  }
}

describe('useRequest', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('execute 解包 code=200 数据并向 onSuccess 传入完整响应，showSuccess 控制成功提示', async () => {
    const { execute } = useRequest()
    const onSuccess = vi.fn()
    const res = ok({ id: 1 }, '连接正常')

    const result = await execute(async () => res, { onSuccess, showSuccess: true })

    expect(result).toEqual({ id: 1 })
    expect(onSuccess).toHaveBeenCalledWith({ id: 1 }, res)
    expect(message.success).toHaveBeenCalledWith('common.success')
  })

  it('execute 业务码失败时按 res.message -> errorText -> 默认 key 兜底提示，showError=false 可静默', async () => {
    const { execute } = useRequest()
    const onError = vi.fn()

    expect(await execute(async () => fail('角色不存在'), { showSuccess: true, onError })).toBeUndefined()
    expect(message.success).not.toHaveBeenCalled()
    expect(message.error).toHaveBeenLastCalledWith('角色不存在')
    expect(onError).toHaveBeenCalledTimes(1)

    await execute(async () => fail(''), { errorText: '删除设备失败' })
    expect(message.error).toHaveBeenLastCalledWith('删除设备失败')

    await execute(async () => fail(''))
    expect(message.error).toHaveBeenLastCalledWith('common.operationFailed')

    vi.clearAllMocks()
    await execute(async () => fail('保存失败'), { showError: false })
    expect(message.error).not.toHaveBeenCalled()
  })

  it('传输层异常、请求取消与 networkErrorText 覆盖规则', async () => {
    const { execute } = useRequest()
    const onError = vi.fn()

    await execute(async () => { throw new Error('500') }, { onError })
    expect(message.error).not.toHaveBeenCalled()
    expect(onError).toHaveBeenCalledTimes(1)

    await execute(async () => { throw new Error('500') }, { errorText: '保存配置失败' })
    expect(message.error).toHaveBeenLastCalledWith({ content: '保存配置失败', key: 'request-error' })

    vi.clearAllMocks()
    await execute(async () => { throw new Error('500') }, { errorText: '登录失败', networkErrorText: null })
    expect(message.error).not.toHaveBeenCalled()

    await execute(async () => { throw new Error('500') }, { showError: false, networkErrorText: '服务端维护中' })
    expect(message.error).toHaveBeenLastCalledWith({ content: '服务端维护中', key: 'request-error' })

    vi.clearAllMocks()
    const canceled = Object.assign(new Error('canceled'), { code: 'ERR_CANCELED' })
    await execute(async () => { throw canceled }, { errorText: '加载失败', onError })
    expect(message.error).not.toHaveBeenCalled()
    expect(onError).toHaveBeenLastCalledWith(canceled)
  })

  it('onFailure 可接管业务码失败与非 2xx 带原文响应，未接管时弹后端原文', async () => {
    await runInScope(async () => {
      const { executeOk } = useRequest()
      const onFailure = vi.fn(() => true)
      const conflict = fail('该模型仍被 2 个角色使用', 409)

      expect(await executeOk(async () => { throw httpFailure(conflict) }, { errorText: '删除失败', onFailure })).toBe(false)
      expect(onFailure).toHaveBeenCalledWith(conflict)
      expect(message.error).not.toHaveBeenCalled()

      expect(await executeOk(async () => fail('需要二次确认', 4090), { onFailure: async () => true })).toBe(false)
      expect(message.error).not.toHaveBeenCalled()

      await executeOk(async () => { throw httpFailure(conflict) }, { errorText: '删除失败' })
      expect(message.error).toHaveBeenLastCalledWith({ content: conflict.message, key: 'request-error' })
    })
  })

  it('并发计数维护实例 loading、共享外部 loadingRef（含异步 onSuccess）与全局遮罩', async () => {
    await runInScope(async () => {
      const a = useRequest()
      const b = useRequest()
      const sharedLoading = ref(false)
      const first = deferred<ApiResponse<string>>()
      const second = deferred<ApiResponse<string>>()
      const afterSuccess = deferred<void>()

      const t1 = a.execute(() => first.promise, { loadingRef: sharedLoading, onSuccess: () => afterSuccess.promise })
      const t2 = b.execute(() => second.promise, { loadingRef: sharedLoading })
      expect(a.loading.value).toBe(true)
      expect(sharedLoading.value).toBe(true)

      first.resolve(ok('1'))
      await Promise.resolve()
      await Promise.resolve()
      expect(sharedLoading.value).toBe(true)

      afterSuccess.resolve()
      await t1
      expect(a.loading.value).toBe(false)
      expect(sharedLoading.value).toBe(true)

      second.reject(new Error('boom'))
      await t2
      expect(sharedLoading.value).toBe(false)
      expect(loadingMock.useLoadingStore).not.toHaveBeenCalled()

      await a.execute(async () => ok('ok'), { showLoading: true, loadingText: '保存中...' })
      expect(loadingMock.store.showLoading).toHaveBeenCalledWith('保存中...')
      expect(loadingMock.store.hideLoading).toHaveBeenCalledTimes(1)
    })
  })

  it('executeOk、executeFull 与 executeAll 正确处理无 data 成功响应及多路合并错误', async () => {
    await runInScope(async () => {
      const { executeOk, executeFull, executeAll } = useRequest()
      const nullData = { code: 200, data: null, message: '操作成功' } as unknown as ApiResponse<void>
      const omittedData = { code: 200, message: '操作成功' } as unknown as ApiResponse<void>

      expect(await executeOk(async () => nullData)).toBe(true)
      expect(await executeOk(async () => omittedData)).toBe(true)
      expect(await executeOk(async () => fail('重名'), { showError: false })).toBe(false)

      expect(await executeFull(async () => ok({ roleId: 9 }))).toEqual({ ok: true, data: { roleId: 9 } })
      expect(await executeFull(async () => fail<{ roleId: number }>('角色名已存在'), { showError: false }))
        .toEqual({ ok: false, data: undefined })

      const onError = vi.fn()
      const partial = await executeAll(
        [async () => ok(1), async () => fail<number>('第二路挂了'), async () => ok('c')] as const,
        { errorText: '批量加载失败', onError },
      )
      expect(partial).toEqual({ ok: false, failed: [1], data: [1, undefined, 'c'] })
      expect(message.error).toHaveBeenCalledTimes(1)
      expect(message.error).toHaveBeenCalledWith({ content: '批量加载失败', key: 'request-error' })
      expect(onError).toHaveBeenCalledWith([1])

      vi.clearAllMocks()
      const allOk = await executeAll([async () => ok('a'), async () => ok(2)] as const, { showLoading: true })
      expect(allOk).toEqual({ ok: true, failed: [], data: ['a', 2] })
      expect(loadingMock.store.showLoading).toHaveBeenCalledTimes(1)
      expect(loadingMock.store.hideLoading).toHaveBeenCalledTimes(1)

      vi.clearAllMocks()
      const { executeAllPages } = useRequest()
      const fetchAll = vi.fn((pageNo: number) =>
        Promise.resolve(ok({ list: pageNo === 1 ? [1, 2] : [3], total: 3 })))
      expect(await executeAllPages(fetchAll, 2)).toEqual([1, 2, 3])
      expect(fetchAll).toHaveBeenCalledTimes(2)

      vi.clearAllMocks()
      const fetchBroken = vi.fn((pageNo: number) =>
        Promise.resolve(pageNo === 1 ? ok({ list: [1, 2], total: 4 }) : fail<{ list: number[]; total: number }>('第二页取不到')))
      expect(await executeAllPages(fetchBroken, 2, { errorText: '导出失败' })).toBeUndefined()
      expect(message.error).toHaveBeenCalledTimes(1)
      expect(message.error).toHaveBeenCalledWith('第二页取不到')
    })
  })

  it('createDebouncedRequest 合并抖动并支持取消与作用域清理，runSafely / runWithGlobalMask 吞异常并收尾遮罩', async () => {
    vi.useFakeTimers()
    try {
      const requestFn = vi.fn((keyword: string) => Promise.resolve(ok([keyword])))
      const scope = effectScope()
      let search!: ((k: string) => void) & { cancel: () => void }
      scope.run(() => {
        search = useRequest().createDebouncedRequest(requestFn, 300)
      })
      search('a')
      search('abc')
      await vi.advanceTimersByTimeAsync(300)
      expect(requestFn).toHaveBeenCalledTimes(1)
      expect(requestFn).toHaveBeenCalledWith('abc')

      search('cancel-me')
      search.cancel()
      await vi.advanceTimersByTimeAsync(300)
      expect(requestFn).toHaveBeenCalledTimes(1)

      search('disposed')
      scope.stop()
      await vi.advanceTimersByTimeAsync(300)
      expect(requestFn).toHaveBeenCalledTimes(1)
    } finally {
      vi.useRealTimers()
    }

    expect(await runSafely(() => Promise.resolve('data'), '失败')).toBe('data')
    expect(await runSafely(() => Promise.reject(Object.assign(new Error('c'), { code: 'ERR_CANCELED' })), '失败')).toBeUndefined()
    expect(message.error).not.toHaveBeenCalled()

    expect(await runWithGlobalMask(() => Promise.reject(new Error('boom')), '加载中...', '加载失败')).toBeUndefined()
    expect(loadingMock.store.showLoading).toHaveBeenCalledWith('加载中...')
    expect(loadingMock.store.hideLoading).toHaveBeenCalledTimes(1)
    expect(message.error).toHaveBeenCalledWith({ content: '加载失败', key: 'request-error' })
  })
})
