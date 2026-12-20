# Terraform and OpenTofu

> **Guide:** User Guide | **Section:** Repositories / Terraform

A `terraform-proxy` repository stands between the Terraform or OpenTofu CLI and one upstream registry (`registry.terraform.io` or `registry.opentofu.org`). It serves providers, modules and signed HashiCorp releases from a cache, and refuses what it cannot vouch for.

This page covers the client setup, what the repository checks, and how to read a refusal. Administrators: see also [PGP Keyring](../../admin-guide/pgp-keyring.md) and [Cooldown](../../admin-guide/cooldown.md).

---

## What it protects against

The checks are meant for the day a registry, a publisher account or a signing key is compromised:

- **Cooldown.** A version released less than the cooldown window ago is hidden from version lists and refused when asked for directly, so a malicious release gets time to be noticed before a build can pick it up.
- **Signatures.** The `SHA256SUMS` of a provider version must be signed by a key Pantera trusts for the publisher's namespace. Keys are pinned on first use, and a changed key is held until an administrator approves it.
- **Checksums.** A provider zip or a release file is stored only when its bytes match the sum in the verified `SHA256SUMS`; a file that does not match is never stored and the download is broken off.
- **Module sources.** A module is served only from a GitHub repository, as an archive Pantera re-packs and checks before storing it.
- **Download hosts.** A package is fetched only from hosts the repository allows.

Nothing here replaces the lock file: keep `.terraform.lock.hcl` under version control.

---

## Prerequisites

- Terraform 1.x or OpenTofu 1.x
- A `terraform-proxy` repository. An administrator creates it with the remote `https://registry.terraform.io` (or `https://registry.opentofu.org`); the repository must have `anonymous_read: true`, and the API refuses it otherwise. The CLIs download provider packages from the URLs the registry names, without credentials, so no `credentials` block is needed in the CLI configuration.

Repository configuration, as an administrator writes it (the cooldown window is an example):

```yaml
repo:
  type: terraform-proxy
  storage:
    type: fs
    path: /var/pantera/data
  anonymous_read: true
  remotes:
    - url: https://registry.terraform.io
  cooldown:
    duration: P7D
```

The examples use `https://pantera.example.com/terraform-proxy`. **Set Me Up** in the UI (`/setup/terraform`) generates the same configuration with your registry URL and repository filled in.

---

## Configure the CLI

The CLI configuration redirects the provider and module services of the registry host to the repository. Your `.tf` files stay as they are.

Terraform, in `~/.terraformrc` (or any file named by `TF_CLI_CONFIG_FILE`):

```hcl
host "registry.terraform.io" {
  services = {
    "providers.v1" = "https://pantera.example.com/terraform-proxy/v1/providers/",
    "modules.v1"   = "https://pantera.example.com/terraform-proxy/v1/modules/"
  }
}
```

OpenTofu, in `~/.tofurc` (or `TF_CLI_CONFIG_FILE`), for a repository whose remote is `https://registry.opentofu.org`:

```hcl
host "registry.opentofu.org" {
  services = {
    "providers.v1" = "https://pantera.example.com/opentofu-proxy/v1/providers/",
    "modules.v1"   = "https://pantera.example.com/opentofu-proxy/v1/modules/"
  }
}
```

Then run `terraform init` (or `tofu init`) as usual.

### Paths

| Path under the repository | Purpose |
|---|---|
| `/v1/providers/<ns>/<type>/versions` | provider versions list |
| `/v1/providers/<ns>/<type>/<version>/download/<os>/<arch>` | provider download answer |
| `/providers/<ns>/<type>/<version>/<file>` | provider zip, `…_SHA256SUMS`, `…_SHA256SUMS.sig` |
| `/v1/modules/<ns>/<name>/<provider>/versions` | module versions list |
| `/v1/modules/<ns>/<name>/<provider>/<version>/download` | module download answer |
| `/modules/<ns>/<name>/<provider>/<version>.tar.gz` | module archive |
| `/releases/<product>/<version>/<file>` | signed HashiCorp releases |

Every read path answers `GET` and `HEAD`. The repository is read-only.

---

## Provider keys

Each provider version has a `SHA256SUMS` file and a detached signature of it. Pantera checks the signature against the keys it trusts for the **scope** of the publisher:

```
terraform:<registry host>/<namespace>
```

in lower case, for example `terraform:registry.terraform.io/hashicorp`. The registry host is the host of the repository's remote.

- **Pinned on first use.** A scope that has no key yet pins the first key the registry advertises for it, if that key made the signature. It is then trusted for every later version.
- **A changed key waits.** When the registry later advertises a different key, it is stored `pending` and the version is refused with `403` (`event.reason: untrusted_key`) until an administrator approves the key on the **PGP Keyring** page. A key a publisher rotated shows up this way; check it with the publisher before approving.
- **Pre-seed keys you rely on.** Pin on first use trusts whichever key the registry names first, which is exactly what an attacker in control of the registry would exploit. An administrator can add the publisher's key before the first fetch, taken from the publisher over a channel you trust. See [Pre-seeding a publisher's key](../../admin-guide/pgp-keyring.md#pre-seeding-a-publishers-key).
- **Unsigned namespaces.** A namespace whose publisher does not sign its packages is refused with `403` (`unsigned`) and listed on the PGP Keyring page as waiting. An administrator marks it **no signature expected**; its packages are then accepted, and the first sum Pantera sees for a package is pinned, so a later zip with other bytes is refused (`tampered`). A package that carries a signature is still verified against the keys of the scope, as long as there is a key to check it with: when the registry names no key for the namespace and the scope trusts none, the package is treated as unsigned and its signature file is stored without being checked.

Revoking or dropping a key does not remove what was already cached: files stored while the key was trusted stay and are served. Evict them if they must no longer be served (see [Cache eviction](#cache-eviction)).

---

## Signed HashiCorp releases

`/releases/` serves the files of `releases.hashicorp.com` (`terraform`, `consul`, `vault` and the other products):

```bash
curl -fLO https://pantera.example.com/terraform-proxy/releases/terraform/1.6.6/terraform_1.6.6_linux_amd64.zip
```

- A release file is served only when it is listed in a `SHA256SUMS` that Pantera has verified. A file the `SHA256SUMS` does not list is `404`, and nothing is fetched for it.
- The `SHA256SUMS` signature is checked against the trusted keys of the scope `terraform:registry.terraform.io/hashicorp`, the scope `hashicorp/*` providers use, whatever the repository's remote is (an OpenTofu repository checks releases against it too). A `/releases/` request never pins a key: an administrator pre-seeds HashiCorp's key in that scope, or a `hashicorp/*` provider download pins it on first use (only on a repository whose remote is `registry.terraform.io`; on a `registry.opentofu.org` repository it pins `terraform:registry.opentofu.org/hashicorp`, so an OpenTofu-only installation must pre-seed `terraform:registry.terraform.io/hashicorp` for `/releases/`). With no trusted key in the scope, a release is refused with `403 untrusted_key` until one is there.
- A release without a signature is refused (`unsigned`) whatever a provider scope allows.
- A listing (a path that ends with `/`) shows what is in the cache and never asks releases.hashicorp.com; a browser sees the repository's browse page. Neither the plain-text listing nor the browse page lists the `<file>.sha256` sums the cache keeps beside a stored file: they are not files of a release and answer `404`. `index.json` files are cached as metadata and refreshed in the background once older than the global metadata period (`file_proxy_metadata_max_age`, `PT2H` by default).

---

## Cooldown and names

Cooldown applies to a repository whose window is set in the repository's `cooldown` block, the cooldown settings of its type, or the global settings, as for other proxies. A version is judged by its release date:

- A version inside the window is removed from the versions list (of the newest 50 versions inside the window; younger ones beyond them are removed without being evaluated) and answers `403` with `event.reason: cooldown_active` when asked for directly.
- A version the registry gives **no release date** is allowed and stays in the versions list. A registry without the v2 API (`404`/`410`) gives no dates at all. A version whose date the registry cannot give right now (its v2 API fails) is hidden from the list unless it is stored, and refused as below when asked for directly.
- When cooldown cannot check a version (its circuit breaker is open after repeated database failures, or the evaluation fails), a version whose files are already stored (a provider version whose `SHA256SUMS` is in the cache, a module whose archive is in the cache, a release file in the cache) is **served**: it was admitted earlier. A version not stored yet is **refused** with `403`, `event.reason: cooldown_unavailable`, `X-Pantera-Cooldown: unavailable` and `Retry-After: 30`; retry once cooldown works again. Versions lists keep the versions released before the window and hide the ones inside it. Every repository type follows this rule (see [When Cooldown Cannot Check](../../admin-guide/cooldown.md#when-cooldown-cannot-check)).
- When cooldown can check, a stored version is judged again by the date the registry gives now: one the registry dates inside the window is refused.
- When every version of a list is blocked, the list answers `403` with the header `X-Pantera-Cooldown: all-blocked` (`unavailable` and `event.reason: cooldown_unavailable` when cooldown could not check one of them).

Blocks and unblocks use the same names as the repository's artifact list, all lower case, with the version:

| Kind | Artifact name | Example |
|---|---|---|
| Provider | `<ns>/<type>` | `hashicorp/aws` |
| Module | `<ns>/<name>/<provider>` | `terraform-aws-modules/vpc/aws` |
| Release | `<product>` | `terraform` |

See [Unblock a Specific Artifact](../../admin-guide/cooldown.md#unblock-a-specific-artifact).

---

## Modules

A module is served only when the registry says its source is a GitHub repository at a ref:

```
git::https://github.com/<owner>/<repo>?ref=<ref>
```

optionally with a `//<subdirectory>`. Any other source (another host, a Git URL over SSH, an S3 or HTTP archive) is refused with `502` (`module_source_unsupported`). Pantera fetches the archive of the ref from `codeload.github.com`, re-packs it so that the module sits at the root of the archive, checks it, and stores it. Clients download the stored archive from Pantera, never from GitHub.

- The archive must be standard `git archive` output, which is what codeload produces: regular files, directories and symbolic links only. Anything else, and anything that could write outside the unpacked directory, refuses the archive (`502` or a broken-off download, `module_archive_invalid`), and nothing is stored.
- A cached archive stays **as first fetched**. A tag moved upstream afterwards does not change what clients get; evict the archive to fetch it again.
- A module is judged by cooldown by its registry release date, like a provider.

---

## Download hosts

A provider package, a module archive and a release are fetched only from hosts the repository allows, and a redirect is followed only to an allowed host (at most 5 hops). A host that is not allowed answers `502` (`download_host_not_allowed`).

`download_hosts` in the repository configuration is a list of bare host names (no scheme, port or path, compared in lower case). When it is absent the defaults apply:

```yaml
download_hosts:
  - releases.hashicorp.com
  - github.com
  - objects.githubusercontent.com
  - release-assets.githubusercontent.com
  - codeload.github.com
```

A list you set **replaces** the defaults, so name every host you need. An explicitly empty list allows no host at all: every download is refused. The repository API and UI refuse an empty or invalid list with `400`; only a hand-edited YAML file can hold one, and then only the valid entries count, with a `WARN` in the log.

A registry that serves its packages from another host (a private registry, for example) needs that host in the list.

---

## Cache eviction

A stored file is served without further checks, so dropping or revoking a key, or finding out that a version is bad, leaves the cached copy in place. To stop serving it, evict it with the repository's cache eviction: `DELETE /<repo>/<path>` as a user with the `delete` permission on the repository (a file, or a subtree such as `providers/hashicorp/aws/5.0.0`), or the administrator's artifact delete. A module version is evicted by the path of its archive, `modules/<namespace>/<name>/<provider>/<version>.tar.gz`; a provider or release version by its directory (`providers/<namespace>/<type>/<version>`, `releases/<product>/<version>`) or file by file: the version stays in the search index while a package or release file of it is stored. See [Configuration Reference](../../configuration-reference.md#http-delete-on-repository-paths).

Beside each provider zip, the cache writer stores `<zip>.sha256` with the verified sum. It is never served and is removed with the file.

---

## Troubleshooting

**Terraform says "requires authentication credentials".** The CLI reports every `403` from a registry that way, including Pantera's refusals for cooldown, an untrusted key, a missing signature or a tampered file. It does not mean credentials are missing. Look up the request in the Pantera log and read `event.reason`:

| `event.reason` | Meaning |
|---|---|
| `cooldown_active` | the version is inside the cooldown window |
| `cooldown_unavailable` | cooldown cannot check the version right now and it is not stored yet; retry later |
| `untrusted_key` | the signature is not by a key trusted for the scope (a new key waits for approval; for `/releases/` pre-seed HashiCorp's key) |
| `unsigned` | no signature, and the scope is not marked "no signature expected" |
| `tampered` | the signature or the package does not match the verified sums |
| `malformed` | a signature or `SHA256SUMS` that cannot be read |
| `download_host_not_allowed` | the registry or a redirect names a host outside `download_hosts` |
| `module_source_unsupported` | the module's source is not a GitHub repository at a ref |
| `module_archive_invalid` | the module archive is not clean `git archive` output |
| `keyring_unavailable` | the keyring could not be read (`503`) |

The full list is in [Logging](../../admin-guide/logging.md#why-a-request-was-not-answered-2xx).

**A version is missing from the list.** It is inside the cooldown window or has no release date. Ask an administrator to [unblock](../../admin-guide/cooldown.md#unblock-a-specific-artifact) it if it is needed now.

**Symbolic links in a module unpack as empty files with Terraform 1.6.6.** This is a limitation of that CLI; Pantera serves the links as they are in the repository.
