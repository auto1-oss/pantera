import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mount, flushPromises, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import PrimeVue from 'primevue/config'
import Aura from '@primeuix/themes/aura'
import PgpKeyringView from '../PgpKeyringView.vue'
import { useNotificationStore } from '@/stores/notifications'
import type { PgpKey, PgpScopeMark } from '@/types'

const listPgpKeysMock = vi.fn()
const listPgpScopesMock = vi.fn()
const uploadPgpKeyMock = vi.fn()
const approvePgpKeyMock = vi.fn()
const deletePgpKeyMock = vi.fn()
const markPgpScopeMock = vi.fn()

vi.mock('@/api/auth', () => ({
  listPgpKeys: (...a: unknown[]) => listPgpKeysMock(...a),
  listPgpScopes: (...a: unknown[]) => listPgpScopesMock(...a),
  uploadPgpKey: (...a: unknown[]) => uploadPgpKeyMock(...a),
  approvePgpKey: (...a: unknown[]) => approvePgpKeyMock(...a),
  deletePgpKey: (...a: unknown[]) => deletePgpKeyMock(...a),
  markPgpScope: (...a: unknown[]) => markPgpScopeMock(...a),
}))

vi.mock('@/components/layout/AppLayout.vue', () => ({
  default: { name: 'AppLayoutStub', template: '<div><slot /></div>' },
}))

const EXAMPLE = 'terraform:registry.example.com/example'
const OTHER = 'terraform:registry.example.com/other'

function key(scope: string, id: string, state: 'trusted' | 'pending'): PgpKey {
  return {
    scope, key_id_hex: id, fingerprint: id.repeat(3).slice(0, 40), state,
    requested_for: state === 'pending' ? 'registry.example.com/example/thing 1.2.3' : null,
    uploaded_by: state === 'pending' ? 'first-use' : 'admin',
    uploaded_at: '2026-12-01T10:00:00Z', description: null,
  }
}

const TRUSTED_MAVEN = key('maven', 'AAAAAAAAAAAAAAAA', 'trusted')
const TRUSTED_EXAMPLE = key(EXAMPLE, 'BBBBBBBBBBBBBBBB', 'trusted')
const TRUSTED_OTHER = key(OTHER, 'CCCCCCCCCCCCCCCC', 'trusted')
const PENDING = key(EXAMPLE, 'DDDDDDDDDDDDDDDD', 'pending')
const WAITING: PgpScopeMark = {
  scope: OTHER, mark: 'unsigned_waiting', requested_for: 'registry.example.com/other/widget 2.0.0',
  marked_by: null, marked_at: '2026-12-01T10:00:00Z',
}

let wrapper: VueWrapper | null = null

async function mountPage(keys: PgpKey[], scopes: PgpScopeMark[] = []): Promise<VueWrapper> {
  listPgpKeysMock.mockResolvedValue(keys)
  listPgpScopesMock.mockResolvedValue(scopes)
  wrapper = mount(PgpKeyringView, {
    attachTo: document.body,
    global: { plugins: [[PrimeVue, { theme: { preset: Aura } }]], directives: { tooltip: {} } },
  })
  await flushPromises()
  return wrapper
}

function q(testid: string): HTMLElement | null {
  return document.querySelector(`[data-testid="${testid}"]`)
}
function qa(selector: string): HTMLElement[] {
  return Array.from(document.querySelectorAll(selector))
}
async function click(el: HTMLElement | null) {
  expect(el, 'element to click').not.toBeNull()
  el!.click()
  await flushPromises()
}
function toasts() {
  return useNotificationStore().toasts
}

beforeEach(() => {
  setActivePinia(createPinia())
  for (const m of [listPgpKeysMock, listPgpScopesMock, uploadPgpKeyMock, approvePgpKeyMock, deletePgpKeyMock, markPgpScopeMock]) {
    m.mockReset()
  }
  approvePgpKeyMock.mockResolvedValue(undefined)
  deletePgpKeyMock.mockResolvedValue(undefined)
  markPgpScopeMock.mockResolvedValue(undefined)
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  document.body.innerHTML = ''
})

describe('PgpKeyringView', () => {
  it('scopeHintListsTwoForms: the page and the add dialog name the maven and terraform scopes and no releases scope', async () => {
    await mountPage([TRUSTED_MAVEN])
    const forms = ['maven', 'terraform:<registry host>/<namespace>']
    const page = document.body.textContent ?? ''
    for (const f of forms) expect(page, f).toContain(f)
    await click(q('pgp-add'))
    const dialog = q('pgp-scope')!.parentElement!.textContent ?? ''
    for (const f of forms) expect(dialog, f).toContain(f)
    expect(page + dialog).not.toContain('releases:releases')
  })


  it('pendingShownFirst: the waiting table comes before the trusted keys', async () => {
    await mountPage([TRUSTED_MAVEN, PENDING], [WAITING])
    const waiting = q('pgp-waiting')!
    const trusted = q('pgp-trusted')!
    expect(waiting).not.toBeNull()
    expect(trusted).not.toBeNull()
    expect(waiting.compareDocumentPosition(trusted) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
    expect(waiting.textContent).toContain(PENDING.key_id_hex)
    expect(waiting.textContent).toContain(OTHER)
    expect(waiting.textContent).not.toContain(TRUSTED_MAVEN.key_id_hex)
    expect(trusted.textContent).toContain(TRUSTED_MAVEN.key_id_hex)
    expect(trusted.textContent).not.toContain(PENDING.key_id_hex)
  })

  it('approveCallsApi: Approve trusts the pending key in its scope and reloads', async () => {
    await mountPage([PENDING])
    await click(q('pgp-approve'))
    expect(approvePgpKeyMock).toHaveBeenCalledWith(EXAMPLE, PENDING.key_id_hex)
    expect(listPgpKeysMock).toHaveBeenCalledTimes(2)
  })

  it('markUnsignedCallsApi: "no signature expected" marks the waiting scope as allowed', async () => {
    await mountPage([], [WAITING])
    await click(q('pgp-mark-allowed'))
    await click(q('pgp-mark-accept'))
    expect(markPgpScopeMock).toHaveBeenCalledWith(OTHER, 'unsigned_allowed')
  })

  it('groupedByScope: trusted keys sit under one header per scope', async () => {
    await mountPage([TRUSTED_MAVEN, TRUSTED_EXAMPLE, TRUSTED_OTHER, key(EXAMPLE, 'EEEEEEEEEEEEEEEE', 'trusted')])
    const headers = qa('[data-testid="pgp-group-header"]').map(h => h.textContent!.trim())
    expect(headers).toEqual(['maven', EXAMPLE, OTHER])
    expect(qa('[data-testid="pgp-trusted"] [data-testid="pgp-key-id"]')).toHaveLength(4)
  })

  it('dropLastTrustedKeyAsksThenForces: a 409 last_trusted_key opens a second confirm, force only on accept', async () => {
    deletePgpKeyMock
      .mockRejectedValueOnce({ response: { status: 409, data: { error: 'last_trusted_key' } } })
      .mockResolvedValueOnce(undefined)
    await mountPage([TRUSTED_EXAMPLE])
    await click(q('pgp-drop'))
    await click(q('pgp-drop-accept'))
    expect(deletePgpKeyMock).toHaveBeenCalledTimes(1)
    expect(deletePgpKeyMock).toHaveBeenLastCalledWith(EXAMPLE, TRUSTED_EXAMPLE.key_id_hex, false)
    const force = q('pgp-force-dialog')
    expect(force, 'force dialog').not.toBeNull()
    expect(force!.textContent).toContain('first use')
    await click(q('pgp-force-accept'))
    expect(deletePgpKeyMock).toHaveBeenCalledTimes(2)
    expect(deletePgpKeyMock).toHaveBeenLastCalledWith(EXAMPLE, TRUSTED_EXAMPLE.key_id_hex, true)
  })

  it('dropLastTrustedKeyAsksThenForces: cancelling the force dialog does not retry', async () => {
    deletePgpKeyMock.mockRejectedValueOnce({ response: { status: 409, data: { error: 'last_trusted_key' } } })
    await mountPage([TRUSTED_EXAMPLE])
    await click(q('pgp-drop'))
    await click(q('pgp-drop-accept'))
    await click(q('pgp-force-cancel'))
    expect(deletePgpKeyMock).toHaveBeenCalledTimes(1)
  })

  it('unusableKeyMessageShown: approving a revoked key explains why it was refused', async () => {
    approvePgpKeyMock.mockRejectedValue({
      response: { status: 409, data: { error: 'pgp_key_unusable', message: 'raw server text' } },
    })
    await mountPage([PENDING])
    await click(q('pgp-approve'))
    const err = toasts().find(t => t.severity === 'error')
    expect(err, 'error toast').toBeDefined()
    expect(`${err!.summary} ${err!.detail}`).toMatch(/revoked|may sign/i)
    expect(err!.detail, 'names a key without a valid user id').toMatch(/no valid user id/i)
  })

  async function addRefused(message: string) {
    uploadPgpKeyMock.mockRejectedValue({
      response: { status: 409, data: { error: 'pgp_key_unusable', message } },
    })
    await mountPage([TRUSTED_MAVEN])
    await click(q('pgp-add'))
    const armor = q('pgp-armor') as HTMLTextAreaElement
    armor.value = '-----BEGIN PGP PUBLIC KEY BLOCK-----'
    armor.dispatchEvent(new Event('input'))
    await flushPromises()
    await click(q('pgp-add-submit'))
    expect(uploadPgpKeyMock).toHaveBeenCalledWith('maven', '-----BEGIN PGP PUBLIC KEY BLOCK-----', '')
    return q('pgp-form-error')!.textContent
  }

  it('unusableKeyMessageShown: adding an unusable key the scope does not hold says it is not added', async () => {
    const text = await addRefused(
      'The key has no key that may sign (revoked, no valid user id, no signing key, or signing'
        + ' subkeys without their back-signature) and is not added',
    )
    expect(text).toMatch(/revoked|may sign/i)
    expect(text).toMatch(/is not added/)
  })

  it('unusableKeyMessageShown: a revoked copy of a stored key says the stored key took it, and the list is read again', async () => {
    const text = await addRefused(
      'Key AAAAAAAAAAAAAAAA has no key that may sign (revoked, no valid user id, no signing key,'
        + ' or signing subkeys without their back-signature). The scope holds it: the stored copy'
        + ' took the signatures of this one, its revocations included, and verifies nothing',
    )
    expect(text).toMatch(/stored copy took the signatures of this one/)
    expect(text, 'never claims the stored key was left alone').not.toMatch(/not trusted|not added/i)
    expect(listPgpKeysMock, 'the changed key is read again').toHaveBeenCalledTimes(2)
  })

  it('markUnsignedAsksFirst: the API is called only after the user accepts', async () => {
    await mountPage([], [WAITING])
    await click(q('pgp-mark-allowed'))
    expect(markPgpScopeMock).not.toHaveBeenCalled()
    expect(q('pgp-mark-dialog')!.textContent).toContain(`Packages of ${OTHER} without a signature will be accepted`)
    await click(q('pgp-mark-accept'))
    expect(markPgpScopeMock).toHaveBeenCalledTimes(1)
    expect(markPgpScopeMock).toHaveBeenCalledWith(OTHER, 'unsigned_allowed')
  })

  it('markUnsignedAsksFirst: cancel makes no API call', async () => {
    await mountPage([], [WAITING])
    await click(q('pgp-mark-allowed'))
    await click(q('pgp-mark-cancel'))
    expect(markPgpScopeMock).not.toHaveBeenCalled()
  })

  it('Dismiss clears the mark of a waiting scope', async () => {
    await mountPage([], [WAITING])
    await click(q('pgp-mark-none'))
    expect(markPgpScopeMock).toHaveBeenCalledWith(OTHER, 'none')
  })

  it('Expect a signature clears an allowed mark', async () => {
    await mountPage([], [{ ...WAITING, mark: 'unsigned_allowed', marked_by: 'admin' }])
    await click(q('pgp-unmark'))
    expect(markPgpScopeMock).toHaveBeenCalledWith(OTHER, 'none')
  })

  it('a 400 for an oversized or unparseable key shows the server message in the dialog', async () => {
    uploadPgpKeyMock.mockRejectedValue({
      response: { status: 400, data: { message: 'public_key_armored takes more than 64 KiB' } },
    })
    await mountPage([])
    await click(q('pgp-add'))
    const armor = q('pgp-armor') as HTMLTextAreaElement
    armor.value = 'garbage'
    armor.dispatchEvent(new Event('input'))
    await flushPromises()
    await click(q('pgp-add-submit'))
    expect(q('pgp-form-error')!.textContent).toContain('more than 64 KiB')
  })
})
