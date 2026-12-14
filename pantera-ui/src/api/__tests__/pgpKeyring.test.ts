import { describe, it, expect, vi, beforeEach } from 'vitest'

const get = vi.fn()
const put = vi.fn()
const post = vi.fn()
const del = vi.fn()

vi.mock('../client', () => ({
  getApiClient: () => ({ get, put, post, delete: del }),
}))

import {
  listPgpKeys, uploadPgpKey, approvePgpKey, deletePgpKey, listPgpScopes, markPgpScope,
} from '../auth'

const SCOPE = 'terraform:registry.example.com/example'
const KEY = {
  scope: SCOPE, key_id_hex: 'DEADBEEF12345678', fingerprint: '0123456789ABCDEF0123456789ABCDEF01234567',
  state: 'trusted', requested_for: null, uploaded_by: 'first-use',
  uploaded_at: '2026-12-01T10:00:00Z', description: null,
}

beforeEach(() => {
  get.mockReset(); put.mockReset(); post.mockReset(); del.mockReset()
})

describe('PGP keyring API wrappers', () => {
  it('lists every key, unwrapping the keys array', async () => {
    get.mockResolvedValue({ data: { keys: [KEY] } })
    expect(await listPgpKeys()).toEqual([KEY])
    expect(get).toHaveBeenCalledWith('/admin/pgp-keys', { params: {} })
  })

  it('lists the keys of one scope', async () => {
    get.mockResolvedValue({ data: { keys: [] } })
    await listPgpKeys(SCOPE)
    expect(get).toHaveBeenCalledWith('/admin/pgp-keys', { params: { scope: SCOPE } })
  })

  it('uploads a key with scope, armor and description', async () => {
    post.mockResolvedValue({ data: { keys: [{ scope: 'maven', key_id_hex: 'AB', fingerprint: 'CD' }] } })
    const out = await uploadPgpKey('maven', 'ARMOR', 'release key')
    expect(post).toHaveBeenCalledWith('/admin/pgp-keys', {
      scope: 'maven', public_key_armored: 'ARMOR', description: 'release key',
    })
    expect(out[0].key_id_hex).toBe('AB')
  })

  it('leaves a blank description out of the upload', async () => {
    post.mockResolvedValue({ data: { keys: [] } })
    await uploadPgpKey('maven', 'ARMOR', '  ')
    expect(post).toHaveBeenCalledWith('/admin/pgp-keys', { scope: 'maven', public_key_armored: 'ARMOR' })
  })

  it('approves a pending key with its scope in the query', async () => {
    post.mockResolvedValue({ status: 204 })
    await approvePgpKey(SCOPE, 'DEADBEEF12345678')
    expect(post).toHaveBeenCalledWith('/admin/pgp-keys/DEADBEEF12345678/approve', null, { params: { scope: SCOPE } })
  })

  it('drops a key without force by default', async () => {
    del.mockResolvedValue({ status: 204 })
    await deletePgpKey(SCOPE, 'DEADBEEF12345678')
    expect(del).toHaveBeenCalledWith('/admin/pgp-keys/DEADBEEF12345678', { params: { scope: SCOPE } })
  })

  it('drops a key with force=true when asked', async () => {
    del.mockResolvedValue({ status: 204 })
    await deletePgpKey(SCOPE, 'DEADBEEF12345678', true)
    expect(del).toHaveBeenCalledWith('/admin/pgp-keys/DEADBEEF12345678', { params: { scope: SCOPE, force: true } })
  })

  it('lists the scope marks, unwrapping scopes', async () => {
    const mark = { scope: SCOPE, mark: 'unsigned_waiting', requested_for: 'x 1', marked_by: null, marked_at: '2026-12-01T10:00:00Z' }
    get.mockResolvedValue({ data: { scopes: [mark] } })
    expect(await listPgpScopes()).toEqual([mark])
    expect(get).toHaveBeenCalledWith('/admin/pgp-scopes')
  })

  it('sets a scope mark', async () => {
    put.mockResolvedValue({ status: 204 })
    await markPgpScope(SCOPE, 'unsigned_allowed')
    expect(put).toHaveBeenCalledWith('/admin/pgp-scopes/mark', { scope: SCOPE, mark: 'unsigned_allowed' })
  })

  it('encodes the key id in the path', async () => {
    post.mockResolvedValue({ status: 204 })
    del.mockResolvedValue({ status: 204 })
    await approvePgpKey(SCOPE, 'A/B')
    await deletePgpKey(SCOPE, 'A/B')
    expect(post.mock.calls[0][0]).toBe('/admin/pgp-keys/A%2FB/approve')
    expect(del.mock.calls[0][0]).toBe('/admin/pgp-keys/A%2FB')
  })
})
