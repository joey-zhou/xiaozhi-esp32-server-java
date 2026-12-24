import { beforeEach, describe, expect, it, vi } from 'vitest'
import { message } from 'ant-design-vue'

const routerMock = vi.hoisted(() => ({
  push: vi.fn(),
  replace: vi.fn(),
  resolve: vi.fn(),
  currentRoute: { value: { query: {} as Record<string, string> } },
}))

/** 照 store 的语义：写入用户信息后 isAdmin 跟着变，落地页据此计算 */
const userStoreMock = vi.hoisted(() => {
  const store = {
    isAdmin: false,
    token: '',
    setUserInfo: vi.fn((user: { isAdmin?: string } | null) => {
      store.isAdmin = user?.isAdmin === '1'
    }),
    setPermissions: vi.fn(),
    setAuthRole: vi.fn(),
    setToken: vi.fn((token: string) => {
      store.token = token
    }),
    clearUserInfo: vi.fn(),
    clearToken: vi.fn(),
    hasPermission: vi.fn(() => false),
    hasAnyPermission: vi.fn(() => false),
  }
  return store
})

const userApiMock = vi.hoisted(() => ({
  login: vi.fn(),
  logout: vi.fn(),
  telLogin: vi.fn(),
  register: vi.fn(),
  resetPassword: vi.fn(),
  getWechatAuthorizeUrl: vi.fn(),
  wechatWebLogin: vi.fn(),
}))

vi.mock('vue-router', () => ({ useRouter: () => routerMock }))
vi.mock('@/store/user', () => ({ useUserStore: () => userStoreMock }))
vi.mock('@/services/user', () => ({
  login: userApiMock.login,
  logout: userApiMock.logout,
  telLogin: userApiMock.telLogin,
  register: userApiMock.register,
  resetPassword: userApiMock.resetPassword,
  getWechatAuthorizeUrl: userApiMock.getWechatAuthorizeUrl,
  wechatWebLogin: userApiMock.wechatWebLogin,
}))

import { useAuth } from '../useAuth'

function loginResponse(isAdmin: string) {
  return {
    code: 200,
    data: {
      user: { userId: 1, name: 'admin', isAdmin },
      permissions: [],
      authRole: null,
      token: 'token-1',
    },
  }
}

describe('useAuth', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    localStorage.clear()
    routerMock.currentRoute.value.query = {}
    routerMock.resolve.mockReturnValue({ meta: {} })
  })

  it('勾选记住我只把用户名写进 localStorage，不落任何形式的密码', async () => {
    userApiMock.login.mockResolvedValue(loginResponse('1'))

    const { login } = useAuth()
    await login({ username: 'admin', password: 'super-secret', rememberMe: true })

    expect(localStorage.getItem('username')).toContain('admin')
    expect(JSON.stringify(localStorage)).not.toContain('super-secret')
    expect(localStorage.getItem('rememberMe')).toBeNull()
  })

  it('取消记住我时清掉已存的用户名', async () => {
    localStorage.setItem('username', 'admin')
    userApiMock.login.mockResolvedValue(loginResponse('1'))

    const { login } = useAuth()
    await login({ username: 'admin', password: 'pwd', rememberMe: false })

    expect(localStorage.getItem('username')).toBe('')
  })

  it('回填只给用户名，并清掉历史版本存下的密码密文', () => {
    localStorage.setItem('username', 'admin')
    localStorage.setItem('rememberMe', 'ciphertext')

    const { getRememberedCredentials } = useAuth()
    const credentials = getRememberedCredentials()

    expect(credentials).toEqual({ username: 'admin', rememberMe: true })
    expect(credentials).not.toHaveProperty('password')
    expect(localStorage.getItem('rememberMe')).toBeNull()
  })

  it('管理员落地仪表盘，普通用户落地设备列表', async () => {
    userApiMock.login.mockResolvedValue(loginResponse('1'))
    const { login } = useAuth()
    await login({ username: 'admin', password: 'pwd' })
    expect(routerMock.push).toHaveBeenLastCalledWith('/dashboard')

    userApiMock.login.mockResolvedValue(loginResponse('0'))
    await login({ username: 'user', password: 'pwd' })
    expect(routerMock.push).toHaveBeenLastCalledWith('/device')
  })

  it('redirect 指向无权限页面时退到 403（与路由守卫的兜底目标保持一致）', async () => {
    routerMock.currentRoute.value.query = { redirect: '/user' }
    routerMock.resolve.mockReturnValue({ path: '/user', fullPath: '/user', meta: { permission: 'system:user' } })
    userStoreMock.hasPermission.mockReturnValue(false)
    userApiMock.login.mockResolvedValue(loginResponse('0'))

    const { login } = useAuth()
    await login({ username: 'user', password: 'pwd' })

    expect(routerMock.push).toHaveBeenCalledWith('/403')
  })

  it('redirect 有权限时按 redirect 跳转，且带 query 的深链原样保留', async () => {
    routerMock.currentRoute.value.query = { redirect: '/user?id=5' }
    routerMock.resolve.mockReturnValue({ meta: { permission: 'system:user' } })
    userStoreMock.hasPermission.mockReturnValue(true)
    userApiMock.login.mockResolvedValue(loginResponse('0'))

    const { login } = useAuth()
    await login({ username: 'user', password: 'pwd' })

    expect(routerMock.push).toHaveBeenCalledWith('/user?id=5')
  })

  it('登录业务码失败时不写会话、不跳转，只弹后端文案', async () => {
    userApiMock.login.mockResolvedValue({ code: 400, data: null, message: '用户名或密码错误' })

    const { login } = useAuth()

    expect(await login({ username: 'admin', password: 'wrong' })).toBe(false)
    expect(userStoreMock.setToken).not.toHaveBeenCalled()
    expect(routerMock.push).not.toHaveBeenCalled()
    expect(message.error).toHaveBeenCalledWith('用户名或密码错误')
  })

  it('HTTP 失败已由拦截器提示，登录不再叠第二条', async () => {
    userApiMock.login.mockRejectedValue(new Error('Request failed with status code 400'))

    const { login } = useAuth()

    expect(await login({ username: 'admin', password: 'wrong' })).toBe(false)
    expect(userStoreMock.setToken).not.toHaveBeenCalled()
    expect(routerMock.push).not.toHaveBeenCalled()
    expect(message.error).not.toHaveBeenCalled()
  })

  it('账号密码登录与手机号登录写入同一套会话状态', async () => {
    userApiMock.login.mockResolvedValue(loginResponse('1'))
    userApiMock.telLogin.mockResolvedValue(loginResponse('1'))

    const { login, telLogin } = useAuth()
    await login({ username: 'admin', password: 'pwd' })
    await telLogin({ tel: '13800000000', code: '123456' })

    expect(userStoreMock.setToken).toHaveBeenCalledTimes(2)
    expect(userStoreMock.setPermissions).toHaveBeenCalledTimes(2)
    expect(userStoreMock.setAuthRole).toHaveBeenCalledTimes(2)
    expect(routerMock.push).toHaveBeenNthCalledWith(1, '/dashboard')
    expect(routerMock.push).toHaveBeenNthCalledWith(2, '/dashboard')
  })

  it('微信扫码登录把登录后要去的页面带进回调地址，再跳到微信的二维码页', async () => {
    routerMock.currentRoute.value.query = { redirect: '/device' }
    routerMock.resolve.mockReturnValue({ href: '/login/wechat', meta: {} })
    userApiMock.getWechatAuthorizeUrl.mockResolvedValue({ code: 200, data: { url: 'https://open.weixin.qq.com/connect/qrconnect?state=s1' } })
    const assign = vi.fn()
    vi.stubGlobal('location', { origin: 'https://xz.example.com', assign })

    try {
      const { startWechatLogin } = useAuth()
      await startWechatLogin()
    } finally {
      vi.unstubAllGlobals()
    }

    expect(userApiMock.getWechatAuthorizeUrl).toHaveBeenCalledWith('https://xz.example.com/login/wechat?redirect=%2Fdevice')
    expect(assign).toHaveBeenCalledWith('https://open.weixin.qq.com/connect/qrconnect?state=s1')
  })

  it('没配扫码登录时不跳走，只弹后端给的原因', async () => {
    routerMock.resolve.mockReturnValue({ href: '/login/wechat', meta: {} })
    userApiMock.getWechatAuthorizeUrl.mockResolvedValue({ code: 409, data: null, message: '还没有配置微信扫码登录' })
    const assign = vi.fn()
    vi.stubGlobal('location', { origin: 'https://xz.example.com', assign })

    try {
      const { startWechatLogin } = useAuth()
      await startWechatLogin()
    } finally {
      vi.unstubAllGlobals()
    }

    expect(assign).not.toHaveBeenCalled()
    expect(message.error).toHaveBeenCalledWith('还没有配置微信扫码登录')
  })

  it('扫码回调换到登录态后写入同一套会话，按 redirect 落地', async () => {
    userApiMock.wechatWebLogin.mockResolvedValue(loginResponse('0'))

    const { wechatLogin } = useAuth()
    const ok = await wechatLogin('c1', 's1')

    expect(ok).toBe(true)
    expect(userApiMock.wechatWebLogin).toHaveBeenCalledWith({ code: 'c1', state: 's1' })
    expect(userStoreMock.setToken).toHaveBeenCalledWith('token-1')
    expect(routerMock.replace).toHaveBeenCalledTimes(1)
  })
})
