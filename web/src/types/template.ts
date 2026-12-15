/** 对应后端 TemplateResp */
export interface PromptTemplate {
  templateId?: number
  templateName: string
  category: string
  templateDesc?: string
  templateContent: string
  /** 1 默认 0 非默认 */
  isDefault: '0' | '1'
  /** 1 启用 0 禁用 */
  state?: '0' | '1'
  createTime?: string
  updateTime?: string
}

import type { PageQueryParams } from './api'

export interface TemplateQuery extends PageQueryParams {
  templateName?: string
  category?: string
}

export interface TemplateFormData {
  templateName: string
  category: string
  customCategory?: string
  templateDesc?: string
  templateContent: string
  isDefault: boolean
}

export interface CategoryOption {
  label: string
  value: string
}

/** 提示词模板选项，选中后把内容填进角色描述，对应后端 TemplateOptionResp */
export interface TemplateOption {
  templateId: number
  templateName: string
  templateContent: string
  /** 1 默认 0 非默认 */
  isDefault: '0' | '1'
}
