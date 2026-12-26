import { describe, it, expect } from 'vitest'
import { buildSnippetCtx } from '../context'
import { terraformSnippets } from '../terraform'
import type { Client } from '../types'

const URL = 'https://pantera.example.com/tf_proxy'

function render(): Client[] {
  return terraformSnippets(buildSnippetCtx({
    repo: 'tf_proxy', pubRepo: '', repoUrl: URL, pubUrl: '',
    user: 'jane@corp.com', token: 'tok-123', mode: 'proxy',
  }))
}

describe('terraformSnippets', () => {
  const clients = render()

  it('offers a Terraform and an OpenTofu client', () => {
    expect(clients.map(c => c.id)).toEqual(['terraform', 'opentofu'])
  })

  it('points providers.v1 and modules.v1 of the registry host at the repository', () => {
    const tf = clients[0].configure[0]
    expect(tf.file).toBe('~/.terraformrc')
    expect(tf.code).toBe([
      'host "registry.terraform.io" {',
      '  services = {',
      `    "providers.v1" = "${URL}/v1/providers/",`,
      `    "modules.v1"   = "${URL}/v1/modules/"`,
      '  }',
      '}',
      '',
    ].join('\n'))
  })

  it('uses registry.opentofu.org for OpenTofu', () => {
    const tofu = clients[1].configure[0]
    expect(tofu.file).toBe('~/.tofurc')
    expect(tofu.code).toContain('host "registry.opentofu.org" {')
    expect(tofu.code).toContain(`"providers.v1" = "${URL}/v1/providers/",`)
  })

  it('needs no credentials and has nothing to publish', () => {
    for (const c of clients) {
      const all = [...c.configure, ...c.resolve, ...c.verify].map(s => s.code).join('\n')
      expect(all).not.toContain('tok-123')
      expect(all).not.toContain('credentials')
      expect(c.publish).toEqual([])
      expect(c.publishNote).toBeTruthy()
      expect(c.verify[0].code).toMatch(/init$/)
    }
  })
})
