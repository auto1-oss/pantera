# npm

> **Guide:** User Guide | **Section:** Repositories / npm

This page covers how to configure npm (and compatible clients like yarn and pnpm) to install packages from and publish packages to Pantera.

---

## Prerequisites

- Node.js with npm, yarn, or pnpm
- A Pantera account with a JWT token (see [Getting Started](../getting-started.md))
- The Pantera hostname and port (default: `pantera-host:8080`)

---

## Configure Your Client

### .npmrc (per-project or global)

Create or edit `.npmrc` in your project root or `~/.npmrc` for global configuration:

```ini
registry=http://pantera-host:8080/npm-group
//pantera-host:8080/:_authToken=your-jwt-token-here
```

Replace:
- `npm-group` with the name of your group repository
- `your-jwt-token-here` with an API token (Profile page, or generate one in the UI's **Set Me Up** page)

Instead of pasting a token you can run `npm login`, see [Logging In with `npm login`](#logging-in-with-npm-login).

### Logging In with `npm login`

`npm login` (and `npm adduser`) work against local, proxy and group repositories:

```bash
npm login --registry http://pantera-host:8080/npm-group/
```

npm first tries its web login, which Pantera declines, and then prompts for your Pantera username and password (to skip the web attempt, pass `--auth-type=legacy`). Pantera checks the password and returns a Pantera API token, which npm writes to your user `.npmrc` as the `_authToken` for that registry path. The token is labelled `npm login`, expires after 30 days (or sooner, if an administrator has set a shorter maximum token lifetime), and appears in your token list in the UI, where you can revoke it. Users who sign in only through SSO have no Pantera password, so they generate an API token in the UI instead. The login request body is limited to 64 KiB (a real login is far smaller); a larger body is answered `413`.

`npm logout` is not supported: Pantera does not revoke tokens through the npm registry API, so every repository (local, proxy or group) declines the request with `404` and `X-Pantera-Reason: not_implemented`, and the command fails (see [Unsupported Endpoints](#unsupported-endpoints)). To log out, delete the `_authToken` line from your user `.npmrc` and revoke the token in the UI.

### Alternative: Basic Auth

If you prefer basic authentication:

```ini
registry=http://pantera-host:8080/npm-group
//pantera-host:8080/:_auth=BASE64_ENCODED
```

Where `BASE64_ENCODED` is the base64 encoding of `username:jwt-token`:

```bash
echo -n "your-username:your-jwt-token" | base64
```

### yarn

yarn v1 uses the same `.npmrc` format, with one important difference: unlike npm, yarn does not walk up the registry path looking for credentials, so the host-root-scoped auth key from the example above (`//pantera-host:8080/:_authToken=...`) is not enough on its own. yarn v1 needs **both** `always-auth=true` **and** an auth key that is either bare or scoped to the **full registry path**:

```ini
registry=http://pantera-host:8080/npm-group/
//pantera-host:8080/npm-group/:_auth=BASE64_ENCODED
always-auth=true
```

Do not add `always-auth` to an npm 7+ `.npmrc` -- the setting was deprecated and removed there, and npm authenticates correctly without it.

For yarn v2+, edit `.yarnrc.yml`:

```yaml
npmRegistryServer: "http://pantera-host:8080/npm-group"
npmAuthToken: "your-jwt-token-here"
```

### pnpm

pnpm reads `.npmrc` natively. No additional configuration is needed.

### Corepack

Corepack (bundled with Node.js) manages the package manager itself (`pnpm`,
`yarn`) rather than your project's dependencies, and it resolves package
manager releases through its own registry setting instead of `.npmrc`:

```bash
export COREPACK_NPM_REGISTRY=http://pantera-host:8080/npm-group
```

Corepack fetches `GET <registry>/<pkg>/<version>` directly (e.g. `/pnpm/9.1.0`
or `/pnpm/latest`) and expects a full version manifest with a `dist.tarball`
field -- the same single-version endpoint covered in
[Fetching a Single Version](#fetching-a-single-version), served correctly by
local, proxy, and group repositories alike. Point `COREPACK_NPM_REGISTRY` at
any of the three.

---

## Install Packages

Once `.npmrc` is configured, standard npm commands work as expected:

```bash
npm install lodash
npm install @myorg/my-internal-package
npm ci
```

All requests are routed through the group repository, which resolves from your local repository first and then from proxied upstream registries (npmjs.org).

A version published upstream is listed by a proxy within about 10 minutes. The proxy keeps each package document (packument) for 10 minutes; the first request after that is answered from the kept document and refreshes it in the background, asking the registry whether it changed (`If-None-Match`). An unchanged document costs the registry a `304` and is kept for another 10 minutes.

---

## Publish Packages

### Step 1: Set the Publish Registry

In your `package.json`, add a `publishConfig` to target the local repository:

```json
{
  "name": "@myorg/my-package",
  "version": "1.0.0",
  "publishConfig": {
    "registry": "http://pantera-host:8080/npm-local"
  }
}
```

### Step 2: Publish

```bash
npm publish
```

Or specify the registry on the command line:

```bash
npm publish --registry http://pantera-host:8080/npm-local
```

### Re-publishing a Version

In a repository with the **Immutable artifacts** setting on (the default), a version can be published once, as on npmjs.org: publishing a version that already exists is refused with `409 Conflict` and the body `{"error": "cannot publish over the previously published version <version>"}` (npm prints `E409`), even when the tarball is identical. Bump the version, or unpublish the old one first. When the administrator has turned the setting off, `npm publish` of an existing version by a user with `write` replaces it. See [Overwrite rules](../getting-started.md#overwrite-rules-immutable).

A publish payload must be consistent; the npm CLI always sends one, so this matters only for hand-written publish scripts. A payload that declares no version, or whose `versions` object has no entry for the version it publishes, answers `400 Bad Request` on every repository. On an immutable repository a payload whose `name` differs from the package in the URL, or whose tarball attachment is not named `<name>-<version>.tgz`, answers `400` too. The body names the problem, for example `{"error": "publish payload targets version 1.0.1 but carries metadata of [1.0.0]"}`.

### Delete a Version by Path

Besides `npm unpublish` (below), a version can be deleted with an HTTP `DELETE` of its tarball's storage path, `<pkg>/-/<pkg>-<version>.tgz`; for a scoped package the scope appears in both parts (`@scope/pkg/-/@scope/pkg-<version>.tgz`). It needs the `delete` permission, answers `204` (or `404` when nothing is stored there) and unpublishes the version: it leaves the packument, and dist-tags pointing at it are dropped (`latest` falls back to the highest remaining version).

```bash
curl -u your-username:your-api-token -X DELETE \
  http://pantera-host:8080/npm-local/@myorg/my-package/-/@myorg/my-package-1.0.0.tgz
```

On an `npm-proxy`, a `DELETE` of a package path (its tarball or the package itself) evicts the cached copy, and the next request fetches it from the upstream again. See [Delete an artifact](../getting-started.md#delete-an-artifact).

---

## Dist-Tags & Custom Channels

Every published version gets the `latest` dist-tag by default. A package always has a `latest` tag: while it has only prerelease versions (for example, its first publish used `--tag next`, or its last stable version was unpublished), `latest` points at the highest prerelease until a stable version is published or you set it with `npm dist-tag add`. To publish to a custom channel (e.g. a beta/next release line) instead:

```bash
npm publish --tag beta
```

Manage tags directly:

```bash
npm dist-tag ls @myorg/my-package
npm dist-tag add @myorg/my-package@1.2.0-beta.1 beta
npm dist-tag rm @myorg/my-package beta
```

Installing from a tag works the same as anywhere else:

```bash
npm install @myorg/my-package@beta
```

Dist-tags are persisted durably per package on local repositories, so `dist-tag ls`/`add`/`rm`, `--tag` publishes, and installing by tag all reflect the same state. `npm deprecate` and `npm unpublish <pkg>@<version>` (single-version) are also effective against local repositories: a deprecated version is marked in the packument, and an unpublished version genuinely stops being served. Removing a version or a dist-tag (`npm unpublish <pkg>@<version>`, `npm dist-tag rm`) requires the `delete` permission; publishing and adding a dist-tag only require `write`.

Whole-package removal (`npm unpublish <pkg> --force`) additionally requires a current packument revision (`_rev`) with the request. The same check applies to both steps of `npm unpublish <pkg>@<version>`: the update that drops the version from the packument (`PUT <pkg>/-rev/<revision>`), and the final delete of the removed version's tarball (`DELETE <pkg>/-/<file>.tgz/-rev/<revision>`) with the revision the packument reports once the version is gone. The revision changes whenever a version or a dist-tag is added or removed (its leading number is the version count), so a client holding a stale packument cannot remove versions published after it read it. The npm CLI does all of this automatically -- it reads the packument before each change -- so this is transparent to normal CLI use. A hand-rolled script that calls the registry API directly must read `_rev` from the package's own packument first and send it with the request; a mismatched revision is rejected with `409 Conflict`, a missing revision (no `/-rev/<rev>` segment, an empty one, or the literal `undefined` -- the usual sign a script never read the packument) with `428 Precondition Required`, and an unknown package with `404 Not Found`. The `409` and `428` responses carry a JSON body such as `{"error": "revision required: ..."}` and an `X-Pantera-Reason` header (`revision_mismatch` or `revision_required`). A `DELETE` of a tarball path with no `/-rev/` segment at all is the [delete by path](#delete-a-version-by-path) above, which needs no revision.

On proxy repositories, `npm dist-tag ls` and `npm search` are forwarded upstream (read-through, not persisted locally). Proxy and group repositories do not accept publishes: `npm publish`, `npm unpublish` and `npm dist-tag add`/`rm` against them answer `405 Method Not Allowed`; publish to a local repository.

---

## Fetching a Single Version

Local, proxy, and group repositories alike serve a specific version's (or
dist-tag's, including `latest`) manifest directly, without downloading the
whole packument:

```bash
npm view @myorg/my-package@1.2.0 version
curl http://pantera-host:8080/npm-local/@myorg/my-package/1.2.0
curl http://pantera-host:8080/npm-local/@myorg/my-package/latest
```

The returned manifest's `dist.tarball` is always rooted at the repository
address you requested -- a proxy or group never hands back another
repository's URL, so the response is usable as-is by strict clients such as
corepack.

`HEAD` requests are also supported on packument and tarball URLs (headers only, no body) — useful for existence checks without downloading. A tarball `HEAD` carries `Content-Length`; a packument `HEAD` carries `ETag` and `Content-Type` but no `Content-Length`, because the packument body is streamed (the `GET` uses chunked transfer encoding too).

---

## Search

`npm search` (and `GET /-/v1/search`) works against local repositories, indexing every published package, and is forwarded to the upstream registry on proxy repositories:

```bash
npm search my-package --registry http://pantera-host:8080/npm-local
```

Results list each package once, at its highest stable version (its highest prerelease if it has no stable version), with the description and keywords from that version's `package.json`. On a local repository the page size (`size`) is capped at 250 packages (default 20); a larger `size` returns 250, and a `from` offset past the last package returns an empty page.

---

## Audit

`npm audit` and `npm ping` work against Pantera repositories. Local repositories have no vulnerability advisory database of their own, so `npm audit` against a local repository always reports a clean, honest zero-vulnerability result (not a lie — there genuinely is nothing to report locally). Proxy and group repositories forward the audit query upstream so real advisories from the upstream registry are reported.

An audit of any npm repository, local, proxy or group, needs the same access as an install from it: log in with `npm login` (or configure a token) as a user who may read the repository, unless the repository allows anonymous reads. With credentials that are not accepted the audit fails with `401`; with a user who may not read the repository, with `403` (before 2.2.21 a local repository answered its empty report to anyone).

Through a group, the audit also needs read access to the group's members, as an install does. A member you may not read is left out of the report, and your administrator sees a warning naming it. Only the group's proxy members have advisories (a local member always reports none), so they decide: if no proxy member answers and one refuses you, the audit fails with that refusal (`401` or `403`); if every proxy member finds the request too large, with `413`; and if no proxy member could run it (each failed or did not answer), with `502` and `{"error":"no member of the group could run the audit"}`, rather than reporting no vulnerabilities. Being allowed to read the group and its local member is not enough.

The audit request to a proxy or group repository may be up to 16 MiB by default, room for the dependency tree of a large project. A larger one fails with `413` and `{"error":"audit request body is too large"}`; your administrator can raise the limit.

### Package Signing & `npm audit signatures`

Local repositories sign every published version with the registry's own key (ECDSA P-256, generated automatically on first publish and reused thereafter), the same way the public npm registry signs packages. The public key is served at `GET /-/npm/v1/keys`, so `npm audit signatures` can verify a locally-published package's `dist.signatures` entry against it:

```bash
npm audit signatures
```

If you published with `npm publish --provenance`, the provenance/attestation bundle is stored and served back at `GET /-/npm/v1/attestations/<pkg>@<version>` — the bundle itself is verified client-side by the npm CLI/Sigstore tooling, exactly as it would be against any other registry. A proxy repository forwards `GET /-/npm/v1/attestations/<pkg>@<version>` and `GET /-/npm/v1/keys` to its upstream registry and relays the answer without caching it.

---

## Tokens & Profile

`npm token` is not supported. Every Pantera repository is JWT-authenticated -- there is no "local, non-JWT" mode for the npm CLI's own token management to manage -- so API tokens are issued from the Pantera UI or REST API instead: see [Generating Long-Lived API Tokens](../getting-started.md#generating-long-lived-api-tokens). This matches Artifactory, which does not support `npm token` either. Requests to `npm token` subcommands are declined; see [Unsupported Endpoints](#unsupported-endpoints).

`npm whoami` and `npm profile get` return the authenticated user's identity on local, proxy and group repositories. `npm profile set` is accepted (`200`) but is a no-op -- Pantera has no per-npm profile field beyond username/email to persist -- and requires the `write` permission.

---

## Unsupported Endpoints

Pantera does not implement the following npm CLI surfaces:

| Command | Area |
|---------|------|
| `npm token` | Registry-scoped token management -- see [Tokens & Profile](#tokens--profile) |
| `npm logout` | Token revocation through the registry -- see [Logging in with npm login](#logging-in-with-npm-login) |
| `npm hook` | Webhooks |
| `npm org` | Write operations (organization membership management) |
| `npm team` | Team management |
| `npm star` | Package starring -- behaves differently, see below |

A request to `npm token`, `npm logout`, `npm hook`, `npm org` (write operations), or `npm team` is declined immediately with `404 Not Found`, an `X-Pantera-Reason: not_implemented` response header, and a small JSON body naming the operation -- never a `5xx`. This is deliberate, not an oversight: npm's client retries any `>= 500` response on a non-`POST` request, and that retry check is purely status-code based, so even a semantically-correct `501 Not Implemented` would still be retried for roughly a minute before the client gave up. Only a `4xx` fails fast.

`npm star` does not get this clean decline. Unlike the others, it has no endpoint of its own: the npm CLI sends it as `PUT /<pkg>` with a `users` key in the body -- the same route and method npm uses to publish that package. Because the request is indistinguishable from a publish at the routing layer, there is no way to add a dedicated decline route for it without also intercepting real publishes, so it falls through to the publish handler, which rejects it as a malformed publish payload instead of naming `star` as the actual operation.

---

## Using Group Repositories

A typical npm group combines:

1. A **local** repository for your organization's private packages
2. A **proxy** repository that caches packages from npmjs.org

Point your `.npmrc` registry at the group, and Pantera handles resolution order automatically. Registry endpoints work through the group as well: `npm dist-tag ls` and attestations are answered by the first member that has the package (local members first), `npm search` merges the results of every member (local packages first), and `GET /-/npm/v1/keys` returns every member's signing keys, so `npm audit signatures` verifies both locally published and upstream packages. If no member can answer a search or keys request (every member is failing or unreachable), the group returns `503` with `Retry-After` instead of an empty result, so retry after the indicated delay.

---

## Common Issues

| Symptom | Cause | Fix |
|---------|-------|-----|
| `401 Unauthorized` | Expired or invalid JWT token | Generate a new token and update `.npmrc` |
| `UNABLE_TO_GET_ISSUER_CERT_LOCALLY` | HTTPS certificate issue | Use `http://` or set `strict-ssl=false` in `.npmrc` |
| `npm ERR! 404 Not Found` | Package not cached in proxy yet, or wrong registry URL | Verify the registry URL in `.npmrc`; check if the proxy has upstream configured |
| `npm ERR! code E403` | User lacks write permission | Contact admin for publish access to the local repository |
| `npm ERR! code E405` on publish | `publishConfig.registry` or `--registry` points at a proxy or group repository | Publish to the local repository |
| `npm ERR! code E409` on publish | That version is already published and the repository is immutable | Bump the version, or unpublish the existing version first |
| `400 Bad Request` with `publish payload ...` in the body | A hand-built publish payload is inconsistent (version, `versions` entry, `name` or tarball file name disagree) | Build the payload as `npm publish` does, or publish with the npm CLI |
| `npm login` fails with `E401` | Wrong password, or an SSO-only account with no Pantera password | Check the password, or generate an API token in the UI and put it in `.npmrc` |
| Publish goes to npmjs.org instead of Pantera | Missing `publishConfig` in `package.json` | Add `publishConfig.registry` or use `--registry` flag |
| `ETARGET` no matching version | Package exists upstream but is in cooldown | Check with admin; see [Cooldown](../cooldown.md) |
| Scoped packages not resolving | Scope registry not configured | Add `@myorg:registry=http://pantera-host:8080/npm-group` to `.npmrc` |
| `npm ERR! 404 Not Found` on a package that works in a browser | Upstream answered with a status Pantera doesn't treat as "not found" (e.g. `410`, `451`, `507`) | Check the response's `X-Pantera-Upstream-Status` header for the real upstream status -- `451` means the package is legally blocked at the source |

---

<details>
<summary>Server-Side Repository Configuration (Admin Reference)</summary>

**Local repository:** `url:` is optional since 2.2.6. Omit it and Pantera
derives the client-facing base (tarball links, and the `.npmrc` the `/.auth`
endpoint returns) from each request, so a repository reachable on several
hostnames hands each client links under the name it used. Set it only to pin
every client to one base regardless of the hostname they asked for.

```yaml
# npm-local.yaml
repo:
  type: npm
  storage:
    type: fs
    path: /var/pantera/data
```

**Proxy repository:** `url:` is optional here -- omit it and Pantera derives
the client-facing base from each request instead (see
[configuration-reference.md §2.3](../../configuration-reference.md#23-proxy-repository)).
Shown explicitly below for a deployment behind a fixed public hostname.

```yaml
# npm-proxy.yaml
repo:
  type: npm-proxy
  url: http://pantera-host:8080/npm-proxy
  remotes:
    - url: "https://registry.npmjs.org"
  storage:
    type: fs
    path: /var/pantera/data
```

**Group repository:**

```yaml
# npm-group.yaml
repo:
  type: npm-group
  members:
    - npm-local
    - npm-proxy
```

</details>

---

## Related Pages

- [Getting Started](../getting-started.md) -- Obtaining JWT tokens
- [Cooldown](../cooldown.md) -- When packages are blocked from upstream
- [Troubleshooting](../troubleshooting.md) -- Common error resolution
