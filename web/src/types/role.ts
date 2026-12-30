import type { PageQueryParams } from './api'

export type RoleModelType = 'llm' | 'agent'
export type VoiceProvider = 'edge' | 'aliyun' | 'aliyun-nls' | 'volcengine' | 'xfyun' | 'minimax' | 'tencent' | 'sherpa-onnx'

// 语音性别
export type VoiceGender = '' | 'male' | 'female'

/** 对应后端 RoleResp */
export interface Role {
  createTime?: string
  updateTime?: string
  roleId: number
  avatar?: string
  roleName: string
  roleDesc?: string
  voiceName?: string
  /** 1 启用 0 禁用 */
  state?: '0' | '1'
  ttsId?: number
  modelId?: number
  modelName?: string
  sttId?: number
  sttHotwords?: string
  temperature?: number
  topP?: number
  vadEnergyTh?: number
  vadSpeechTh?: number
  vadSilenceTh?: number
  vadSilenceMs?: number
  inactiveTimeoutSeconds?: number
  modelProvider?: string
  ttsProvider?: string
  isDefault?: '0' | '1'
  totalDevice?: number
  ttsPitch?: number
  ttsSpeed?: number
}

export interface RoleQueryParams extends PageQueryParams {
  roleName?: string
  isDefault?: number
}

export interface VoiceOption {
  label?: string
  value?: string
  gender: VoiceGender
  provider: VoiceProvider
  ttsId?: number
  model?: string
}

export interface ModelOption {
  label: string
  value: number
  desc?: string
  type: RoleModelType
  provider: string
  configName?: string
  configDesc?: string
  agentName?: string
  agentDesc?: string
}

export interface SttOption {
  label: string
  value: number
  desc?: string
  /** 识别服务商，本地识别为空；决定热词输入框显不显示 */
  provider?: string
}

/** 服务端本地语音识别状态，对应后端 LocalSttResp */
export interface LocalStt {
  provider: 'sherpa-onnx' | 'vosk' | null
  available: boolean
}

export interface RoleFormData {
  roleId?: number
  roleName: string
  roleDesc?: string
  avatar?: string
  isDefault: boolean
  modelType: RoleModelType
  modelId?: number
  temperature?: number
  topP?: number
  sttId?: number
  sttHotwords?: string
  vadSpeechTh?: number
  vadSilenceTh?: number
  vadEnergyTh?: number
  vadSilenceMs?: number
  inactiveTimeoutSeconds?: number
  // 语音合成相关
  voiceName?: string
  ttsId?: number
  gender?: VoiceGender
  ttsPitch?: number
  ttsSpeed?: number
}

// 测试语音参数
export interface TestVoiceParams {
  voiceName: string
  ttsId: number
  message: string
  provider: string
  ttsPitch?: number
  ttsSpeed?: number
}

export interface TestVoiceResult {
  audioUrl: string
}

/**
 * 角色参数默认值，真源是后端 RoleBO（经 GET /api/role/defaults 下发），前端不自带第二份
 */
export interface RoleDefaults {
  temperature: number
  topP: number
  vadSpeechTh: number
  vadSilenceTh: number
  vadEnergyTh: number
  vadSilenceMs: number
  inactiveTimeoutSeconds?: number
  ttsPitch: number
  ttsSpeed: number
}

/**
 * 角色新增、修改的提交体，对应后端 RoleCreateReq / RoleUpdateReq：
 * 工具选择随角色一起存，不带表示这次不改
 */
export interface RoleSubmitData {
  /** 只用来拼更新路径，不进请求体 */
  roleId?: number
  roleName?: string
  roleDesc?: string
  avatar?: string
  voiceName?: string
  ttsPitch?: number
  ttsSpeed?: number
  /** 只有修改带，新建的角色一律启用 */
  state?: '0' | '1'
  ttsId?: number
  modelId?: number
  sttId?: number
  sttHotwords?: string
  temperature?: number
  topP?: number
  vadEnergyTh?: number
  vadSpeechTh?: number
  vadSilenceTh?: number
  vadSilenceMs?: number
  inactiveTimeoutSeconds?: number
  isDefault?: '0' | '1'
  excludeTools?: string[]
}

/** 角色选项，下拉与名称回显用，对应后端 RoleOptionResp */
export interface RoleOption {
  roleId: number
  roleName: string
  roleDesc?: string
  avatar?: string
  /** 1 默认 0 非默认 */
  isDefault: '0' | '1'
}
