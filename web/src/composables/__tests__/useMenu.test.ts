import { defineComponent, h } from 'vue'
import { mount } from '@vue/test-utils'
import { createMemoryHistory, createRouter } from 'vue-router'
import { beforeEach, describe, expect, it, vi } from 'vitest'

const userStoreMock = vi.hoisted(() => ({
  token: 'token-1',
  isAdmin: false,
  hasPermission: vi.fn((key: string) => key === 'system:device' || key === 'system:role'),
  hasAnyPermission: vi.fn((keys: string[]) => keys.includes('system:device') || keys.includes('system:role')),
}))

vi.mock('@/store/user', () => ({ useUserStore: () => userStoreMock }))

import { useMenu } from '../useMenu'

const Empty = defineComponent({ render: () => h('div') })

function buildRouter() {
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      {
        path: '/',
        component: Empty,
        children: [
          { path: 'device', name: 'device', component: Empty, meta: { title: 'device', permission: 'system:device' } },
          { path: 'role', name: 'role', component: Empty, meta: { title: 'role', permission: 'system:role', parent: 'router.parent.roleManagement' } },
          { path: 'chat', name: 'chat', component: Empty, meta: { title: 'chat', permission: 'system:chat' } },
          { path: 'user', name: 'user', component: Empty, meta: { title: 'user', isAdmin: true, parent: 'router.parent.settings' } },
        ],
      },
    ],
  })
}

async function mountMenu(initialPath = '/device') {
  const router = buildRouter()
  await router.push(initialPath)
  let menu!: ReturnType<typeof useMenu>
  mount(defineComponent({
    setup() {
      menu = useMenu()
      return () => h('div')
    },
  }), { global: { plugins: [router] } })
  return { menu, router }
}

describe('useMenu', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    userStoreMock.token = 'token-1'
    userStoreMock.isAdmin = false
    userStoreMock.hasPermission.mockImplementation((key: string) => key === 'system:device' || key === 'system:role')
    userStoreMock.hasAnyPermission.mockImplementation((keys: string[]) => keys.includes('system:device') || keys.includes('system:role'))
  })

  it('侧边栏与路由守卫同一份准入判定：过滤管理员页与无权限页，裁剪空父菜单并保留有子项父菜单', async () => {
    const { menu } = await mountMenu()

    expect(menu.menuItems.value.map(item => item.name)).toEqual(['device', 'router.parent.roleManagement'])
    expect(menu.menuItems.value[1]?.children?.map(item => item.name)).toEqual(['role'])
  })

  it('未登录（无 token）时按统一准入判定拦截所有受保护菜单', async () => {
    userStoreMock.token = ''
    const { menu } = await mountMenu()

    expect(menu.menuItems.value).toEqual([])
  })

  it('根级父菜单按手风琴模式展开，切换路由时自动同步展开当前父菜单', async () => {
    const { menu, router } = await mountMenu('/device')
    expect(menu.openKeys.value).toEqual([])

    menu.handleOpenChange(['router.parent.roleManagement'])
    expect(menu.openKeys.value).toEqual(['router.parent.roleManagement'])

    menu.handleOpenChange(['router.parent.roleManagement', 'router.parent.settings'])
    expect(menu.openKeys.value).toEqual(['router.parent.settings'])

    await router.push('/role')
    expect(menu.openKeys.value).toEqual(['router.parent.roleManagement'])
  })
})
