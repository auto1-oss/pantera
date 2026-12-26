# Getting Started

> **Guide:** User Guide | **Section:** Getting Started

This page covers the essentials you need before interacting with Pantera as a package consumer or publisher: what Pantera is, which formats it supports, how repositories are organized, and how to obtain credentials.

---

> **v2.1 upgrade notice:** JWT tokens have changed. All previously issued tokens are invalid. Log in again to obtain a new token. For CI/CD pipelines and build tools, generate a new API token. See your administrator or the [Upgrade Procedures](../admin-guide/upgrade-procedures.md#jwt-migration-hs256-to-rs256) for details.

---

## What is Pantera

Pantera is a universal artifact registry that hosts, proxies, and groups package repositories across 17 formats in a single deployment. It serves as the central gateway for all artifact traffic in your organization -- whether you are pulling open-source dependencies, pushing internal builds, or searching for artifacts across teams. This guide assumes a running Pantera instance; if you need to deploy one, see the [Admin Guide -- Installation](../admin-guide/installation.md) (prebuilt Docker images are published for every release).

---

## Supported Formats

| Format | Client Tools | Local | Proxy | Group |
|--------|-------------|:-----:|:-----:|:-----:|
| Maven / Gradle | `mvn`, `gradle` | yes | yes | yes |
| Docker (OCI) | `docker`, `podman` | yes | yes | yes |
| npm | `npm`, `yarn`, `pnpm` | yes | yes | yes |
| PyPI | `pip`, `twine` | yes | yes | -- |
| PHP / Composer | `composer` | yes | yes | yes |
| Go Modules | `go` | yes | yes | yes |
| Helm | `helm` | yes | -- | -- |
| Generic Files | `curl`, `wget` | yes | yes | yes |
| Terraform / OpenTofu | `terraform`, `tofu` | -- | yes | -- |
| RubyGems | `gem`, `bundler` | yes | -- | yes |
| NuGet | `dotnet`, `nuget` | yes | -- | -- |
| Debian | `apt` | yes | -- | -- |
| RPM | `yum`, `dnf` | yes | -- | -- |
| Conda | `conda` | yes | -- | -- |
| Conan | `conan` | yes | -- | -- |
| Hex | `mix` | yes | -- | -- |

---

## Repository Modes

Pantera organizes packages into **repositories**. Each repository operates in one of three modes:

### Local

A local repository is the authoritative source for artifacts. You push packages directly to it, and clients pull from it. Use local repositories for your organization's internal builds.

**URL pattern:** `http://pantera-host:8080/<repo-name>/<path>`

### Proxy

A proxy repository caches artifacts from an upstream registry (such as Maven Central, npmjs.org, or Docker Hub). The first time a client requests a package, Pantera fetches it from upstream and caches it locally. Subsequent requests are served from cache.

**URL pattern:** `http://pantera-host:8080/<repo-name>/<path>`

### Group

A group repository aggregates multiple local and proxy repositories under a single URL. When a client requests a package, Pantera checks member repositories in order and returns the first match. This is the recommended way to configure your clients -- point them at a single group URL and let Pantera resolve from the right source.

**URL pattern:** `http://pantera-host:8080/<group-repo-name>/<path>`

**Resolution order example:**

```
maven-group
  |-- maven-local      (checked first -- your internal artifacts)
  |-- maven-central    (checked second -- open-source from Maven Central)
```

---

## Overwriting and Deleting Artifacts

### Overwrite rules (`immutable`)

Every local repository except Docker has an **Immutable artifacts** setting (`immutable`), chosen by the administrator. It is on unless the administrator turned it off; ask them which applies to the repository you publish to.

- **On:** an artifact that is already stored is never overwritten. Uploading it again is refused with the status in the table below, and the stored artifact is kept. Some formats accept an identical re-upload, so a retried CI job still succeeds.
- **Off:** any user with `write` on the repository overwrites an artifact by uploading it again. RPM and Hex still require their replace flag (`?override=true`, `?replace=true`). The format's metadata and search follow the new content.

| Format | Refusal when the setting is on | Identical re-upload |
|--------|--------------------------------|---------------------|
| Maven, Gradle | `409 Conflict` (release versions only) | Accepted |
| Composer | `409 Conflict` (releases only) | Accepted |
| Go | `409 Conflict` | Accepted |
| PyPI | `400 File already exists` | Accepted |
| Generic files | `409 Conflict` | Accepted |
| npm | `409 Conflict` | Refused |
| RubyGems, Helm, NuGet, Conda, Debian | `409 Conflict` | Refused |
| RPM | `409 Conflict`, also with `?override=true` | Refused |
| Hex | `422`, also with `?replace=true` | Refused |
| Conan | `upload_urls` answers `404` naming the existing file; an upload to an existing file answers `409` | Refused |

Files that are meant to change stay writable whatever the setting: Maven `-SNAPSHOT` versions and `maven-metadata.xml` (with its checksums), Composer dev branches (`dev-*`, `*-dev`), a Go version's `.info` until its `.zip` is stored, and the index files Pantera maintains itself. Docker has no `immutable` setting: moving an existing tag needs the `overwrite` permission (see [Docker](repositories/docker.md)). The import endpoint (`PUT /.import/...`) always refuses to replace a file with different content, whatever the setting.

### Delete an artifact

A user with the `delete` permission on a local repository deletes a file, or a whole directory, with an HTTP `DELETE` of its path on the repository URL:

```bash
curl -u your-username:your-api-token -X DELETE \
  http://pantera-host:8080/maven-local/com/example/my-lib/1.0.0
```

| Response | Meaning |
|----------|---------|
| `204 No Content` | Deleted |
| `404 Not Found` | Nothing is stored or indexed at the path |
| `400 Bad Request` | The path is the repository root, or is not a valid path (for example it contains `..`) |
| `401` / `403` | No credentials, or no `delete` permission on the repository |

Deleting a directory removes everything under it and nothing beside it (deleting `my-lib` does not touch `my-lib-extra`). Search stops returning the deleted files, and the format's own metadata stops listing them: Maven `maven-metadata.xml`, the npm packument (deleting a tarball unpublishes that version), Composer `p2` files, Go `@v/list`, the NuGet version list, Hex `packages/<name>`, RubyGems specs, Conda `repodata.json` and Helm `index.yaml`. A delete is allowed whether or not the repository is immutable. Each format page shows the storage path to use.

PyPI, RPM and Debian repositories keep their own delete instead (see their pages; those deletes also remove the artifact from search), and Docker deletes through the registry API (see [Docker](repositories/docker.md#delete-images)). npm `unpublish` and `dist-tag rm`, `dotnet nuget delete`, `mix hex.publish --revert` and the Helm chart API (`DELETE /<repo>/charts/<name>/<version>`) keep working alongside the path delete. The UI's **Delete** action and the REST API ([`DELETE /api/v1/repositories/:name/artifacts`](../rest-api-reference.md#delete-apiv1repositoriesnameartifacts)) do the same as the path delete.

### Evict a cached file from a proxy

On a `file`, `maven`, `gradle`, `npm`, `pypi`, `go` or `php` proxy repository, the same `DELETE` evicts the cached copy instead: the file (or directory) is removed from the proxy's cache together with its checksum files, its search entries, and the repository's cached "not found" answer and metadata for it. The upstream is never contacted; the next request fetches the artifact again. It needs `delete` on the proxy repository and answers `204`, or `404` when nothing is cached at the path. A download that is already in progress when you evict can store the file again. Docker proxies and group repositories answer `405`.

---

## Obtaining Access

### First login after a fresh install

A brand-new Pantera install creates a single administrator so you can log in and finish setup:

| Username | Password | Notes |
|---|---|---|
| `admin` | Set by your operator via `PANTERA_BOOTSTRAP_ADMIN_PASSWORD`, or a random password the operator reads from `<pantera.home>/bootstrap-admin-password` on the server (default `/var/pantera/bootstrap-admin-password`). Ask your administrator for it. | **Must** change on first login. The server refuses every other API call until a compliant password is set. |

Your first login goes to the built-in force-password-change screen. The new password must meet these rules:

- ≥ 12 characters
- At least one uppercase, lowercase, digit, and special character
- Not equal to the username
- Not in the well-known weak-password list

These rules are enforced server-side, so a direct API call with a weak password is rejected with `400 WEAK_PASSWORD`. **Change this initial password on first sign-in.**

### Step 1: Get an Access Token

Authenticate with your username and password to receive a JWT access token and refresh token:

```bash
curl -X POST http://pantera-host:8086/api/v1/auth/token \
  -H "Content-Type: application/json" \
  -d '{"name": "your-username", "pass": "your-password"}'
```

Response:

```json
{
  "token": "eyJhbGciOiJSUzI1NiIs...",
  "refresh_token": "eyJhbGciOiJSUzI1NiIs...",
  "expires_in": 3600
}
```

The `token` field is your **access token** (valid for 1 hour by default). The `refresh_token` lets you obtain a new access token without re-entering your password.

If your organization uses Okta with MFA, include the `mfa_code` field:

```json
{
  "name": "user@company.com",
  "pass": "your-password",
  "mfa_code": "123456"
}
```

> **Note:** All tokens are now signed with RS256 (asymmetric keys). Access tokens are short-lived (1 hour). For tools that need persistent credentials, use a long-lived API token (see below).

### Refreshing Your Access Token

When your access token expires, exchange the refresh token for a new one:

```bash
curl -X POST http://pantera-host:8086/api/v1/auth/refresh \
  -H "Authorization: Bearer $REFRESH_TOKEN"
```

The Management UI handles token refresh automatically. If you are scripting against the API, call this endpoint when you receive a `401` — refresh tokens are single-use, so each response returns a new `refresh_token`; store and use the latest one (reusing a spent refresh token is rejected with `401`).

### Step 2: Use the Token as Your Password

In all client configurations (Maven `settings.xml`, `.npmrc`, `pip.conf`, Docker login, etc.), use:

- **Username:** your Pantera username (e.g., `your-username` or `user@company.com`)
- **Password:** the access token (or API token, for persistent configurations)

This works because Pantera supports **JWT-as-Password** authentication: your token is verified locally from the RS256 signature, making authentication fast with no external IdP call.

### SSO Login (Okta / Keycloak)

If your organization has configured SSO, you can also log in through the Management UI at `http://pantera-host:8090/login`. Click the SSO provider button (e.g., "Continue with okta") and complete authentication through your identity provider. After login, you can generate API tokens from your profile page.

---

## Generating Long-Lived API Tokens

Access tokens expire (default: 1 hour). For CI/CD pipelines and automated tools, generate a long-lived API token that does not expire on short intervals:

```bash
# First, get an access token (see Step 1 above)
ACCESS_TOKEN="eyJhbGciOi..."

# Then generate a long-lived token
curl -X POST http://pantera-host:8086/api/v1/auth/token/generate \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"label": "CI Pipeline Token", "expiry_days": 90}'
```

Response:

```json
{
  "token": "eyJhbGciOiJSUzI1NiIs...",
  "id": "550e8400-e29b-41d4-a716-446655440000",
  "label": "CI Pipeline Token",
  "expires_at": "2026-06-20T12:00:00Z",
  "permanent": false
}
```

Set `"expiry_days": 0` for a non-expiring token (if allowed by your administrator -- check with your Pantera admin if you are unsure).

### Managing Your Tokens

| Action | Command |
|--------|---------|
| List your tokens | `GET /api/v1/auth/tokens` |
| Revoke a token | `DELETE /api/v1/auth/tokens/<token-id>` |

You can also manage tokens from the Management UI under **Profile**.

See the [REST API Reference](../rest-api-reference.md) for full details on token management endpoints.

---

## Next Steps

Choose the guide for your package format:

- [Maven](repositories/maven.md)
- [npm](repositories/npm.md)
- [Docker](repositories/docker.md)
- [PyPI](repositories/pypi.md)
- [Composer (PHP)](repositories/composer.md)
- [Go Modules](repositories/go.md)
- [Helm](repositories/helm.md)
- [Generic Files](repositories/generic-files.md)
- [Other Formats](repositories/other-formats.md)

---

## Related Pages

- [User Guide Index](index.md)
- [REST API Reference](../rest-api-reference.md) -- Authentication endpoints
- [Management UI](ui-guide.md) -- Browser-based access
