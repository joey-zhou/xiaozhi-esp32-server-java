import { http } from './request'
import api from './api'
import type { User, UserQueryParams, UserState, UpdateUserParams, LoginResponse, WechatAuthorize } from '@/types/user'

/**
 * 用户登录
 */
export function login(data: { username: string; password: string }) {
  return http.post<LoginResponse>(api.user.login, data)
}

/**
 * 手机号验证码登录
 */
export function telLogin(data: { tel: string; code: string }) {
  return http.post<LoginResponse>(api.user.telLogin, data)
}

/**
 * 微信扫码登录：取二维码页地址，扫完带着 code 与 state 回到 redirectUri
 */
export function getWechatAuthorizeUrl(redirectUri: string) {
  return http.get<WechatAuthorize>(`${api.user.wxWebLogin}/authorize`, { redirectUri })
}

/**
 * 微信扫码登录：用回调带回的 code 与 state 换登录态
 */
export function wechatWebLogin(data: { code: string; state: string }) {
  return http.post<LoginResponse>(api.user.wxWebLogin, data)
}

/**
 * 检查Token有效性
 * 用于页面刷新时验证登录状态
 */
export function checkToken() {
  return http.get<LoginResponse>(api.user.checkToken)
}

/**
 * 注销当前会话。
 * 只清前端存储不够：不调它服务端的 Sa-Token 会话仍然有效，旧 token 还能继续用
 */
export function logout() {
  return http.post(api.user.logout)
}

/**
 * 用户注册
 */
export function register(data: {
  name: string
  username: string
  email: string
  tel?: string
  password: string
  verifyCode: string
}) {
  // 后端期望的参数名是 code，前端使用 verifyCode 更语义化
  const { verifyCode, tel, ...rest } = data
  // 手机号为选填项：后端 @Pattern 对空字符串会校验失败（null 才会跳过），
  // 因此未填写时不要发送该字段，避免误报“手机号格式不正确”
  const payload: Record<string, unknown> = { ...rest, code: verifyCode }
  if (tel) {
    payload.tel = tel
  }
  return http.post(api.user.root, payload)
}

/**
 * 重置密码
 */
export function resetPassword(data: {
  email: string
  code: string
  password: string
}) {
  return http.post(api.user.resetPassword, data)
}

/**
 * 检查用户是否存在
 */
export function checkUser(data: { username?: string; email?: string }) {
  return http.get(api.user.checkUser, data)
}

/**
 * 发送邮箱验证码
 */
export function sendEmailCaptcha(data: { email: string; type: string }) {
  return http.post(api.user.sendEmailCaptcha, data)
}

/**
 * 发送短信验证码
 */
export function sendSmsCaptcha(data: { tel: string; type: string }) {
  return http.post(api.user.sendSmsCaptcha, data)
}

/**
 * 查询用户列表
 */
export function queryUsers(params: Partial<UserQueryParams>) {
  return http.getPage<User>(api.user.root, params)
}

/**
 * 启用或禁用账号，禁用后该账号已登录的会话立即失效
 */
export function updateUserState(userId: number, state: UserState) {
  return http.put<User>(`${api.user.root}/${userId}/state`, null, { params: { state } })
}

/**
 * 更新用户信息
 */
export function updateUser(data: Partial<UpdateUserParams>) {
  const { userId, ...updateData } = data
  return http.put(`${api.user.root}/${userId}`, updateData)
}
