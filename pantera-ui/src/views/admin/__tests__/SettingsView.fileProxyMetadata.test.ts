import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mount, flushPromises, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import PrimeVue from 'primevue/config'
import Aura from '@primeuix/themes/aura'
import SettingsView from '../SettingsView.vue'
import { useAuthStore } from '@/stores/auth'
import { useNotificationStore } from '@/stores/notifications'

const getMetaMock = vi.fn()
const updateMetaMock = vi.fn()
const updateDockerSettingsMock = vi.fn()

vi.mock('@/api/signInFailures', () => ({
  getSignInReportSettings: () => Promise.resolve({}),
  updateSignInReportSettings: vi.fn().mockResolvedValue(undefined),
}))

vi.mock('@/api/failedLogins', () => ({
  getFailedLoginsSettings: () => Promise.resolve({}),
  updateFailedLoginsSettings: vi.fn().mockResolvedValue(undefined),
  listLockedUsers: () => Promise.resolve([]),
  unlockUser: vi.fn(),
  unlockAllUsers: vi.fn(),
}))

vi.mock('@/api/settings', () => ({
  getSettings: () => Promise.resolve({
    port: 8080,
    version: '2.2.15',
    prefixes: [],
    jwt: { expires: true, expiry_seconds: 3600 },
    http_client: {
      proxy_timeout: 60,
      connection_timeout: 15000,
      idle_timeout: 30000,
      follow_redirects: true,
      connection_acquire_timeout: 30000,
      max_connections_per_destination: 64,
      max_requests_queued_per_destination: 256,
    },
    http_server: { request_timeout: 'PT2M' },
  }),
  getCooldownConfig: () => Promise.resolve({ enabled: true, minimum_allowed_age: '7d' }),
  updatePrefixes: vi.fn().mockResolvedValue(undefined),
  updateSettingsSection: vi.fn().mockResolvedValue(undefined),
  updateCooldownConfig: vi.fn().mockResolvedValue(undefined),
}))

vi.mock('@/api/auth', () => ({
  getAuthSettings: () => Promise.resolve({}),
  updateAuthSettings: vi.fn().mockResolvedValue(undefined),
  getCircuitBreakerSettings: () => Promise.resolve({}),
  updateCircuitBreakerSettings: vi.fn().mockResolvedValue(undefined),
  getUpstreamBreakerSettings: () => Promise.resolve({}),
  updateUpstreamBreakerSettings: vi.fn().mockResolvedValue(undefined),
  getDockerSettings: () => Promise.resolve({ tag_refresh_seconds: 3600 }),
  updateDockerSettings: (...a: unknown[]) => updateDockerSettingsMock(...a),
  getFileProxyMetadataSettings: (...a: unknown[]) => getMetaMock(...a),
  updateFileProxyMetadataSettings: (...a: unknown[]) => updateMetaMock(...a),
  getClientBaseUrlSettings: () => Promise.resolve({}),
  updateClientBaseUrlSettings: vi.fn().mockResolvedValue(undefined),
  getRequestLimitsSettings: () => Promise.resolve({}),
  updateRequestLimitsSettings: vi.fn().mockResolvedValue(undefined),
  getEgressSettings: () => Promise.resolve({}),
  updateEgressSettings: vi.fn().mockResolvedValue(undefined),
}))

vi.mock('@/composables/useRuntimeSettings', async () => {
  const { ref, reactive, computed } = await import('vue')
  const fakeRow = () => ref({ key: '', value: 0, default: 0, source: 'default' })
  const keys = [
    'adaptive', 'min_permits', 'max_permits', 'initial_permits',
    'target_p99_ms', 'window_seconds', 'ramp_up_step', 'ramp_down_factor',
  ].map(k => `http_client.bulkhead.${k}`)
  return {
    useRuntimeSettings: () => ({
      load: () => Promise.resolve(),
      loading: ref(false),
      loadError: ref(''),
      rows: Object.fromEntries(keys.map(k => [k, fakeRow()])),
      edited: reactive(Object.fromEntries(keys.map(k => [k, 1]))),
      anyDirty: computed(() => false),
      isDirty: () => false,
      isOverridden: () => false,
      saving: reactive({}),
      saveOne: vi.fn(),
      saveAllDirty: vi.fn(),
      resetOne: vi.fn(),
    }),
  }
})

vi.mock('@/components/layout/AppLayout.vue', () => ({
  default: { name: 'AppLayoutStub', template: '<div><slot /></div>' },
}))

const DEFAULTS = {
  file_proxy_metadata_paths: ['**/index.json'],
  file_proxy_metadata_max_age: 'PT2H',
}

interface MetaVm {
  fileProxyMetadataPaths: string
  fileProxyMetadataMaxAge: string
  saveAll: () => Promise<void>
}

let wrapper: VueWrapper | null = null

async function mountView() {
  wrapper = mount(SettingsView, {
    attachTo: document.body,
    global: {
      plugins: [[PrimeVue, { theme: { preset: Aura } }]],
      directives: { tooltip: {} },
      stubs: {
        'router-link': { props: ['to'], template: '<a :data-to="to"><slot /></a>' },
      },
    },
  })
  await flushPromises()
  return wrapper
}

function vmOf(w: VueWrapper): MetaVm {
  return w.vm as unknown as MetaVm
}

function card(w: VueWrapper) {
  return w.find('[data-testid="file-proxy-metadata-card"]')
}

function toasts() {
  return useNotificationStore().toasts
}

beforeEach(() => {
  setActivePinia(createPinia())
  const auth = useAuthStore()
  auth.user = {
    name: 'admin', context: 'local',
    permissions: { api_user_permissions: ['read', 'create', 'update', 'delete', 'enable'] },
  } as unknown as typeof auth.user
  getMetaMock.mockReset().mockResolvedValue(DEFAULTS)
  updateMetaMock.mockReset().mockResolvedValue(undefined)
  updateDockerSettingsMock.mockReset().mockResolvedValue(undefined)
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  document.body.innerHTML = ''
})

describe('SettingsView: File proxy metadata card', () => {
  it('loads the patterns (one per line) and the period of the server', async () => {
    getMetaMock.mockResolvedValue({
      file_proxy_metadata_paths: ['**/index.json', '**/versions.json'],
      file_proxy_metadata_max_age: 'PT30M',
    })

    const w = await mountView()

    expect(vmOf(w).fileProxyMetadataPaths, 'one pattern per line').toBe('**/index.json\n**/versions.json')
    expect(vmOf(w).fileProxyMetadataMaxAge, 'the period of the server').toBe('PT30M')
    expect(
      w.find('[data-testid="settings-save-bar"]').exists(),
      'the loaded values are the baseline: nothing is dirty',
    ).toBe(false)
  })

  it('keeps the defaults when the setting cannot be loaded', async () => {
    getMetaMock.mockRejectedValue({ response: { status: 500, data: {} } })

    const w = await mountView()

    expect(vmOf(w).fileProxyMetadataPaths, 'the default pattern').toBe('**/index.json')
    expect(vmOf(w).fileProxyMetadataMaxAge, 'the default period').toBe('PT2H')
    expect(w.find('[data-testid="settings-save-bar"]').exists(), 'nothing is dirty').toBe(false)
  })

  it('names the card, the fields and what a refresh does', async () => {
    const w = await mountView()
    const text = card(w).text()

    for (const label of ['File proxy metadata', 'Metadata patterns', 'Refresh a stored copy older than']) {
      expect(text, `label "${label}"`).toContain(label)
    }
    expect(text, 'stale-while-revalidate').toContain('served at once')
    expect(text, 'cooldown').toContain('not held by cooldown')
    expect(text, 'the repository override').toContain('A repository can override both')
  })

  it('becomes dirty on its own and applies without a restart', async () => {
    const w = await mountView()

    vmOf(w).fileProxyMetadataMaxAge = 'PT1H'
    await flushPromises()

    expect(w.find('[data-testid="save-bar-chip-file_proxy_metadata"]').exists(), 'the card is dirty').toBe(true)
    expect(
      w.find('[data-testid="save-bar-chip-docker_proxy"]').exists(),
      'the docker card is not',
    ).toBe(false)
    expect(
      w.find('[data-testid="section-pill-file_proxy_metadata"]').text(),
      'the change applies without a restart',
    ).toContain('Hot reload')

    vmOf(w).fileProxyMetadataMaxAge = 'PT2H'
    await flushPromises()
    expect(w.find('[data-testid="settings-save-bar"]').exists(), 'clean again at the loaded value').toBe(false)
  })

  it('saves the patterns as a list and the period as text', async () => {
    const w = await mountView()
    const vm = vmOf(w)
    vm.fileProxyMetadataPaths = '**/versions.json\n\n  *.xml  \n'
    vm.fileProxyMetadataMaxAge = 'P1D'
    await flushPromises()

    expect(w.find('[data-testid="file-proxy-metadata-problem"]').exists(), 'no problem shown').toBe(false)
    await vm.saveAll()
    await flushPromises()

    expect(updateMetaMock, 'one request').toHaveBeenCalledTimes(1)
    expect(updateMetaMock.mock.calls[0][0], 'blank lines are dropped, lines are trimmed').toEqual({
      file_proxy_metadata_paths: ['**/versions.json', '*.xml'],
      file_proxy_metadata_max_age: 'P1D',
    })
    expect(updateDockerSettingsMock, 'no other card is saved').not.toHaveBeenCalled()
    expect(w.find('[data-testid="settings-save-bar"]').exists(), 'the saved values are the baseline').toBe(false)
  })

  it('saves an empty list: no path is refreshed', async () => {
    const w = await mountView()
    const vm = vmOf(w)
    vm.fileProxyMetadataPaths = ''
    await flushPromises()

    await vm.saveAll()
    await flushPromises()

    expect(updateMetaMock.mock.calls[0][0].file_proxy_metadata_paths).toEqual([])
  })

  it.each([['2 hours'], ['PT'], ['7200'], ['']] as const)('does not save the period "%s"', async (age) => {
    const w = await mountView()
    const vm = vmOf(w)
    vm.fileProxyMetadataMaxAge = age
    await flushPromises()

    expect(
      w.find('[data-testid="file-proxy-metadata-problem"]').text(),
      'the card says what is wrong while editing',
    ).toContain('ISO-8601')

    await vm.saveAll()
    await flushPromises()

    expect(updateMetaMock, 'nothing is sent').not.toHaveBeenCalled()
    expect(toasts().some(t => t.severity === 'error'), 'the save reports the reason').toBe(true)
    expect(w.find('[data-testid="save-bar-chip-file_proxy_metadata"]').exists(), 'the edit is kept').toBe(true)
  })

  it('does not save a pattern with an unclosed bracket', async () => {
    const w = await mountView()
    const vm = vmOf(w)
    vm.fileProxyMetadataPaths = 'a/[b'
    await flushPromises()

    expect(w.find('[data-testid="file-proxy-metadata-problem"]').text()).toContain('a/[b')
    await vm.saveAll()
    await flushPromises()
    expect(updateMetaMock, 'nothing is sent').not.toHaveBeenCalled()
  })

  it('shows the message of a 400 from the server and keeps the card dirty', async () => {
    updateMetaMock.mockRejectedValue({
      response: {
        status: 400,
        data: {
          error: 'BAD_REQUEST',
          message: 'Invalid file-proxy metadata setting: file_proxy_metadata_max_age must be positive',
          status: 400,
        },
      },
    })
    const w = await mountView()
    const vm = vmOf(w)
    vm.fileProxyMetadataMaxAge = 'PT0S'
    await flushPromises()

    await vm.saveAll()
    await flushPromises()

    expect(
      toasts().some(t => t.severity === 'error'
        && t.detail === 'Invalid file-proxy metadata setting: file_proxy_metadata_max_age must be positive'),
      'the server message is shown',
    ).toBe(true)
    expect(w.find('[data-testid="save-bar-chip-file_proxy_metadata"]').exists(), 'stays dirty').toBe(true)
    expect(vm.fileProxyMetadataMaxAge, 'the edit is kept').toBe('PT0S')
  })

  it('Discard restores the loaded values', async () => {
    getMetaMock.mockResolvedValue({
      file_proxy_metadata_paths: ['x.json'], file_proxy_metadata_max_age: 'PT5M',
    })
    const w = await mountView()
    const vm = vmOf(w)
    vm.fileProxyMetadataPaths = 'y.json'
    vm.fileProxyMetadataMaxAge = 'PT9M'
    await flushPromises()

    await w.find('[data-testid="settings-discard"]').trigger('click')
    await flushPromises()

    expect(vm.fileProxyMetadataPaths).toBe('x.json')
    expect(vm.fileProxyMetadataMaxAge).toBe('PT5M')
    expect(w.find('[data-testid="settings-save-bar"]').exists(), 'nothing is dirty').toBe(false)
    expect(updateMetaMock, 'nothing was sent').not.toHaveBeenCalled()
  })
})
