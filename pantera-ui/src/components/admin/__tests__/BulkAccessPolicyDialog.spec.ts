import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import PrimeVue from 'primevue/config'
import Aura from '@primeuix/themes/aura'
import BulkAccessPolicyDialog from '../BulkAccessPolicyDialog.vue'

// Module mock: bulkUpdateAccessPolicy is the only thing the dialog calls.
// We capture invocations so submit() assertions can verify the request body.
const bulkUpdateAccessPolicy = vi.fn()
const getMembers = vi.fn()

vi.mock('@/api/repos', () => ({
  bulkUpdateAccessPolicy: (...args: unknown[]) => bulkUpdateAccessPolicy(...args),
  getMembers: (...args: unknown[]) => getMembers(...args),
}))

function mountDialog(props: Partial<{
  visible: boolean
  selectorType: 'hosted' | 'proxy' | 'group' | 'all'
  selectedNames: string[]
  selectedItems: Array<{ name: string; type: string; mode?: 'hosted' | 'proxy' | 'group' }>
  scopeCount: number
}> = {}) {
  return mount(BulkAccessPolicyDialog, {
    attachTo: document.body,
    props: {
      visible: true,
      selectorType: 'all',
      scopeCount: 0,
      ...props,
    },
    global: {
      plugins: [[PrimeVue, { theme: { preset: Aura } }]],
    },
  })
}

describe('BulkAccessPolicyDialog', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    bulkUpdateAccessPolicy.mockReset()
  })

  it('describes a hosted scope with the count + type label', async () => {
    const wrapper = mountDialog({ selectorType: 'hosted', scopeCount: 5 })
    await flushPromises()
    // Dialog renders to document.body (PrimeVue teleports).
    expect(document.body.textContent).toContain('all 5 hosted repositories')
    wrapper.unmount()
  })

  it('shows the hosted-read warning only when both conditions hold', async () => {
    const wrapper = mountDialog({ selectorType: 'hosted', scopeCount: 5 })
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      setRead: boolean; anonymousRead: boolean; warnHostedRead: boolean
    }
    // No toggles flipped yet -> no warning.
    expect(vm.warnHostedRead).toBe(false)

    vm.setRead = true
    vm.anonymousRead = true
    await flushPromises()
    expect(vm.warnHostedRead).toBe(true)
    expect(document.body.textContent).toContain('allow anonymous reads')
    wrapper.unmount()
  })

  it('submit emits applied with the API result and forwards the patch body', async () => {
    const apiResult = {
      updated: [{
        name: 'maven-central',
        previous: { anonymous_read: false, anonymous_write: false },
        current:  { anonymous_read: true,  anonymous_write: false },
      }],
      skipped: [],
    }
    bulkUpdateAccessPolicy.mockResolvedValueOnce(apiResult)

    const wrapper = mountDialog({
      selectorType: 'proxy',
      scopeCount: 12,
      selectedNames: ['maven-central', 'npm-registry'],
    })
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      setRead: boolean; anonymousRead: boolean; submit: () => Promise<void>
    }
    vm.setRead = true
    vm.anonymousRead = true
    await flushPromises()

    await vm.submit()
    await flushPromises()

    expect(bulkUpdateAccessPolicy).toHaveBeenCalledTimes(1)
    expect(bulkUpdateAccessPolicy).toHaveBeenCalledWith({
      selector: { type: 'proxy', names: ['maven-central', 'npm-registry'] },
      anonymous_read: true,
    })

    const applied = wrapper.emitted('applied') as Array<[typeof apiResult]>
    expect(applied).toHaveLength(1)
    expect(applied[0][0]).toEqual(apiResult)

    const visible = wrapper.emitted('update:visible') as Array<[boolean]>
    expect(visible.some(e => e[0] === false)).toBe(true)
    wrapper.unmount()
  })

  async function applyWith(items: Array<{ name: string; type: string; mode?: 'hosted' | 'proxy' | 'group' }>) {
    const wrapper = mountDialog({
      selectorType: 'all',
      scopeCount: items.length,
      selectedNames: items.map(i => i.name),
      selectedItems: items,
    })
    await flushPromises()
    const vm = wrapper.vm as unknown as { setRead: boolean; anonymousRead: boolean }
    vm.setRead = true
    vm.anonymousRead = true
    await flushPromises()
    const apply = document.body.querySelector('[data-testid="bulk-apply"]') as HTMLElement
    apply.click()
    await flushPromises()
    return wrapper
  }

  it('bulkWithGroupAsksConfirmationListingMembers', async () => {
    getMembers.mockResolvedValueOnce([
      { name: 'npm-local', type: 'npm', enabled: true },
      { name: 'npm-proxy', type: 'npm-proxy', enabled: true },
    ])
    bulkUpdateAccessPolicy.mockResolvedValueOnce({ updated: [], skipped: [] })
    const wrapper = await applyWith([
      { name: 'npm-all', type: 'npm-group', mode: 'group' },
      { name: 'maven-local', type: 'maven', mode: 'hosted' },
    ])
    expect(bulkUpdateAccessPolicy).not.toHaveBeenCalled()
    const dialog = document.body.querySelector('[data-testid="bulk-group-confirm-dialog"]')
    expect(dialog, 'group confirmation is open').not.toBeNull()
    expect(getMembers).toHaveBeenCalledWith('npm-all')
    expect(dialog?.textContent).toContain('npm-all')
    expect(dialog?.textContent).toContain('npm-local')
    expect(dialog?.textContent).toContain('npm-proxy')
    ;(document.body.querySelector('[data-testid="bulk-group-confirm"]') as HTMLElement).click()
    await flushPromises()
    expect(bulkUpdateAccessPolicy).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('bulkWithoutGroupSubmitsDirectly', async () => {
    bulkUpdateAccessPolicy.mockResolvedValueOnce({ updated: [], skipped: [] })
    const wrapper = await applyWith([
      { name: 'maven-local', type: 'maven', mode: 'hosted' },
    ])
    expect(document.body.querySelector('[data-testid="bulk-group-confirm-dialog"]')).toBeNull()
    expect(bulkUpdateAccessPolicy).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })
})
