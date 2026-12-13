import { beforeEach, describe, expect, it, vi } from 'vitest'

const serviceMock = vi.hoisted(() => ({
  queryConfigs: vi.fn(),
  queryAgents: vi.fn(),
  querySherpaVoices: vi.fn(),
  queryLocalStt: vi.fn(),
}))

vi.mock('@/services/config', () => ({ queryConfigs: serviceMock.queryConfigs }))
vi.mock('@/services/agent', () => ({ queryAgents: serviceMock.queryAgents }))
vi.mock('@/services/role', () => ({
  querySherpaVoices: serviceMock.querySherpaVoices,
  queryLocalStt: serviceMock.queryLocalStt,
}))

import { message } from 'ant-design-vue'
import { useRoleManager } from '../useRoleManager'

const page = (list: unknown[]) => ({ code: 200, message: 'ok', data: { list, total: list.length } })

const EDGE_JSON = [
  { Locale: 'zh-CN', ShortName: 'zh-CN-XiaoxiaoNeural', Gender: 'Female' },
  { Locale: 'en-US', ShortName: 'en-US-JennyNeural', Gender: 'Female' },
]
const ALIYUN_JSON = [{ label: '知厨', value: 'zhichu', gender: 'male' }]

function stubVoiceJsonFetch() {
  const fetchMock = vi.fn(async (url: string) => ({
    ok: true,
    json: async () => (url.includes('edge') ? EDGE_JSON : ALIYUN_JSON),
  }))
  vi.stubGlobal('fetch', fetchMock)
  return fetchMock
}

describe('useRoleManager', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    serviceMock.querySherpaVoices.mockResolvedValue({ code: 200, message: 'ok', data: [] })
    serviceMock.queryLocalStt.mockResolvedValue({ code: 200, message: 'ok', data: { provider: 'sherpa-onnx', available: true } })
  })

  it('对话模型与智能体合并降级：单源异常不阻塞全局，重复加载不累加', async () => {
    serviceMock.queryConfigs.mockResolvedValue(
      page([{ configId: 1, configName: 'gpt', modelType: 'chat', provider: 'openai' }]),
    )
    serviceMock.queryAgents.mockImplementation(async ({ provider }: { provider: string }) => {
      if (provider === 'coze') throw new Error('coze down')
      if (provider === 'dify') return page([{ configId: 2, agentName: 'dify-bot', provider: 'dify' }])
      return page([])
    })

    const { allModels, loadAllModels } = useRoleManager()
    await loadAllModels()
    expect(allModels.value.map(m => m.value)).toEqual([1, 2])
    expect(message.error).toHaveBeenCalledTimes(1)

    serviceMock.queryAgents.mockResolvedValue(page([]))
    await loadAllModels()
    expect(allModels.value.map(m => m.value)).toEqual([1])
  })

  it('按需加载并跨实例缓存静态音色清单，区分中文 Edge 与已配置 TTS 提供商', async () => {
    const fetchMock = stubVoiceJsonFetch()
    serviceMock.queryConfigs.mockResolvedValue(page([{ configId: 9, provider: 'aliyun' }]))

    const first = useRoleManager()
    await first.loadAllVoices()
    expect(fetchMock.mock.calls.map(([url]) => url)).toEqual([
      '/static/assets/edgeVoicesList.json',
      '/static/assets/aliyunVoicesList.json',
    ])
    expect(first.allVoices.value).toEqual([
      { label: 'Xiaoxiao (zh-CN)', value: 'zh-CN-XiaoxiaoNeural', gender: 'female', provider: 'edge', ttsId: -1 },
      { label: '知厨', value: 'zhichu', gender: 'male', provider: 'aliyun', ttsId: 9 },
    ])
    expect(first.ttsIdOf('zh-CN-XiaoxiaoNeural')).toBe(-1)
    expect(first.ttsIdOf('zhichu')).toBe(9)
    expect(first.ttsIdOf('non-existent')).toBeUndefined()

    const second = useRoleManager()
    await second.loadAllVoices()
    expect(fetchMock).toHaveBeenCalledTimes(2)
  })

  it('区分未配置静默退化与请求异常保留旧清单，并统一提供商展示名与标签色', async () => {
    stubVoiceJsonFetch()
    const manager = useRoleManager()

    // 非 200 静默退化：TTS 仅剩 edge，STT 仅留本地识别
    serviceMock.queryConfigs.mockResolvedValue({ code: 500, message: 'empty', data: null })
    await manager.loadAllVoices()
    await manager.loadSttOptions()
    expect(manager.allVoices.value.map(v => v.provider)).toEqual(['edge'])
    expect(manager.sttOptions.value).toEqual([{ label: 'role.localSttSenseVoice', value: -1, desc: 'role.localSttDesc' }])
    expect(message.error).not.toHaveBeenCalled()

    // 无本地模型时清空本地识别选项
    serviceMock.queryConfigs.mockResolvedValue(page([{ configId: 3, configName: '火山', configDesc: 'd' }]))
    serviceMock.queryLocalStt.mockResolvedValueOnce({ code: 200, message: 'ok', data: { provider: null, available: false } })
    await manager.loadSttOptions()
    expect(manager.sttOptions.value.map(o => o.label)).toEqual(['火山'])
    expect(manager.localSttAvailable.value).toBe(false)

    // 请求抛错保留上一次清单并报错
    const prevStt = manager.sttOptions.value
    serviceMock.queryConfigs.mockRejectedValueOnce(new Error('network'))
    await manager.loadSttOptions()
    expect(manager.sttOptions.value).toBe(prevStt)
    expect(message.error).toHaveBeenCalledWith(expect.objectContaining({ content: 'role.loadSttFailed' }))

    expect(manager.formatProviderName('edge')).toBe('微软Edge')
    expect(manager.formatProviderName('aliyun-nls')).toBe('阿里云NLS')
    expect(manager.formatProviderName('unknown')).toBe('Unknown')
    expect(manager.getVoiceTagColor('volcengine')).toBe('blue')
    expect(manager.getVoiceTagColor()).toBe('green')
  })
})
