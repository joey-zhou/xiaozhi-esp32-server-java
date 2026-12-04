import { beforeEach, describe, expect, it, vi } from 'vitest'

const requestMock = vi.hoisted(() => ({
  shouldIgnoreRequestError: vi.fn(() => false),
  isForbiddenError: vi.fn(() => false),
  takeOverFailure: vi.fn((error: unknown) => (error as { apiResponse?: unknown }).apiResponse),
}))

vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string) => key }) }))
vi.mock('ant-design-vue', () => ({
  message: { error: vi.fn(), success: vi.fn(), warning: vi.fn() },
}))
vi.mock('@/services/request', () => requestMock)
vi.mock('@vueuse/core', () => ({ useDebounceFn: (fn: () => void) => fn }))

import { message } from 'ant-design-vue'
import { useTable } from '../useTable'

type Row = { id: number }
const pageOk = (list: Row[], total: number) => ({ code: 200, message: 'ok', data: { list, total } })

describe('useTable', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    requestMock.shouldIgnoreRequestError.mockReturnValue(false)
    requestMock.isForbiddenError.mockReturnValue(false)
  })

  it('按分页与最新动态查询条件拉取列表，总数缩减或归零时自动钳制页码', async () => {
    let keyword = 'first'
    const fetchFn = vi.fn().mockResolvedValue(pageOk([{ id: 1 }], 40))
    const table = useTable<Row, { keyword: string }>(fetchFn, () => ({ keyword }))

    expect(table.pagination.pageSizeOptions).toEqual(['10', '30', '50', '100', '1000'])
    table.pagination.total = 41
    table.pagination.current = 5
    await table.fetchData()
    expect(fetchFn).toHaveBeenCalledWith({ pageNo: 5, pageSize: 10, keyword: 'first' })
    expect(table.pagination.current).toBe(4)

    keyword = 'second'
    table.debouncedSearch()
    await vi.waitFor(() => expect(fetchFn).toHaveBeenCalledTimes(2))
    expect(table.pagination.current).toBe(1)
    expect(fetchFn).toHaveBeenLastCalledWith({ pageNo: 1, pageSize: 10, keyword: 'second' })

    table.onTableChange({ current: 2, pageSize: 30 })
    await vi.waitFor(() => expect(fetchFn).toHaveBeenCalledTimes(3))
    expect(fetchFn).toHaveBeenLastCalledWith({ pageNo: 2, pageSize: 30, keyword: 'second' })

    await table.loadData(vi.fn().mockResolvedValue(pageOk([], 0)))
    expect(table.pagination.current).toBe(1)
  })

  it('区分业务失败、非 2xx 原文、网络异常、403 与取消错误，并支持 retryLoad 重放最近加载', async () => {
    const table = useTable<Row>()

    await table.loadData(vi.fn().mockResolvedValue({ code: 500, message: 'boom', data: null }))
    expect(table.loadError.value).toBe('boom')
    expect(message.error).toHaveBeenLastCalledWith('boom')

    const badParam = Object.assign(new Error('400'), { apiResponse: { code: 400, message: '分页参数不合法', data: null } })
    await table.loadData(vi.fn().mockRejectedValue(badParam))
    expect(table.loadError.value).toBe('分页参数不合法')
    expect(message.error).toHaveBeenLastCalledWith({ content: '分页参数不合法', key: 'request-error' })

    vi.clearAllMocks()
    requestMock.isForbiddenError.mockReturnValueOnce(true)
    await table.loadData(vi.fn().mockRejectedValue(new Error('forbidden')))
    expect(table.loadError.value).toBe('error.forbidden')
    expect(message.error).not.toHaveBeenCalled()

    requestMock.shouldIgnoreRequestError.mockReturnValueOnce(true)
    await table.loadData(vi.fn().mockRejectedValue(new Error('canceled')))
    expect(table.loadError.value).toBeNull()

    const adHocFetch = vi.fn()
      .mockRejectedValueOnce(new Error('Network Error'))
      .mockResolvedValueOnce(pageOk([{ id: 9 }], 1))
    await table.loadData(adHocFetch)
    expect(table.loadError.value).toBe('common.loadDataFailed')

    await table.retryLoad()
    expect(adHocFetch).toHaveBeenCalledTimes(2)
    expect(table.loadError.value).toBeNull()
    expect(table.data.value).toEqual([{ id: 9 }])
  })

  it('并发竞态：丢弃过期请求的成功与失败响应', async () => {
    const table = useTable<Row>()
    let resolveSlow!: (v: ReturnType<typeof pageOk>) => void
    let rejectStale!: (e: unknown) => void

    const slow = table.loadData(() => new Promise<ReturnType<typeof pageOk>>(r => { resolveSlow = r }))
    await table.loadData(async () => pageOk([{ id: 2 }], 1))
    resolveSlow(pageOk([{ id: 1 }], 99))
    await slow
    expect(table.data.value).toEqual([{ id: 2 }])

    vi.clearAllMocks()
    const failingStale = table.loadData(() => new Promise<ReturnType<typeof pageOk>>((_r, rej) => { rejectStale = rej }))
    await table.loadData(async () => pageOk([{ id: 3 }], 1))
    rejectStale(new Error('boom'))
    await failingStale
    expect(message.error).not.toHaveBeenCalled()
    expect(table.loading.value).toBe(false)
  })
})
