/**
 * 路由路径常量
 * 集中管理所有路由路径，避免硬编码字符串分散在各处
 */
export const ROUTES = {
  HOME: '/',
  LOGIN: '/login',
  WECHAT_LOGIN: '/login/wechat',
  REGISTER: '/register',
  FORGET: '/forget',
  DASHBOARD: '/dashboard',
  USER: '/user',
  DEVICE: '/device',
  ROLE: '/role',
  TEMPLATE: '/template',
  MEMORY_CHAT: '/memory/chat',
  CONFIG_MODEL: '/config/model',
  CONFIG_AGENT: '/config/agent',
  CONFIG_STT: '/config/stt',
  CONFIG_TTS: '/config/tts',
  CONFIG_OSS: '/config/oss',
  CHAT: '/chat',
  AUTH_ROLE: '/auth-role',
  SETTING_ACCOUNT: '/setting/account',
  ERROR_403: '/403',
  ERROR_404: '/404',
} as const

/** 主布局下的子路由写相对路径，由 ROUTES 去掉开头的斜杠得到 */
export function childPath(path: string): string {
  return path.replace(/^\//, '')
}

/**
 * 登录后的默认落地路由
 * 管理员进仪表盘，普通用户进智能体列表
 */
export function defaultRouteFor(isAdmin: boolean): string {
  return isAdmin ? ROUTES.DASHBOARD : ROUTES.DEVICE
}
