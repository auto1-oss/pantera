# Pantera REST API Reference

**Version:** 2.1.0
**Base URL:** `http://localhost:8086/api/v1`
**Repository Port:** `8080` (artifact operations, health, version, import)
**Metrics Port:** `8087` (Prometheus metrics)

All Management API endpoints are served on port **8086** under the `/api/v1` prefix.
Repository-facing endpoints (health, version, import, artifact serving) are on port **8080**.

---

## Table of Contents

1. [Authentication](#1-authentication)
2. [Current User](#2-current-user)
3. [API Token Management](#3-api-token-management)
4. [Repository Management](#4-repository-management)
5. [User Management](#5-user-management)
6. [Role Management](#6-role-management)
7. [Storage Alias Management](#7-storage-alias-management)
8. [Artifact Operations](#8-artifact-operations)
9. [Search](#9-search)
10. [Cooldown Management](#10-cooldown-management)
11. [Settings](#11-settings)
12. [Auth Provider Management](#12-auth-provider-management)
13. [Admin: Auth Settings](#13-admin-auth-settings)
14. [Admin: PGP Keyring](#14-admin-pgp-keyring)
15. [Dashboard](#15-dashboard)
16. [Health and System](#16-health-and-system)
17. [Import](#17-import)
18. [Error Format](#18-error-format)
19. [Pagination](#19-pagination)
20. [Admin: Cache Tools](#20-admin-cache-tools)

---

## 1. Authentication

All `/api/v1/*` endpoints require a JWT Bearer token in the `Authorization` header, except for:

- `POST /api/v1/auth/token` (login)
- `GET /api/v1/auth/providers` (list auth providers)
- `GET /api/v1/auth/providers/:name/redirect` (SSO redirect URL)
- `POST /api/v1/auth/callback` (SSO code exchange)
- `GET /api/v1/repositories/:name/artifact/download-direct` (uses HMAC token)
- `GET /api/v1/health` (public health check)

CORS is enabled for all `/api/v1/*` routes with `Access-Control-Allow-Origin: *`.

**Password change required (2.2.21).** While a user must change the password (`must_change_password: true` in `GET /api/v1/auth/me`; the bootstrap administrator until its first change), every request with a token of that user is refused with `403`, whatever the token: a session of the UI or an API token. Only these pass:

- `GET /api/v1/auth/me`
- `POST /api/v1/auth/refresh`
- `POST /api/v1/users/<own name>/password`: the user's own password change; another user's password stays refused

```json
{
  "error": "PASSWORD_CHANGE_REQUIRED",
  "message": "Change your password before using the API",
  "status": 403
}
```

The change revokes every token of the user, as every password change does: sign in again with the new password, and make new API tokens. The routes above that need no token are not affected. A server without a database has no such flag and refuses nothing for it.

### POST /api/v1/auth/token

Authenticate with username and password. Returns an RS256-signed access token and a refresh token. Auth providers are tried in priority order (local, Okta, Keycloak).

**Authentication:** None required.

**Request Body:**

```json
{
  "name": "admin",
  "pass": "password123",
  "mfa_code": "123456"
}
```

| Field      | Type   | Required | Description                                      |
|------------|--------|----------|--------------------------------------------------|
| `name`     | string | Yes      | Username                                         |
| `pass`     | string | Yes      | Password                                         |
| `mfa_code` | string | No       | Okta MFA verification code (required if MFA is enabled) |

**Response (200):**

```json
{
  "token": "eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9...",
  "refresh_token": "eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9...",
  "expires_in": 3600
}
```

| Field           | Type    | Description                                              |
|-----------------|---------|----------------------------------------------------------|
| `token`         | string  | RS256-signed access token (type: `access`). Use as Bearer or as JWT password. |
| `refresh_token` | string  | RS256-signed refresh token (type: `refresh`). Store securely; used only to obtain new access tokens via `POST /api/v1/auth/refresh` — it is not accepted as a Bearer credential or password on any other API route or repository endpoint. |
| `expires_in`    | integer | Access token lifetime in seconds (matches `access-token-expiry-seconds`). |

> **Breaking change from v2.0:** The response previously returned only `{"token": "..."}`. Clients that stored the token for long-lived use must now use API tokens (`POST /api/v1/auth/token/generate`) or refresh the access token via `POST /api/v1/auth/refresh`.

**Response (400):** the request has no body, or `name` or `pass` is missing, empty or not a string (a body that sends `password` instead of `pass`, say). It is not a failed login: no provider is asked and nothing is counted towards a delay or lock (2.2.21).

```json
{
  "error": "BAD_REQUEST",
  "message": "Fields 'name' and 'pass' are required",
  "status": 400
}
```

**Response (401):**

```json
{
  "error": "UNAUTHORIZED",
  "message": "Invalid credentials",
  "status": 401
}
```

**Response (403):** the login was not checked (2.2.15). `error` says why:

| `error` | Meaning |
|---------|---------|
| `LOGIN_DELAYED` | Logins of this user are delayed after wrong passwords. `Retry-After` gives the seconds to wait. |
| `SIGN_IN_PAUSED` | Password sign-in of this user is paused after sign-ins whose second factor was not confirmed. `Retry-After` gives the seconds to wait; the message says the minutes. |
| `ACCOUNT_LOCKED` | The user is locked after failed logins until an administrator unlocks it, or until the automatic unlock time has passed. |

See [Failed Logins](admin-guide/failed-logins.md).

**Response (503):** `SERVICE_UNAVAILABLE`: the identity provider could not check the login (2.2.15). It is not a failed login of the user.

**curl example:**

```bash
curl -X POST http://localhost:8086/api/v1/auth/token \
  -H "Content-Type: application/json" \
  -d '{"name": "admin", "pass": "password123"}'
```

---

### POST /api/v1/auth/refresh

Exchange a refresh token for a new token pair (an access token plus a rotated refresh token). The refresh token must not be expired or revoked.

**Authentication:** the **refresh** token (not an access or API token) as `Authorization: Bearer <refresh_token>`. The request has no body; a refresh token sent in a JSON body is not read, and the call answers `401`.

**Response (200):**

```json
{
  "token": "eyJhbGciOiJSUzI1NiIs...",
  "refresh_token": "eyJhbGciOiJSUzI1NiIs...",
  "expires_in": 3600
}
```

**Response (401):** the refresh token is missing, expired or revoked, or the bearer token is not a refresh token.

**curl example:**

```bash
curl -X POST http://localhost:8086/api/v1/auth/refresh \
  -H "Authorization: Bearer $REFRESH_TOKEN"
```

---

### GET /api/v1/auth/providers

List configured authentication providers (local, Okta, Keycloak).

**Authentication:** None required.

**Response (200):**

```json
{
  "providers": [
    { "type": "local", "enabled": true },
    { "type": "okta", "enabled": true },
    { "type": "keycloak", "enabled": false }
  ]
}
```

**curl example:**

```bash
curl http://localhost:8086/api/v1/auth/providers
```

---

### GET /api/v1/auth/providers/:name/redirect

Build the OAuth2 authorization URL for an SSO provider (Okta or Keycloak). Used by the UI to initiate the SSO login flow.

**Authentication:** None required.

**Query Parameters:**

| Parameter      | Required | Description                              |
|----------------|----------|------------------------------------------|
| `callback_url` | Yes      | The URL the IdP should redirect back to  |

**Response (200):**

```json
{
  "url": "https://your-org.okta.com/oauth2/v1/authorize?client_id=...&response_type=code&scope=openid+profile&redirect_uri=...&state=...",
  "state": "a1b2c3d4e5f6"
}
```

**curl example:**

```bash
curl "http://localhost:8086/api/v1/auth/providers/okta/redirect?callback_url=http://localhost:3000/callback"
```

---

### POST /api/v1/auth/callback

Exchange an OAuth2 authorization code for a Pantera JWT. The server performs the token exchange with the IdP, extracts the user identity and groups from the `id_token`, maps groups to Pantera roles, and provisions the user.

**Authentication:** None required.

**Request Body:**

```json
{
  "code": "authorization_code_from_idp",
  "provider": "okta",
  "callback_url": "http://localhost:3000/callback",
  "state": "a1b2c3d4e5f6"
}
```

| Field          | Type   | Required | Description                       |
|----------------|--------|----------|-----------------------------------|
| `code`         | string | Yes      | OAuth2 authorization code         |
| `provider`     | string | Yes      | Provider type name (e.g. "okta")  |
| `callback_url` | string | Yes      | The redirect URI used in the authorize request |
| `state`        | string | Yes      | The opaque `state` returned by `GET /api/v1/auth/providers/:name/redirect`, sent back verbatim so Pantera can match the pending login it started (shared across cluster nodes over Valkey since 2.2.9). Single-use and expiring. |

**Response (200):**

```json
{
  "token": "eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9...",
  "refresh_token": "eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9...",
  "expires_in": 3600
}
```

**Response (401):** the `state` is missing, unknown, already redeemed, or expired — restart the login from the `/redirect` step.

**curl example:**

```bash
curl -X POST http://localhost:8086/api/v1/auth/callback \
  -H "Content-Type: application/json" \
  -d '{"code": "abc123", "provider": "okta", "callback_url": "http://localhost:3000/callback", "state": "a1b2c3d4e5f6"}'
```

---

## 2. Current User

### GET /api/v1/auth/me

Get the currently authenticated user's profile, including resolved permissions across all API permission domains.

**Authentication:** JWT Bearer token required.

**Response (200):**

```json
{
  "name": "admin",
  "context": "local",
  "email": "admin@example.com",
  "groups": ["developers"],
  "permissions": {
    "api_repository_permissions": ["read", "create", "update", "delete", "move"],
    "api_user_permissions": ["read", "create", "update", "delete", "enable", "change_password"],
    "api_role_permissions": ["read", "create", "update", "delete", "enable"],
    "api_alias_permissions": ["read", "create", "delete"],
    "api_cooldown_permissions": ["read", "write"],
    "api_search_permissions": ["read", "write"],
    "can_delete_artifacts": true
  },
  "must_change_password": false
}
```

`must_change_password` (users kept in the database) `true` means the user must change the password before anything else: the other routes answer `403 PASSWORD_CHANGE_REQUIRED` until then ([Authentication](#1-authentication)).

**curl example:**

```bash
curl http://localhost:8086/api/v1/auth/me \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

## 3. API Token Management

### POST /api/v1/auth/token/generate

Generate a long-lived API token for programmatic access. The authenticated user does not need to provide their password again, since they already hold a valid JWT session.

**Authentication:** JWT Bearer **session** (access) token required. An API token cannot mint further API tokens, and a refresh token is refused (`401`).

**Request Body:**

```json
{
  "label": "CI/CD Pipeline Token",
  "expiry_days": 90
}
```

| Field         | Type    | Required | Description                                        |
|---------------|---------|----------|----------------------------------------------------|
| `label`       | string  | No       | Human-readable label (default: "API Token")        |
| `expiry_days` | integer | No       | Days until expiry (default: 30, 0 = non-expiring)  |

**Response (200):**

```json
{
  "token": "eyJhbGciOi...",
  "id": "550e8400-e29b-41d4-a716-446655440000",
  "label": "CI/CD Pipeline Token",
  "expires_at": "2026-06-20T12:00:00Z",
  "permanent": false
}
```

**curl example:**

```bash
curl -X POST http://localhost:8086/api/v1/auth/token/generate \
  -H "Authorization: Bearer eyJhbGciOi..." \
  -H "Content-Type: application/json" \
  -d '{"label": "CI/CD Pipeline Token", "expiry_days": 90}'
```

---

### GET /api/v1/auth/tokens

List all API tokens belonging to the authenticated user. Token values are not returned -- only metadata.

**Authentication:** JWT Bearer token required.

**Response (200):**

```json
{
  "tokens": [
    {
      "id": "550e8400-e29b-41d4-a716-446655440000",
      "label": "CI/CD Pipeline Token",
      "created_at": "2026-03-22T10:00:00Z",
      "expires_at": "2026-06-20T10:00:00Z",
      "expired": false
    },
    {
      "id": "660e8400-e29b-41d4-a716-446655440001",
      "label": "Permanent Token",
      "created_at": "2026-01-15T08:00:00Z",
      "permanent": true
    }
  ]
}
```

**curl example:**

```bash
curl http://localhost:8086/api/v1/auth/tokens \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### DELETE /api/v1/auth/tokens/:tokenId

Revoke an API token. Only the owner of the token can revoke it.

**Authentication:** JWT Bearer token required.

**Path Parameters:**

| Parameter | Description                    |
|-----------|--------------------------------|
| `tokenId` | UUID of the token to revoke   |

**Response (204):** No content on success.

**Response (404):**

```json
{
  "error": "NOT_FOUND",
  "message": "Token not found",
  "status": 404
}
```

**curl example:**

```bash
curl -X DELETE http://localhost:8086/api/v1/auth/tokens/550e8400-e29b-41d4-a716-446655440000 \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

## 4. Repository Management

### GET /api/v1/repositories

List all repositories with pagination, filtering, name search and sorting. Results are filtered by the caller's `read` permission on each repository. The list is built from one query over the repository table and projects only the fields below out of each configuration, so credentials cannot appear in it.

**Authentication:** JWT Bearer token required.
**Permission:** `api_repository_permissions:read`

**Query Parameters:**

| Parameter | Type    | Default | Description                              |
|-----------|---------|---------|------------------------------------------|
| `page`    | integer | 0       | Zero-based page number                   |
| `size`    | integer | 20      | Items per page (max 100)                 |
| `type`    | string  | --      | Filter by repository type (substring)    |
| `q`       | string  | --      | Filter by repository name (substring)    |
| `mode`    | string  | --      | `hosted`, `proxy` or `group`             |
| `sort`    | string  | `name`  | `name`, `type` or `updated_at`           |
| `order`   | string  | `asc`   | `asc` or `desc`                          |

An unknown `mode`, `sort` or `order` value answers `400 BAD_REQUEST`.

**Response (200):**

```json
{
  "items": [
    {
      "name": "maven-central", "type": "maven-proxy", "mode": "proxy",
      "storage": "fs", "anonymous_read": false, "anonymous_write": false,
      "immutable": null, "updated_at": "2026-10-01T09:12:44Z", "updated_by": "ayd"
    },
    {
      "name": "npm-local", "type": "npm", "mode": "hosted",
      "storage": "s3-main", "anonymous_read": true, "anonymous_write": false,
      "immutable": true, "updated_at": "2026-10-03T15:02:10Z", "updated_by": "ci-bot"
    }
  ],
  "page": 0,
  "size": 20,
  "total": 2,
  "hasMore": false
}
```

| Field | Description |
|-------|-------------|
| `mode` | `hosted`, `proxy` (type ends in `-proxy`) or `group` (type ends in `-group`) |
| `storage` | `fs`, `s3`, or the storage alias name the repository references; `null` when it has no storage (groups) |
| `anonymous_read`, `anonymous_write` | The repository's anonymous-access flags; `false` when unset |
| `immutable` | `true` or `false` when set on the repository, `null` for the format default |
| `updated_at` | Last change time; `null` on a YAML-only deployment |
| `updated_by` | Last editor, else the creator, else `null` |

**curl example:**

```bash
curl "http://localhost:8086/api/v1/repositories?type=maven&page=0&size=10" \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### GET /api/v1/repositories/:name

Get the configuration of a specific repository.

**Authentication:** JWT Bearer token required.
**Permission:** `api_repository_permissions:read` **and** `adapter_basic_permissions` `read` on `:name` (2.2.9 — the same per-repository filter the list endpoint applies; a repository the caller cannot list cannot be read here either).

**Secrets are write-only (2.2.9).** Secret-bearing fields anywhere in the returned document — `remotes[].password`, storage `credentials.secretAccessKey` / `sessionToken`, tokens, API keys — are returned as the mask `"***"`, never in plaintext. Submitting a document that still contains `"***"` in a secret field via `PUT` keeps the stored value (so an edit of an unrelated field does not clobber the secret); submitting a new value replaces it.

**Path Parameters:**

| Parameter | Description      |
|-----------|------------------|
| `name`    | Repository name  |

**Response (200):**

```json
{
  "repo": {
    "type": "maven-proxy",
    "storage": "default",
    "remotes": [
      { "url": "https://repo1.maven.org/maven2" }
    ]
  }
}
```

**Response (404):**

```json
{
  "error": "NOT_FOUND",
  "message": "Repository 'nonexistent' not found",
  "status": 404
}
```

**curl example:**

```bash
curl http://localhost:8086/api/v1/repositories/maven-central \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### HEAD /api/v1/repositories/:name

Check whether a repository exists. Returns 200 if found, 404 if not.

**Authentication:** JWT Bearer token required.
**Permission:** `api_repository_permissions:read`

**Response:** 200 (exists) or 404 (not found). No body.

**curl example:**

```bash
curl -I http://localhost:8086/api/v1/repositories/maven-central \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### PUT /api/v1/repositories/:name

Create a new repository or update an existing one. If the repository exists, the `update` permission is required; otherwise `create` is required.

**Authentication:** JWT Bearer token required.
**Permission:** `api_repository_permissions:create` (new) or `api_repository_permissions:update` (existing)

**Path Parameters:**

| Parameter | Description      |
|-----------|------------------|
| `name`    | Repository name  |

**Request Body:**

```json
{
  "repo": {
    "type": "maven-proxy",
    "storage": "default",
    "remotes": [
      { "url": "https://repo1.maven.org/maven2" }
    ]
  }
}
```

| Field          | Type   | Required | Description                                            |
|----------------|--------|----------|--------------------------------------------------------|
| `repo.type`    | string | Yes      | Repository type (e.g. `maven`, `npm`, `docker-proxy`)  |
| `repo.storage` | string | Yes      | Storage alias name (e.g. `default`)                    |
| `repo.anonymous_read` | boolean | No | When `true`, a `GET`/`HEAD`/`OPTIONS` without credentials is served as `anonymous`. Default `false` for every type. On a group it decides for everything read through the group |
| `repo.anonymous_write` | boolean | No | When `true`, uploads without credentials are served (never a delete). Hosted repositories only. Default `false` |
| `repo.immutable` | boolean | No     | Local repositories except `docker`: when `true` (the default when the key is absent) a stored artifact is never overwritten; `false` lets users with `write` overwrite. See [Immutable artifacts](configuration-reference.md#immutable-artifacts) |
| `repo.tag_refresh_seconds` | integer | No | `docker-proxy` only: seconds a cached image tag is served before the upstream is asked for its digest again, `0` (every request) to `31536000`. Absent: the global `docker_tag_refresh_seconds` applies (see [`/admin/docker-settings`](#get-apiv1admindocker-settings)) |
| `repo.metadata_paths` | array of strings | No | `file-proxy` only: globs (relative to the repository root) of the files refreshed in the background once their cached copy is older than `repo.metadata_max_age`. Absent: the global `file_proxy_metadata_paths` applies (see [`/admin/file-proxy-metadata-settings`](#get-apiv1adminfile-proxy-metadata-settings)) |
| `repo.metadata_max_age` | string | No | `file-proxy` only: ISO-8601 duration (e.g. `PT30M`). Absent: the global `file_proxy_metadata_max_age` applies |

Supported `repo.type` values: `file`, `file-proxy`, `file-group`, `maven`, `maven-proxy`, `maven-group`, `gradle`, `gradle-proxy`, `gradle-group`, `npm`, `npm-proxy`, `npm-group`, `pypi`, `pypi-proxy`, `pypi-group`, `docker`, `docker-proxy`, `docker-group`, `go`, `go-proxy`, `go-group`, `php`, `php-proxy`, `php-group`, `gem`, `gem-group`, `helm`, `rpm`, `nuget`, `deb`, `conda`, `conan`, `hexpm`, `terraform-proxy`.

A `terraform-proxy` (a Terraform / OpenTofu registry proxy, see [Terraform repositories](user-guide/repositories/terraform.md)) is refused with `400` unless it has `anonymous_read: true`, exactly one entry in `remotes`, and, when `download_hosts` is given, a non-empty list of bare host names (no scheme, port or path).

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| `repo.download_hosts` | array of strings | No | `terraform-proxy` only: the hosts a provider package, module archive or HashiCorp release may be downloaded from. Absent: `releases.hashicorp.com`, `github.com`, `objects.githubusercontent.com`, `release-assets.githubusercontent.com`, `codeload.github.com`. Entries are bare host names; an invalid or empty list answers `400` |

**Response (200):** Empty body on success.

**Response (400):** Invalid body, including `repo.anonymous_write: true` on a proxy or a group (`anonymous_write is allowed on hosted repositories only`; a full-body `PUT` that echoes a stored legacy `true` on a proxy gets the same `400` until it is set to `false`), a `repo.type` that is not supported (the message lists the supported types), a `repo.immutable` that is not a JSON boolean (`immutable must be a boolean`; the string `"false"` is refused too), or a `repo.tag_refresh_seconds` that is not a JSON integer from 0 to 31536000 (`tag_refresh_seconds must be an integer from 0 to 31536000`; a string such as `"600"` is refused too). A `repo.metadata_paths` that is not an array of valid globs (`metadata_paths must be a list of valid globs: ...`) or a `repo.metadata_max_age` that is not a positive ISO-8601 duration (`metadata_max_age must be a positive ISO-8601 duration such as PT2H`) is refused too.

For a group, `repo.routing` is checked (v2.2.15+): `Invalid routing rules: rule 2: 'jboss' is not a member of the group; rule 3: pattern is not a valid regular expression: ...`. Rules are numbered from 1 in the order sent. A rule is refused when it is not an object, names no `member`, names a repository that is not in `repo.members`, names a member that is a group, has neither `prefix` nor `pattern` or both, has a `pattern` that is not a valid regular expression, or repeats an earlier rule. Nothing is saved when one rule is refused. See [Routing rules](configuration-reference.md#routing-rules).

The body replaces the repository's whole configuration: when updating a repository that has `"immutable": false`, send the key again, or the repository becomes immutable.

**Response (409):** Creating a repository under the former name of a renamed repository that still serves it (`keep_old_name_days` of the rename).

A new repository's data directory is named after it, unless that directory already holds files (left by a delete made before 2.2.14) or belongs to a deleted repository that is not purged yet: then the repository gets a directory of its own (`<name>~<n>`) and starts empty.

**curl example:**

```bash
curl -X PUT http://localhost:8086/api/v1/repositories/maven-central \
  -H "Authorization: Bearer eyJhbGciOi..." \
  -H "Content-Type: application/json" \
  -d '{
    "repo": {
      "type": "maven-proxy",
      "storage": "default",
      "remotes": [{"url": "https://repo1.maven.org/maven2"}]
    }
  }'
```

---

### DELETE /api/v1/repositories/:name

Delete a repository.

The repository stops existing in one database transaction: its name is free, it is no longer served or returned by search on any node, and it leaves the groups' member lists it is removed from. No file is removed inside the request, so the answer does not depend on the repository's size. Its data is removed afterwards by a background purge job ([Repository jobs](#repository-jobs)), after the restore window. Until the purge starts the delete can be undone ([POST /api/v1/deleted-repositories/:key/restore](#post-apiv1deleted-repositorieskeyrestore)).

The purge removes everything under the repository's directory in its storage (S3: `DeleteObjects` in batches of 1000, plus unfinished multipart uploads; filesystem: the files and the directories they leave empty), then its rows in the search index and its cooldown history. It is resumable: a node that stops is replaced by another, which continues after the last object removed. Other repositories that share the storage are not touched. A group repository has no data of its own. A repository created later under the same name never sees the old data: it gets a directory of its own until the purge has finished.

With the delete, role grants that name the repository exactly are removed from the roles (pattern grants such as `*` or `maven-*` are kept), and its repository-scoped storage aliases, cooldown exemptions and live cooldown blocks are removed. A restore puts the grants, aliases, exemptions and group memberships back.

**Authentication:** JWT Bearer token required.
**Permission:** `api_repository_permissions:delete`

**Query parameters:**

| Parameter | Default | Description |
|---|---|---|
| `force` | `false` | Delete a repository that is a member of group repositories, removing it from their member lists. Without it such a delete answers `409`. |
| `retention_hours` | `PANTERA_REPO_DELETE_RETENTION_HOURS` (24) | Restore window before the purge starts, `0`–`8760`. `0` purges at once. |

**Response (202):**

```json
{
  "status": "deleting",
  "job_id": 42,
  "repo_key": "old-repo",
  "purge_after": "2026-11-24T10:15:30Z",
  "removed_from_groups": [],
  "message": "Repository 'old-repo' is deleted; its data is purged in the background after 2026-11-24T10:15:30Z and can be restored until the purge starts"
}
```

**Response (409):** The repository is a member of one or more groups and `force` is not set. Nothing was changed.

```json
{
  "error": "CONFLICT",
  "message": "Repository 'old-repo' is a member of group(s) all-maven; remove it from them or delete with force=true",
  "status": 409
}
```

**Response (404):**

```json
{
  "error": "NOT_FOUND",
  "message": "Repository 'nonexistent' not found",
  "status": 404
}
```

**Response (400):** `retention_hours` is not an integer between 0 and 8760.

**curl example:**

```bash
curl -X DELETE "http://localhost:8086/api/v1/repositories/old-repo?retention_hours=0" \
  -H "Authorization: Bearer eyJhbGciOi..."
```

**Without a database** the repository's data is removed inside the request, one storage delete per object: the response waits up to 5 seconds, then answers `202` with `{"status": "deleting", "message": ...}` while the removal continues on that node, `200` with an empty body when it finished in time, or `500` when it failed (the repository is kept). `force` and `retention_hours` are ignored and there is no restore. This mode is not meant for large repositories.

---

### PUT /api/v1/repositories/:name/move

Rename a repository.

One database transaction changes the name. The repository keeps its immutable key, which is the directory of its data in its storage and its identity in the search index, so no object is copied and no index row is rewritten: the answer does not depend on the repository's size, and requests in flight are not interrupted. The same transaction rewrites what refers to the repository by name: the member lists of the groups that contain it, role grants that name it exactly (pattern grants are not touched: the repository matches them by its new name or not at all), its repository-scoped storage aliases, cooldown exemptions and live cooldown blocks. Its cooldown history is moved to the new name by a background job.

Clients must use the new name. With `keep_old_name_days` the old name keeps serving the repository for that many days, and no other repository can take the old name until then.

**Authentication:** JWT Bearer token required.
**Permission:** `api_repository_permissions:move`

**Request Body:**

```json
{
  "new_name": "maven-central-v2",
  "keep_old_name_days": 30
}
```

| Field | Required | Description |
|---|---|---|
| `new_name` | yes | New repository name. |
| `keep_old_name_days` | no | Days the old name keeps serving requests, `0`–`365`. Default `0`: the old name answers `404` at once. |

**Response (200):**

```json
{
  "name": "maven-central-v2",
  "previous_name": "maven-central",
  "repo_key": "maven-central",
  "keep_old_name_days": 30,
  "groups_updated": ["all-maven"],
  "roles_updated": ["developers"]
}
```

**Response (409):** A repository named `new_name` exists, or `new_name` is the former name of another repository that still serves it.

```json
{
  "error": "CONFLICT",
  "message": "Repository 'maven-central-v2' already exists",
  "status": 409
}
```

**Response (404):**

```json
{
  "error": "NOT_FOUND",
  "message": "Repository 'nonexistent' not found",
  "status": 404
}
```

**curl example:**

```bash
curl -X PUT http://localhost:8086/api/v1/repositories/maven-central/move \
  -H "Authorization: Bearer eyJhbGciOi..." \
  -H "Content-Type: application/json" \
  -d '{"new_name": "maven-central-v2", "keep_old_name_days": 30}'
```

**Without a database** the repository's data is copied to a directory named after the new name and the old directory is removed, inside the request; the response is `200` with an empty body. `keep_old_name_days` is ignored. This mode is not meant for large repositories.

---

### Repository jobs

Background work on repositories. Every node runs jobs; a job is worked on by the node that holds its lease, and continues on another node from its checkpoint when that node stops. Requires a database.

| `type` | Work |
|---|---|
| `purge` | Remove the objects, index rows and cooldown history of a deleted repository. |
| `orphan_purge` | Remove a storage directory no repository owns. |
| `rename_followup` | Move the cooldown history of a renamed repository to its new name. |

| `state` | Meaning |
|---|---|
| `pending` | Waiting: for its start time (the restore window, or the delay after a failed attempt) or for a node. |
| `running` | A node (`node`) works on it. |
| `failed` | Gave up after 8 failed attempts; `last_error` says why. It stays failed until retried. |
| `done` | Finished. |
| `cancelled` | The delete was restored. |

| `phase` | Meaning |
|---|---|
| `waiting` | Not started. A delete in this phase can be restored. |
| `objects` | Removing storage objects. |
| `verify` | Checking that nothing was written to the directory while it was purged. For a deleted repository this check runs once the repository has been gone for 30 minutes, so that requests that were in flight at the delete have ended. |
| `rows` | Removing or rewriting database rows. |

**Authentication:** JWT Bearer token required.
**Permission:** `api_repository_permissions:delete` for every endpoint below.

#### GET /api/v1/repository-jobs

Jobs, unfinished first, then newest first (at most 200). Finished jobs are kept for 30 days.

```json
{
  "items": [
    {
      "id": 42,
      "type": "purge",
      "repo_key": "old-repo",
      "repo_name": "old-repo",
      "state": "running",
      "phase": "objects",
      "objects_done": 1250000,
      "rows_done": 0,
      "attempts": 0,
      "last_error": null,
      "not_before": "2026-11-24T10:15:30Z",
      "node": "pantera-1-3f9c2a",
      "created_by": "admin",
      "created_at": "2026-11-23T10:15:30Z",
      "updated_at": "2026-11-24T10:42:07Z",
      "finished_at": null
    }
  ]
}
```

#### GET /api/v1/repository-jobs/:id

One job, as an item of the list above. `404` when there is no such job.

#### POST /api/v1/repository-jobs/:id/retry

Queue a `failed` job again. Answers the job; `409` when the job is not failed.

#### POST /api/v1/repository-jobs/:id/start

End the restore window of a delete whose purge is still `pending` in phase `waiting`: the purge starts now and the delete can no longer be restored. Answers the job; `409` when the job has started or ended.

#### GET /api/v1/deleted-repositories

Repositories that were deleted and whose data is not purged yet.

```json
{
  "items": [
    {
      "repo_key": "old-repo",
      "name": "old-repo",
      "type": "maven",
      "deleted_at": "2026-11-23T10:15:30Z",
      "deleted_by": "admin",
      "purge_after": "2026-11-24T10:15:30Z"
    }
  ]
}
```

#### POST /api/v1/deleted-repositories/:key/restore

Undo a delete whose purge has not started. The repository comes back with its data, configuration, exact role grants, repository-scoped storage aliases, cooldown exemptions and its place in the groups that still exist. Live cooldown blocks are not restored; they are evaluated again on the next request.

**Request Body** (optional):

```json
{ "name": "old-repo-restored" }
```

`name` restores the repository under another name, for when its old name was taken meanwhile.

**Response (200):**

```json
{ "name": "old-repo", "repo_key": "old-repo", "rejoined_groups": ["all-maven"] }
```

**Response (409):** The purge has started, or the name is taken. **Response (404):** No deleted repository has that key.

#### GET /api/v1/repository-orphans

Storage directories that no repository owns: files left by deletes made before 2.2.14 (a removal that failed or was interrupted, files written while it ran) or by an interrupted rename. Every storage that a repository uses is scanned at its top level; a directory is reported when it holds at least one object and matches no repository key, no deleted repository and no running purge. Names starting with `.` or `_` are never reported. The scan only reports.

```json
{
  "items": [
    {
      "storage": "5f2b9c1e0a7d4e38",
      "location": "s3 bucket=artifacts region=eu-west-1",
      "directory": "old-maven",
      "objects": 1000,
      "more": true
    }
  ]
}
```

`objects` is counted up to 1000; `more` tells there are more.

#### POST /api/v1/repository-orphans/purge

Queue the purge of one reported directory. The storage may hold data Pantera does not own: check the directory before purging it. The directory is checked again when the request arrives and refused (`409`) if a repository owns it by then.

**Request Body:**

```json
{ "storage": "5f2b9c1e0a7d4e38", "directory": "old-maven" }
```

**Response (202):**

```json
{ "status": "purging", "job_id": 57 }
```

---

### GET /api/v1/repositories/:name/members

List members of a group repository: the member repository names from the group's `members` list, in the declared (resolution) order.

**Authentication:** JWT Bearer token required.
**Permission:** `api_repository_permissions:read`

**Response (200):**

```json
{
  "type": "maven-group",
  "members": [
    "maven-local",
    "maven-central"
  ]
}
```

For non-group repositories:

```json
{
  "type": "not-a-group",
  "members": []
}
```

**curl example:**

```bash
curl http://localhost:8086/api/v1/repositories/maven-group/members \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### POST /api/v1/repositories/:name/routing/test

Check the [routing rules](configuration-reference.md#routing-rules) of a group and say which repositories it would ask for a path (v2.2.15+). No repository is asked and nothing is saved, so it also answers for members and rules that are not saved yet.

**Authentication:** JWT Bearer token required.
**Permission:** `api_repository_permissions:read`

**Request Body:**

```json
{
  "path": "org/jboss/logging/jboss-logging/3.5.0.Final/jboss-logging-3.5.0.Final.pom",
  "members": ["libs-release-local", "thirdparty", "jboss"],
  "routing": [
    { "member": "jboss", "prefix": "org/jboss/" }
  ]
}
```

| Field     | Type   | Required | Description |
|-----------|--------|----------|-------------|
| `path`    | string | No       | Path inside the repository, as in the URL after the group's name. A leading slash is ignored. Left out: the rules are checked and the repositories listed, without a decision |
| `members` | array  | No       | Members to test with. Left out: the saved members. Required for a group that is not saved yet |
| `routing` | array  | No       | Rules to test with. Left out: the saved rules |

**Response (200):** the repositories in the order the group asks them. The repositories of a nested group stand in the place of that group, each repository once.

```json
{
  "path": "org/jboss/logging/jboss-logging/3.5.0.Final/jboss-logging-3.5.0.Final.pom",
  "members": [
    { "member": "libs-release-local", "through": "", "asked": true, "rule": 0, "why": "no rules: asked for every path" },
    { "member": "maven-central", "through": "thirdparty", "asked": false, "rule": 0, "why": "no rule of the group 'thirdparty' matches: skipped" },
    { "member": "jboss", "through": "", "asked": true, "rule": 1, "why": "rule 1 matches" }
  ],
  "inherited": [
    { "group": "thirdparty", "member": "maven-central", "pattern": "(?!org/jboss/).*" }
  ]
}
```

| Field       | Description |
|-------------|-------------|
| `through`   | The nested group the repository is a member of; empty for a direct member |
| `asked`     | `false`: the repository is skipped for this path and counts as "not found". Only with a `path` |
| `rule`      | Number of the rule of this group that matched, counted from 1 over the `routing` list; `0` when none of them did. Only with a `path` |
| `why`       | The decision in words. Only with a `path` |
| `inherited` | The rules of the nested groups, each with the group that holds it. They are changed in that group |

**Response (400):** a `path` that is not a string, a group that is not saved and no `members` in the body, or rules that would be refused on save (same message as `PUT /api/v1/repositories/:name`).

**curl example:**

```bash
curl -X POST http://localhost:8086/api/v1/repositories/libs-release/routing/test \
  -H "Authorization: Bearer eyJhbGciOi..." \
  -H "Content-Type: application/json" \
  -d '{"path": "com/acme/app/1.0/app-1.0.pom"}'
```

### POST /api/v1/repositories/access-policy/bulk

Set `anonymous_read` and/or `anonymous_write` on many repositories in one request. Each repository is saved on its own: one that cannot be changed is reported in `skipped` and the rest continue.

**Authentication:** JWT Bearer token required.
**Permission:** `api_repository_permissions:update`

**Request Body:**

```json
{
  "selector": { "type": "proxy", "names": ["npm-proxy", "pypi-proxy"] },
  "anonymous_read": true
}
```

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| `selector.type` | string | Yes | `hosted`, `proxy`, `group` or `all` |
| `selector.names` | array of strings | No | Narrows the selection to these repositories |
| `anonymous_read` | boolean | One of the two | New value of `anonymous_read` |
| `anonymous_write` | boolean | One of the two | New value of `anonymous_write` |

A flag that is left out keeps each repository's current value. An unset `anonymous_read` reads as `false` for every kind.

With `anonymous_write: true`, a repository that is not hosted is skipped entirely: its `anonymous_read` change in the same request is not applied either, and it is reported in `skipped` with the reason `anonymous_write_not_hosted`.

**Response (200):**

```json
{
  "updated": [
    {
      "name": "npm-proxy",
      "previous": { "anonymous_read": false, "anonymous_write": false },
      "current":  { "anonymous_read": true,  "anonymous_write": false }
    }
  ],
  "skipped": [
    { "name": "pypi-proxy", "reason": "no_change" }
  ]
}
```

`skipped[].reason` is `not_found`, `no_change`, `anonymous_write_not_hosted`, `anonymous_read_required` or `save_failed: <message>`.

A `terraform-proxy` repository must keep `anonymous_read: true` (Terraform and OpenTofu fetch provider packages without credentials): a request that would set it to `false` skips the repository with the reason `anonymous_read_required`, whatever else the request changes.

**Response (400):** a missing or invalid `selector`, a flag that is not a boolean, or neither flag given (`at least one of anonymous_read or anonymous_write must be set`).

**curl example:**

```bash
curl -X POST http://localhost:8086/api/v1/repositories/access-policy/bulk \
  -H "Authorization: Bearer eyJhbGciOi..." \
  -H "Content-Type: application/json" \
  -d '{"selector": {"type": "hosted"}, "anonymous_write": false}'
```

---

---

## 5. User Management

### GET /api/v1/users

List all users with pagination, optional search, and server-side sorting.

**Authentication:** JWT Bearer token required.
**Permission:** `api_user_permissions:read`

**Query Parameters:**

| Parameter  | Type    | Default    | Description                                                       |
|------------|---------|------------|-------------------------------------------------------------------|
| `page`     | integer | 0          | Zero-based page number                                            |
| `size`     | integer | 20         | Items per page (max 100)                                          |
| `q`        | string  | --         | Search filter (case-insensitive substring on username and email)  |
| `sort`     | string  | `username` | Sort field: `username`, `email`, `enabled`, or `auth_provider`   |
| `sort_dir` | string  | `asc`      | Sort direction: `asc` or `desc`                                   |

**Response (200):**

```json
{
  "items": [
    { "name": "admin", "type": "plain", "email": "admin@example.com" },
    { "name": "reader", "type": "plain" }
  ],
  "page": 0,
  "size": 20,
  "total": 2,
  "hasMore": false
}
```

**curl example:**

```bash
curl "http://localhost:8086/api/v1/users?page=0&size=50" \
  -H "Authorization: Bearer eyJhbGciOi..."

# Search for users whose name or email contains "alice", sorted by email descending
curl "http://localhost:8086/api/v1/users?q=alice&sort=email&sort_dir=desc" \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### GET /api/v1/users/:name

Get details for a specific user.

**Authentication:** JWT Bearer token required.
**Permission:** `api_user_permissions:read`

**Response (200):**

```json
{
  "type": "plain",
  "email": "admin@example.com",
  "roles": ["admin"],
  "enabled": true
}
```

**Response (404):**

```json
{
  "error": "NOT_FOUND",
  "message": "User 'nonexistent' not found",
  "status": 404
}
```

**curl example:**

```bash
curl http://localhost:8086/api/v1/users/admin \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### PUT /api/v1/users/:name

Create a new user or update an existing one. If the user exists, the `update` permission is required; otherwise `create` is required. The field `password` is accepted as an alias for `pass`.

**Authentication:** JWT Bearer token required.
**Permission:** `api_user_permissions:create` (new) or `api_user_permissions:update` (existing)

**Privilege ceiling (2.2.9).** `create`/`update` is a delegated authoring right, not root; unless the caller holds `all_permission`:
- An **existing** user can only be modified if they hold no `all_permission` and only roles the caller also holds — a delegated manager cannot edit, strip the roles of, or reset an administrator or a user above their own roles.
- Resetting an **existing** user's password (`pass`/`password` on an existing user) additionally requires `api_user_permissions:change_password`; it revokes that user's live tokens. Your **own** password is changed with `POST /api/v1/users/:name/password` and your current password, not through this endpoint.
- `roles` may only name roles the caller **already holds** — a caller cannot assign (to themselves or anyone) a role above their own, so the built-in `admin` role cannot be self-assigned.
- `type` may only be a password format (`plain`, `sha256`); setting an identity-provider type is reserved to administrators.

Requests exceeding the ceiling are refused with `403`. For every caller:
- `sso_subject` and `auth_provider` in the body are ignored — the SSO login flow alone binds an identity.
- Send the password once, as `pass` or `password`; both with different values is refused with `400`.
- Any password (on creation or reset) must satisfy the password policy; otherwise the request is refused with `400 WEAK_PASSWORD` and nothing is written. A reset updates the other fields and the password in one transaction.

**Request Body:**

```json
{
  "type": "plain",
  "pass": "securePassword123",
  "email": "user@example.com",
  "roles": ["reader", "developer"]
}
```

| Field    | Type     | Required | Description                                  |
|----------|----------|----------|----------------------------------------------|
| `type`   | string   | No       | Auth type (default: `plain`)                 |
| `pass`   | string   | Yes*     | Password (*or use `password` field alias)    |
| `email`  | string   | No       | User email address                           |
| `roles`  | string[] | No       | List of role names to assign                 |

**Response (201):** Empty body on success.

**curl example:**

```bash
curl -X PUT http://localhost:8086/api/v1/users/newuser \
  -H "Authorization: Bearer eyJhbGciOi..." \
  -H "Content-Type: application/json" \
  -d '{"type": "plain", "pass": "securePassword123", "email": "newuser@example.com"}'
```

---

### DELETE /api/v1/users/:name

Delete a user.

**Authentication:** JWT Bearer token required.
**Permission:** `api_user_permissions:delete`

**Response (200):** Empty body on success.

**Response (404):**

```json
{
  "error": "NOT_FOUND",
  "message": "User 'nonexistent' not found",
  "status": 404
}
```

**curl example:**

```bash
curl -X DELETE http://localhost:8086/api/v1/users/olduser \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### POST /api/v1/users/:name/password

Change a user's password.

- **Your own password** (`:name` is you): no permission is needed, but `old_pass` must be your current local password (checked against the stored password only — a token is not accepted). A wrong `old_pass` is refused with `403`.
- **Another user's password** (reset): requires `api_user_permissions:change_password`, no `old_pass`, and the privilege ceiling of `PUT /api/v1/users/:name` — unless you hold `all_permission`, the target must hold no `all_permission` and only roles you also hold (`403` otherwise).

Either way the new password must satisfy the password policy (`400 WEAK_PASSWORD`), and every live token of the user is revoked.

A user who must change the password (`PASSWORD_CHANGE_REQUIRED`) can call this route for the own name only; the change clears the flag.

**Authentication:** JWT Bearer token required.
**Permission:** none for your own password; `api_user_permissions:change_password` to reset another user's

**Request Body:**

```json
{
  "old_pass": "currentPassword",
  "new_pass": "newSecurePassword"
}
```

**Response (200):** Empty body on success.

**Response (403):**

```json
{
  "error": "FORBIDDEN",
  "message": "Current password is incorrect.",
  "status": 403
}
```

**curl example:**

```bash
curl -X POST http://localhost:8086/api/v1/users/admin/password \
  -H "Authorization: Bearer eyJhbGciOi..." \
  -H "Content-Type: application/json" \
  -d '{"old_pass": "currentPassword", "new_pass": "newSecurePassword"}'
```

---

### POST /api/v1/users/:name/enable

Enable a disabled user account.

**Authentication:** JWT Bearer token required.
**Permission:** `api_user_permissions:enable`

**Response (200):** Empty body on success.

**Response (404):**

```json
{
  "error": "NOT_FOUND",
  "message": "User 'nonexistent' not found",
  "status": 404
}
```

**curl example:**

```bash
curl -X POST http://localhost:8086/api/v1/users/jdoe/enable \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### POST /api/v1/users/:name/disable

Disable a user account.

**Authentication:** JWT Bearer token required.
**Permission:** `api_user_permissions:enable`

**Response (200):** Empty body on success.

**Response (404):**

```json
{
  "error": "NOT_FOUND",
  "message": "User 'nonexistent' not found",
  "status": 404
}
```

**curl example:**

```bash
curl -X POST http://localhost:8086/api/v1/users/jdoe/disable \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

## 6. Role Management

### GET /api/v1/roles

List all roles with pagination, optional search, and server-side sorting.

**Authentication:** JWT Bearer token required.
**Permission:** `api_role_permissions:read`

**Query Parameters:**

| Parameter  | Type    | Default | Description                                                |
|------------|---------|---------|------------------------------------------------------------|
| `page`     | integer | 0       | Zero-based page number                                     |
| `size`     | integer | 20      | Items per page (max 100)                                   |
| `q`        | string  | --      | Search filter (case-insensitive substring on role name)    |
| `sort`     | string  | `name`  | Sort field: `name` or `enabled`                            |
| `sort_dir` | string  | `asc`   | Sort direction: `asc` or `desc`                            |

**Response (200):**

```json
{
  "items": [
    { "name": "admin", "enabled": true, "permissions": { "all_permission": {} } },
    { "name": "reader", "enabled": true, "permissions": { "adapter_basic_permissions": { "*": ["read"] } } }
  ],
  "page": 0,
  "size": 20,
  "total": 2,
  "hasMore": false
}
```

**curl example:**

```bash
curl "http://localhost:8086/api/v1/roles?page=0&size=50" \
  -H "Authorization: Bearer eyJhbGciOi..."

# Search for roles whose name contains "dev", sorted by name
curl "http://localhost:8086/api/v1/roles?q=dev&sort=name&sort_dir=asc" \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### GET /api/v1/roles/:name

Get details for a specific role.

**Authentication:** JWT Bearer token required.
**Permission:** `api_role_permissions:read`

**Response (200):**

```json
{
  "permissions": {
    "adapter_basic_permissions": {
      "maven-central": ["read"],
      "npm-local": ["read", "write"]
    }
  },
  "enabled": true
}
```

**Response (404):**

```json
{
  "error": "NOT_FOUND",
  "message": "Role 'nonexistent' not found",
  "status": 404
}
```

**curl example:**

```bash
curl http://localhost:8086/api/v1/roles/developer \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### PUT /api/v1/roles/:name

Create a new role or update an existing one. If the role exists, the `update` permission is required; otherwise `create` is required.

**Authentication:** JWT Bearer token required.
**Permission:** `api_role_permissions:create` (new) or `api_role_permissions:update` (existing)

**Privilege ceiling (2.2.9).** Unless the caller holds `all_permission`: the built-in `admin` role cannot be modified; `all_permission` cannot be authored into a role; and every permission the role would grant must already be implied by the caller's own effective permissions (evaluated on the materialised permissions, not the raw JSON). A role editor therefore cannot grant themselves or others anything above what they hold. Requests exceeding the ceiling are refused with `403`.

**Request Body:** the keys of `permissions` are permission types, not repository names. Repository access goes under `adapter_basic_permissions`, keyed by repository name (`*` for every repository), with the actions `read`, `write` and `delete` (`download`/`upload` are accepted aliases of `read`/`write`). Docker repositories additionally use `docker_repository_permissions` and `docker_registry_permissions`; management-API access uses the `api_*_permissions` types. The full list of types and actions is in the [authorization guide](admin-guide/authorization.md).

```json
{
  "permissions": {
    "adapter_basic_permissions": {
      "maven-central": ["read"],
      "npm-local": ["read", "write", "delete"]
    }
  }
}
```

**Response (201):** Empty body on success.

**Response (400):** the body is not JSON, or a key of `permissions` is not a registered permission type (for example a repository name used as a top-level key) or has a malformed value. Nothing is stored.

```json
{
  "error": "BAD_REQUEST",
  "message": "Invalid role permissions: Permission type maven-central is not found. The keys of 'permissions' must be permission types such as adapter_basic_permissions, keyed by repository inside",
  "status": 400
}
```

**curl example:**

```bash
curl -X PUT http://localhost:8086/api/v1/roles/developer \
  -H "Authorization: Bearer eyJhbGciOi..." \
  -H "Content-Type: application/json" \
  -d '{"permissions": {"adapter_basic_permissions": {"maven-central": ["read"], "npm-local": ["read", "write", "delete"]}}}'
```

---

### DELETE /api/v1/roles/:name

Delete a role.

**Authentication:** JWT Bearer token required.
**Permission:** `api_role_permissions:delete`

**Response (200):** Empty body on success.

**Response (404):**

```json
{
  "error": "NOT_FOUND",
  "message": "Role 'nonexistent' not found",
  "status": 404
}
```

**curl example:**

```bash
curl -X DELETE http://localhost:8086/api/v1/roles/old-role \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### POST /api/v1/roles/:name/enable

Enable a disabled role.

**Authentication:** JWT Bearer token required.
**Permission:** `api_role_permissions:enable`

**Response (200):** Empty body on success.

**curl example:**

```bash
curl -X POST http://localhost:8086/api/v1/roles/developer/enable \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### POST /api/v1/roles/:name/disable

Disable a role.

**Authentication:** JWT Bearer token required.
**Permission:** `api_role_permissions:enable`

**Response (200):** Empty body on success.

**curl example:**

```bash
curl -X POST http://localhost:8086/api/v1/roles/developer/disable \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

## 7. Storage Alias Management

### GET /api/v1/storages

List all global storage aliases.

**Authentication:** JWT Bearer token required.
**Permission:** `api_storage_alias_permissions:read`

Backend credentials in each alias `config` (`secretAccessKey`, `sessionToken`, tokens, passwords) are returned masked as `"***"` (2.2.9) — the same write-only rule as repository configuration.

**Response (200):**

```json
[
  {
    "name": "default",
    "config": {
      "type": "fs",
      "path": "/var/pantera/data"
    }
  },
  {
    "name": "s3-prod",
    "config": {
      "type": "s3",
      "bucket": "pantera-artifacts",
      "region": "eu-west-1"
    }
  }
]
```

**curl example:**

```bash
curl http://localhost:8086/api/v1/storages \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### PUT /api/v1/storages/:name

Create or update a global storage alias.

**Authentication:** JWT Bearer token required.
**Permission:** `api_storage_alias_permissions:create`

**Request Body:**

```json
{
  "type": "fs",
  "path": "/var/pantera/data"
}
```

**Response (200):** Empty body on success.

**Response (400):** A local-filesystem (`fs`, `vertx-file`) `path` outside the approved roots (`fs_storage_roots`), or an S3 `endpoint` the egress policy refuses. An update that keeps the alias's saved path is not re-validated.

**curl example:**

```bash
curl -X PUT http://localhost:8086/api/v1/storages/default \
  -H "Authorization: Bearer eyJhbGciOi..." \
  -H "Content-Type: application/json" \
  -d '{"type": "fs", "path": "/var/pantera/data"}'
```

---

### DELETE /api/v1/storages/:name

Delete a global storage alias. Fails with 409 if any repositories reference it.

**Authentication:** JWT Bearer token required.
**Permission:** `api_storage_alias_permissions:delete`

**Response (200):** Empty body on success.

**Response (409):**

```json
{
  "error": "CONFLICT",
  "message": "Cannot delete alias 'default': used by repositories: maven-central, npm-local",
  "status": 409
}
```

**curl example:**

```bash
curl -X DELETE http://localhost:8086/api/v1/storages/old-storage \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### GET /api/v1/repositories/:name/storages

List storage aliases scoped to a specific repository.

**Authentication:** JWT Bearer token required.
**Permission:** `api_storage_alias_permissions:read` **and** `adapter_basic_permissions` `read` on `:name` (2.2.9 — per-repository scope is enforced in addition to the global bit).

**Response (200):**

```json
[
  {
    "name": "local",
    "config": {
      "type": "fs",
      "path": "/var/pantera/data/custom"
    }
  }
]
```

**curl example:**

```bash
curl http://localhost:8086/api/v1/repositories/maven-central/storages \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### PUT /api/v1/repositories/:name/storages/:alias

Create or update a storage alias scoped to a repository.

**Authentication:** JWT Bearer token required.
**Permission:** `api_storage_alias_permissions:create` **and** `adapter_basic_permissions` `write` on `:name` (2.2.9 — this route previously accepted the read-only alias grant; an alias write rewrites the repository's backing storage and now requires the create bit plus repository-scoped write).

**Request Body:**

```json
{
  "type": "fs",
  "path": "/var/pantera/data/maven-custom"
}
```

**Response (200):** Empty body on success.

**Response (400):** A local-filesystem (`fs`, `vertx-file`) `path` outside the approved roots (`fs_storage_roots`), or an S3 `endpoint` the egress policy refuses. An update that keeps the alias's saved path is not re-validated.

**curl example:**

```bash
curl -X PUT http://localhost:8086/api/v1/repositories/maven-central/storages/local \
  -H "Authorization: Bearer eyJhbGciOi..." \
  -H "Content-Type: application/json" \
  -d '{"type": "fs", "path": "/var/pantera/data/maven-custom"}'
```

---

### DELETE /api/v1/repositories/:name/storages/:alias

Delete a repository-scoped storage alias.

**Authentication:** JWT Bearer token required.
**Permission:** `api_storage_alias_permissions:delete` **and** `adapter_basic_permissions` `delete` on `:name` (2.2.9).

**Response (200):** Empty body on success.

**curl example:**

```bash
curl -X DELETE http://localhost:8086/api/v1/repositories/maven-central/storages/local \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

## 8. Artifact Operations

### GET /api/v1/repositories/:name/tree

Browse the storage contents of a repository. Returns a shallow directory listing at the given path.

**Authentication:** JWT Bearer token required.
**Permission:** `api_repository_permissions:read`

**Query Parameters:**

| Parameter | Type   | Default | Description                              |
|-----------|--------|---------|------------------------------------------|
| `path`    | string | `/`     | Directory path within the repository     |

**Response (200):**

```json
{
  "items": [
    { "name": "com", "path": "com", "type": "directory" },
    { "name": "maven-metadata.xml", "path": "maven-metadata.xml", "type": "file" }
  ],
  "marker": null,
  "hasMore": false
}
```

**curl example:**

```bash
curl "http://localhost:8086/api/v1/repositories/maven-local/tree?path=/com/example" \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### GET /api/v1/repositories/:name/artifact

Get metadata for a specific artifact file in a repository.

**Authentication:** JWT Bearer token required.
**Permission:** `api_repository_permissions:read`

**Query Parameters:**

| Parameter | Type   | Required | Description                    |
|-----------|--------|----------|--------------------------------|
| `path`    | string | Yes      | Artifact path in the repository |

**Response (200):**

```json
{
  "path": "com/example/lib/1.0/lib-1.0.jar",
  "name": "lib-1.0.jar",
  "size": 15234,
  "modified": "2026-03-20T14:30:00Z",
  "checksums": {
    "md5": "d41d8cd98f00b204e9800998ecf8427e"
  }
}
```

**curl example:**

```bash
curl "http://localhost:8086/api/v1/repositories/maven-local/artifact?path=com/example/lib/1.0/lib-1.0.jar" \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### GET /api/v1/repositories/:name/artifact/pull

Get technology-specific pull/install instructions for an artifact.

**Authentication:** JWT Bearer token required.
**Permission:** `api_repository_permissions:read`

**Query Parameters:**

| Parameter | Type   | Required | Description                    |
|-----------|--------|----------|--------------------------------|
| `path`    | string | Yes      | Artifact path in the repository |

**Response (200):**

```json
{
  "type": "maven-proxy",
  "instructions": [
    "mvn dependency:get -Dartifact=com.example:lib:1.0",
    "curl -O <pantera-url>/maven-central/com/example/lib/1.0/lib-1.0.jar"
  ]
}
```

The generated instructions are technology-aware: Maven produces `mvn` commands, npm produces `npm install`, Docker produces `docker pull <pantera-host>/<repo>/<image>:<tag>` (the tag named by a `_manifests/tags/<tag>` path, `@sha256:<digest>` for a `_manifests/revisions` path, a `<tag>` placeholder otherwise), PyPI produces `pip install`, Helm produces `helm` commands, NuGet produces `dotnet add package`, Go produces `go get`, and generic repositories produce `curl`/`wget` commands.

**curl example:**

```bash
curl "http://localhost:8086/api/v1/repositories/maven-local/artifact/pull?path=com/example/lib/1.0/lib-1.0.jar" \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### GET /api/v1/repositories/:name/artifact/download

Download an artifact file. Streams the content directly from storage with `Content-Disposition: attachment`.

**Authentication:** JWT Bearer token required.
**Permission:** `api_repository_permissions:read`

**Query Parameters:**

| Parameter | Type   | Required | Description                    |
|-----------|--------|----------|--------------------------------|
| `path`    | string | Yes      | Artifact path in the repository |

**Response (200):** Binary file content with headers:
- `Content-Disposition: attachment; filename="<filename>"` (RFC 6266: quotes, backslashes, control and non-ASCII characters in the quoted name are replaced by `_`, and `filename*=UTF-8''<percent-encoded name>` carries the exact name whenever it differs)
- `Content-Type: application/octet-stream`
- `Content-Length: <size>` (when available)

**curl example:**

```bash
curl -OJ "http://localhost:8086/api/v1/repositories/maven-local/artifact/download?path=com/example/lib/1.0/lib-1.0.jar" \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### POST /api/v1/repositories/:name/artifact/download-token

Generate a short-lived (60 seconds), **single-use** HMAC-signed download token bound to the repository, the path and the issuing user. This enables native browser downloads without requiring the JWT in the URL. The UI calls this first, then opens the `download-direct` URL in a new tab. The signing key comes from `PANTERA_DOWNLOAD_TOKEN_SECRET` or a persisted random key shared by all nodes (see the environment-variables reference); it is never derived from process metadata.

**Authentication:** JWT Bearer token required.
**Permission:** `api_repository_permissions:read`

**Query Parameters:**

| Parameter | Type   | Required | Description                    |
|-----------|--------|----------|--------------------------------|
| `path`    | string | Yes      | Artifact path in the repository |

**Response (200):**

```json
{
  "token": "bWF2ZW4tY2VudHJhbA..."
}
```

**curl example:**

```bash
curl -X POST "http://localhost:8086/api/v1/repositories/maven-local/artifact/download-token?path=com/example/lib/1.0/lib-1.0.jar" \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### GET /api/v1/repositories/:name/artifact/download-direct

Download an artifact using an HMAC download token instead of JWT authentication. Tokens are valid for 60 seconds (future-dated timestamps are rejected), are scoped to a specific repository and path, are spent on first use, and the user who issued the token must still hold read permission on the repository at redemption — a token proves possession, not authorization.

**Authentication:** HMAC token in query parameter (no JWT required).

**Query Parameters:**

| Parameter | Type   | Required | Description                       |
|-----------|--------|----------|-----------------------------------|
| `token`   | string | Yes      | HMAC download token from `/download-token` |

**Response (200):** Binary file content with headers:
- `Content-Disposition: attachment; filename="<filename>"` (RFC 6266: quotes, backslashes, control and non-ASCII characters in the quoted name are replaced by `_`, and `filename*=UTF-8''<percent-encoded name>` carries the exact name whenever it differs)
- `Content-Type: application/octet-stream`
- `Content-Length: <size>` (when available)

**Response (401):** Token expired, not yet valid, already used, invalid signature, or malformed token.

**Response (403):** Token issued for a different repository, or the issuing user no longer holds read permission on this repository.

**curl example:**

```bash
curl -OJ "http://localhost:8086/api/v1/repositories/maven-local/artifact/download-direct?token=bWF2ZW4tY2VudHJhbA..."
```

---

### DELETE /api/v1/repositories/:name/artifacts

Delete a specific artifact from a repository. The search index, format metadata and audit trail are updated as described under [DELETE /api/v1/repositories/:name/packages](#delete-apiv1repositoriesnamepackages).

The same delete is available on the repository URL itself, for clients and scripts that hold a repository credential instead of an API session: `DELETE /<repo>/<path>` on the repository port (Basic or token authentication, `delete` in `adapter_basic_permissions` on the repository instead of `api_repository_permissions:delete`). It deletes a file, or a directory subtree when the path is a directory, runs the same cascade and answers `204`, `404` when the path is neither stored nor indexed, or `400` for the repository root or an invalid path. It applies to local repositories except `pypi`, `rpm`, `deb` and `docker`, which keep their native deletes (NuGet `/package/<id>/<version>` and the Hex release revert API also stay native); on `file`, `maven`, `gradle`, `npm`, `pypi`, `go` and `php` proxies it evicts the cached copy instead. See [HTTP DELETE on repository paths](configuration-reference.md#http-delete-on-repository-paths).

```bash
curl -u alice:your-api-token -X DELETE http://localhost:8080/maven-local/com/example/lib/1.0/lib-1.0.jar
```

**Authentication:** JWT Bearer token required.
**Permission:** `api_repository_permissions:delete`

**Request Body:**

```json
{
  "path": "com/example/lib/1.0/lib-1.0.jar"
}
```

**Response (204):** No content on success.

**Response (404):** the path is neither stored nor indexed.

**curl example:**

```bash
curl -X DELETE http://localhost:8086/api/v1/repositories/maven-local/artifacts \
  -H "Authorization: Bearer eyJhbGciOi..." \
  -H "Content-Type: application/json" \
  -d '{"path": "com/example/lib/1.0/lib-1.0.jar"}'
```

---

### DELETE /api/v1/repositories/:name/packages

Delete an entire package folder (directory and all contents) from a repository. Only the folder and the keys under it are removed; a sibling whose name merely starts the same (`lib-extra` next to `lib`) is untouched.

Both delete endpoints keep what is derived from storage consistent, and write an `artifact_delete` audit record:

- the search index rows indexed from the deleted path are removed (search and locate stop returning them), including rows of uploads to that path still waiting to be indexed when the delete ran;
- on a filesystem storage, directories left empty by the delete are removed (a symbolic link to a directory, e.g. a repository directory placed on another volume, is never removed);
- in a local `maven`/`gradle` repository, versions that no longer exist are removed from the artifact's `maven-metadata.xml` (`latest`/`release` move to the highest remaining version, checksums are rewritten, a metadata file left with no version is removed);
- in a local `php` repository, versions whose archive was deleted are removed from `p2/<vendor>/<package>.json`;
- in a local `pypi` repository, the cached simple indexes are dropped and regenerated from storage on the next request;
- in a local `conda` repository, packages whose file was deleted are removed from their subdir's `repodata.json`;
- in a local `gem` repository, `specs.4.8`, `latest_specs.4.8` (the highest remaining version of each gem), `prerelease_specs.4.8` and their `.gz` variants are rebuilt from the gems left, and the `quick/Marshal.4.8/<name>-<version>.gemspec.rz` of each deleted gem is removed;
- in a local `npm` repository, a version whose tarball (`<pkg>/-/<pkg>-<version>.tgz`, or the whole `<pkg>/-` folder) was deleted is unpublished: it leaves the packument and the dist-tags pointing at it are dropped (`latest` falls back to the highest remaining version);
- in a local `helm` repository, chart versions whose archive was deleted are removed from `index.yaml` (a chart left with no version is removed);
- in a local `nuget` repository, versions whose `.nupkg` or `.nuspec` was deleted are removed from `<id>/index.json` (removed when no version is left);
- in a local `go` repository, `<module>/@v/list` is rewritten to the versions whose `.zip` is still stored (removed when none is left);
- in a local `hexpm` repository, releases whose `tarballs/<name>-<version>.tar` was deleted are removed from `packages/<name>` (removed when no release is left).

`deb` and `rpm` indexes (`Packages.gz`/`Release`/`InRelease`, `repodata/`) are not updated by these endpoints. Remove Debian and RPM packages with an HTTP `DELETE` of the package path on the repository itself (`/<repo>/<path>`), which updates those indexes (for RPM in the default `update: on: upload` mode; an optional `X-Checksum-<algorithm>` header makes RPM verify the file first). These native deletes also remove the artifact from search.

Index updates for conda, gem, helm, nuget and hexpm are serialized with uploads to the same package or index (on every node sharing the storage); the go list rewrite is serialized with uploads on the same node. A concurrent upload is neither lost nor lists a deleted package again.

The search index rows and format metadata are cleaned up even when storage no longer holds the path (for example rows left behind by an earlier failure). The delete answers `204` when it removed files or search index rows, and `404` (`NOT_FOUND`) when the path is neither stored nor indexed.

**Authentication:** JWT Bearer token required.
**Permission:** `api_repository_permissions:delete`

**Request Body:**

```json
{
  "path": "com/example/lib/1.0"
}
```

**Response (204):** No content on success.

**Response (404):** the path is neither stored nor indexed.

**curl example:**

```bash
curl -X DELETE http://localhost:8086/api/v1/repositories/maven-local/packages \
  -H "Authorization: Bearer eyJhbGciOi..." \
  -H "Content-Type: application/json" \
  -d '{"path": "com/example/lib/1.0"}'
```

---

### POST /api/v1/pypi/:repo/:package/:version/yank

Yank a release of a hosted PyPI package (PEP 592). Every distribution file of
the version is marked yanked and the package's simple index is regenerated, so
pip and uv see the change on their next resolve: an unpinned requirement skips
the release, an exact pin still installs it with a warning. `:package` accepts
any PEP 503 spelling (`QA_Pkg`, `qa-pkg`).

**Authentication:** JWT Bearer token required.
**Permission:** `adapter_basic_permissions` `write` on `:repo`.

**Request Body (optional):**

```json
{
  "reason": "broken build"
}
```

The reason is optional, capped at 512 characters, and shown to clients as the
yank reason. Without a reason the release is still yanked.

**Response (204):** No content on success.

**Errors:** `404 NOT_FOUND` when the repository does not exist or the version
has no distribution files; `403` without `write` on the repository.

**curl example:**

```bash
curl -X POST http://localhost:8086/api/v1/pypi/pypi/requests/2.31.0/yank \
  -H "Authorization: Bearer eyJhbGciOi..." \
  -H "Content-Type: application/json" \
  -d '{"reason": "broken build"}'
```

---

### POST /api/v1/pypi/:repo/:package/:version/unyank

Reverse a yank: every distribution file of the version is marked not yanked and
the package's simple index is regenerated.

**Authentication:** JWT Bearer token required.
**Permission:** `adapter_basic_permissions` `write` on `:repo`.

**Response (204):** No content on success.

**Errors:** `404 NOT_FOUND` when the repository does not exist or the version
has no distribution files; `403` without `write` on the repository.

**curl example:**

```bash
curl -X POST http://localhost:8086/api/v1/pypi/pypi/requests/2.31.0/unyank \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

## 9. Search

### GET /api/v1/search

Full-text search across all indexed artifacts. Results are filtered by the caller's `read` permission on each repository — and since 2.2.9 that scope also governs `total`, `hasMore`, `type_counts` and `repo_counts` (they are computed over the authorised set, so a caller with no repository read grant receives empty aggregates rather than global counts or the names of restricted repositories). Supports plain full-text search and structured field filters.

**Authentication:** JWT Bearer token required.
**Permission:** `api_search_permissions:read`

**Query Parameters:**

| Parameter | Type    | Default | Description                                                   |
|-----------|---------|---------|---------------------------------------------------------------|
| `q`       | string  | --      | Search query (required). Supports plain text and field filters (see below). |
| `page`    | integer | 0       | Zero-based page number                                        |
| `size`    | integer | 20      | Items per page (max 100)                                      |

**Structured Query Syntax:**

The `q` parameter supports field-prefixed filters in addition to plain full-text search:

| Prefix | Match type | Example |
|--------|-----------|---------|
| `name:value` | Case-insensitive substring on artifact name | `name:spring-boot` |
| `version:value` | Case-insensitive substring on version | `version:3.2` |
| `repo:value` | Exact match on repository name | `repo:maven-central` |
| `type:value` | Prefix match on repository type (strips `-proxy`/`-group`) | `type:maven` |

Combine with `AND` / `OR` and parentheses:

```
name:pydantic AND version:2.12
name:pydantic AND (version:2.12 OR version:2.11)
repo:pypi-proxy AND type:pypi
```

Plain text without prefixes triggers full-text search as before:

```
spring boot
```

**Pagination limits:** The effective SQL offset (`page * size`) is capped at 10,000. Requests exceeding this limit are rejected with `400 Bad Request`. Use field filters to narrow results instead of paginating deeply.

**Response (200):**

```json
{
  "items": [
    {
      "repo_type": "maven-proxy",
      "repo_name": "maven-central",
      "artifact_path": "com/example/lib/1.0/lib-1.0.jar",
      "artifact_name": "lib",
      "version": "1.0",
      "size": 15234,
      "created_at": "2026-03-20T14:30:00Z",
      "owner": "admin",
      "path_prefix": "com/example/lib/1.0/lib-1.0.jar"
    }
  ],
  "page": 0,
  "size": 20,
  "total": 1,
  "hasMore": false
}
```

`path_prefix` is present only when the indexing writer recorded the artifact's real storage key. `artifact_path` is always a display name (a package name, a synthetic identifier, or a real path depending on the format) and must not be assumed to be resolvable to a storage location; `path_prefix`, when present, always is. Currently populated by the npm/pypi/go/maven-or-gradle/composer proxy processors and by gem, hexpm, and conda uploads; absent for other writers (older rows, local/hosted uploads of other formats, docker, helm, debian, rpm, files, conan, and the bulk importer) — clients must fall back to `artifact_path`-based logic when it is absent.

**Response (400):**

```json
{
  "code": 400,
  "message": "Missing 'q' parameter"
}
```

**curl example:**

```bash
# Plain full-text search
curl "http://localhost:8086/api/v1/search?q=guava&page=0&size=10" \
  -H "Authorization: Bearer eyJhbGciOi..."

# Structured search: name filter + version OR
curl "http://localhost:8086/api/v1/search?q=name%3Aguava+AND+%28version%3A32.1+OR+version%3A33.0%29&page=0&size=10" \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### GET /api/v1/search/locate

Locate which repositories contain an artifact at a given path.

**Authentication:** JWT Bearer token required.
**Permission:** `api_search_permissions:read`

**Query Parameters:**

| Parameter | Type   | Required | Description          |
|-----------|--------|----------|----------------------|
| `path`    | string | Yes      | Artifact path to locate |

**Response (200):**

```json
{
  "repositories": ["maven-central", "maven-local"],
  "count": 2
}
```

**curl example:**

```bash
curl "http://localhost:8086/api/v1/search/locate?path=com/google/guava/guava/32.1.3-jre/guava-32.1.3-jre.jar" \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### POST /api/v1/search/reindex

Start a full rebuild of the artifact search index. The request returns at
once; the rebuild runs in the background on a dedicated thread. Follow its
progress with `GET /api/v1/search/reindex`.

A rebuild has two phases:

1. **Prune.** Deletes the index rows of every repository that no longer
   exists, in batches of 500. This phase is skipped when no repository is
   configured, so a failed repository listing cannot empty the index.
2. **Rebuild.** For each repository whose storage is on the local file
   system (`fs` or `vertx-file`), Pantera scans the storage with the same
   per-format scanners the `pantera-backfill` CLI uses. It upserts one row per
   artifact it finds, then deletes that repository's artifact rows for files
   that are no longer in storage. The following are left as they are:
   - rows an upload wrote after the rebuild of that repository started;
   - checksum, signature and metadata rows.

   An existing row keeps its owner and creation time. The rebuild only
   updates its size and storage key.

Repositories are **skipped** (their rows are left untouched, and the reason is
logged) when:

- they are group repositories;
- their storage is not on the local file system, such as S3;
- their type has no scanner (Conan, RPM, NuGet);
- their storage directory does not exist yet.

Only one rebuild runs at a time: a second request on the same node gets
`409`. In a cluster, a node that finds the rebuild lock held by another
node finishes at once, and its status reports that in `last_error`.

**Authentication:** JWT Bearer token required.
**Permission:** `api_search_permissions:write`

**Response (202):** The response contains the status fields of
`GET /api/v1/search/reindex`, plus:

```json
{
  "status": "started",
  "message": "Full reindex initiated",
  "state": "running",
  "started_at": "2026-09-24T10:00:00Z",
  "finished_at": null,
  "repos_total": 0,
  "repos_done": 0,
  "repos_skipped": 0,
  "repos_failed": 0,
  "rows_pruned": 0,
  "rows_upserted": 0,
  "rows_removed": 0,
  "last_error": null
}
```

**Response (409):** a rebuild is already running. The body has the same
status fields, with `"code": 409` and `"status": "running"`.

**Response (503):** no database is configured, so there is no index to rebuild.

**curl example:**

```bash
curl -X POST http://localhost:8086/api/v1/search/reindex \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### GET /api/v1/search/reindex

Status of the current or last index rebuild on this node.

**Authentication:** JWT Bearer token required.
**Permission:** `api_search_permissions:write`

**Response (200):**

```json
{
  "state": "idle",
  "started_at": "2026-09-24T10:00:00Z",
  "finished_at": "2026-09-24T10:03:12Z",
  "repos_total": 42,
  "repos_done": 42,
  "repos_skipped": 6,
  "repos_failed": 0,
  "rows_pruned": 1830,
  "rows_upserted": 51200,
  "rows_removed": 12,
  "last_error": null
}
```

| Field | Description |
|-------|-------------|
| `state` | `running` or `idle` |
| `started_at` / `finished_at` | ISO-8601 start and end of the current or last run. `null` before the first run; `finished_at` is `null` while running |
| `repos_total` / `repos_done` | Repositories in the run, and how many are finished (rebuilt, skipped or failed) |
| `repos_skipped` / `repos_failed` | Repositories skipped (see above) and repositories whose rebuild failed |
| `rows_pruned` | Rows deleted because their repository no longer exists |
| `rows_upserted` | Rows inserted or changed from storage |
| `rows_removed` | Rows deleted because their artifact is no longer in storage |
| `last_error` | Last error of the run (a failed repository, or a run that could not start), else `null` |

**Response (503):** no database is configured.

**curl example:**

```bash
curl http://localhost:8086/api/v1/search/reindex \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### GET /api/v1/search/stats

Get artifact index statistics (total documents, index size, etc.).

**Authentication:** JWT Bearer token required.
**Permission:** `api_search_permissions:read`

**Response (200):**

```json
{
  "total_documents": 145230,
  "index_size_bytes": 52428800,
  "last_indexed": "2026-03-22T10:00:00Z"
}
```

The exact fields depend on the index implementation (PostgreSQL full-text or in-memory).

**curl example:**

```bash
curl http://localhost:8086/api/v1/search/stats \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

## 10. Cooldown Management

Cooldown prevents recently-published upstream artifacts from being cached in
proxy repositories for a configurable period, protecting against supply-chain
attacks involving newly uploaded malicious packages.

Cooldown is enforced at two layers:

1. **Metadata filtering** -- on every metadata response served from a proxy
   repository (port 8080), blocked versions are silently removed so client
   resolvers (npm, pip, go, docker, composer, mvn) never see them. This covers
   both direct installs and transitive-dependency resolution. See
   [Cooldown Metadata Filtering](cooldown-metadata-filtering.md) for the full
   adapter coverage matrix.
2. **Artifact fetch gate** -- a direct request for a specific blocked artifact
   returns a format-appropriate 403 (or 404 `MANIFEST_UNKNOWN` for Docker tags)
   with a `Retry-After` header. For `file-proxy`, which has no metadata
   filtering, this is the only enforcement layer and triggers based on the
   artifact's cached-at / remote-modified timestamp.

The management API endpoints below (served on port 8086) control policy and
state -- the actual filtering happens transparently on the repository port.

### GET /api/v1/cooldown/config

Get the current cooldown configuration, including global settings and per-repository-type overrides.

**Authentication:** JWT Bearer token required.
**Permission:** `api_cooldown_permissions:read`

**Response (200):**

```json
{
  "enabled": true,
  "minimum_allowed_age": "7d",
  "repo_types": {
    "maven-proxy": {
      "enabled": true,
      "minimum_allowed_age": "3d"
    },
    "npm-proxy": {
      "enabled": false,
      "minimum_allowed_age": "7d"
    }
  }
}
```

Duration values are formatted as `Nd` (days), `Nh` (hours), or `Nm` (minutes).

**curl example:**

```bash
curl http://localhost:8086/api/v1/cooldown/config \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### PUT /api/v1/cooldown/config

Update cooldown configuration with hot reload. Changes take effect immediately without restart. Before the request is answered the stored blocks are brought in line with the new settings: the active blocks of a level cooldown is switched off for (global, repository type, repository) are released and recorded as an unblock by the caller, and every block whose release date is known ends that date plus the window now in force (a block whose new end has passed is closed as expired). See [Blocks Follow a Settings Change](admin-guide/cooldown.md#blocks-follow-a-settings-change).

**Authentication:** JWT Bearer token required.
**Permission:** `api_cooldown_permissions:write`

**Request Body:**

```json
{
  "enabled": true,
  "minimum_allowed_age": "7d",
  "repo_types": {
    "maven-proxy": {
      "enabled": true,
      "minimum_allowed_age": "3d"
    },
    "npm-proxy": {
      "enabled": false,
      "minimum_allowed_age": "7d"
    }
  }
}
```

**Response (200):**

```json
{
  "status": "saved"
}
```

Additional optional fields (v2.2.1+):
- `history_retention_days` (int, `(0, 3650]`) -- days to retain archive rows before auto-purge. Default 90.
- `cleanup_batch_limit` (int, `(0, 100000]`) -- max rows moved from live to history per cleanup tick. Default 10000.

Out-of-range values return `400 BAD_REQUEST` with an explanatory message.

**curl example:**

```bash
curl -X PUT http://localhost:8086/api/v1/cooldown/config \
  -H "Authorization: Bearer eyJhbGciOi..." \
  -H "Content-Type: application/json" \
  -d '{"enabled": true, "minimum_allowed_age": "5d"}'
```

---

### GET /api/v1/cooldown/overview

List all proxy repositories that have cooldown enabled, including the active block count for each. A repository's own cooldown settings (its `cooldown` block, or `PUT /api/v1/cooldown/config`) come first, then its type's, then the global ones: a repository is listed with the window in force for it.

**Authentication:** JWT Bearer token required.
**Permission:** `api_cooldown_permissions:read`

**Response (200):**

```json
{
  "repos": [
    {
      "name": "maven-central",
      "type": "maven-proxy",
      "cooldown": "7d",
      "active_blocks": 23
    },
    {
      "name": "npm-proxy",
      "type": "npm-proxy",
      "cooldown": "3d",
      "active_blocks": 5
    }
  ]
}
```

**curl example:**

```bash
curl http://localhost:8086/api/v1/cooldown/overview \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### GET /api/v1/cooldown/blocked

Get a paginated list of currently blocked artifacts. Supports server-side search filtering.

**Authentication:** JWT Bearer token required.
**Permission:** `api_cooldown_permissions:read`

**Query Parameters:**

| Parameter   | Type    | Default | Description                                      |
|-------------|---------|---------|--------------------------------------------------|
| `page`      | integer | 0       | Zero-based page number                           |
| `size`      | integer | 50      | Items per page (max 100)                         |
| `search`    | string  | --      | Filter by artifact name, repo, or version        |
| `repo`      | string  | --      | Exact match on repository name                   |
| `repo_type` | string  | --      | Exact match on repository type (e.g. `npm-proxy`)|

**Response (200):**

```json
{
  "items": [
    {
      "package_name": "com.example:malicious-lib",
      "version": "1.0.0",
      "repo": "maven-central",
      "repo_type": "maven-proxy",
      "reason": "FRESH_RELEASE",
      "blocked_date": "2026-03-22T08:00:00Z",
      "blocked_until": "2026-03-29T08:00:00Z",
      "remaining_hours": 168
    }
  ],
  "page": 0,
  "size": 50,
  "total": 1,
  "hasMore": false
}
```

**curl example:**

```bash
curl "http://localhost:8086/api/v1/cooldown/blocked?page=0&size=50&search=guava" \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### GET /api/v1/cooldown/history

Returns a paginated, permission-scoped list of archived cooldown entries
(expired or manually unblocked blocks retained for audit).

**Authentication:** JWT Bearer token required.
**Required permission:** `api_cooldown_history_permissions.read` (global)
plus `adapter_basic_permissions.read` on a repo to see its rows.

**Query params** (all optional):
- `page` (int, default 0)
- `size` (int, default 50)
- `search` (string, ILIKE match on artifact/version/repo)
- `repo` (string, exact match)
- `repo_type` (string, exact match, e.g. `npm-proxy`)
- `sort_by` (one of `package_name`, `version`, `repo`, `repo_type`,
  `reason`, `archived_at`, `archive_reason`; default `archived_at`)
- `sort_dir` (`asc`|`desc`, default `desc`)

**Response:**

    {
      "items": [
        {
          "package_name": "lodash",
          "version": "4.17.20",
          "repo": "npm-central",
          "repo_type": "npm-proxy",
          "reason": "FRESH_RELEASE",
          "blocked_date": "2026-03-15T09:00:00Z",
          "blocked_until": "2026-03-22T09:00:00Z",
          "archived_at": "2026-03-22T09:00:02Z",
          "archive_reason": "EXPIRED",
          "archived_by": "system"
        }
      ],
      "total": 1,
      "page": 0,
      "size": 50
    }

---

### POST /api/v1/repositories/:name/cooldown/unblock

Manually unblock a specific artifact version in a repository. The release
holds until the version's original `blocked_until`: the entry is archived to
cooldown history (`MANUAL_UNBLOCK`), removed from `GET /api/v1/cooldown/blocked`,
and the version is not re-blocked by later requests. Filtered metadata for the
package is invalidated before the response. Unblocking a version that has no
active block is a no-op that still returns `204`.

`artifact` is the name the block is listed under in `GET /api/v1/cooldown/blocked`
(`package_name`). For a `maven`/`gradle` repository that is the dotted
`groupId.artifactId`; the `groupId:artifactId` form used below is accepted and
normalised to it. For a `file-proxy` it is the request path, and `version` the
file name (2.2.21); the version `latest` a `file-proxy` block had before is
accepted and reaches the block of the file. An unblock of a `file-proxy` file
also releases a block under `latest`, which a 2.2.20 node writes during a
rolling upgrade; when there is none, the unblock is written under `latest` too
(and under the file name for a block under `latest`), so a node of either
version finds it. See the per-format naming table in the
[cooldown admin guide](admin-guide/cooldown.md).

**Authentication:** JWT Bearer token required.
**Permission:** `api_cooldown_permissions:write`

**Request Body:**

```json
{
  "artifact": "com.example:lib",
  "version": "1.0.0"
}
```

**Response (204):** No content on success.

**curl example:**

```bash
curl -X POST http://localhost:8086/api/v1/repositories/maven-central/cooldown/unblock \
  -H "Authorization: Bearer eyJhbGciOi..." \
  -H "Content-Type: application/json" \
  -d '{"artifact": "com.example:lib", "version": "1.0.0"}'
```

---

### POST /api/v1/repositories/:name/cooldown/unblock-all

Unblock all currently blocked artifacts in a repository. Each release holds
until that version's original `blocked_until`, exactly as for a single unblock.

**Authentication:** JWT Bearer token required.
**Permission:** `api_cooldown_permissions:write`

**Response (204):** No content on success.

**curl example:**

```bash
curl -X POST http://localhost:8086/api/v1/repositories/maven-central/cooldown/unblock-all \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### GET /api/v1/repositories/:name/cooldown/exemptions

List the cooldown exemptions of a proxy repository.

**Authentication:** JWT Bearer token required.
**Permission:** `api_cooldown_permissions:read`, plus the repository's `read` permission.

**Response (200):**

```json
{
  "repository": "npm-proxy",
  "exemptions": [
    {
      "pattern": "@myorg/*",
      "expires_at": null,
      "reason": "our own packages",
      "created_by": "admin",
      "created_at": "2026-10-27T13:00:00Z",
      "active": true
    }
  ],
  "released": 0
}
```

`active` is `false` once `expires_at` has passed. A repository that does not
exist answers `404`; one that is not a proxy answers `400`.

---

### PUT /api/v1/repositories/:name/cooldown/exemptions

Replace the cooldown exemptions of a proxy repository. Packages matching an
unexpired rule are never blocked and never filtered out of metadata. Saving
releases their active blocks (archived as `MANUAL_UNBLOCK`), drops the
repository's cooldown decision and filtered-metadata caches, reloads the list
on every node, and is audited as `COOLDOWN_EXEMPTIONS_UPDATE`.

**Authentication:** JWT Bearer token required.
**Permission:** `api_cooldown_permissions:write`, plus the repository's `write` permission.

**Request Body:** up to 500 rules; an empty array removes every exemption.

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| `pattern` | string | Yes | Exact package name, or a prefix ending in a single `*`. Case-insensitive. No whitespace; `*` only as the last character; `*` alone is rejected. Maven/Gradle `groupId:artifactId` is stored as `groupId.artifactId`; PyPI names are PEP 503-normalised. |
| `expires_at` | string \| null | No | ISO-8601 instant in the future; `null` or absent for never. |
| `reason` | string | No | Free text. |

```json
{
  "exemptions": [
    { "pattern": "@myorg/*", "reason": "our own packages" },
    { "pattern": "left-pad", "expires_at": "2026-12-31T00:00:00Z" }
  ]
}
```

**Response (200):** the stored list, in the `GET` shape, with `released` set
to the number of active blocks the save released. An invalid rule answers
`400` and nothing is changed.

**curl example:**

```bash
curl -X PUT http://localhost:8086/api/v1/repositories/npm-proxy/cooldown/exemptions \
  -H "Authorization: Bearer eyJhbGciOi..." \
  -H "Content-Type: application/json" \
  -d '{"exemptions":[{"pattern":"@myorg/*"}]}'
```

---

### POST /api/v1/cooldown/unblock

Unblock several artifact versions, across repositories, in one request. Each
item goes through exactly the single-unblock path above (release held until
the version's original `blocked_until`, archived as `MANUAL_UNBLOCK`, filtered
metadata invalidated), and every item is audited as `COOLDOWN_UNBLOCK` with
`bulk=true`. Items are processed in order; duplicates collapse to one (after the artifact name is normalised, so a Maven `g:a` and `g.a` of the same version count once). Each entry in the response echoes the item as it was sent.

**Authentication:** JWT Bearer token required.
**Permission:** `api_cooldown_permissions:write`, plus the repository's `write`
permission for each item. An item on a repository the caller may not write is
reported in `failed` with reason `forbidden` and is not unblocked.

**Request Body:** 1 to 500 items; every item needs `repo`, `artifact` and
`version`. An empty, oversized or malformed body answers `400` and nothing is
unblocked.

```json
{
  "items": [
    { "repo": "npm-proxy",   "artifact": "lodash",          "version": "4.17.21" },
    { "repo": "maven-central", "artifact": "com.example:lib", "version": "1.0.0" }
  ]
}
```

**Response (200):** always `200` for a valid request; per-item outcomes:

```json
{
  "unblocked": [
    { "repo": "npm-proxy", "artifact": "lodash", "version": "4.17.21" }
  ],
  "failed": [
    { "repo": "maven-central", "artifact": "com.example:lib", "version": "1.0.0", "reason": "Repository 'maven-central' not found" }
  ]
}
```

**curl example:**

```bash
curl -X POST http://localhost:8086/api/v1/cooldown/unblock \
  -H "Authorization: Bearer eyJhbGciOi..." \
  -H "Content-Type: application/json" \
  -d '{"items":[{"repo":"npm-proxy","artifact":"lodash","version":"4.17.21"}]}'
```

---

### GET /api/v1/cooldown/inspect

Explain, per version of one package, what the cooldown state and every cache
layer say, and flag where they disagree. For every proxy and group repository
of the format (or only `repo` and everything a group `repo` reaches) the
version listing is fetched in-process through the repository's own slice with
the caller's credentials -- exactly what a client of that repository is served
right now -- next to the cooldown-filtered envelope (this node's L1 and the
shared L2), the negative-cache entries and the package's live and archived
cooldown records.

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin` (admin only)

**Query Parameters:**

| Parameter  | Type   | Required | Description |
|------------|--------|----------|-------------|
| `repoType` | string | yes      | Format family: `npm`, `pypi`, `maven`, `gradle`, `go`, `php`, `docker`, ... |
| `package`  | string | yes      | Package as a client names it (`lodash`, `@scope/pkg`, `requests`, `com.example:lib`, `vendor/pkg`, module path) |
| `repo`     | string | no       | Limit to one repository (404 when not configured) |

Version listings are read for npm (packument `versions`), pypi (simple-index
file links), maven/gradle (`maven-metadata.xml`), go (`@v/list`) and composer
(`p2`); other formats answer `metadata.unsupported: true`.

**Response (200):**

```json
{
  "package": "openai",
  "repoType": "npm",
  "node": "pantera-1",
  "repos": [
    {
      "name": "npm_proxy",
      "type": "npm-proxy",
      "mode": "proxy",
      "metadata": {"status": 200, "fetchedVia": "in-process", "path": "/openai", "visibleVersions": ["4.0.0"]},
      "envelope": {"l1": {"present": true, "ageMs": 5120}, "l2": {"present": true, "ttlRemainingMs": 43100000}},
      "negativeCache": [
        {"key": {"scope": "npm_proxy", "repoType": "npm-proxy", "artifactName": "openai", "artifactVersion": "4.1.0"}, "l1": false, "l2": true}
      ]
    },
    {"name": "npm_group", "type": "npm-group", "mode": "group", "members": ["npm_proxy"], "metadata": {"status": 200, "fetchedVia": "in-process", "path": "/openai", "visibleVersions": ["4.0.0"]}, "envelope": {"l1": {"present": false, "ageMs": null}, "l2": {"present": false, "ttlRemainingMs": null}}, "negativeCache": []}
  ],
  "versions": [
    {
      "version": "4.1.0",
      "cooldown": {"state": "released", "blockedUntil": "2026-09-25T10:00:00Z", "reason": "FRESH_RELEASE", "repo": "npm_proxy", "source": "live"},
      "visibleIn": [],
      "hiddenIn": ["npm_proxy", "npm_group"],
      "mismatch": true,
      "mismatchReason": "released but hidden in npm_proxy"
    }
  ]
}
```

`cooldown.state` is `blocked`, `released` (manually unblocked), `expired` or
`none`. A version is a `mismatch` when it is `released`/`expired` yet missing
from the listing of the repository it was blocked in, when a group hides it
while a member lists it, or when it is `blocked` yet still listed by the
repository holding the block. `metadata.status` is `0` with `metadata.error`
when the in-process request failed.

When nothing is known under the exact name -- no version and no repository
answering `200` for its metadata -- the response also carries `didYouMean`:
up to 5 suggestions in the shape of
[`GET /api/v1/cooldown/inspect/suggest`](#get-apiv1cooldowninspectsuggest),
found by searching for the name (then, if that finds nothing, for its parts
split at `- _ . / : @`). The typed name itself is never suggested.

```json
{
  "package": "jackson-databind",
  "repoType": "maven",
  "repos": [],
  "versions": [],
  "didYouMean": [
    {"package": "com.fasterxml.jackson.core:jackson-databind", "display": "com.fasterxml.jackson.core:jackson-databind", "repoType": "maven", "sources": ["index"], "repos": ["maven_proxy"]}
  ]
}
```

**curl example:**

```bash
curl "http://localhost:8086/api/v1/cooldown/inspect?repoType=npm&package=openai" \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### GET /api/v1/cooldown/inspect/suggest

Type-ahead for the package inspector: package names that contain what the
operator typed, in the form `GET /api/v1/cooldown/inspect` accepts. Names come
from the artifacts index and from the live and archived cooldown records.

The text is split on whitespace into words; a package matches when every word
is a case-insensitive substring of its stored name or of its inspector form
(`jackson databind`, `http5`, `@types node`, `core:jackson`). A single word is
the same substring match (`ILIKE '%word%'`) the cooldown list `search` and
the package search use, so every package they return for that text is
suggested too. Results are ranked exact name, exact last segment (maven
artifactId, npm name after the scope), prefix, word at the start of a name
part, then any substring; ties alphabetically. One entry per package, merged
over repositories and sources.

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin` (admin only)

**Query Parameters:**

| Parameter  | Type    | Required | Description |
|------------|---------|----------|-------------|
| `q`        | string  | yes      | Text to search for (at most 200 characters) |
| `repoType` | string  | no       | Format family or repository type (`npm`, `npm-proxy`, `pypi`, ...); `maven` and `gradle` both cover every maven-layout repository. Omit to search every format |
| `limit`    | integer | no       | Maximum suggestions, default `20`, capped at `50` |

**Response (200):**

```json
{
  "suggestions": [
    {
      "package": "com.fasterxml.jackson.core:jackson-databind",
      "display": "com.fasterxml.jackson.core:jackson-databind",
      "repoType": "maven",
      "sources": ["index", "cooldown"],
      "repos": ["maven_group", "maven_proxy"]
    }
  ],
  "node": "pantera-1"
}
```

| Field      | Description |
|------------|-------------|
| `package`  | Name to pass to `inspect`: maven/gradle `groupId:artifactId` (derived from the index path), pypi PEP 503 normalised, docker the image name as stored (`library/ubuntu`), others as stored. A maven name known only in the dotted form with no index path stays dotted |
| `display`  | Human form; for an unresolved maven name it adds `(groupId:artifactId not in the index)` |
| `repoType` | Format family of the repositories it was found in |
| `sources`  | `index` (artifacts index) and/or `cooldown` (live or archived cooldown records) |
| `repos`    | Repositories it was found in, sorted |

Returns `400` for a missing or over-long `q` or a non-numeric or non-positive
`limit`. Without a database the list is empty.

**curl example:**

```bash
curl "http://localhost:8086/api/v1/cooldown/inspect/suggest?repoType=maven&q=jackson%20databind" \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### POST /api/v1/cooldown/refresh-package

Clear every cache layer that can hide or stale-serve one package, on every
node, then inspect it again. In order: each proxy in scope revalidates its
cached raw upstream metadata through the adapter's own refresh path (npm:
conditional packument refresh; pypi: cached simple-index pages; maven: the
artifact's `maven-metadata.xml` cache entries -- other formats report
`unsupported`); the cooldown-filtered envelopes are dropped from this node's
L1, from L2 and from peers' L1; the package's negative-cache entries are
dropped in every scope and tier. Audit-logged as `COOLDOWN_REFRESH_PACKAGE`.

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin` (admin only)

**Request Body:**

```json
{"repoType": "npm", "package": "openai", "repo": "npm_group"}
```

`repo` is optional; the scope is the same as for `GET /api/v1/cooldown/inspect`.

**Response (200):**

```json
{
  "package": "openai",
  "repoType": "npm",
  "node": "pantera-1",
  "revalidated": [{"repo": "npm_proxy", "outcome": "revalidated"}],
  "cleared": {"envelopes": {"l1": 2, "l2": 2}, "negativeCache": {"l1": 0, "l2": 1}},
  "before": { "...": "inspect document" },
  "after": { "...": "inspect document" }
}
```

Revalidation outcomes: `revalidated`, `refreshed`, `not_modified`,
`not_cached`, `invalidated`, `upstream_gone`, `not_found`,
`upstream_status_<code>`, `unsupported`, `failed: <reason>` (several are
joined with `,` when a repository has more than one remote or index variant).

**curl example:**

```bash
curl -X POST http://localhost:8086/api/v1/cooldown/refresh-package \
  -H "Authorization: Bearer eyJhbGciOi..." \
  -H "Content-Type: application/json" \
  -d '{"repoType": "npm", "package": "openai"}'
```

---

## 11. Settings

### GET /api/v1/settings

Get the full Pantera configuration, including port, JWT settings, HTTP client/server settings, metrics, cooldown, auth providers (with secrets masked), database status, and cache status.

**Authentication:** JWT Bearer token required.
**Permission:** `api_role_permissions:read`

**Response (200):**

```json
{
  "port": 8080,
  "version": "2.0.0",
  "prefixes": ["test_prefix"],
  "jwt": {
    "algorithm": "RS256",
    "access_token_expiry_seconds": 3600,
    "refresh_token_expiry_seconds": 604800
  },
  "http_client": {
    "proxy_timeout": 30000,
    "connection_timeout": 15000,
    "idle_timeout": 60000,
    "follow_redirects": true,
    "connection_acquire_timeout": 30000,
    "max_connections_per_destination": 64,
    "max_requests_queued_per_destination": 128
  },
  "http_server": {
    "request_timeout": "PT60S"
  },
  "metrics": {
    "enabled": true,
    "jvm": true,
    "http": true,
    "storage": true,
    "endpoint": "/metrics/vertx",
    "port": 8087
  },
  "cooldown": {
    "enabled": true,
    "minimum_allowed_age": "7d"
  },
  "credentials": [
    {
      "id": 1,
      "type": "jwt-password",
      "priority": 1,
      "enabled": true,
      "config": {
        "client-secret": "ab***yz"
      }
    }
  ],
  "database": {
    "configured": true
  },
  "caches": {
    "valkey_configured": false
  }
}
```

Secret values in auth provider configs are automatically masked (e.g., `"ab***yz"`).

**curl example:**

```bash
curl http://localhost:8086/api/v1/settings \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### GET /api/v1/settings/ui

Get the UI-facing settings. Readable by any authenticated user: it holds only the values the UI needs to render links and client setup instructions (Set Me Up).

**Authentication:** JWT Bearer token required.
**Permission:** none beyond authentication.

**Response (200):**

```json
{
  "ui": {
    "prefixes": ["test_prefix"],
    "grafana_url": "https://grafana.example.com",
    "registry_url": "https://registry.example.com"
  }
}
```

| Field | Description |
|-------|-------------|
| `ui.prefixes` | Global path prefixes (`meta.global_prefixes`), always present; `[]` when none are configured. Set Me Up appends the first one to the registry URL. |
| `ui.grafana_url` | Grafana link shown on the Dashboard. Present only when set. |
| `ui.registry_url` | Client-facing registry address used in Set Me Up snippets; overrides the UI container's `REGISTRY_URL`. Present only when set. |

`grafana_url` and `registry_url` are saved with `PUT /api/v1/settings/ui` (see [PUT /api/v1/settings/:section](#put-apiv1settingssection)); prefixes are managed with `PUT /api/v1/settings/prefixes`.

**curl example:**

```bash
curl http://localhost:8086/api/v1/settings/ui \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### PUT /api/v1/settings/prefixes

Update the global URL prefixes list. Changes are persisted to both the YAML config file and the database (when available).

**Authentication:** JWT Bearer token required.
**Permission:** `api_role_permissions:update`

**Request Body:**

```json
{
  "prefixes": ["test_prefix", "v2"]
}
```

**Response (200):** Empty body on success.

**curl example:**

```bash
curl -X PUT http://localhost:8086/api/v1/settings/prefixes \
  -H "Authorization: Bearer eyJhbGciOi..." \
  -H "Content-Type: application/json" \
  -d '{"prefixes": ["test_prefix", "v2"]}'
```

---

### PUT /api/v1/settings/:section

Update a specific settings section by name. The section is persisted to the database. Requires a configured database.

**Authentication:** JWT Bearer token required.
**Permission:** `api_role_permissions:update`

**Path Parameters:**

| Parameter | Description                                              |
|-----------|----------------------------------------------------------|
| `section` | Settings section name (e.g., `http_client`, `jwt`)      |

**Request Body:** JSON object with the section-specific fields.

**Response (200):**

```json
{
  "status": "saved"
}
```

**Response (503):**

```json
{
  "error": "UNAVAILABLE",
  "message": "Database not configured; settings updates require database",
  "status": 503
}
```

**curl example:**

```bash
curl -X PUT http://localhost:8086/api/v1/settings/http_client \
  -H "Authorization: Bearer eyJhbGciOi..." \
  -H "Content-Type: application/json" \
  -d '{"proxy_timeout": 60000, "connection_timeout": 30000}'
```

---

## 12. Auth Provider Management

### PUT /api/v1/auth-providers/:id/toggle

Enable or disable an authentication provider.

**Authentication:** JWT Bearer token required.
**Permission:** `api_role_permissions:update`

**Path Parameters:**

| Parameter | Description                                   |
|-----------|-----------------------------------------------|
| `id`      | Numeric auth provider ID (from settings)      |

**Request Body:**

```json
{
  "enabled": true
}
```

**Response (200):**

```json
{
  "status": "saved"
}
```

**curl example:**

```bash
curl -X PUT http://localhost:8086/api/v1/auth-providers/2/toggle \
  -H "Authorization: Bearer eyJhbGciOi..." \
  -H "Content-Type: application/json" \
  -d '{"enabled": false}'
```

---

### PUT /api/v1/auth-providers/:id/config

Update the configuration of an authentication provider.

**Authentication:** JWT Bearer token required.
**Permission:** `api_role_permissions:update`

**Path Parameters:**

| Parameter | Description                                   |
|-----------|-----------------------------------------------|
| `id`      | Numeric auth provider ID (from settings)      |

**Request Body:** JSON object with provider-specific configuration fields (e.g., `issuer`, `client-id`, `client-secret` for Okta).

**Response (200):**

```json
{
  "status": "saved"
}
```

**curl example:**

```bash
curl -X PUT http://localhost:8086/api/v1/auth-providers/2/config \
  -H "Authorization: Bearer eyJhbGciOi..." \
  -H "Content-Type: application/json" \
  -d '{"issuer": "https://your-org.okta.com", "client-id": "abc123"}'
```

---

## 13. Admin: Auth Settings

Admin endpoints for managing JWT token policy and performing user revocation. All endpoints require admin-level permissions.

### GET /api/v1/admin/auth-settings

Retrieve the current token policy settings.

**Authentication:** JWT Bearer token required.
**Permission:** `api_role_permissions:read`

**Response (200):**

```json
{
  "access_token_expiry_seconds": 3600,
  "refresh_token_expiry_seconds": 604800,
  "api_token_max_expiry_days": 90,
  "allow_permanent_tokens": false
}
```

| Field | Type | Description |
|-------|------|-------------|
| `access_token_expiry_seconds` | integer | Access token TTL in seconds |
| `refresh_token_expiry_seconds` | integer | Refresh token TTL in seconds |
| `api_token_max_expiry_days` | integer | Maximum allowed `expiry_days` for user-generated API tokens |
| `allow_permanent_tokens` | boolean | Whether users may request non-expiring API tokens (`expiry_days: 0`) |

**curl example:**

```bash
curl http://localhost:8086/api/v1/admin/auth-settings \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

---

### PUT /api/v1/admin/auth-settings

Update token policy settings. Changes take effect immediately for all new tokens. Existing tokens are not invalidated.

**Authentication:** JWT Bearer token required.
**Permission:** `api_role_permissions:update`

**Request Body:**

```json
{
  "access_token_expiry_seconds": 1800,
  "refresh_token_expiry_seconds": 86400,
  "api_token_max_expiry_days": 30,
  "allow_permanent_tokens": false
}
```

All fields are optional; omitted fields retain their current values.

**Response (200):**

```json
{
  "status": "saved"
}
```

**curl example:**

```bash
curl -X PUT http://localhost:8086/api/v1/admin/auth-settings \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"access_token_expiry_seconds": 1800, "allow_permanent_tokens": false}'
```

---

### GET /api/v1/admin/client-base-url-settings

Retrieve the current client-facing base URL derivation settings — governs how `ClientBaseUrl` (pantera-core) builds absolute URLs Pantera emits (e.g. npm `dist.tarball`) for a repository with no explicit `url:` configured.

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin`

**Response (200):**

```json
{
  "trust_forwarded_headers": "false",
  "client_base_host_allowlist": "",
  "client_base_url": ""
}
```

| Field | Type | Description |
|-------|------|-------------|
| `client_base_url` | string (absolute URL) | Canonical origin (+ optional path prefix), e.g. `https://reg.example.com/artifactory`. Empty string is unset (the default). When non-empty it is ENFORCED for every repository on the main port without an explicit `url:` — `trust_forwarded_headers` and `client_base_host_allowlist` below stop being consulted for those repositories. A repository on its own `port` links to the origin it is served on, so both fields below, and `client_base_scheme`, still apply to it. Takes precedence over both fields below; a repository's own `url:` still wins over this setting. |
| `trust_forwarded_headers` | string (`"true"`/`"false"`) | Whether `X-Forwarded-Proto`/`-Host`/`-Prefix` are honoured. Default `"false"`. While `client_base_url` is set it is ignored on the main port, but still applies to a repository on its own `port`. |
| `client_base_host_allowlist` | string (comma-separated) | `Host` header values permitted for base-URL derivation. Empty string is PERMISSIVE — any `Host` is honoured (the default). While `client_base_url` is set it is ignored on the main port, but still applies to a repository on its own `port`: list each such port's client-facing `host:port`. |

**curl example:**

```bash
curl http://localhost:8086/api/v1/admin/client-base-url-settings \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

---

### PUT /api/v1/admin/client-base-url-settings

Update the client-facing base URL derivation settings. All three fields are optional — partial updates are accepted; omitted fields retain their current values. Values are validated (round-tripped through the settings record) before anything is written; an invalid `trust_forwarded_headers` (anything other than `"true"`/`"false"`) or a `client_base_url` that doesn't parse as an absolute `http`/`https` URL is rejected with `400` and nothing is persisted. Takes effect on the very next request — every `ClientBaseUrl` reads the current settings on construction, no restart required; in a cluster, the change is broadcast to every node.

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin`

**Request Body:**

```json
{
  "client_base_url": "https://reg.example.com/artifactory",
  "trust_forwarded_headers": "false",
  "client_base_host_allowlist": "registry.example.com,registry.example.com:8443"
}
```

**Response (204):** No content.

**Response (400):**

```json
{
  "error": "BAD_REQUEST",
  "message": "trust_forwarded_headers must be \"true\" or \"false\"",
  "status": 400
}
```

**curl example:**

```bash
curl -X PUT http://localhost:8086/api/v1/admin/client-base-url-settings \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"client_base_host_allowlist": "registry.example.com"}'
```

**curl example (canonical override):**

```bash
curl -X PUT http://localhost:8086/api/v1/admin/client-base-url-settings \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"client_base_url": "https://reg.example.com/artifactory"}'
```

---

### GET /api/v1/admin/docker-settings

Retrieve the tag refresh age of `docker-proxy` repositories: how long a cached image tag (e.g. `latest`) is served before Pantera asks the upstream with a `HEAD` whether the tag still names the same digest. The value in force: the `docker_tag_refresh_seconds` row, else `PANTERA_DOCKER_TAG_REFRESH_SECONDS`, else `3600`. See [Docker proxy tag refresh](configuration-reference.md#docker-proxy-tag-refresh-auth_settings-table).

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin`

**Response (200):** the value is a JSON integer, not a string.

```json
{
  "tag_refresh_seconds": 3600
}
```

| Field | Type | Description |
|-------|------|-------------|
| `tag_refresh_seconds` | integer (0-31536000) | Seconds a cached tag is served before it is checked against the upstream; `0` checks on every request. A repository's own `tag_refresh_seconds` overrides it. |

**curl example:**

```bash
curl http://localhost:8086/api/v1/admin/docker-settings \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

---

### PUT /api/v1/admin/docker-settings

Set the tag refresh age. The body carries `tag_refresh_seconds` as a JSON integer from `0` to `31536000`; a string, a fraction, a value out of range, a `null`, an empty body or any other key answers `400` and writes nothing. The value is written to the `docker_tag_refresh_seconds` row of `auth_settings` and applies to the next request of the node that served the `PUT`, without a restart, and within 30 seconds on every other node of a cluster (each re-reads the row every 30 seconds). Every successful update is logged (`event.category=configuration`, `event.action=docker_settings_update`).

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin`

**Request Body:**

```json
{
  "tag_refresh_seconds": 600
}
```

**Response (204):** No content.

**Response (400):**

```json
{
  "error": "BAD_REQUEST",
  "message": "Invalid docker setting: tag_refresh_seconds must be an integer from 0 to 31536000",
  "status": 400
}
```

**curl example:**

```bash
curl -X PUT http://localhost:8086/api/v1/admin/docker-settings \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"tag_refresh_seconds": 600}'
```

---

### GET /api/v1/admin/file-proxy-metadata-settings

Retrieve the global metadata rule of `file-proxy` repositories: the globs of the paths that are refreshed in the background and the age of a cached copy that starts a refresh. The value in force: the `file_proxy_metadata_paths` / `file_proxy_metadata_max_age` rows, else `PANTERA_FILE_PROXY_METADATA_PATHS` / `PANTERA_FILE_PROXY_METADATA_MAX_AGE`, else `["**/index.json"]` and `PT2H`. See [File proxy metadata refresh](configuration-reference.md#file-proxy-metadata-refresh-auth_settings-table).

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin`

**Response (200):** the paths are a JSON array, the age an ISO-8601 string.

```json
{
  "file_proxy_metadata_paths": ["**/index.json"],
  "file_proxy_metadata_max_age": "PT2H"
}
```

| Field | Type | Description |
|-------|------|-------------|
| `file_proxy_metadata_paths` | array of strings | Globs relative to the repository root. A repository's own `metadata_paths` overrides them. |
| `file_proxy_metadata_max_age` | string (ISO-8601) | Age of a cached copy that starts a background refresh. A repository's own `metadata_max_age` overrides it. |

**curl example:**

```bash
curl http://localhost:8086/api/v1/admin/file-proxy-metadata-settings \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

---

### PUT /api/v1/admin/file-proxy-metadata-settings

Set one or both values. `file_proxy_metadata_paths` is a JSON array of globs that compile (`PathMatcher` syntax; `[]` refreshes nothing); `file_proxy_metadata_max_age` is a positive ISO-8601 duration string. A value of another type, a glob that does not compile, a blank glob, a zero or negative duration, a `null`, an empty body or any other key answers `400` and writes nothing. The rows are written to `auth_settings` and apply to the next request of the node that served the `PUT`, without a restart, and within 30 seconds on every other node of a cluster. Every update is logged (`event.category=configuration`, `event.action=file_proxy_metadata_settings_update`) and audited with the action `FILE_PROXY_METADATA_SETTINGS`.

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin`

**Request Body:**

```json
{
  "file_proxy_metadata_paths": ["**/index.json", "**/versions.json"],
  "file_proxy_metadata_max_age": "PT30M"
}
```

**Response (204):** No content.

**Response (400):**

```json
{
  "error": "BAD_REQUEST",
  "message": "Invalid file-proxy metadata setting: file_proxy_metadata_paths 'a/[b' is not a valid glob: Missing ']'",
  "status": 400
}
```

**curl example:**

```bash
curl -X PUT http://localhost:8086/api/v1/admin/file-proxy-metadata-settings \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"file_proxy_metadata_max_age": "PT30M"}'
```

---

### GET /api/v1/admin/request-limits-settings

Retrieve the request &amp; storage limits (2.2.9): the hard cap on a single request body and the directories a local-filesystem (`fs`, `vertx-file`) repository or alias storage path may live under. Environment fallbacks `PANTERA_MAX_REQUEST_BODY_BYTES` / `PANTERA_FS_STORAGE_ROOTS` apply only while no row has been saved.

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin`

**Response (200):** every key is always present; all values are strings.

```json
{
  "max_request_body_bytes": "10737418240",
  "fs_storage_roots": "/var/pantera/data"
}
```

| Field | Type | Description |
|-------|------|-------------|
| `max_request_body_bytes` | string (integer bytes, ≥ 1048576) | Hard cap on a single request body; a declared size above it answers `413` before any byte is read, chunked bodies are metered as they stream. Default `10737418240` (10 GiB). |
| `fs_storage_roots` | string (path-separator delimited absolute directories) | Approved roots for local-filesystem (`fs`, `vertx-file`) storage paths submitted through `PUT /api/v1/repositories/<name>`, the storage-alias `PUT` endpoints, or the UI; symlinks are followed before the containment check. Default `/var/pantera/data`. |

**curl example:**

```bash
curl http://localhost:8086/api/v1/admin/request-limits-settings \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

---

### PUT /api/v1/admin/request-limits-settings

Partial updates are accepted; omitted keys keep their current values. The merged result is validated (round-tripped through the setting's constructor) before anything is written: an unknown key, a `null` value, or a cap below 1 MiB, a non-integer, an empty root list or a relative root, is rejected with `400` and nothing is persisted. Takes effect on the very next request on every node: the HTTP server reads the cap per request and the repository API reads the roots per write. Every successful update is audit-logged (`event.category=configuration`).

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin`

**Request Body:** any subset of the fields above, values as strings.

**Response (204):** No content.

**Response (400):**

```json
{
  "error": "BAD_REQUEST",
  "message": "Invalid request-limits setting: ..."
}
```

---

### GET /api/v1/admin/egress-settings

Retrieve the outbound egress policy (2.2.9) applied to every connection Pantera makes on its own behalf (proxy remotes, index links, bearer-token realms, storage-alias endpoints) and the hosts trusted to receive upstream credentials. Link-local and cloud-metadata destinations are refused regardless of these settings. Environment fallbacks `PANTERA_EGRESS_BLOCK_PRIVATE` / `PANTERA_EGRESS_ALLOW_HOSTS` / `PANTERA_UPSTREAM_CREDENTIAL_ALLOW_HOSTS` apply only while no row has been saved.

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin`

**Response (200):** every key is always present; all values are strings.

```json
{
  "egress_block_private": "false",
  "egress_allow_hosts": "",
  "upstream_credential_allow_hosts": ""
}
```

| Field | Type | Description |
|-------|------|-------------|
| `egress_block_private` | string (`"true"`/`"false"`) | Also refuse loopback and private ranges (RFC1918, `fc00::/7` unique-local, `100.64.0.0/10` shared address space). Default `"false"`. |
| `egress_allow_hosts` | string (comma-separated host names) | Hosts exempt from the strict-mode loopback/private-range refusal; never from the metadata, link-local, any-local or multicast refusal. Default empty. |
| `upstream_credential_allow_hosts` | string (comma-separated host names) | Additional hosts that may receive an upstream's credentials (the host of a bearer-token realm or of an index/mirror link); by default only the upstream host itself, with no parent-domain rule -- Docker Hub needs `auth.docker.io`. Default empty. |

**curl example:**

```bash
curl http://localhost:8086/api/v1/admin/egress-settings \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

---

### PUT /api/v1/admin/egress-settings

Partial updates are accepted; omitted keys keep their current values. The merged result is validated (round-tripped through the setting's constructor) before anything is written: an unknown key, a `null` value, or a boolean other than `"true"`/`"false"` or an entry that is not a host name, is rejected with `400` and nothing is persisted. Takes effect on the next outbound connection and credential decision on every node; repository and storage-alias writes are validated against the same policy. Every successful update is audit-logged (`event.category=configuration`).

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin`

**Request Body:** any subset of the fields above, values as strings.

**Response (204):** No content.

**Response (400):**

```json
{
  "error": "BAD_REQUEST",
  "message": "Invalid egress setting: ..."
}
```

---

### GET /api/v1/admin/failed-logins-settings

Retrieve the policy of failed sign-ins (2.2.15): the delay and the lock after wrong passwords, and the pause after sign-ins whose second factor was not confirmed. See [Failed Logins](admin-guide/failed-logins.md).

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin`

**Response (200):**

```json
{
  "failed_logins_delay_from_failure": "2",
  "failed_logins_first_delay_seconds": "1",
  "failed_logins_max_delay_seconds": "60",
  "failed_logins_lock_after": "3",
  "failed_logins_unlock_after_minutes": "0",
  "failed_logins_forget_after_minutes": "0",
  "failed_logins_count_rejected_keys": "false",
  "failed_logins_lock_all_credentials": "true",
  "failed_logins_full_lock_enabled": "true",
  "failed_logins_full_lock_addresses": "3",
  "failed_logins_second_factor_limit": "5",
  "failed_logins_second_factor_pause_minutes": "15"
}
```

**curl example:**

```bash
curl http://localhost:8086/api/v1/admin/failed-logins-settings \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

---

### PUT /api/v1/admin/failed-logins-settings

Partial updates are accepted; omitted keys keep their current values. The merged policy is validated: a value outside its range, or a longest delay below the first delay, answers `400` and writes nothing. The change applies to the next login on every node. Setting `failed_logins_lock_after` to `0` unlocks every locked user within 15 seconds; setting `failed_logins_second_factor_limit` to `0` switches the pause off. `failed_logins_full_lock_addresses` is 2 to 100; switching `failed_logins_full_lock_enabled` off unlocks nobody who is already locked at every address.

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin`

**Request Body:** any subset of the fields above, values as strings.

**Response (204):** No content.

**Response (400):**

```json
{
  "error": "BAD_REQUEST",
  "message": "Invalid failed-logins setting: failed_logins_lock_after must be between 0 and 100"
}
```

---

### GET /api/v1/admin/password-sign-in-settings

Where each identity provider checks a user name and password (2.2.15). See [Password sign-in](admin-guide/authentication.md#password-sign-in-where-a-provider-takes-passwords).

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin`

**Response (200):**

```json
{
  "password_sign_in_okta": "all",
  "password_sign_in_keycloak": "all",
  "password_sign_in_github": "all"
}
```

| Value  | The provider checks a password |
|--------|--------------------------------|
| `all`  | on the sign-in form, on `POST /api/v1/auth/token` and with repository requests |
| `form` | on the sign-in form and `POST /api/v1/auth/token` only |
| `off`  | nowhere |

A provider type is listed whether it is configured or not.

---

### PUT /api/v1/admin/password-sign-in-settings

Partial updates are accepted; omitted keys keep their current values. The change applies to the next login on every node.

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin`

**Request Body:** any subset of the fields above.

```json
{ "password_sign_in_okta": "form" }
```

**Response (204):** No content.

**Response (400):** an unknown key, or a value that is not `all`, `form` or `off`.

```json
{
  "error": "BAD_REQUEST",
  "message": "Invalid password-sign-in setting: 'ui' is not a password sign-in mode (all, form, off)"
}
```

---

### GET /api/v1/locked-users

List the locks after failed logins, oldest first (2.2.15): one item per user name and client address, and one for a name locked at every address. A locked name need not be a Pantera user.

**Authentication:** JWT Bearer token required.
**Permission:** `api_user_permissions:read`

**Response (200):**

```json
{
  "items": [
    {
      "name": "alice@example.com",
      "address": "203.0.113.9",
      "scope": "address",
      "locked": true,
      "failures": 3,
      "locked_at": "2026-01-01T10:00:04.099Z",
      "last_failure_at": "2026-01-01T10:00:04.099Z",
      "client_ip": "203.0.113.9",
      "user_agent": "Apache-Maven/3.9.9",
      "path": "repository",
      "credential": "password",
      "account_status": "enabled",
      "account_name": "Alice@Example.com"
    }
  ],
  "total": 1
}
```

`address` is the client address the lock is for: `*` for a lock at every address, empty for the requests whose address is unknown. `scope` is `address`, or `all` for the lock at every address (`address` `*`) (2.2.21). `path` is `repository`, `ui` or `api`; `credential` is `password` or `api_key`.

`account_status` says whether the name is a Pantera user (2.2.19): `enabled` or `disabled` for a user, `none` for a name no user has, `unknown` when the installation keeps no users or the lookup failed. A name matches a user whatever the case of either. `account_name` is the user's name as it is stored, `null` for anything but a user. The four sign-in failures lists below carry the same two fields for their `user`; there an empty `user` is `none`.

---

### GET /api/v1/users/:name/failed-logins

The failed logins counted for one user name: the count, whether the name is locked, and where the last failed login came from. A name without failed logins answers `{"name": "...", "failures": 0, "locked": false, "fully_locked": false}`. `locked` is true when the name is locked at one address at least, `fully_locked` when it is locked at every address (2.2.21).

**Authentication:** JWT Bearer token required.
**Permission:** `api_user_permissions:read`

---

### POST /api/v1/users/:name/unlock

Remove the lock and the count of one user name (2.2.15). Without a query parameter every row of the name is cleared: the locks and counts of every address and the lock at every address. With `address` only that row is cleared: a client address, `*` for the lock at every address alone (it ends the full lock and the pause and starts the count towards it again; failures from before the unlock at addresses without a lock do not count again, a lock still in force does; the rows of the single addresses keep their counts and locks), or an empty value for the requests whose address is unknown.

**Authentication:** JWT Bearer token required.
**Permission:** `api_user_permissions:enable`

**Query parameter:** `address` (optional, 2.2.21).

**Response (200):**

```json
{ "name": "alice@example.com", "unlocked": true }
```

With `address` the answer also carries it: `{ "name": "alice@example.com", "unlocked": true, "address": "203.0.113.9" }`. `unlocked` is `false` when nothing was locked.

```bash
curl -X POST "http://localhost:8086/api/v1/users/alice@example.com/unlock?address=203.0.113.9" \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

---

### POST /api/v1/users/unlock-all

Remove every lock.

**Authentication:** JWT Bearer token required.
**Permission:** `api_user_permissions:enable`

**Response (200):**

```json
{ "unlocked": ["alice@example.com", "bob"], "count": 2 }
```

---

### POST /api/v1/admin/revoke-user/:username

Immediately revoke all tokens (access, refresh, and API) for the specified user. The revocation is written to the `revocation_blocklist` table (the durable source of truth on every node) and, when Valkey is available, propagated to all cluster nodes via Valkey pub/sub for sub-second fan-out; every node — with or without Valkey — also reconciles against the DB on a throttled 5-second poll, and a node that boots after the revocation hydrates it immediately, so a restart or a missed pub/sub message never re-honors a revoked token.

> Note: Access tokens (which are not DB-stored) issued up to the moment of revocation are rejected until they expire naturally. Tokens issued afterwards are unaffected, so the user can sign in again immediately — to keep a user out, disable the account (`POST /api/v1/users/:name/disable`). The same revocation runs when a user's password is changed or reset.

**Authentication:** JWT Bearer token required.
**Permission:** `api_user_permissions:update`

**Path Parameters:**

| Parameter  | Description              |
|------------|--------------------------|
| `username` | Username to revoke       |

**Response (200):**

```json
{
  "status": "revoked",
  "username": "jdoe",
  "tokens_revoked": 3
}
```

**Response (404):**

```json
{
  "error": "NOT_FOUND",
  "message": "User 'jdoe' not found",
  "status": 404
}
```

**curl example:**

```bash
curl -X POST http://localhost:8086/api/v1/admin/revoke-user/jdoe \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

---

### GET /api/v1/sign-in-failures/api-keys

Rejected API keys with their owner, the most recent first unless `sort` says otherwise (2.2.15). One line per user, client address and key. See [Sign-in Failures Report](admin-guide/sign-in-failures.md).

**Authentication:** JWT Bearer token required.
**Permission:** `api_user_permissions:read`

**Query Parameters** (the same for the three lists):

| Parameter   | Default | Description |
|-------------|---------|-------------|
| `user`      | --      | Part of the user name, any case |
| `client_ip` | --      | Part of the client address |
| `reason`    | --      | The whole reason token of the line (2.2.19): `reason` of a rejected key, `last_reason` of the other two lists |
| `verified`  | --      | `true` or `false`: only lines whose user is proven, or only the others (2.2.19). For rejected keys, `false` is the keys this installation did not issue (`api_key_unknown`) |
| `sort`      | `last_seen` | Column the lines are sorted by (2.2.19): `last_seen`, `first_seen`, `count` (`rejected`, `failed` or `unconfirmed`), `refused`, `user`, `client_ip`. Lines with equal values come most recent first |
| `order`     | `desc`  | `asc` or `desc` (2.2.19) |
| `page`      | `0`     | Page number, from 0 |
| `size`      | `50`    | Lines per page, at most 200 |

Any other value of `sort`, `order` or `verified` is refused with `400 BAD_REQUEST`. Text is sorted by its bytes, so upper case comes before lower case.

**Response (200):**

```json
{
  "items": [
    {
      "user": "alice@example.com",
      "client_ip": "192.0.2.7",
      "user_agent": "Apache-Maven/3.9.9",
      "path": "repository",
      "verified": true,
      "key_id": "a922f096-0c1b-4f0e-9d7a-2c5a3f1e8b11",
      "key_name": "CI token",
      "key_created_at": "2026-01-01T00:00:00Z",
      "key_expires_at": "2026-02-01T00:00:00Z",
      "reason": "api_key_expired",
      "rejected": 48,
      "first_rejected_at": "2026-02-02T16:12:00Z",
      "last_rejected_at": "2026-02-02T19:29:00Z",
      "account_status": "enabled",
      "account_name": "Alice@Example.com"
    }
  ],
  "page": 0,
  "size": 50,
  "total": 1,
  "hasMore": false
}
```

| Field | Description |
|-------|-------------|
| `reason` | `api_key_expired`, `api_key_revoked`, `api_key_refused` (valid, but its owner is disabled or it came with another user name) or `api_key_unknown` (not signed by this installation) |
| `verified` | `false` for `api_key_unknown`: the key proves no owner, and `user` is only the name the client sent |
| `key_id` | Id of the key; empty for an unverified key |
| `key_name`, `key_created_at`, `key_expires_at` | From the stored key; `null` for an unverified key or one that is no longer stored |
| `rejected` | Requests rejected with this key from this address |
| `path` | `repository` or `api` |
| `account_status`, `account_name` | Whether `user` is a Pantera user, as for [`GET /api/v1/locked-users`](#get-apiv1locked-users) |

---

### GET /api/v1/sign-in-failures/passwords

Failed password logins, one line per user and client address, with the user's state now (2.2.15).

**Authentication:** JWT Bearer token required.
**Permission:** `api_user_permissions:read`

**Response (200):** paginated as above; an item:

```json
{
  "user": "alice@example.com",
  "client_ip": "192.0.2.7",
  "user_agent": "Apache-Maven/3.9.9",
  "path": "repository",
  "failed": 3,
  "refused": 12,
  "last_reason": "account_locked",
  "first_failure_at": "2026-02-02T16:12:00Z",
  "last_failure_at": "2026-02-02T16:14:10Z",
  "state": {
    "failures": 3,
    "locked": true,
    "locked_at": "2026-02-02T16:12:09Z",
    "delayed_seconds": 0,
    "unlocked_at": null,
    "unlocked_by": null
  }
}
```

| Field | Description |
|-------|-------------|
| `failed` | Logins that were checked and failed; these count towards the lock |
| `refused` | Logins refused without a check, during a delay or a lock |
| `last_reason` | `wrong_credentials`, `login_delayed` or `account_locked` |
| `path` | `ui` (the sign-in form), `api` or `repository` |
| `state` | The user's state now: failed logins on record, the lock and since when, seconds a login is still delayed, and the last unlock by an administrator |

---

### GET /api/v1/sign-in-failures/second-factor

Sign-ins whose password was right but whose second factor was not confirmed (an Okta push denied or not answered, a wrong code), and password sign-ins refused during the pause that follows them, one line per user and client address (2.2.15). These are never failed logins. See [Failed Logins](admin-guide/failed-logins.md#the-pause).

**Authentication:** JWT Bearer token required.
**Permission:** `api_user_permissions:read`

**Response (200):** paginated as above; an item:

```json
{
  "user": "alice@example.com",
  "client_ip": "192.0.2.9",
  "user_agent": "Mozilla/5.0",
  "path": "ui",
  "unconfirmed": 5,
  "refused": 2,
  "last_reason": "sign_in_paused",
  "counted": 5,
  "paused_until": "2026-02-02T16:27:55Z",
  "paused": true,
  "first_seen_at": "2026-02-02T16:08:40Z",
  "last_seen_at": "2026-02-02T16:13:10Z"
}
```

| Field | Description |
|-------|-------------|
| `unconfirmed` | Sign-ins whose second factor was not confirmed |
| `refused` | Password sign-ins refused without a check during a pause |
| `last_reason` | `second_factor_failed` or `sign_in_paused` |
| `counted` | Unconfirmed second factors counted toward the pause at the last event |
| `paused_until` | When the pause ends; `null` when the count did not reach the limit |
| `paused` | Whether that pause still runs |

---

### GET /api/v1/auth/rejected-keys

The caller's own rejected API keys (2.2.15): the items of `GET /api/v1/sign-in-failures/api-keys` for the signed-in user, with `page` and `size`.

**Authentication:** JWT Bearer token required.
**Permission:** none: every signed-in user.

---

### GET /api/v1/admin/sign-in-report-settings

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin`

**Response (200):**

```json
{
  "sign_in_report_enabled": "true",
  "sign_in_report_retention_days": "90"
}
```

---

### PUT /api/v1/admin/sign-in-report-settings

Partial updates are accepted. `sign_in_report_enabled` is `true` or `false`; `sign_in_report_retention_days` is 1 to 3650. The change applies on every node without a restart.

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin`

**Response (204):** No content.

**Response (400):**

```json
{
  "error": "BAD_REQUEST",
  "message": "Invalid sign-in-report setting: sign_in_report_retention_days must be between 1 and 3650"
}
```

---

## 14. Admin: PGP Keyring

Trusted OpenPGP public keys, kept per scope (2.2.21). A scope is either `maven` or `terraform:<registry host>/<namespace>`. The `maven` scope holds the keys that Maven and Gradle repositories with `verifyPgp: true` verify `.asc`/`.sig` signatures against (2.3.0); nothing is pinned in it on first use. A `terraform:` scope is a Terraform registry namespace, e.g. `terraform:registry.terraform.io/hashicorp`. HashiCorp's releases under `/releases/` of a `terraform-proxy` are checked against `terraform:registry.terraform.io/hashicorp`, the scope of its providers (a release never offers or pins a key there). Scope names are case-insensitive: every route takes a scope in any spelling and answers it in lower case; a blank scope answers `400`.

A key reaches a scope in two ways: an admin adds it (`POST /api/v1/admin/pgp-keys`), or it is offered when a package signed with it is fetched. An offered key is pinned on first use (state `trusted`, `uploaded_by: first-use`) when the scope has no trusted key; a different key offered later is stored `pending` until an admin approves or drops it. A key that verifies nothing (its primary key is revoked or has no valid user id, or neither the primary key nor any subkey with its back-signature may sign data) is never pinned: it is stored `pending` and logged (`event.action: pgp_key_unusable`).

Only what a key's primary key verifiably signed is stored: its revocations and direct-key signatures, its user ids with its own certifications of them, and the subkeys it bound or revoked, with those bindings and revocations. Certifications made by other keys, user attributes, user ids and subkeys the primary key did not certify, and every signature that does not verify are dropped. A key takes at most 64 KiB (65536 bytes) as given and as stored. A key offered or added again with the fingerprint of a stored key keeps its state and takes what the new copy adds that its primary key signed: a later expiry, a new signing subkey, a new user id or a revocation. An offered copy that would make the stored key larger than 64 KiB is not joined; the stored copy is kept and the offer is logged (`event.action: pgp_key_too_large`). A stored copy that cannot be read is never replaced by an offer (`event.action: pgp_key_refresh`, failure) nor by an admin (`400`).

A key verifies a data signature only when its own signatures allow it, by the rules GnuPG 2.4 applies: a primary key that has a valid user id (one it certified and did not revoke since; a user id whose newest self-signature is a revocation is revoked), unless its newest self-signature, a direct-key signature or the certification of a valid user id, states key flags without signing; a subkey when its newest binding by the primary key verifies and allows signing, carries the subkey's back-signature (an embedded primary key binding signature made by the subkey, RFC 4880 §5.2.1) that verifies, and the primary key did not revoke it. A subkey for encryption only needs no back-signature. A signing subkey without one is left out and logged once each time its scope is read (`event.action: pgp_key_read`, `event.reason: subkey_not_cross_certified`); the key's other keys still verify. A key whose primary key has no valid user id, revoked itself, or was revoked by a designated revoker (a revocation that verifies with the revoker's key from the same armored block or from any key of the same scope) verifies nothing, nor do its subkeys. A revocation by a designated revoker whose key the scope does not hold is kept and ignored, and logged when the key is stored (`event.action: pgp_key_revocation`, `event.reason: revocation_key_missing`). Whether a key had expired is read from that same verified self-signature or binding, at the time the data signature was made: a key is valid up to and including the second its expiry names, and a subkey is valid only while its primary key is. All of this is decided once, when the keys of a scope are read, not on each check. See [Key validity](admin-guide/pgp-keyring.md#key-validity-as-gnupg-applies-it).

A scope may carry a mark: `unsigned_waiting` once a package without a signature was asked for, `unsigned_allowed` once an admin allows packages without a signature.

Every change applies at once on the node that served it and is announced to the other nodes of a cluster over Valkey (cache-invalidation namespace `pgp-keyring`); a node that misses the announcement reads the database again within 30 seconds. Every change is logged (`event.category=configuration`) and audited, naming the admin:

| Route | `event.action` | Audit action |
|-------|----------------|--------------|
| `POST /api/v1/admin/pgp-keys` | `pgp_key_add` | `PGP_KEY_ADD` |
| `POST /api/v1/admin/pgp-keys/:keyId/approve` | `pgp_key_approve` | `PGP_KEY_APPROVE` |
| `DELETE /api/v1/admin/pgp-keys/:keyId` | `pgp_key_drop` | `PGP_KEY_DROP` |
| `PUT /api/v1/admin/pgp-scopes/mark` | `pgp_scope_mark` | `PGP_SCOPE_MARK` |

A request that is refused (`400`, `404`, `409`) changes nothing and is not audited.

### GET /api/v1/admin/pgp-keys

List the stored keys, trusted and pending, ordered by scope and key id. The armored key material is never returned.

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin`

**Query Parameters:**

| Parameter | Description |
|-----------|-------------|
| `scope` | Optional. Only the keys of this scope. |

**Response (200):**

```json
{
  "keys": [
    {
      "scope": "terraform:registry.example.com/example",
      "key_id_hex": "DEADBEEF12345678",
      "fingerprint": "0123456789ABCDEF0123456789ABCDEF01234567",
      "state": "trusted",
      "requested_for": "registry.example.com/example/thing 1.2.3",
      "uploaded_by": "first-use",
      "uploaded_at": "2026-12-01T10:00:00Z",
      "description": null
    }
  ]
}
```

| Field | Type | Description |
|-------|------|-------------|
| `scope` | string | Scope, in lower case. |
| `key_id_hex` | string | 64-bit id of the primary key, 16 upper-case hex digits. |
| `fingerprint` | string | Fingerprint of the primary key, 40 upper-case hex digits. |
| `state` | string | `trusted` or `pending`. |
| `requested_for` | string or null | What offered the key on first use. |
| `uploaded_by` | string | The admin who added the key, or `first-use`. |
| `uploaded_at` | string (ISO-8601) | When the key was stored. |
| `description` | string or null | What the admin wrote about the key. |

**curl example:**

```bash
curl "http://localhost:8086/api/v1/admin/pgp-keys?scope=terraform:registry.example.com/example" \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

---

### POST /api/v1/admin/pgp-keys

Trust one OpenPGP v4 public key in a scope, keeping only what its primary key signed (see above). A key the scope already holds (same fingerprint) is joined with the stored copy, whatever the new copy carries, so a revocation in either copy is kept: the key becomes `trusted` when the joined key may sign, and keeps its state when it verifies nothing.

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin`

**Request Body:**

```json
{
  "scope": "maven",
  "public_key_armored": "-----BEGIN PGP PUBLIC KEY BLOCK-----\n...\n-----END PGP PUBLIC KEY BLOCK-----",
  "description": "Release signing key"
}
```

| Field | Type | Description |
|-------|------|-------------|
| `scope` | string | Optional, default `maven`. |
| `public_key_armored` | string | Exactly one OpenPGP v4 public key (a primary key with its subkeys), ASCII-armored, at most 64 KiB. |
| `description` | string | Optional. |

**Response (201):**

```json
{
  "keys": [
    {
      "scope": "maven",
      "key_id_hex": "DEADBEEF12345678",
      "fingerprint": "0123456789ABCDEF0123456789ABCDEF01234567"
    }
  ]
}
```

When the key, joined with the stored copy, revokes one of its subkeys, old rows under that subkey's id whose block holds the key, added by hand on 2.2.20 or stored by a 2.3.0 pre-release (see [PGP Keyring](admin-guide/pgp-keyring.md#maven-keys-from-2220-or-a-230-pre-release)), are dropped in the same change, so none keeps trusting the revoked subkey. The key's entry then lists them (`"dropped": ["<ids>"]`), and so does the audit (`dropped`).

**Response (400):** `public_key_armored` is missing, takes more than 64 KiB, or is not exactly one OpenPGP v4 public key (two keys in one block, a v3 or v6 key, anything else); the key joined with the stored copy of the same key would take more than 64 KiB, or that stored copy cannot be read (the stored row is left as it is); the scope is blank; or the body is not a JSON object. Export a large key without the certifications of other keys (`gpg --export --armor --export-options export-minimal <key id>`).

**Response (409):** the key verifies nothing (its primary key is revoked or has no valid user id, or neither the primary key nor any subkey may sign data). A key the scope does not hold is not added:

```json
{
  "error": "pgp_key_unusable",
  "message": "The key has no key that may sign (revoked, no valid user id, no signing key, or signing subkeys without their back-signature) and is not added",
  "status": 409
}
```

When the scope holds the key, the copy was joined with the stored one all the same: the stored key took its revocations (or kept its own) and verifies nothing from then on. It keeps its state, and the change is audited (`PGP_KEY_ADD`, with `verifies: false`). Old rows under the id of one of its subkeys, added by hand on 2.2.20 or stored by a 2.3.0 pre-release (see [PGP Keyring](admin-guide/pgp-keyring.md#maven-keys-from-2220-or-a-230-pre-release)), are dropped with it, as a drop takes them, so none keeps trusting a subkey; a key held only in such rows is stored under its own id. The message then ends with `The old rows of its keys are dropped: <ids>`, and the audit lists them (`dropped`). A 2xx would say the key is trusted, so the answer stays `409 pgp_key_unusable`, as for any key that verifies nothing; the message says the stored copy changed:

```json
{
  "error": "pgp_key_unusable",
  "message": "Key DEADBEEF12345678 has no key that may sign (revoked, no valid user id, no signing key, or signing subkeys without their back-signature). The scope holds it: the stored copy took the signatures of this one, its revocations included, and verifies nothing",
  "status": 409
}
```

An add never lets a revoked key verify (see [PGP Keyring](admin-guide/pgp-keyring.md#a-change-never-lets-a-revoked-key-verify)). When the old rows it would drop, or the other keys of a block the key's own row holds (the add keeps the key alone), include the only key of a designated revoker the scope holds, a key revoked in the scope, or by this copy, would verify: nothing is changed, nothing is audited, and the answer is `409 pgp_key_unusable`. The message names those keys and the rows to drop first, in an order in which each drop goes through where one exists; a named drop can itself be refused (`409 CONFLICT`, or `409 last_trusted_key` in a `terraform:` scope without `force=true`), and its message names what to drop first. The rows hold those keys, so dropping them takes trust away, and the copy can be added after that. When the copy itself revokes the key, as here, the message says instead that the key then verifies nothing and not to add the copy again: with its designated revoker's key gone from the scope, the revocation could not be verified and the copy would be added `trusted`. Here the scope holds the key only in an old row under its subkey's id, beside its revoker's key:

```json
{
  "error": "pgp_key_unusable",
  "message": "Key DEADBEEF12345678: adding this copy would let keys verify that are revoked now, in the scope or by this copy: DEADBEEF12345678. Nothing is changed. Drop their rows first, in this order: 0123456789ABCDEF; that takes trust away. Key DEADBEEF12345678 then verifies nothing. Do not add this copy again: without its designated revoker's key in the scope, its revocation cannot be verified",
  "status": 409
}
```

**curl example:**

```bash
jq -n --arg key "$(cat signer-public-key.asc)" \
  '{scope: "maven", public_key_armored: $key, description: "Release signing key"}' \
| curl -X POST http://localhost:8086/api/v1/admin/pgp-keys \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d @-
```

---

### POST /api/v1/admin/pgp-keys/:keyId/approve

Trust a pending key.

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin`

**Path and Query Parameters:**

| Parameter | Description |
|-----------|-------------|
| `keyId` | The `key_id_hex` of the key, 16 hex digits. |
| `scope` | Required. Scope of the key. |

**Response (204):** No content.

**Response (404):** the scope holds no pending key with this id (a trusted key is not approved again).

**Response (409):** the key cannot sign anything (its primary key is revoked, or it has no key bound for signing), so it is not approved:

```json
{
  "error": "pgp_key_unusable",
  "message": "Key DEADBEEF12345678 has no key that may sign (revoked, no valid user id, no signing key, or signing subkeys without their back-signature) and is not approved",
  "status": 409
}
```

**Response (400):** `scope` is missing or blank, or `keyId` is not 16 hex digits.

**curl example:**

```bash
curl -X POST "http://localhost:8086/api/v1/admin/pgp-keys/DEADBEEF12345678/approve?scope=terraform:registry.example.com/example" \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

---

### DELETE /api/v1/admin/pgp-keys/:keyId

Drop a key, trusted or pending. To replace a leaked key, add or approve its replacement first, then drop the leaked one.

A drop also removes the old rows that share a key or subkey with the dropped key and whose block holds a key the dropped row stands for (same fingerprint), so dropping a key that binds another publisher's subkey leaves that publisher's old row. Only `maven` keys added by hand on 2.2.20 or stored by a 2.3.0 pre-release have such rows, a block of several keys or a row under a subkey's id: dropping the primary key's row drops its subkeys' rows, and dropping a subkey's row drops its primary key's row (see [PGP Keyring](admin-guide/pgp-keyring.md#maven-keys-from-2220-or-a-230-pre-release)). Two rows that each hold one key under its primary key id never drop each other, whatever key ids they share. The `PGP_KEY_DROP` audit lists every row removed (`dropped`, a JSON array of key ids).

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin`

**Path and Query Parameters:**

| Parameter | Description |
|-----------|-------------|
| `keyId` | The `key_id_hex` of the key, 16 hex digits. |
| `scope` | Required. Scope of the key. |
| `force` | Optional. `true` drops the last trusted key of a scope. |

**Response (204):** No content.

**Response (404):** the scope holds no key with this id.

**Response (409):** the key is the last trusted key of a `terraform:` scope (`maven` pins nothing on first use and never answers `last_trusted_key`; rows a drop takes along exist only in `maven`, so a drop in a `terraform:` scope removes only the named key). Without a trusted key, the next key offered for the scope would be pinned on first use; `force=true` drops it all the same. The check and the drop run under one lock of the scope, so two drops sent at the same moment cannot both pass it.

```json
{
  "error": "last_trusted_key",
  "message": "Dropping key DEADBEEF12345678 would remove the last trusted key of scope terraform:registry.example.com/example: without a trusted key the next key offered for the scope is pinned on first use. Add force=true to drop it",
  "status": 409
}
```

**Response (409):** the drop would let a revoked key verify (see [PGP Keyring](admin-guide/pgp-keyring.md#a-change-never-lets-a-revoked-key-verify)): the rows it removes hold the only key of a designated revoker the scope holds, and a key that revoker revoked still has trusted rows (pending rows do not count). This is checked in every scope, under the same lock, and `force=true` does not bypass it. Nothing is removed or audited. The message names the revoked keys and the rows to drop first, in an order in which each drop goes through where one exists; a named drop can itself be refused (`409 CONFLICT`, or `409 last_trusted_key` in a `terraform:` scope without `force=true`), and its message names what to drop first; they hold those keys, so dropping them takes trust away, and the key can be dropped after that:

```json
{
  "error": "CONFLICT",
  "message": "Dropping key DEADBEEF12345678 from scope maven would let keys verify that are revoked now: 89ABCDEF01234567. Nothing is changed. Drop their rows first, in this order: 89ABCDEF01234567; that takes trust away, and key DEADBEEF12345678 can then be dropped",
  "status": 409
}
```

**Response (400):** `scope` is missing or blank, or `keyId` is not 16 hex digits.

**curl example:**

```bash
curl -X DELETE "http://localhost:8086/api/v1/admin/pgp-keys/DEADBEEF12345678?scope=maven" \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

---

### GET /api/v1/admin/pgp-scopes

List the scopes that carry a mark, ordered by scope. A scope without a mark expects a signature and is not listed.

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin`

**Response (200):**

```json
{
  "scopes": [
    {
      "scope": "terraform:registry.example.com/example",
      "mark": "unsigned_waiting",
      "requested_for": "registry.example.com/example/thing 1.2.3",
      "marked_by": null,
      "marked_at": "2026-12-01T10:00:00Z"
    }
  ]
}
```

| Field | Type | Description |
|-------|------|-------------|
| `scope` | string | Scope, in lower case. |
| `mark` | string | `unsigned_waiting` or `unsigned_allowed`. |
| `requested_for` | string or null | What asked for a package without a signature. |
| `marked_by` | string or null | The admin who set the mark; null while it waits. |
| `marked_at` | string (ISO-8601) | When the mark was set. |

**curl example:**

```bash
curl http://localhost:8086/api/v1/admin/pgp-scopes \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

---

### PUT /api/v1/admin/pgp-scopes/mark

Allow packages without a signature in a scope (`unsigned_allowed`), or expect a signature again (`none`, which removes the mark).

**Authentication:** JWT Bearer token required.
**Permission:** `api_admin_permissions:admin`

**Request Body:**

```json
{
  "scope": "terraform:registry.example.com/example",
  "mark": "unsigned_allowed"
}
```

**Response (204):** No content.

**Response (400):** `scope` is missing or blank, `mark` is neither `unsigned_allowed` nor `none`, or the body is not a JSON object.

**curl example:**

```bash
curl -X PUT http://localhost:8086/api/v1/admin/pgp-scopes/mark \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"scope": "terraform:registry.example.com/example", "mark": "unsigned_allowed"}'
```

---

## 15. Dashboard

Dashboard endpoints provide aggregated statistics for the Pantera UI. Responses are served from a 30-second in-memory cache.

### GET /api/v1/dashboard/stats

Get aggregated system statistics: repository count, artifact count, total storage usage, blocked artifact count, and top repositories by artifact count.

**Authentication:** JWT Bearer token required.

**Response (200):**

```json
{
  "repo_count": 15,
  "artifact_count": 145230,
  "total_storage": 52428800000,
  "blocked_count": 23,
  "top_repos": [
    {
      "name": "maven-central",
      "type": "maven-proxy",
      "artifact_count": 89000,
      "size": 32000000000
    }
  ]
}
```

**curl example:**

```bash
curl http://localhost:8086/api/v1/dashboard/stats \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### GET /api/v1/dashboard/repos-by-type

Get repository count grouped by repository type.

**Authentication:** JWT Bearer token required.

**Response (200):**

```json
{
  "types": {
    "maven-proxy": 3,
    "npm-proxy": 2,
    "docker-proxy": 4,
    "maven": 2,
    "helm": 1
  }
}
```

**curl example:**

```bash
curl http://localhost:8086/api/v1/dashboard/repos-by-type \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

### GET /api/v1/dashboard/requests

Get request rate time series data. Currently returns a placeholder response.

**Authentication:** JWT Bearer token required.

**Query Parameters:**

| Parameter | Type   | Default | Description                  |
|-----------|--------|---------|------------------------------|
| `period`  | string | `24h`   | Time period (e.g., `24h`, `7d`) |

**Response (200):**

```json
{
  "period": "24h",
  "data": []
}
```

**curl example:**

```bash
curl "http://localhost:8086/api/v1/dashboard/requests?period=7d" \
  -H "Authorization: Bearer eyJhbGciOi..."
```

---

## 16. Health and System

These endpoints are served on the **repository port** (default 8080), not the management API port.

### GET /.health

Lightweight health check for NLB/load-balancer probes. No authentication required. Returns 200 immediately with no I/O.

**Port:** 8080
**Authentication:** None required.

**Response (200):**

```json
{
  "status": "ok"
}
```

**curl example:**

```bash
curl http://localhost:8080/.health
```

---

### GET /.version

Get the Pantera application version.

**Port:** 8080
**Authentication:** None required.
**Method:** GET only.

**Response (200):**

```json
[
  { "version": "2.0.0" }
]
```

**curl example:**

```bash
curl http://localhost:8080/.version
```

---

### GET /api/v1/health

Management API health check endpoint (on the API port).

**Port:** 8086
**Authentication:** None required.

**Response (200):**

```json
{
  "status": "ok"
}
```

**curl example:**

```bash
curl http://localhost:8086/api/v1/health
```

---

### GET /metrics/vertx

Prometheus metrics endpoint. Exposes JVM, HTTP, and storage metrics when enabled in the Pantera configuration.

**Port:** 8087 (configurable)
**Authentication:** None required.

**Response (200):** Prometheus text format.

**curl example:**

```bash
curl http://localhost:8087/metrics/vertx
```

---

## 17. Import

The import endpoint is served on the **repository port** (default 8080). It provides a bulk import mechanism for migrating artifacts from external registries into Pantera.

### PUT /.import/:repository/:path

Import an artifact into a repository. Supports idempotent uploads with checksum verification. Imports may target only local/hosted repositories, and published files are immutable (re-importing different bytes for an existing file is refused, whatever the repository's `immutable` setting; identical bytes replay as `200 ALREADY_PRESENT`).

**Port:** 8080
**Method:** PUT or POST
**Authentication:** Repository-level authentication (Basic or Bearer).

**Path Parameters:**

| Parameter    | Description                                   |
|--------------|-----------------------------------------------|
| `repository` | Target repository name                        |
| `path`       | Artifact storage path (e.g., `com/example/lib/1.0/lib-1.0.jar`) |

**Required Headers:**

| Header                        | Description                                     |
|-------------------------------|-------------------------------------------------|
| `X-Pantera-Repo-Type`        | Repository type (e.g., `maven`, `npm`, `pypi`)  |
| `X-Pantera-Idempotency-Key`  | Unique key for idempotent uploads               |

**Optional Headers:**

| Header                        | Description                                      |
|-------------------------------|--------------------------------------------------|
| `X-Pantera-Artifact-Name`    | Logical artifact name. When absent, the name a native publish of the format records is derived from the artifact path (for example `groupId.artifactId` for Maven) |
| `X-Pantera-Artifact-Version` | Artifact version. When absent, derived from the artifact path like the name; `UNKNOWN` when the path carries none |
| `X-Pantera-Artifact-Size`    | Size in bytes (falls back to `Content-Length`)    |
| `X-Pantera-Artifact-Owner`   | Ignored; the owner and audit `user.name` are the authenticated caller |
| `X-Pantera-Artifact-Created` | Created timestamp (milliseconds since epoch)     |
| `X-Pantera-Artifact-Release` | Release timestamp (milliseconds since epoch)     |
| `X-Pantera-Checksum-Sha1`   | Expected SHA-1 checksum                          |
| `X-Pantera-Checksum-Sha256` | Expected SHA-256 checksum                        |
| `X-Pantera-Checksum-Md5`    | Expected MD5 checksum                            |
| `X-Pantera-Checksum-Mode`   | Checksum policy (`COMPUTE` default, `METADATA`, `SKIP`) |
| `X-Pantera-Metadata-Only`   | If `true`, only index metadata without storing bytes |

**Request Body:** Raw artifact binary content.

**Response (201) -- Created:**

```json
{
  "status": "CREATED",
  "message": "Artifact imported successfully",
  "size": 15234,
  "digests": {
    "sha1": "a94a8fe5ccb19ba61c4c0873d391e987982fbbd3",
    "sha256": "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08",
    "md5": "d41d8cd98f00b204e9800998ecf8427e"
  }
}
```

**Response (200) -- Already Present (idempotent replay):**

```json
{
  "status": "ALREADY_PRESENT",
  "message": "Artifact already exists with matching checksum",
  "size": 15234,
  "digests": { ... }
}
```

**Response (409) -- Checksum Mismatch:**

```json
{
  "status": "CHECKSUM_MISMATCH",
  "message": "SHA-256 mismatch: expected abc123... got def456...",
  "size": 15234,
  "digests": { ... }
}
```

**Response (409) -- Already Published (immutable):**

Re-importing *different* bytes for a file that is already stored is refused; identical bytes replay as `200 ALREADY_PRESENT`. Maven `-SNAPSHOT` versions and Composer dev branches stay writable.

```json
{
  "status": "CONFLICT",
  "message": "Import refused: artifact already exists with different content"
}
```

**Response (400) -- Not a Local Repository:**

The target is a proxy or group repository; imports may only target local/hosted repositories.

**Response (400) -- Invalid Metadata:**

```json
{
  "status": "INVALID_METADATA",
  "message": "Missing required header X-Pantera-Repo-Type",
  "size": 0,
  "digests": {}
}
```

**Response (503) -- Retry Later:**

```json
{
  "status": "RETRY_LATER",
  "message": "Import queue is full, retry after 5 seconds",
  "size": 0,
  "digests": {}
}
```

**curl example:**

```bash
curl -X PUT http://localhost:8080/.import/maven-local/com/example/lib/1.0/lib-1.0.jar \
  -H "X-Pantera-Repo-Type: maven" \
  -H "X-Pantera-Idempotency-Key: import-lib-1.0-$(date +%s)" \
  -H "X-Pantera-Artifact-Name: lib" \
  -H "X-Pantera-Artifact-Version: 1.0" \
  -H "X-Pantera-Checksum-Sha256: 9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08" \
  --data-binary @lib-1.0.jar
```

---

## 18. Error Format

All API errors follow a consistent JSON format:

```json
{
  "error": "ERROR_CODE",
  "message": "Human-readable error description",
  "status": 400
}
```

| Field     | Type    | Description                           |
|-----------|---------|---------------------------------------|
| `error`   | string  | Machine-readable error code           |
| `message` | string  | Human-readable description            |
| `status`  | integer | HTTP status code                      |

**Common Error Codes:**

| Code              | HTTP Status | Description                          |
|-------------------|-------------|--------------------------------------|
| `BAD_REQUEST`     | 400         | Invalid request body or parameters   |
| `UNAUTHORIZED`    | 401         | Missing or invalid credentials       |
| `FORBIDDEN`       | 403         | Insufficient permissions             |
| `PASSWORD_CHANGE_REQUIRED` | 403 | The user must change the password first; see [Authentication](#1-authentication) |
| `NOT_FOUND`       | 404         | Resource not found                   |
| `CONFLICT`        | 409         | Resource conflict (e.g., dependency) |
| `INTERNAL_ERROR`  | 500         | Server-side error                    |
| `NOT_IMPLEMENTED` | 501         | Feature not available                |
| `UNAVAILABLE`     | 503         | Dependency unavailable (e.g., no DB) |

A `500` caused by an exception answers `message: "Internal server error"`; the exception is logged (`event.action: api_request`, with `error.*` and the request's `trace.id`), never returned.

---

## 19. Pagination

All list endpoints use a consistent pagination format:

```json
{
  "items": [ ... ],
  "page": 0,
  "size": 20,
  "total": 150,
  "hasMore": true
}
```

| Field     | Type    | Description                                    |
|-----------|---------|------------------------------------------------|
| `items`   | array   | Array of result objects for the current page    |
| `page`    | integer | Current zero-based page number                  |
| `size`    | integer | Requested page size                             |
| `total`   | integer | Total number of items across all pages          |
| `hasMore` | boolean | Whether more pages exist after the current one  |

Default page size is 20. Maximum page size is 100. Requesting a page beyond the total returns an empty `items` array with `hasMore: false`.

---

## 20. Admin: Cache Tools

Diagnostics and invalidation for the negative (404) cache, plus the request
troubleshooter. All endpoints are admin only (`api_admin_permissions:admin`), and
every response names the answering `node`. With Valkey configured the
negative cache is cluster-wide: listings, probes and invalidations read and
write the shared L2 tier (cursor `SCAN` of `negative2:*`, bounded at 100,000
keys) merged with the answering node's L1, and peers drop their L1 entries
over pub/sub. Without Valkey everything is the answering node's L1
(`"source": "L1-only"`). Mutations are audit-logged (`CACHE_CLEAR`).

A negative-cache key is `{scope, repoType, artifactName, artifactVersion}`:
the repository that cached the 404, its type, and the artifact as that
producer names it -- group repositories use the dotted/normalised
artifact name, proxies the URL form (`com/example/lib`). The version is
`<version>/<file>` for both: a 404 is remembered per file, never for a
version as a whole (proxies used the bare version up to 2.2.11; such
entries are no longer consulted and expire with their TTL). An empty
`artifactVersion` is a metadata (version-less) key.

### GET /api/v1/admin/neg-cache

Paginated entries.

**Query Parameters:** `q` (case-insensitive substring over artifact name,
version and scope; `com.example:lib` also finds `com/example/lib`), `scope`
and `repoType` (exact), `page` (default 0), `pageSize` (default 20, max 100).

**Response (200):**

```json
{
  "items": [
    {
      "key": {"scope": "npm_group", "repoType": "npm-group", "artifactName": "lodash", "artifactVersion": "4.17.21/lodash-4.17.21.tgz"},
      "tiers": ["L1", "L2"],
      "tier": "L1",
      "ttlRemainingMs": 86012345
    }
  ],
  "page": 0, "size": 20, "pageSize": 20, "total": 1, "hasMore": false,
  "source": "L2+L1", "truncated": false, "node": "pantera-1"
}
```

`ttlRemainingMs` is the L2 TTL, `null` for an entry only in this node's L1.
`truncated` is `true` when the L2 scan hit its bound.

### GET /api/v1/admin/neg-cache/probe

Presence of every negative-cache key a request could be shadowed by. Forms:

| Parameters | Keys probed |
|------------|-------------|
| `url` = full client URL (host, optional global prefix and `api/` segment) or `/<repo>/<path>` | every key the serving path derives for it: the group resolver's key for each group on the walk and each leaf repository's proxy key |
| `key` = flat key `scope:repoType:artifactName:version` (`:` inside a field URL-encoded as `%3A`) | that key |
| `scope`, `repoType`, `artifactName`, optional `version` | that key |

An unknown repository in `url` answers 404; none of the forms answers 400.

**Response (200):**

```json
{
  "keys": [
    {"key": {"scope": "npm_group", "repoType": "npm-group", "artifactName": "lodash", "artifactVersion": "4.17.21/lodash-4.17.21.tgz"}, "flat": "npm_group:npm-group:lodash:4.17.21/lodash-4.17.21.tgz", "producer": "group", "l1": false, "l2": true, "ttlRemainingMs": 86000000},
    {"key": {"scope": "npm_proxy", "repoType": "npm-proxy", "artifactName": "lodash", "artifactVersion": "4.17.21"}, "flat": "npm_proxy:npm-proxy:lodash:4.17.21", "producer": "proxy", "l1": false, "l2": false, "ttlRemainingMs": null}
  ],
  "shadowed": true,
  "present": true,
  "repo": "npm_group", "repoType": "npm-group", "path": "/lodash/-/lodash-4.17.21.tgz",
  "node": "pantera-1"
}
```

The single-key forms also return `tiers` (`["L1","L2"]` subset).

### POST /api/v1/admin/neg-cache/invalidate

Invalidate one key on every node. Counts are honest: `l1` is what this node
removed, `l2` the Valkey `DEL` reply.

**Request Body:** `{"scope": "npm_group", "repoType": "npm-group", "artifactName": "lodash", "version": "4.17.21/lodash-4.17.21.tgz"}` -- `version` `""` (or omitted) is the metadata key; `scope`, `repoType`, `artifactName` are required.

**Response (200):**

```json
{"l1": 0, "l2": 1, "node": "pantera-1", "invalidated": {"l1": 0, "l2": 1}}
```

### POST /api/v1/admin/neg-cache/invalidate-package

Invalidate every entry of a package -- under any producer's spelling, in
every scope, in both tiers, on every node.

**Request Body:** `{"artifactName": "com.example:lib", "repoType": "maven"}` -- `repoType` (a family or a repository type) is optional and restricts the match to that format.

**Response (200):** same shape as `invalidate`.

### POST /api/v1/admin/neg-cache/invalidate-pattern

Invalidate by pattern across L2 and every node. Each of `scope`, `repoType`,
`artifactName`, `version` is optional: absent matches everything, a value
with `*` is a glob, anything else is exact. Rate-limited to 10 requests per
minute per admin (429 beyond).

**Request Body:** `{"scope": "npm_group", "artifactName": "@types/*"}`

**Response (200):** same shape as `invalidate`.

### GET /api/v1/admin/neg-cache/stats

**Response (200):**

```json
{
  "enabled": true, "l1Size": 1204, "l2Size": 5310, "l2SizeTruncated": false,
  "hitCount": 91231, "missCount": 1201, "hitRate": 0.987,
  "evictionCount": 0, "requestCount": 92432, "source": "L2+L1", "node": "pantera-1"
}
```

`l1Size` and the counters are the answering node's; `l2Size` counts the
shared L2 (`null` without Valkey). `hitRate` is a 0-1 fraction.

### GET /api/v1/admin/troubleshoot

Explain why a repository request fails or serves stale content. The request
is replayed once, in-process, through the addressed repository's slice with
the caller's credentials (it answers what an authorized admin client would
get). The replay is traced: every repository on its way records what it
answered and why. Then each layer is checked.

A proxy on the way that does not hold the file asks its upstream but
stores nothing (2.2.15): no file, no metadata document, no search-index
row, and no background refresh is started. A Maven or Gradle proxy answers
`200` with a short text in place of the file; a proxy of another format
(npm, PyPI, Go, Composer, Docker, file) hands on what the upstream sent.

**Query Parameters:** `url` (required) -- a full client URL (host, optional
global prefix and `api/` segment) or a repository-relative path such as
`/npm_group/lodash`, `/pypi_group/simple/requests/`,
`/go_proxy/github.com/foo/bar/@v/list`,
`/maven_group/com/example/lib/maven-metadata.xml` or
`/php_proxy/p2/vendor/pkg.json`.

**Response (200):**

```json
{
  "url": "/maven_group/com/acme/lib/1.0/lib-1.0.pom",
  "node": "pantera-1",
  "repo": {"name": "maven_group", "type": "maven-group", "mode": "group", "members": ["maven", "maven_proxy"]},
  "parsed": {"package": "com.acme:lib", "version": "1.0", "kind": "artifact", "path": "/com/acme/lib/1.0/lib-1.0.pom"},
  "request": {"status": 404, "reason": "upstream_status_404", "headers": {"content-length": "0"}, "bodySnippet": "", "bodyBytes": 0},
  "verdict": {
    "status": "problem",
    "summary": "HTTP 404: none of the repositories asked has this file. Nothing is cached wrongly and nothing failed.",
    "advice": "Nothing is wrong in Pantera. Check the coordinates, and whether the artifact is published in a repository this one does not include."
  },
  "trace": [
    {"repository": "maven", "type": "maven", "mode": "local", "status": 404, "reason": "not_found", "explanation": "does not have this path", "durationMs": 3},
    {"repository": "maven_proxy", "type": "maven-proxy", "mode": "proxy", "status": 404, "reason": "upstream_status_404", "explanation": "its upstream answered 404: the upstream does not have this file", "durationMs": 350, "upstreams": ["https://repo1.maven.org/maven2"]},
    {"repository": "maven_group", "type": "maven-group", "mode": "group", "status": 404, "reason": "upstream_status_404", "explanation": "no member has this file", "durationMs": 356}
  ],
  "checks": [
    {"id": "repository", "layer": "repository", "status": "ok", "message": "Repository maven_group exists (maven-group, group)"},
    {"id": "request", "layer": "repository", "status": "problem", "message": "Request answers 404: maven_group: no member has this file"},
    {"id": "group-walk", "layer": "group", "status": "problem", "message": "Members asked: maven: 404 (does not have this path) → maven_proxy: 404 (its upstream answered 404: the upstream does not have this file) — no member served this path", "members": [{"name": "maven", "status": 404, "reason": "not_found", "explanation": "does not have this path"}, {"name": "maven_proxy", "status": 404, "reason": "upstream_status_404", "explanation": "its upstream answered 404: the upstream does not have this file"}]},
    {"id": "negative-cache", "layer": "negative-cache", "status": "ok", "message": "No cached 404 shadowed this request (3 key(s) checked before the replay; what the replay itself cached was removed again)"},
    {"id": "cooldown", "layer": "cooldown", "status": "ok", "message": "Cooldown state of 1.0: none"},
    {"id": "upstream-breaker:maven_proxy:https://repo1.maven.org:443", "layer": "upstream", "status": "ok", "message": "Upstream breaker https://repo1.maven.org:443 is closed"}
  ]
}
```

`verdict` is the conclusion in one sentence: `status` (`ok`, `problem`, or
`info` for an answer that is Pantera doing what it was told, such as a
cooldown block or a refused account), `summary` and `advice` (may be empty).

`trace` has one entry per repository, in the order they answered: the
members a group asked, then the addressed repository. `status` is 0 when
the repository failed without an answer; `reason` is the `event.reason`
token of that answer's access record (absent for a 2xx, see
[Logging](admin-guide/logging.md#why-a-request-was-not-answered-2xx));
`explanation` says it in words; `upstreams` are the remote URLs of a proxy.
A group that answered by itself (from its negative cache) has no member
entries.

The negative cache is read before the replay. A `negative-cache:<scope>`
problem is an entry that was there before; what the replay itself cached
is removed again and not reported.

`checks[].status` is `ok`, `problem` or `info`; `layer` is one of
`repository`, `group`, `negative-cache`, `cooldown`, `metadata`, `upstream`.
A problem may carry a `fix` -- a relative API call (`action`, `endpoint`,
`body`) the UI runs as-is: `invalidate` (negative cache key), `unblock`
(`/api/v1/repositories/<repo>/cooldown/unblock`) or `refresh-package`.
When no configured repository is addressed, `repo`, `parsed` and `request`
are `null` and the only check is a `repository` problem. A missing `url`
answers 400.

**curl example:**

```bash
curl -G http://localhost:8086/api/v1/admin/troubleshoot \
  --data-urlencode "url=https://pantera.example.com/api/npm_group/lodash/-/lodash-4.17.21.tgz" \
  -H "Authorization: Bearer eyJhbGciOi..."
```
