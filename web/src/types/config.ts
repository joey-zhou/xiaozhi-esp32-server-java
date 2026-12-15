import type { PageQueryParams } from './api'

/**
 * 配置类型
 */
export type ConfigType = 'llm' | 'stt' | 'tts' | 'agent' | 'oss'
export type ConfigModelType = 'chat' | 'vision' | 'intent' | 'embedding'

/**
 * 配置的具名字段，列表出参与编辑表单共用
 */
interface ConfigFields {
  configId?: number
  configType: ConfigType
  provider: string
  configName: string
  configDesc?: string
  modelType?: ConfigModelType
  /** 1 启用 0 禁用 */
  state?: '0' | '1'
  createTime?: string
  // API相关字段
  appId?: string
  apiKey?: string
  apiSecret?: string
  ak?: string
  sk?: string
  apiUrl?: string
  projectId?: string
  region?: string
  enableThinking?: boolean
  // 提交时按模型清单静默带上，页面不展示不可编辑
  contextLength?: number
  imageInput?: boolean
  // 表单字段由 config/providerConfig.ts 的 ConfigField.name 驱动，动态下标取值靠这条索引签名。
  // 类型是上面全部具名字段的并集，TS 要求具名属性必须可赋给索引签名
  [key: string]: string | number | boolean | undefined
}

/** 对应后端 ConfigResp，也是提交体 */
export interface Config extends ConfigFields {
  /** 1 默认 0 非默认 */
  isDefault?: '0' | '1'
}

/** 配置编辑表单：是否默认用开关，提交时转成 '0'/'1' */
export interface ConfigFormData extends Partial<ConfigFields> {
  isDefault: boolean
}

/**
 * 配置查询参数
 */
export interface ConfigQueryParams extends PageQueryParams {
  configType: ConfigType
  provider?: string
  configName?: string
  modelType?: string,
  state?: string
}

/**
 * 配置字段定义
 */
export interface ConfigField {
  name: string
  label: string
  required: boolean
  inputType?: string  // 'text' | 'password' | 'select'
  placeholder?: string
  span?: number
  help?: string
  suffix?: string
  defaultUrl?: string
  options?: Array<{ label: string; value: string }>  // 下拉选项（当 inputType 为 'select' 时使用）
}

/**
 * 配置类型信息
 */
export interface ConfigTypeInfo {
  label: string
  permissionPrefix?: string
  typeOptions?: Array<{ value: string; label: string; key?: string; configNameOptions?: string[] }>
  typeFields?: Record<string, ConfigField[]>
}

/**
 * 模型选项（LLM 工厂里的模型名，仅 value/label 两个字段）
 * 与 types/role.ts 的 ModelOption（角色可选的模型配置记录）是两码事，故单独命名
 */
export interface LlmModelOption {
  value: string
  label: string
}

/**
 * LLM 工厂模型信息
 */
export interface LLMModel {
  llm_name: string
  model_type: string
  max_tokens?: number
  is_tools?: boolean
  tags?: string
}

/**
 * LLM 工厂信息
 */
export interface LLMFactory {
  name: string
  llm: LLMModel[]
  url?: string
  rank?: string
  status?: string
}

/** 配置选项，选模型、选合成与识别服务用，对应后端 ConfigOptionResp */
export interface ConfigOption {
  configId: number
  configName: string
  configDesc?: string
  provider: string
  modelType?: ConfigModelType
}

/** 配置选项的查询条件，对应后端 ConfigOptionReq */
export interface ConfigOptionQuery {
  configType: ConfigType
  modelType?: ConfigModelType
}
