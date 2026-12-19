# Authentication

> **Guide:** Admin Guide | **Section:** Authentication

Pantera supports multiple authentication providers that can be combined in a priority chain. This page covers the configuration and operation of each provider.

---

## ⚠ Bootstrap Administrator (Fresh Install)

On a database-backed start where no `admin` user and no holder of the `admin` role yet exists, Pantera bootstraps a single administrator so you can log in and complete setup:

| Field | Value |
|---|---|
| **Username** | `admin` |
| **Password** | From `PANTERA_BOOTSTRAP_ADMIN_PASSWORD` if set; otherwise a random password written to `<pantera.home>/bootstrap-admin-password` (default `/var/pantera/bootstrap-admin-password`, mode 0600). Never a fixed default. |
| **Role** | `admin` (all permissions) |
| **Must change password** | `true` |

**Until the password is changed the server refuses every other API call** ([what it answers](#what-the-api-answers-until-the-password-is-changed)) and the UI redirects to a forced-password-change page. The complexity rules (enforced server-side in `PasswordPolicy.java` and mirrored in the UI) are:

- At least **12 characters**
- At least one **uppercase** letter
- At least one **lowercase** letter
- At least one **digit**
- At least one **special character** (`!@#$%^&*()-_=+[]{};:,.<>?/|~` etc.)
- **Not** equal to the username
- **Not** in the well-known weak-password list (`password`, `admin`, `changeme`, ...)

When `PANTERA_BOOTSTRAP_ADMIN_PASSWORD` is set (non-blank) that value is used. Otherwise Pantera generates a random password and writes it to an owner-only file `<pantera.home>/bootstrap-admin-password` (default `/var/pantera/bootstrap-admin-password`, mode 0600); the startup log records only that file's path, at WARN level — never the password. Read it, sign in, change the password, then delete the file. With the bundled docker-compose stack: `docker cp pantera:/var/pantera/bootstrap-admin-password - | tar -xO` (the image has no shell or `cat`).

The same rules apply to every local password: self-service changes, an admin resetting a user's password, and the initial password in the **Create User** dialog. The UI shows the checklist while you type and displays the server's rejection message if a password (or a role you are not allowed to grant) is refused.

⚠ **Change this password immediately.** The bootstrap only runs when no `admin` user and no other holder of the `admin` role exists, so it will not overwrite an existing admin account.

### What the API answers until the password is changed

While the `must_change_password` flag of a user is set (the bootstrap administrator until its first change; an operator can set it in the `users` table), the server refuses every `/api/v1/*` request made with a token of that user, a UI session and an API token alike (v2.2.21+):

```json
{"error": "PASSWORD_CHANGE_REQUIRED", "message": "Change your password before using the API", "status": 403}
```

Only these pass:

| Request | Why |
|---|---|
| `GET /api/v1/auth/me` | The UI learns that the password must be changed (`must_change_password: true`). |
| `POST /api/v1/auth/refresh` | The session lasts while the user picks a password. |
| `POST /api/v1/users/<own name>/password` | The change itself, with the current password. The password of another user stays refused. |

The routes that take no token (sign-in, the provider list, SSO, `GET /api/v1/health`, the signed artifact download) are not affected, and neither are repository requests: the flag gates the management API only.

The change clears the flag and, as every password change does, revokes every token of the user: sign in again with the new password and make new API tokens. On the node that made the change the next request passes at once; the other nodes of a cluster drop the flag when the Valkey invalidation reaches them. Otherwise a node keeps the flag it read: once that is 10 seconds old, the user's next request starts a new read and still gets the old answer, and so does any request that arrives while the read runs. So a flag set in the database by hand is in force on every node about 10 seconds later, once that user has made one more request.

When the flag cannot be read (the database fails), the request is let through and a `WARN` record (`event.action: password_change_check`) names the user. A node keeps refusing a user it read as flagged for as long as it holds that answer; after 10 minutes without a request from that user, a restart or an eviction it holds none, and a database error then lets that user through too, with the same `WARN`. A server without a database has no flag and refuses nothing for it. Users of the `env` provider without a row in the database are never flagged, and SSO sign-in creates users without the flag. See [Logging](logging.md#management-api-refusals-for-a-password-change) for the records.

---

## Protected Providers

Two provider types are **protected** and cannot be disabled or deleted via the UI or API:

- **`local`** — username/password authentication against the `users` table. Required for fallback access if SSO breaks.
- **`jwt-password`** — API token authentication. Required for the REST API and client-tool integrations.

The UI disables the toggle and delete buttons for these providers with an explanatory tooltip. The backend also refuses the operations with HTTP 400:

```
{"code": 400, "message": "Cannot disable the 'local' provider — it is required for fallback access."}
```

Both providers are auto-created on a fresh install if they don't already exist, so every Pantera instance always has a working fallback.

---

## Provider Evaluation Order

Pantera evaluates authentication providers in the order listed in `meta.credentials`. The first provider that recognizes the credentials authenticates the request. If no provider matches, the request is rejected with HTTP 401.

```yaml
meta:
  credentials:
    - type: keycloak       # Checked first
    - type: jwt-password   # Checked second
    - type: okta           # Checked third
    - type: env            # Checked fourth
    - type: local          # Checked last
```

Recommended ordering for production:

1. **SSO providers** (keycloak, okta) -- Handle interactive users first.
2. **jwt-password** -- Handle programmatic clients using JWT tokens as passwords.
3. **env** -- One user name and password from the environment. It grants no permissions itself: see [Environment Variables Provider](#environment-variables-provider-type-env).
4. **local** -- The user files, without a database. With a database, its users are checked before this list and a `local` entry is skipped.

### API keys are checked apart from passwords

A credential that has the form of an API key is checked by the `jwt-password` provider only, wherever that provider stands in the list. The form is that of a JWT: three parts separated by dots, the first one starting with `eyJ`.

- A key that is expired, revoked or signed by another installation is answered with `401`. It is never passed to another provider, so Keycloak, Okta and the directory behind them never see it as a wrong password.
- Without a `jwt-password` entry, a credential of that form is rejected.
- Every other credential is a password: it is checked by the remaining providers in the listed order, and never by `jwt-password`.

This holds for repository requests (the password of HTTP Basic authentication) and for the sign-in form. Before 2.2.15 a rejected key went on to the providers listed after `jwt-password`, and with an Okta or Keycloak provider every repeat of the request was a failed login for that user at the identity provider.

### Which credentials reach an identity provider

The `keycloak`, `okta` and `github` providers send the credential to a service outside Pantera. Every wrong one is a failed login of that user there, and at the directory behind it. This is what reaches them:

| Credential | Reaches an identity provider? |
|------------|-------------------------------|
| A password, for a user name the provider's `user-domains` match | Yes, once per login. A login the credential cache still remembers after a success is not sent again. |
| A password during a login delay, or for a locked user | No. See [Failed Logins](failed-logins.md). |
| A credential with the form of an API key, valid or not | No. |
| A Bearer token | No. |
| A password of a local user who has a password in Pantera | No: the local check decides, also when it fails. |
| A password, where the provider's **Password sign-in** setting does not allow it | No. See below. |

### Password sign-in: where a provider takes passwords

An administrator decides for each of these providers where it checks a user name and password (v2.2.15+): **Settings → Auth Providers**, **Password sign-in** on the provider's card, or `PUT /api/v1/admin/password-sign-in-settings`.

| Mode | Setting value | The provider checks a password |
|------|---------------|--------------------------------|
| Sign-in form and repositories | `all` (default) | on the sign-in form, on `POST /api/v1/auth/token`, and with repository requests (`mvn`, `npm`, `docker login`, `curl -u`). |
| Sign-in form only | `form` | on the sign-in form and `POST /api/v1/auth/token`. A repository request with a directory password is answered `401` and the provider is not asked; clients use an API key. |
| Off | `off` | nowhere. |

The setting applies to the next login on every node, without a restart. It does not touch the provider's sign-in button (the browser redirect), which sends no password through Pantera, and not API keys.

What to expect:

- A login the provider would have accepted, where the setting keeps it from the provider, is a failed login like any other: it is counted for the [login delay and the account lock](failed-logins.md). A build tool that keeps sending a directory password after a change to `form` locks its user after the configured number of failures. Hand out API keys first.
- A login accepted on the sign-in form is not handed to a repository request, and a login remembered under one mode is not served under another.
- With `form`, a second factor still works: only the sign-in form can ask for one.
- Each skipped check is a `DEBUG` record `password_sign_in_skipped`; a change of the setting is an `INFO` record `password_sign_in_settings_update` that names the new value.

`pantera_auth_provider_checks_total` counts every check that is sent by `provider` and `outcome` (`accepted`, `rejected`, `refused`, `unavailable`), and the **Pantera - Sign-in** dashboard charts it. Watch `rejected` after an upgrade or a configuration change: before 2.2.15 nothing showed that Pantera had started to send credentials to an identity provider.

---

## Environment Variables Provider (type: env)

The simplest provider. Reads one user name and password from environment variables (`PANTERA_USER_NAME` / `PANTERA_USER_PASS`). It only signs that user in, with the auth context `env`: it grants no permissions of its own. What the user may do comes from the policy, as for any other user, and that depends on whether Pantera has a database. It is separate from the database bootstrap administrator (user `admin`, whose initial password comes from `PANTERA_BOOTSTRAP_ADMIN_PASSWORD`).

```yaml
credentials:
  - type: env
```

| Environment Variable | Description |
|---------------------|-------------|
| `PANTERA_USER_NAME` | User name |
| `PANTERA_USER_PASS` | Password |

It has no additional configuration keys.

### The env user with a database

With `artifacts_database` set, the database is the policy, whatever `meta.policy` says:

- **The env user signs in only as a database user.** With no enabled user of that name in the database (the default), the env sign-in is refused exactly as for a disabled user: the sign-in form and `POST /api/v1/auth/token` answer `401` without a token, and repository requests are answered `401`. Pantera logs one `WARN` per refused sign-in (`event.action: login`, "the env user has no database user"; the password is not logged) that says how to create the user (v2.2.21+; before, the sign-in succeeded and the token was then refused on every API call).
- **To allow it, and give it permissions**, create a database user of the same name **without a password** and give it roles. The UI's **Create User** dialog asks for a password, so an administrator uses the API:

  ```bash
  curl -X PUT http://pantera-host:8086/api/v1/users/<PANTERA_USER_NAME> \
    -H "Authorization: Bearer $TOKEN" \
    -H "Content-Type: application/json" \
    -d '{"type": "plain", "roles": ["admin"]}'
  ```

  The env user then has the roles of that user, on repositories, in the API and in the UI. Disabling that user stops the env sign-in.
- **Do not give that user a password**, and do not set `PANTERA_USER_NAME` to the name of a user who has one (the bootstrap user `admin`, for one). A database user with a password owns its name: the env password is then refused (`event.action: provider_reject_authoritative`), and only the database password signs in.

### The env user without a database

Without a database, `meta.policy` decides:

- **`policy: type: local`**: the user has what its file `users/<PANTERA_USER_NAME>.yaml` in the policy storage grants (`permissions` and `roles`), plus the role `default/env` (the file `roles/default/env.yaml`), which every sign-in through this provider gets. The user file needs no password for this provider. With neither file the user has no permissions (`403` on repositories and in the API), and Pantera logs an `ERROR` for each missing file. To give it every permission:

  ```yaml
  # roles/default/env.yaml in the policy storage
  permissions:
    all_permission: {}
  ```

- **No `meta.policy` section**: every request is denied, also those of this user.

---

## Pantera Native Users (type: local)

Native user management stored in YAML files under the policy storage path, or in the PostgreSQL database when configured.

```yaml
credentials:
  - type: local
```

With a database, the users of the database sign in whatever this list says, and a `local` entry is skipped: the files under `users/` are imported into the database once. A type that no provider registers, such as `pantera`, is not loaded: an `ERROR` (`event.action: auth_init`) names it at the start.

Users are managed via:

- **YAML files** -- Stored in `users/` under the policy storage path. See [Authorization](authorization.md) for the file format.
- **REST API** -- Create, update, and delete users programmatically. See the [REST API Reference](../rest-api-reference.md#5-user-management).
- **Management UI** -- User management interface at port 8090.

---

## Keycloak OIDC (type: keycloak)

Enterprise SSO via Keycloak. Users are provisioned automatically on first login.

```yaml
credentials:
  - type: keycloak
    url: "http://keycloak:8080"
    realm: pantera
    client-id: pantera
    client-password: ${KEYCLOAK_CLIENT_SECRET}
    user-domains:
      - "local"
```

### Configuration Keys

| Key | Type | Required | Default | Description |
|-----|------|----------|---------|-------------|
| `url` | string | Yes | -- | Keycloak server base URL |
| `realm` | string | Yes | -- | Keycloak realm name |
| `client-id` | string | Yes | -- | OIDC client identifier |
| `client-password` | string | Yes | -- | OIDC client secret (supports `${ENV_VAR}`) |
| `user-domains` | list | No | -- | Accepted email domain suffixes for user matching |

### Keycloak Setup Steps

1. Create a realm named `pantera` in the Keycloak admin console.
2. Create a client with ID `pantera`, set the access type to "confidential".
3. Set the client secret and copy it to `KEYCLOAK_CLIENT_SECRET`.
4. Configure valid redirect URIs to include the Pantera UI callback URL.
5. Create users or connect to your LDAP/AD directory.

### User Domain Matching

The `user-domains` list controls which Keycloak users are accepted. When set, the user's email domain must match one of the listed suffixes. For example, with `user-domains: ["local"]`, only emails ending in `@local` are accepted.

---

## Okta OIDC with MFA (type: okta)

Okta integration with group-to-role mapping and multi-factor authentication support.

```yaml
credentials:
  - type: okta
    issuer: ${OKTA_ISSUER}
    client-id: ${OKTA_CLIENT_ID}
    client-secret: ${OKTA_CLIENT_SECRET}
    redirect-uri: ${OKTA_REDIRECT_URI}
    scope: "openid email profile groups"
    groups-claim: "groups"
    group-roles:
      - pantera_readers: "reader"
      - pantera_admins: "admin"
    user-domains:
      - "@auto1.local"
```

### Configuration Keys

| Key | Type | Required | Default | Description |
|-----|------|----------|---------|-------------|
| `issuer` | string | Yes | -- | Okta issuer URL (e.g., `https://your-org.okta.com`) |
| `client-id` | string | Yes | -- | OIDC client identifier |
| `client-secret` | string | Yes | -- | OIDC client secret |
| `redirect-uri` | string | Yes | -- | OAuth2 redirect URI |
| `scope` | string | No | `openid email profile groups` | Space-separated OIDC scopes |
| `groups-claim` | string | No | `groups` | JWT claim containing group membership |
| `group-roles` | list of maps | No | -- | Maps Okta groups to Pantera roles |
| `user-domains` | list | No | -- | Accepted email domain suffixes |
| `authn-url` | string | No | auto | Override authentication endpoint URL |
| `authorize-url` | string | No | auto | Override authorization endpoint URL |
| `token-url` | string | No | auto | Override token endpoint URL |

### Group-to-Role Mapping

The `group-roles` list maps Okta group names to Pantera role names. When a user authenticates via Okta, their group memberships are read from the `groups` claim in the id_token. Each matching group assigns the corresponding Pantera role.

```yaml
group-roles:
  - pantera_readers: "reader"      # Okta group -> Pantera role
  - pantera_developers: "deployer"
  - pantera_admins: "admin"
```

### User Provisioning for Username/Password Logins

A user who authenticates with an Okta username and password (basic auth from a client, or the login form) is created or updated in Pantera on each successful login, in the place authorization reads users from:

| Deployment | Users are written to |
|------------|----------------------|
| Database configured (`meta.artifacts_database`) | the `users` and `user_roles` tables, with `auth_provider = okta` for a new user |
| No database | the YAML policy storage (`meta.policy.storage`), as `users/<name>.yml` |

Both behave the same:

- Roles mapped from the user's Okta groups by `group-roles` are **added** to the roles the user already has. A group without a mapping gives no role. Roles are never removed by a login.
- The email is updated.
- The enabled state of an existing user is never changed: a user disabled in Pantera stays disabled.
- The provider of an existing user is never changed.

With a database, a mapped role must already exist in Pantera (roles are not created by a login; an unknown role is skipped with a WARN), and a role added to an existing user takes effect when that user's cached permissions expire.

No YAML policy storage is needed when a database is configured. With neither, the provider cannot be loaded.

### A Provider That Cannot Be Loaded

A provider listed under `meta.credentials` that cannot be built at startup (missing key, unresolved environment variable, no place to provision users) is left out of the authentication chain until the next start, and every login that relies on it is rejected. Startup logs one ERROR for it:

```
event.category=authentication event.action=auth_init event.outcome=failure event.provider=<type>
message: Auth provider '<type>' is configured but could not be loaded: <reason>. It is DISABLED until the next start ...
```

Fix the entry (or the environment variables it refers to) and restart.

### MFA Authentication

When Okta MFA is enabled, pass the MFA code in the login request:

```bash
curl -X POST http://pantera-host:8086/api/v1/auth/token \
  -H "Content-Type: application/json" \
  -d '{"name":"user@auto1.local","pass":"password","mfa_code":"123456"}'
```

The `mfa_code` field is only required when the Okta organization enforces MFA. If MFA is not configured, omit the field.

Without `mfa_code`, a sign-in through this endpoint (the sign-in form uses it) starts an Okta Verify push and waits up to 30 seconds for the person to approve it.

**A repository login never starts a push and never sends a code** (v2.2.15+). When a build tool sends a directory password as its HTTP Basic password and Okta asks for a second factor, Pantera refuses the login with `401`, verifies no factor, and records `event.reason: mfa_required` in the application log and on the access record of the request. Before 2.2.15 every such request sent a push to the user's phone and held a sign-in thread for up to 30 seconds. Users whose Okta policy asks for a second factor on this path have to use an API key for build tools.

### Okta Setup Steps

1. Create an OIDC application in the Okta admin console (Web Application type).
2. Set the sign-in redirect URI to your Pantera UI callback URL.
3. Enable the `groups` scope and add a `groups` claim to the id_token.
4. Create Okta groups (e.g., `pantera_readers`, `pantera_admins`) and assign users.
5. Copy the client ID, client secret, and issuer URL to your Pantera environment.

### Sign-in from the Okta Dashboard

A user who opens Pantera from the Okta dashboard is signed in without a further click (v2.2.13+).

In the Okta application, under **General**, edit the **Login** settings:

1. Set **Login initiated by** to *Either Okta or App* and display the application icon to users.
2. Set **Login flow** to *Redirect to app to initiate login (OIDC Compliant)*.
3. Set **Initiate login URI** to the address of the Pantera UI, for example `https://pantera-ui.example.com/`.

With the Okta Terraform provider these are `login_mode = "SPEC"`, `login_uri`, `hide_web = false` and `hide_ios = false` on `okta_app_oauth`.

Okta opens that address with an `iss` parameter that names its issuer. The UI then starts the sign-in the **Continue with okta** button starts, and the user arrives signed in. Details:

- The sign-in starts only when the configured Okta provider is the issuer named: its authorize URL has the same scheme, host and port as `iss`. With any other value the sign-in page is shown and waits for a click.
- A user who already has a Pantera session in that browser gets the UI at once.
- The flow is the authorization code flow Pantera always uses, with its own `state` and `nonce`. No implicit grant is needed, and nothing changes on the server.

---

## JWT-as-Password (type: jwt-password)

Allows clients to use a JWT token (obtained via the API) as the password in HTTP Basic Authentication. This is the recommended authentication mode for all non-interactive clients (Maven, npm, pip, Docker, Helm, Go, etc.).

```yaml
credentials:
  - type: jwt-password
```

No additional configuration keys are required. The JWT signature is verified locally using the RS256 public key, making this the highest-performance auth method -- no database queries or external IdP calls are needed for access tokens.

### How It Works

1. A user (or CI pipeline) obtains an access token via `POST /api/v1/auth/token` or a long-lived API token via `POST /api/v1/auth/token/generate`.
2. The token is used as the password in the client's Basic Auth configuration.
3. Pantera verifies the RS256 JWT signature and expiry locally (no DB hit for access tokens).

### Client Configuration Examples

**Maven (settings.xml):**

```xml
<server>
  <id>pantera</id>
  <username>user@example.com</username>
  <password>eyJhbGciOiJSUzI1NiIs...</password>
</server>
```

**npm (.npmrc):**

```ini
//pantera-host:8080/:_authToken=eyJhbGciOiJSUzI1NiIs...
```

**Docker:**

```bash
docker login pantera-host:8080 -u user@example.com -p eyJhbGciOiJSUzI1NiIs...
```

**pip (pip.conf):**

```ini
[global]
index-url = http://user:eyJhbGciOiJSUzI1NiIs...@pantera-host:8080/pypi-proxy/simple
```

---

## JWT Token Configuration

Pantera uses RS256 asymmetric signing. The private key signs tokens; the public key verifies them. Both keys are loaded from PEM files at startup.

> **Breaking change (v2.1.0+):** The `meta.jwt.secret` (HS256) field is no longer supported. Pantera will refuse to start if `secret` is present. Generate an RSA key pair and update your configuration.

### Key Pair Generation

```bash
# Generate a 2048-bit RSA private key
openssl genrsa -out /etc/pantera/jwt-private.pem 2048

# Derive the public key
openssl rsa -in /etc/pantera/jwt-private.pem -pubout -out /etc/pantera/jwt-public.pem

# Restrict permissions (private key must not be world-readable)
chmod 600 /etc/pantera/jwt-private.pem
chmod 644 /etc/pantera/jwt-public.pem
```

### pantera.yml Configuration

```yaml
meta:
  jwt:
    private-key-path: ${JWT_PRIVATE_KEY_PATH}   # Path to PEM private key file
    public-key-path: ${JWT_PUBLIC_KEY_PATH}      # Path to PEM public key file
    access-token-expiry-seconds: 3600            # Access token TTL (default: 1 hour)
    refresh-token-expiry-seconds: 604800         # Refresh token TTL (default: 7 days)
```

| Key | Type | Required | Default | Description |
|-----|------|----------|---------|-------------|
| `private-key-path` | string | Yes | -- | Path to RSA private key PEM file. Supports `${ENV_VAR}`. |
| `public-key-path` | string | Yes | -- | Path to RSA public key PEM file. Supports `${ENV_VAR}`. |
| `access-token-expiry-seconds` | int | No | `3600` | Access token lifetime (1 hour default) |
| `refresh-token-expiry-seconds` | int | No | `604800` | Refresh token lifetime (7 days default) |

The same key pair also signs the Hex registry (clients pin its public key from `<hex-repo-url>/public_key`), the short-lived conda upload URLs, and the Conan upload URLs. Rotating the key pair invalidates every issued token and makes existing `mix hex.repo add --public-key` registrations fail signature checks until clients fetch the new key and re-add the repository.

### Token Architecture

Pantera issues three types of tokens:

| Token Type | TTL | Stored in DB | Use Case |
|-----------|-----|-------------|----------|
| **access** | 1 hour (configurable) | No | All API and proxy requests |
| **refresh** | 7 days (configurable) | Yes | Obtain new access tokens |
| **api** | User-chosen (or permanent) | Yes | CI/CD pipelines, build tools |

Access tokens are verified entirely from the JWT signature -- no DB query. Refresh and API tokens are also checked against the `user_tokens` table.

### Login Response Format

`POST /api/v1/auth/token` now returns both an access token and a refresh token:

```json
{
  "token": "eyJhbGciOiJSUzI1NiIs...",
  "refresh_token": "eyJhbGciOiJSUzI1NiIs...",
  "expires_in": 3600
}
```

### Token Refresh

Exchange a refresh token for a new access token:

```bash
curl -X POST http://pantera-host:8086/api/v1/auth/refresh \
  -H "Authorization: Bearer $REFRESH_TOKEN"
```

### Generating API Tokens

For CI/CD and automated tools, generate a long-lived API token:

```bash
curl -X POST http://pantera-host:8086/api/v1/auth/token/generate \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"label":"CI Pipeline Token","expiry_days":90}'
```

Set `expiry_days` to `0` for a non-expiring token (requires the admin to allow permanent tokens in the auth settings).

### Token Management

| Action | API Endpoint |
|--------|-------------|
| Login | `POST /api/v1/auth/token` |
| Refresh access token | `POST /api/v1/auth/refresh` |
| Generate API token | `POST /api/v1/auth/token/generate` |
| List tokens | `GET /api/v1/auth/tokens` |
| Revoke token | `DELETE /api/v1/auth/tokens/:tokenId` |

See the [REST API Reference](../rest-api-reference.md#3-api-token-management) for full details.

---

## Auth Settings (Admin)

Administrators can configure token TTLs and permanent token policy without a server restart. Changes take effect immediately and are stored in the database.

### View Auth Settings

```bash
curl http://pantera-host:8086/api/v1/admin/auth-settings \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

Response:

```json
{
  "access_token_expiry_seconds": 3600,
  "refresh_token_expiry_seconds": 604800,
  "api_token_max_expiry_days": 90,
  "allow_permanent_tokens": false
}
```

### Update Auth Settings

```bash
curl -X PUT http://pantera-host:8086/api/v1/admin/auth-settings \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "access_token_expiry_seconds": 1800,
    "refresh_token_expiry_seconds": 86400,
    "api_token_max_expiry_days": 30,
    "allow_permanent_tokens": false
  }'
```

### User Revocation

Immediately invalidate all tokens for a user (access, refresh, and API tokens):

```bash
curl -X POST http://pantera-host:8086/api/v1/admin/revoke-user/jdoe \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

This publishes a revocation event via Valkey pub/sub, propagating to all cluster nodes within milliseconds; the event carries the revocation instant and lifetime, so every node holds the entry for as long as the node that issued it. Nodes without Valkey fall back to polling the database every 5 seconds.

Refresh and API tokens are revoked in the `user_tokens` table. Access tokens (which are not stored in DB) issued before the revocation — compared at millisecond precision — are rejected via the revocation blocklist until they expire naturally; tokens issued afterwards are not affected, so the user can sign in again. To keep a user out, disable the account instead.

Blocklist entries are kept in Valkey (with a TTL) and, when a database is configured, in the `revocation_blocklist` table. A node reloads every live entry from both at startup, so a restart does not forget a revocation.

---

## Authentication Cache

Pantera caches authentication decisions to reduce load on external IdPs and the database:

```yaml
meta:
  caches:
    auth:
      ttl: 5m
      maxSize: 1000
      valkey:
        enabled: true
        l1MaxSize: 1000
        l1Ttl: 5m
        l2MaxSize: 100000
        l2Ttl: 5m
```

The auth cache stores successful authentication results. After a password change or user disable, the cache entry will expire naturally after the TTL, or you can invalidate it by restarting the node or clearing the Valkey L2 cache.

---

## Related Pages

- [Authorization](authorization.md) -- RBAC roles and permissions
- [Configuration](configuration.md) -- Main pantera.yml structure
- [Configuration Reference](../configuration-reference.md#14-metajwt) -- JWT configuration key reference
- [REST API Reference](../rest-api-reference.md#1-authentication) -- Auth API endpoints (including new refresh and admin endpoints)
- [Upgrade Procedures](upgrade-procedures.md) -- Migration steps from HS256 to RS256
