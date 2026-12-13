import { describe, it, expect } from 'vitest'
import {
  REPO_MODE_FILTERS, REPO_TYPE_DESCRIPTIONS, REPO_TYPE_CREATE_OPTIONS, REPO_TYPE_FILTERS, repoModeLabel, techLabel,
} from '../repoTypes'

describe('repo mode helpers', () => {
  it('labels the mode from the API field and falls back to the type suffix', () => {
    expect(repoModeLabel('proxy', 'maven-proxy')).toBe('Proxy')
    expect(repoModeLabel(undefined, 'npm-group')).toBe('Group')
    expect(repoModeLabel(undefined, 'npm')).toBe('Hosted')
  })

  it('offers the three modes plus all', () => {
    expect(REPO_MODE_FILTERS.map(o => o.value)).toEqual([null, 'hosted', 'proxy', 'group'])
  })

  it('describes every create option base type', () => {
    for (const base of ['maven', 'docker', 'npm', 'pypi', 'go', 'gradle', 'helm', 'nuget', 'deb', 'rpm', 'conda', 'gem', 'conan', 'hexpm', 'php', 'file', 'terraform']) {
      expect(REPO_TYPE_DESCRIPTIONS[base], base).toBeTruthy()
    }
  })

  it('offers terraform-proxy as a repository type and filter', () => {
    expect(REPO_TYPE_CREATE_OPTIONS.find(o => o.value === 'terraform-proxy')?.label).toBe('Terraform (Proxy)')
    expect(REPO_TYPE_FILTERS.some(o => o.value === 'terraform')).toBe(true)
    expect(techLabel('terraform-proxy')).toBe('Terraform')
    expect(REPO_TYPE_DESCRIPTIONS.terraform)
      .toBe('Terraform / OpenTofu registry proxy with cooldown and signature checks')
  })
})
