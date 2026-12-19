import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mount, flushPromises, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createRouter, createMemoryHistory, type Router } from 'vue-router'
import PrimeVue from 'primevue/config'
import Aura from '@primeuix/themes/aura'
import ForcePasswordChangeView from '../ForcePasswordChangeView.vue'
import * as authApi from '@/api/auth'
import * as usersApi from '@/api/users'
import PasswordComplexityForm from '@/components/auth/PasswordComplexityForm.vue'
import {
  PASSWORD_CHANGE_APPLYING_MESSAGE,
  rememberPasswordChangeRedirect,
  sentToPasswordChange,
} from '@/utils/passwordChange'
import type { UserInfo } from '@/types'

vi.mock('@/api/auth', () => ({
  getProviders: vi.fn(),
  getProviderRedirect: vi.fn(),
  login: vi.fn(),
  getMe: vi.fn(),
}))

vi.mock('@/api/users', () => ({
  changePassword: vi.fn(),
}))

let wrapper: VueWrapper | null = null

/** What `/auth/me` answers. */
function me(mustChange: boolean): UserInfo {
  return {
    name: 'admin',
    context: 'local',
    permissions: {},
    must_change_password: mustChange,
  } as unknown as UserInfo
}

/** The change page, opened by a page load as the API client opens it. */
async function openChangePage(): Promise<{ router: Router; view: VueWrapper }> {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/auth/change-password', name: 'force-change-password', component: ForcePasswordChangeView },
      { path: '/', name: 'dashboard', component: { template: '<div />' } },
    ],
  })
  await router.push('/auth/change-password')
  wrapper = mount(ForcePasswordChangeView, {
    global: { plugins: [[PrimeVue, { theme: { preset: Aura } }], router] },
  })
  await flushPromises()
  return { router, view: wrapper }
}

function applying(view: VueWrapper): string {
  const note = view.find('[data-testid="password-change-applying"]')
  return note.exists() ? note.text() : ''
}

describe('ForcePasswordChangeView: a password that is already changed', () => {
  beforeEach(() => {
    sessionStorage.clear()
    localStorage.clear()
    localStorage.setItem('access_token', 'access-1')
    setActivePinia(createPinia())
    vi.mocked(authApi.getMe).mockReset().mockResolvedValue(me(false))
  })

  afterEach(() => {
    wrapper?.unmount()
    wrapper = null
    vi.useRealTimers()
  })

  it('stays and says so when the API sent the person here a moment ago', async () => {
    // The loop: /auth/me says changed, a node still refuses, the client sends the person back.
    rememberPasswordChangeRedirect()

    const { router, view } = await openChangePage()

    expect(router.currentRoute.value.name, 'the page must not send the person away again')
      .toBe('force-change-password')
    expect(applying(view), 'the page must say the change is still being applied')
      .toContain(PASSWORD_CHANGE_APPLYING_MESSAGE)
  })

  it('goes on to the dashboard when the person asks to try again', async () => {
    rememberPasswordChangeRedirect()
    const { router, view } = await openChangePage()

    await view.find('[data-testid="password-change-retry"]').trigger('click')
    await flushPromises()

    expect(router.currentRoute.value.name, 'the dashboard must be opened').toBe('dashboard')
    expect(sentToPasswordChange(), 'the note must be read').toBe(false)
  })

  it('sends the person to the dashboard when nothing sent them here', async () => {
    const { router, view } = await openChangePage()

    expect(router.currentRoute.value.name, 'the dashboard must be opened').toBe('dashboard')
    expect(applying(view), 'no note on the way out').toBe('')
  })

  it('sends the person to the dashboard when the note is old', async () => {
    rememberPasswordChangeRedirect(Date.now() - 60_000)

    const { router } = await openChangePage()

    expect(router.currentRoute.value.name, 'the dashboard must be opened').toBe('dashboard')
  })

  it('shows the form to a user who must still change the password', async () => {
    rememberPasswordChangeRedirect()
    vi.mocked(authApi.getMe).mockResolvedValue(me(true))

    const { router, view } = await openChangePage()

    expect(router.currentRoute.value.name, 'the page must stay').toBe('force-change-password')
    expect(view.find('form').exists(), 'the form must be shown').toBe(true)
    expect(applying(view), 'no note for a user who must change the password').toBe('')
  })
})

describe('ForcePasswordChangeView: the change itself', () => {
  beforeEach(() => {
    sessionStorage.clear()
    localStorage.clear()
    localStorage.setItem('access_token', 'access-1')
    setActivePinia(createPinia())
    vi.mocked(usersApi.changePassword).mockReset().mockResolvedValue(undefined as never)
  })

  afterEach(() => {
    wrapper?.unmount()
    wrapper = null
  })

  it('forgets the redirect note once the password is changed', async () => {
    // The note was left by a refused API call before the person changed the password.
    rememberPasswordChangeRedirect()
    vi.mocked(authApi.getMe)
      .mockReset()
      .mockResolvedValueOnce(me(true))
      .mockResolvedValue(me(false))
    const { router, view } = await openChangePage()
    expect(view.find('form').exists(), 'the form must be shown').toBe(true)

    const form = view.findComponent(PasswordComplexityForm)
    form.vm.$emit('update:oldPassword', 'Old-Pass-2026!')
    form.vm.$emit('update:password', 'New-Pass-2026!x')
    form.vm.$emit('valid', true)
    await flushPromises()
    await view.find('form').trigger('submit')
    await flushPromises()

    expect(usersApi.changePassword, 'the change must be sent').toHaveBeenCalledTimes(1)
    expect(router.currentRoute.value.name, 'the dashboard must be opened').toBe('dashboard')
    expect(sentToPasswordChange(), 'the note must be gone after the change').toBe(false)
  })
})
