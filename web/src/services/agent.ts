/**
 * 智能体管理相关服务
 */
import { http } from './request'
import api from './api'
import type { Agent, AgentOption, AgentQueryParams } from '@/types/agent'

/**
 * 查询智能体列表
 */
export function queryAgents(params: Partial<AgentQueryParams>) {
  return http.getPage<Agent>(api.agent, params)
}

/**
 * 某个平台的智能体选项，角色选模型一次取全
 */
export function queryAgentOptions(provider: string) {
  return http.getList<AgentOption>(`${api.agent}/options`, { provider })
}
