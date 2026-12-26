import type { Client, FormatSnippets, SnippetCtx } from './types'

/**
 * Terraform and OpenTofu through a terraform-proxy repository. The CLI
 * configuration redirects the `providers.v1` and `modules.v1` services of the
 * default registry host to the repository; nothing in the configurations
 * changes. No credentials block: the repository type requires anonymous
 * reads, because the CLIs fetch provider packages from the download URLs the
 * registry answers with, without credentials.
 */

const PUBLISH_NOTE =
  'A terraform-proxy repository is read-only: it serves providers and modules from the upstream registry. '
  + 'Publishing is not supported.'

function hostBlock(ctx: SnippetCtx, registryHost: string): string {
  return [
    `host "${registryHost}" {`,
    '  services = {',
    `    "providers.v1" = "${ctx.repoUrl}/v1/providers/",`,
    `    "modules.v1"   = "${ctx.repoUrl}/v1/modules/"`,
    '  }',
    '}',
    '',
  ].join('\n')
}

function client(
  ctx: SnippetCtx,
  opts: { id: string, label: string, cli: string, registryHost: string, file: string, envVar: string, download: string },
): Client {
  return {
    id: opts.id,
    label: opts.label,
    configure: [
      {
        title: 'Point the CLI at the repository',
        description:
          `Redirects the providers and modules of <code>${opts.registryHost}</code> to this repository. `
          + `Without a file, save it anywhere and set <code>${opts.envVar}</code> to its path. `
          + 'No <code>credentials</code> block is needed: the repository allows anonymous reads. '
          + 'A version that cooldown holds back is missing from the list; one the signature check refuses is '
          + 'answered 403, which the CLI reports as "requires authentication credentials". '
          + 'The Pantera log tells the reason.',
        code: hostBlock(ctx, opts.registryHost),
        file: opts.file,
        download: opts.download,
      },
    ],
    resolve: [
      {
        title: 'Install providers and modules',
        description:
          `In a directory with your configuration (<code>.tf</code> files), <code>${opts.cli} init</code> `
          + 'downloads every provider and module through the repository. '
          + 'Modules are served only from GitHub sources (<code>git::https://github.com/OWNER/REPO?ref=…</code>).',
        code: `${opts.cli} init`,
      },
    ],
    publish: [],
    verify: [
      {
        title: 'Check the setup',
        description:
          'Succeeds with "has been successfully initialized". The requests appear in the repository\'s '
          + 'artifact list once a version has been fetched.',
        code: `${opts.cli} init`,
      },
    ],
    publishNote: PUBLISH_NOTE,
  }
}

export const terraformSnippets: FormatSnippets = ctx => [
  client(ctx, {
    id: 'terraform', label: 'Terraform', cli: 'terraform', registryHost: 'registry.terraform.io',
    file: '~/.terraformrc', envVar: 'TF_CLI_CONFIG_FILE', download: '.terraformrc',
  }),
  client(ctx, {
    id: 'opentofu', label: 'OpenTofu', cli: 'tofu', registryHost: 'registry.opentofu.org',
    file: '~/.tofurc', envVar: 'TF_CLI_CONFIG_FILE', download: '.tofurc',
  }),
]
