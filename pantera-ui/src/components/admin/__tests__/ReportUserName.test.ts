import { describe, it, expect, beforeEach } from 'vitest'
import { mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import PrimeVue from 'primevue/config'
import Aura from '@primeuix/themes/aura'
import ReportUserName from '../ReportUserName.vue'
import { useAuthStore } from '@/stores/auth'
import type { AccountStatus } from '@/api/signInFailures'

function signInAs(actions: string[]) {
  const auth = useAuthStore()
  auth.user = {
    name: 'admin', context: 'local',
    permissions: { api_user_permissions: actions },
  } as unknown as typeof auth.user
}

function render(name: string, status?: AccountStatus, account?: string | null) {
  return mount(ReportUserName, {
    props: { name, status, account },
    global: {
      plugins: [[PrimeVue, { theme: { preset: Aura } }]],
      stubs: {
        'router-link': { props: ['to'], template: '<a :data-to="JSON.stringify(to)"><slot /></a>' },
      },
    },
  })
}

beforeEach(() => {
  setActivePinia(createPinia())
  signInAs(['read', 'update'])
})

describe('A name of the sign-in failures report', () => {
  it('links a user to the user page by the name as it is stored', () => {
    const w = render('alice@example.com', 'enabled', 'Alice@Example.com')

    const link = w.find('a[data-to]')
    expect(link.text(), 'the name as the report has it').toBe('alice@example.com')
    expect(JSON.parse(link.attributes('data-to')!), 'to the stored user').toEqual({
      name: 'admin-user-detail', params: { name: 'Alice@Example.com' },
    })
    expect(w.find('[data-testid="account-tag"]').exists(), 'no tag').toBe(false)
  })

  it('marks a disabled user and still links it', () => {
    const w = render('carol', 'disabled', 'carol')

    expect(w.find('a[data-to]').exists(), 'linked').toBe(true)
    expect(w.find('[data-testid="account-tag"]').text(), 'the tag').toBe('Disabled')
  })

  it('says that a name belongs to no Pantera user', () => {
    const w = render('${env.packages_username}', 'none', null)

    expect(w.find('a[data-to]').exists(), 'no link').toBe(false)
    expect(w.find('[data-testid="line-user"]').text(), 'the name').toBe('${env.packages_username}')
    expect(w.find('[data-testid="account-tag"]').text(), 'the tag').toBe('No Pantera user')
  })

  it('shows "(no name)" without a tag for a line without a name', () => {
    const w = render('', 'none', null)

    expect(w.find('[data-testid="line-user"]').text(), 'the name').toBe('(no name)')
    expect(w.find('[data-testid="account-tag"]').exists(), 'no tag').toBe(false)
  })

  it('says nothing about a name the server could not look up', () => {
    const w = render('bob', 'unknown', null)

    expect(w.find('[data-testid="line-user"]').text(), 'the name').toBe('bob')
    expect(w.find('[data-testid="account-tag"]').exists(), 'no tag').toBe(false)
    expect(w.find('a[data-to]').exists(), 'no link').toBe(false)
  })

  it('does not link without the permission to edit users', () => {
    signInAs(['read'])
    const w = render('alice', 'enabled', 'alice')

    expect(w.find('a[data-to]').exists(), 'no link').toBe(false)
    expect(w.find('[data-testid="line-user"]').text(), 'the name').toBe('alice')
  })
})
