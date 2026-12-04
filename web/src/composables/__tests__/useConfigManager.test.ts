import { beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string) => key }) }))
vi.mock('ant-design-vue', () => ({
  message: { error: vi.fn(), success: vi.fn() },
  Modal: { confirm: vi.fn() },
}))
vi.mock('@/store/loading', () => ({
  useLoadingStore: () => ({ showLoading: vi.fn(), hideLoading: vi.fn() }),
}))
vi.mock('@/services/request', () => ({
  shouldIgnoreRequestError: vi.fn(() => false),
  isForbiddenError: vi.fn(() => false),
  takeOverFailure: vi.fn((error: unknown) => (error as { apiResponse?: unknown }).apiResponse),
}))
vi.mock('@/services/config', () => ({
  queryConfigs: vi.fn(),
  updateConfig: vi.fn(),
  deleteConfig: vi.fn(),
}))
vi.mock('@/locales', () => ({
  i18n: { global: { t: (key: string) => key } },
}))

import { Modal, message } from 'ant-design-vue'
import { deleteConfig, queryConfigs, updateConfig } from '@/services/config'
import { useConfigManager } from '../useConfigManager'

const queryConfigsMock = vi.mocked(queryConfigs)
const updateConfigMock = vi.mocked(updateConfig)
const deleteConfigMock = vi.mocked(deleteConfig)
const confirmMock = vi.mocked(Modal.confirm)

const pageOk = () => Promise.resolve({ code: 200, message: 'ok', data: { list: [], total: 0 } })

describe('useConfigManager', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    queryConfigsMock.mockImplementation(pageOk as never)
  })

  it('跨实例共享模型目录索引并按模型类型隔离桶，非 llm 使用静态选项不进入加载态', async () => {
    const first = useConfigManager('llm')
    const second = useConfigManager('llm')
    await vi.waitFor(() => expect(first.typeOptionsLoading.value).toBe(false))
    expect(second.typeOptionsLoading.value).toBe(false)

    const chat = first.getModelsByProviderAndType('OpenAI', 'chat')
    expect(chat.length).toBeGreaterThan(0)
    expect(chat.every(m => m.model_type === 'chat')).toBe(true)
    expect(second.getModelsByProviderAndType('OpenAI', 'chat')).toBe(chat)
    expect(second.typeOptions.value).toBe(first.typeOptions.value)
    expect(first.getModelsByProviderAndType('not-a-provider', 'chat')).toEqual([])

    const oss = useConfigManager('oss')
    expect(oss.typeOptionsLoading.value).toBe(false)
    expect(oss.typeOptions.value.some(item => item.value === 'local')).toBe(true)
  })

  it('删除与切换默认对象存储遇到 4090 待确认码时弹窗二次确认，确认带 confirm=true 重发、取消保持不变', async () => {
    deleteConfigMock
      .mockResolvedValueOnce({ code: 4090, message: '还有历史文件', data: null } as never)
      .mockResolvedValueOnce({ code: 200, message: 'ok', data: null } as never)
    confirmMock.mockImplementationOnce(((props: { onOk?: () => void }) => {
      props.onOk?.()
      return { destroy: vi.fn(), update: vi.fn() }
    }) as never)

    const oss = useConfigManager('oss')
    await oss.deleteConfig(3)
    expect(deleteConfigMock.mock.calls).toEqual([[3, false], [3, true]])
    expect(message.success).toHaveBeenCalledWith('common.deleteSuccess')

    vi.clearAllMocks()
    updateConfigMock.mockResolvedValueOnce({ code: 4090, message: '还有历史文件', data: null } as never)
    confirmMock.mockImplementationOnce(((props: { onCancel?: () => void }) => {
      props.onCancel?.()
      return { destroy: vi.fn(), update: vi.fn() }
    }) as never)
    await oss.setAsDefault({ configId: 3, configName: 'cos' } as never)
    expect(updateConfigMock).toHaveBeenCalledTimes(1)
    expect(message.error).not.toHaveBeenCalled()
    expect(queryConfigsMock).not.toHaveBeenCalled()
  })

  it('常规删除、设默认与失败提示：tts 跳过设默认，传输异常复用统一 key 提示维护', async () => {
    const llm = useConfigManager('llm')
    deleteConfigMock.mockResolvedValueOnce({ code: 500, message: '删不掉', data: null } as never)
    await llm.deleteConfig(7)
    expect(message.error).toHaveBeenCalledWith('删不掉')
    expect(queryConfigsMock).not.toHaveBeenCalled()

    updateConfigMock.mockResolvedValueOnce({ code: 200, message: 'ok', data: null } as never)
    await llm.setAsDefault({ configId: 3, configName: 'gpt', modelType: 'chat' } as never)
    expect(updateConfigMock).toHaveBeenCalledWith(
      { configId: 3, configType: 'llm', modelType: 'chat', isDefault: '1' },
      false,
    )
    expect(message.success).toHaveBeenCalledWith('common.setDefaultSuccess')
    expect(queryConfigsMock).toHaveBeenCalledTimes(1)

    vi.clearAllMocks()
    const tts = useConfigManager('tts')
    await tts.setAsDefault({ configId: 3, configName: 'v', modelType: 'chat' } as never)
    expect(updateConfigMock).not.toHaveBeenCalled()

    updateConfigMock.mockRejectedValueOnce(new Error('boom'))
    await llm.setAsDefault({ configId: 3, configName: 'gpt', modelType: 'chat' } as never)
    expect(message.error).toHaveBeenCalledWith({ content: 'common.serverMaintenance', key: 'request-error' })
    expect(llm.loading.value).toBe(false)
  })
})
