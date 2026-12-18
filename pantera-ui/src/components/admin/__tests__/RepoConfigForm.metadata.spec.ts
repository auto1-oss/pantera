import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import PrimeVue from 'primevue/config'
import Aura from '@primeuix/themes/aura'
import RepoConfigForm from '../RepoConfigForm.vue'
import type { RepoConfigEnvelope } from '@/types/repo'

const getMetaMock = vi.fn()

vi.mock('@/api/settings', () => ({
  listStorages: vi.fn().mockResolvedValue([]),
  putStorage: vi.fn().mockResolvedValue(undefined),
}))
vi.mock('@/api/repos', () => ({
  listRepos: vi.fn().mockResolvedValue({
    items: [], page: 0, size: 20, total: 0, hasMore: false,
  }),
  putRepo: vi.fn().mockResolvedValue(undefined),
}))
vi.mock('@/api/auth', () => ({
  getFileProxyMetadataSettings: (...a: unknown[]) => getMetaMock(...a),
}))

function mountForm(initialConfig: RepoConfigEnvelope, readOnlyType = true) {
  return mount(RepoConfigForm, {
    props: { config: null, initialConfig, readOnlyType },
    global: { plugins: [[PrimeVue, { theme: { preset: Aura } }]] },
  })
}

function lastEmittedRepo(wrapper: ReturnType<typeof mountForm>) {
  const events = wrapper.emitted('update:config') as
    Array<[RepoConfigEnvelope]> | undefined
  if (!events || events.length === 0) {
    throw new Error('RepoConfigForm did not emit update:config')
  }
  return events[events.length - 1][0].repo
}

function lastValid(wrapper: ReturnType<typeof mountForm>) {
  const events = wrapper.emitted('valid-change') as Array<[boolean]> | undefined
  if (!events || events.length === 0) {
    throw new Error('RepoConfigForm did not emit valid-change')
  }
  return events[events.length - 1][0]
}

type Exposed = { metadataPaths: string; metadataMaxAge: string; isFileProxy: boolean }

const FS = { type: 'fs' as const, path: '/var/pantera/data' }
const REMOTES = [{ url: 'https://releases.example.com' }]

describe('RepoConfigForm: file-proxy metadata', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    getMetaMock.mockReset().mockResolvedValue({
      file_proxy_metadata_paths: ['**/index.json'],
      file_proxy_metadata_max_age: 'PT2H',
    })
  })

  it('starts a new file-proxy empty and emits no key', async () => {
    const wrapper = mountForm({ repo: { type: 'file-proxy', storage: FS } }, false)
    await flushPromises()
    const exposed = wrapper.vm as unknown as Exposed
    expect(exposed.isFileProxy, 'the fields apply').toBe(true)
    expect(exposed.metadataPaths, 'empty: the global setting applies').toBe('')
    expect('metadata_paths' in lastEmittedRepo(wrapper), 'no paths key').toBe(false)
    expect('metadata_max_age' in lastEmittedRepo(wrapper), 'no period key').toBe(false)
    expect(wrapper.text(), 'the card').toContain('Metadata refresh')
  })

  it('shows the global defaults as placeholders', async () => {
    getMetaMock.mockResolvedValue({
      file_proxy_metadata_paths: ['**/index.json', '**/versions.json'],
      file_proxy_metadata_max_age: 'PT90M',
    })
    const wrapper = mountForm({ repo: { type: 'file-proxy', storage: FS, remotes: REMOTES } })
    await flushPromises()
    expect(
      wrapper.find('#metadataPaths').attributes('placeholder'),
      'the global patterns',
    ).toBe('**/index.json\n**/versions.json')
    expect(
      wrapper.find('#metadataMaxAge').attributes('placeholder'),
      'the global period',
    ).toBe('PT90M')
  })

  it('falls back to the built-in defaults when the global setting cannot be read', async () => {
    getMetaMock.mockRejectedValue({ response: { status: 403 } })
    const wrapper = mountForm({ repo: { type: 'file-proxy', storage: FS, remotes: REMOTES } })
    await flushPromises()
    expect(wrapper.find('#metadataPaths').attributes('placeholder')).toBe('**/index.json')
    expect(wrapper.find('#metadataMaxAge').attributes('placeholder')).toBe('PT2H')
  })

  it('loads saved values and emits them back', async () => {
    const wrapper = mountForm({
      repo: {
        type: 'file-proxy', storage: FS, remotes: REMOTES,
        metadata_paths: ['**/versions.json', '*.xml'], metadata_max_age: 'PT30M',
      },
    })
    await flushPromises()
    const exposed = wrapper.vm as unknown as Exposed
    expect(exposed.metadataPaths, 'one pattern per line').toBe('**/versions.json\n*.xml')
    expect(exposed.metadataMaxAge).toBe('PT30M')
    expect(lastEmittedRepo(wrapper).metadata_paths, 'round-tripped as a list').toEqual(['**/versions.json', '*.xml'])
    expect(lastEmittedRepo(wrapper).metadata_max_age).toBe('PT30M')
  })

  it('emits what is typed and removes the keys when the fields are cleared', async () => {
    const wrapper = mountForm({ repo: { type: 'file-proxy', storage: FS, remotes: REMOTES } })
    await flushPromises()
    const exposed = wrapper.vm as unknown as Exposed
    exposed.metadataPaths = ' a.json \n\nb/**/c.json '
    exposed.metadataMaxAge = ' PT1H '
    await flushPromises()
    expect(lastEmittedRepo(wrapper).metadata_paths, 'trimmed, blank lines dropped')
      .toEqual(['a.json', 'b/**/c.json'])
    expect(lastEmittedRepo(wrapper).metadata_max_age).toBe('PT1H')

    exposed.metadataPaths = ''
    exposed.metadataMaxAge = ''
    await flushPromises()
    expect('metadata_paths' in lastEmittedRepo(wrapper)).toBe(false)
    expect('metadata_max_age' in lastEmittedRepo(wrapper)).toBe(false)
  })

  it.each([['2 hours'], ['PT'], ['7200']] as const)('marks the form invalid for the period "%s"', async (age) => {
    const wrapper = mountForm({ repo: { type: 'file-proxy', storage: FS, remotes: REMOTES } })
    await flushPromises()
    expect(lastValid(wrapper), 'valid before').toBe(true)
    ;(wrapper.vm as unknown as Exposed).metadataMaxAge = age
    await flushPromises()
    expect(lastValid(wrapper), 'invalid after').toBe(false)
  })

  it('marks the form invalid for a pattern with an unclosed bracket', async () => {
    const wrapper = mountForm({ repo: { type: 'file-proxy', storage: FS, remotes: REMOTES } })
    await flushPromises()
    ;(wrapper.vm as unknown as Exposed).metadataPaths = 'a/[b'
    await flushPromises()
    expect(lastValid(wrapper)).toBe(false)
  })

  it.each([
    ['file', {}],
    ['maven-proxy', { remotes: [{ url: 'https://repo1.maven.org/maven2' }] }],
    ['file-group', { members: ['files-local'] }],
  ])('hides the fields and adds no key for %s', async (type, extra) => {
    const wrapper = mountForm({ repo: { type, storage: FS, ...extra } })
    await flushPromises()
    expect((wrapper.vm as unknown as Exposed).isFileProxy).toBe(false)
    expect(wrapper.find('#metadataPaths').exists()).toBe(false)
    expect('metadata_paths' in lastEmittedRepo(wrapper)).toBe(false)
    expect(getMetaMock, 'the global setting is not asked for').not.toHaveBeenCalled()
  })
})
