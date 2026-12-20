# Logging

> **Guide:** Admin Guide | **Section:** Logging

Pantera uses Log4j2 with ECS (Elastic Common Schema) JSON layout for structured logging. This format is natively compatible with Elasticsearch, Kibana, Splunk, Datadog, and any JSON log aggregator.

---

## ECS JSON Format

All log entries are emitted as single-line JSON objects. Example:

```json
{
  "@timestamp": "2024-12-01T10:30:00.000Z",
  "log.level": "INFO",
  "message": "AsyncApiVerticle started",
  "service.name": "pantera",
  "service.version": "2.0.0",
  "event.category": "api",
  "event.action": "server_start",
  "event.outcome": "success",
  "url.port": 8086
}
```

### Core Fields (every log entry)

| Field | Description |
|-------|-------------|
| `@timestamp` | ISO-8601 event timestamp |
| `log.level` | Log level: TRACE, DEBUG, INFO, WARN, ERROR, FATAL |
| `log.source` | Index-routing hint: `audit`, `http`, or `application` (added v2.2.0) |
| `message` | Human-readable log message (never raw HTTP request lines) |
| `service.name` | Always `pantera` |
| `service.version` | Pantera version |
| `service.environment` | Deployment environment (development, staging, production) |
| `logger_name` | Fully qualified Java class/logger name |
| `process.thread.name` | Thread name |

> **`log.source` (v2.2.0+):** Every `EcsLogger` emission now carries a `log.source` field with one of three values — `audit` for entries from the `artifact.audit` logger and the admin-operation audit pipeline, `http` for access-log entries from `EcsLoggingSlice`, and `application` for everything else. Shipper pipelines can route on this field directly (e.g. send `audit` to a write-once Elastic data stream, `http` to a high-volume daily-rotated index, `application` to a shorter-retention index) without parsing the logger name. The field is **always present** on emissions from Pantera 2.2.0+; absence on older entries can be treated as `application`.

### Event Fields

| Field | Description | Values |
|-------|-------------|--------|
| `event.category` | Event category (ECS-compliant) | `api`, `authentication`, `configuration`, `database`, `file`, `host`, `iam`, `network`, `package`, `process`, `web` |
| `event.action` | Specific action | `server_start`, `artifact_upload`, `token_validate`, `group_fanout_miss`, `group_lookup_miss`, `sso_callback`, etc. |
| `event.outcome` | Result of the action | `success`, `failure`, `unknown` (ECS-compliant values only) |
| `event.duration` | Duration in milliseconds | Long integer |
| `event.reason` | Human-readable reason for the outcome | Free text |

**Note (v2.1.3+):** Pantera now uses ECS-compliant event.category values per
https://www.elastic.co/docs/reference/ecs/ecs-allowed-values-event-category .
Earlier versions used custom categories (`repository`, `group`, `cache`,
`cooldown`, `pypi`, etc.). If you have existing Kibana saved queries or
dashboards filtering on the old categories, update them using the migration
table below:

| Old category | New ECS category |
|--------------|------------------|
| repository, http, server, group, pypi, npm, maven, docker | web |
| cache, cooldown, search, index, artifact | database |
| storage | file |
| scheduling, metrics, scripting, events | process |
| cluster, system, memory | host |
| user, admin | iam |
| security | authentication |
| factory | configuration |

**Note (v2.1.3+):** `event.duration` is in **milliseconds** (Pantera convention,
deviates from ECS nanoseconds standard). Historical logs may have nanosecond
values — check the timestamp before applying queries. If you have Kibana saved
queries comparing event.duration to nanosecond thresholds (e.g. `> 1000000000`
for 1s), divide by 1_000_000 to convert.

Example slow-request query (>5s):
- Old (nanoseconds): `event.duration > 5000000000`
- New (milliseconds): `event.duration > 5000`

### HTTP Fields (request/response logging)

| Field | Description |
|-------|-------------|
| `http.request.method` | HTTP method (GET, POST, PUT, DELETE) |
| `http.request.headers` | Request headers (sanitized, auth stripped) |
| `http.response.status_code` | Numeric HTTP status code |
| `http.response.body.bytes` | Response body size in bytes |
| `http.response.headers` | Response headers |
| `http.response.mime_type` | Response content type |
| `http.version` | HTTP version (1.1, 2) |

### URL Fields

| Field | Description |
|-------|-------------|
| `url.original` | Full original request URI (path + query) |
| `url.path` | Request path component |
| `url.query` | Query string (if present) |
| `url.domain` | Target hostname |
| `url.port` | Target port |
| `url.full` | Complete URL including scheme |

Credentials carried in a URL are masked as `***REDACTED***` in every URL field, in `file.path`, in `message` / `error.message` / `error.stack_trace`, and in every other string field (such as a `repository.name` parsed from a request path): query parameters such as `token`, `signature` or `api_key`, `user:password@` userinfo, JWTs and JWT fragments anywhere in the text (a raw token split across path segments, such as the payload and signature a conda client moves after the repository name), the token segment of `/-/user/token/<token>` (sent by `npm logout`) and `/-/npm/v1/tokens/token/<key>`, and the conda token segment of `/t/<token>/`.

### User and Auth Fields

| Field | Description |
|-------|-------------|
| `user.name` | Authenticated username |

### Error Fields (present on exceptions)

| Field | Description |
|-------|-------------|
| `error.type` | Exception class name |
| `error.message` | Exception message |
| `error.stack_trace` | Full stack trace |

### Package Fields (artifact operations)

| Field | Description | ECS Standard? |
|-------|-------------|--------------|
| `package.name` | Package/artifact name | Yes |
| `package.version` | Package version | Yes |
| `package.size` | Package size in bytes | Yes |
| `package.path` | Storage path of the artifact | Custom |
| `package.release_date` | Upstream release timestamp (ISO-8601, omitted if unavailable) | Custom |
| `package.age` | Age of the package for cooldown evaluation | Custom |
| `package.checksum` | SHA-256 digest of the artifact | Custom |
| `package.group` | Package group/namespace (e.g., Maven groupId) | Custom |

### Repository Fields (custom, Pantera-specific)

| Field | Description |
|-------|-------------|
| `repository.name` | Repository name |
| `repository.type` | Repository type (maven-proxy, npm-hosted, etc.) |

### File Fields (storage operations)

| Field | Description |
|-------|-------------|
| `file.name` | Filename |
| `file.path` | File path in storage |
| `file.size` | File size in bytes |
| `file.type` | File format (ZIP, TAR.GZ, etc.) |
| `file.directory` | Parent directory |
| `file.target_path` | Destination path (for moves/copies) |

### Container Fields (Docker adapter)

| Field | Description |
|-------|-------------|
| `container.image.name` | Docker image name |
| `container.image.tag` | Image tag |
| `container.image.hash.all` | Image digest |

A manifest lookup that finds nothing writes one `manifest_get` record (logger `com.auto1.pantera.docker`) with `repository.name`, `container.image.name` and the reference as `container.image.tag` or `container.image.hash.all`:

| Level | `event.reason` | Meaning |
|---|---|---|
| `DEBUG` | `manifest_unknown` | No manifest is stored under that tag or digest. Ordinary: a tag nobody pushed, or the first pull of an image through a proxy (the upstream is asked next). |
| `WARN` | `manifest_blob_missing` | The tag or digest link exists, but the manifest blob it points at is not in storage: the stored image is inconsistent and has to be pushed (or, on a proxy, evicted and pulled) again. |

### Destination Fields (proxy/upstream)

| Field | Description |
|-------|-------------|
| `destination.address` | Upstream server hostname |
| `destination.port` | Upstream server port |

> **Custom fields:** Fields marked "Custom" above are Pantera-specific extensions under the `package.*` and `repository.*` namespaces. ECS is designed to be extensible — custom fields are fully supported by Elasticsearch and won't conflict with standard ECS mappings.

> **Field naming convention:** All fields follow ECS dot-notation (`namespace.field`). Custom fields use `package.*` for artifact metadata and `repository.*` for repository metadata. Never use bare field names or underscores in field names.

> **ECS-only field policy (v2.2.0+):** Pantera 2.2.0 retires the previous `auto1.*` extension namespace. Every shipped field is either an ECS standard or one of the documented Pantera-namespaced extensions (`package.*`, `repository.*`, `pantera.*`). Renames applied in 2.2.0: `audit.action` → `event.action`, `audit.actor` → `user.name`, `file` → `file.name`, `repository.member` → `member.name`. Dashboards or saved queries that still reference the old names need a search-and-replace.

---

## Trace, Span, and Transaction Correlation

Every log entry on the request path carries three correlation fields:

| Field | Description |
|-------|-------------|
| `trace.id` | Inbound-request-scoped identifier. Generated at the edge (`EcsLoggingSlice`) and propagated across every async hop. |
| `span.id` | The current logical span within the trace (one per slice / DB call / outbound HTTP request). |
| `transaction.id` | Per-request identifier, populated by `EcsLoggingSlice` (generated if absent — root span). First-class MDC key as of v2.2.0. |

As of v2.2.0 the correlation contract is closed across:

- Cross-instance pub/sub: `CacheInvalidationPubSub` stamps `trace.id` + `span.id` into a versioned envelope (v2 prefix; v1 still parsed for rolling-deploy compatibility).
- Quartz jobs (`scheduleJob` writes MDC into `JobDataMap`; `TracingJobWrapper` restores it on `Job.execute`).
- Async cache and metadata refreshes (PyPI `ProxySlice` background refresh).

Audit-log entries inherit the originating HTTP request's `trace.id` so an artifact upload and its HTTP session join in Kibana under a single value.

---

## Why a Request Was Not Answered 2xx

Every access record (logger `http.access`, `event.action: http_request`) carries `repository.name` and `repository.type` of the repository the request was for -- for a group the group itself, not the member that supplied the artifact -- and the client's `user_agent.original` (v2.2.14+; a request that matched no repository, such as an unknown repository name, has no `repository.*`).

Every access record (logger `http.access`, `event.action: http_request`) with a status of 400 or above carries `event.reason`: a short token saying why (v2.2.12+). It is on the access record itself, so it needs no second record, no matching `trace.id` and no debug logging. A 404 from the negative cache and a 404 of the upstream, or a 503 for a full bulkhead and a 502 after a lost connection, are told apart by this one field.

| `event.reason` | The request was answered this way because |
|----------------|---------------------------------------------|
| `negative_cache` | A proxy or a group answered 404 from its negative cache; the upstream was not asked. For a group it also means a member did. |
| `upstream_status_<code>` | The upstream answered `<code>`: `upstream_status_404` is the upstream's own "not found", `upstream_status_403` its refusal, `upstream_status_503` its failure. On a 404 with `upstream_status_401`, `_403`, `_400` and the like, see below. |
| `upstream_no_files` | A PyPI proxy answered 404 for a project page that its upstream served (200) without a single file. The 404 is remembered in the negative cache like the upstream's own 404 (v2.2.15+). |
| `connection_closed`, `connection_refused`, `connect_timeout`, `read_timeout`, `idle_timeout`, `request_timeout`, `unknown_host`, `tls_error`, `egress_denied`, `request_rejected` | The call to the upstream failed that way. The answer is a 5xx. |
| `file_descriptors_exhausted` | The process ran out of file descriptors (`Too many open files`, EMFILE): a file could not be opened or read. A cached npm entry that cannot be read is served as a miss, with an `ERROR` record of `event.action: file_descriptors_exhausted`. See the [runbook](../runbooks/file-descriptors.md) (v2.2.21+). |
| `bulkhead_full` | The repository had no free permit within its wait bound (503). |
| `circuit_open` | The circuit breaker of the upstream, or of every remaining group member, is open. |
| `cooldown_active` | Cooldown blocks the artifact. |
| `cooldown_unavailable` | Cooldown cannot check the version (its circuit breaker is open, the evaluation failed, or the release date could not be looked up) and the version is not cached yet, so it is refused (403, `X-Pantera-Cooldown: unavailable`, `Retry-After`); a cached version is served. Also a version list whose every version is hidden while cooldown could not check one of them, and a `maven-metadata.xml` whose filtering failed and that cannot be decided by release date either. The refusal of a download is also an `artifact_access` audit record with outcome `failure` and this reason. Every repository type (v2.2.21+). See [When Cooldown Cannot Check](cooldown.md#when-cooldown-cannot-check). |
| `untrusted_key`, `unsigned`, `tampered`, `malformed` | A `terraform-proxy` refused a provider version (403): its `SHA256SUMS` is not signed by a key the repository trusts for the namespace (a new key waits in the PGP keyring), has no signature while the namespace expects one, does not match its signature or the registry's download answer, or cannot be read (v2.2.21+). For a provider package (`…_<os>_<arch>.zip`) the client gets 403 `tampered`, and nothing is stored, when the `SHA256SUMS` does not list the package or its sum is not the one pinned when a namespace that allows unsigned providers first served it (the package is not requested from the download host), and when the download host's answer declares an empty file (`Content-Length: 0`: the package is requested, then refused). A package whose bytes are not the ones its `SHA256SUMS` lists is found only once it has streamed, and it is never stored: its last bytes are held back until the sum is known, so a client never receives the whole file. When the forgery is found before any byte went out (a package that arrived in one piece), the client gets 502 with `Retry-After`. Otherwise it gets the 200 head and part of the body, and the download is broken off: a package fetched from the download host is sent chunked (the host's length is not passed on), so the client sees an unfinished chunked body over HTTP/1.1 (the connection is closed), or a reset stream over HTTP/2. Both write a `WARN` record (`event.reason: tampered`, logger `com.auto1.pantera.terraform`) and the `response_stream` record of the broken answer. A package that is stored has its verified sum stored beside it as `<package>.sha256` (not served). Under `/releases/` (HashiCorp's releases) the `SHA256SUMS` must be signed by a key trusted in the scope `terraform:registry.terraform.io/hashicorp` (pre-seeded by an admin, or pinned on first use by a `hashicorp/*` provider download): otherwise the answer is `untrusted_key` and its message says to pre-seed HashiCorp's key under that scope, since a release never pins a key on first use or stores one pending; a release without a signature is `unsigned` whatever the scope allows for providers; a file that the signed `SHA256SUMS` does not list is 404 `not_found` and is not fetched; a file whose bytes are not the listed ones is refused or broken off as a provider package is. |
| `pins_unavailable` | A `terraform-proxy` could not read or write the pinned sums of provider packages, so a package of a namespace that allows unsigned providers was not served (503) (v2.2.21+). |
| `download_host_not_allowed` | The registry named a download URL, or a redirect led to a host, that is not in the repository's `download_hosts`; for a module, `codeload.github.com` (where its GitHub archive is fetched) is not in them; for `/releases/`, `releases.hashicorp.com` is not in them (502) (v2.2.21+). |
| `keyring_unavailable` | The PGP keyring could not be read, so the signature was not judged (503) (v2.2.21+). |
| `upstream_malformed` | The registry's download answer lacks a field or names a URL that is not allowed, or gives no location for a module version (502) (v2.2.21+). |
| `module_source_unsupported` | A `terraform-proxy` serves a module only from the archive of a GitHub repository at a ref: the registry's location for the version is not `git::https://github.com/<owner>/<repo>[//<subdirectory>]?ref=<ref>` (a relative location is resolved against the registry's download URL first). The client gets 502 with the source named, without its query (v2.2.21+). |
| `module_archive_invalid` | A `terraform-proxy` refused the GitHub archive of a module version, and stored nothing. Codeload archives are `git archive` output, and only the tar headers `git archive` writes are read: POSIX ustar headers of regular files, directories (no data) and symbolic links (no data), at most one PAX header per entry (at most 4 KiB, keys `path`, `linkpath`, `mtime`) and one global PAX header as the very first header (at most 4 KiB, key `comment`); any other header type (GNU long names, hard links, devices, FIFOs, sparse files, vendor types), malformed PAX records, or an entry other than a directory whose name ends with `/` refuses the archive before the tar reader parses it. It is refused as well when it does not have exactly one top directory; when an entry name is absolute or has a `..` segment, a backslash or a segment of dots and spaces only once that directory is stripped; when a link may lead out of the archive (also through another link, with paths compared as a file system that ignores case and Unicode normalisation compares them), an entry is written through a link or a link takes the place of a directory that has entries; when its directories and links are too many or too long to check (8 MiB of path segments); or when it holds more than 100 000 entries or 512 MiB uncompressed. Each entry is checked before it is written out. Refused within its first megabyte (most modules), the client gets 502; refused later, the download is broken off before the end of the gzip stream, so the client never has a whole archive (v2.2.21+). |
| `skipped_by_routing_rule` | A group answered 404 and asked no member: every member is limited by [routing rules](../configuration-reference.md#routing-rules) to other paths (v2.2.15+). When at least one member was asked, the record carries that member's reason instead. |
| `audit_body_too_large` | An `npm-proxy` or `npm-group` refused an `npm audit` whose body is over the audit cap (413): `PANTERA_NPM_AUDIT_MAX_BODY_BYTES`, 16 MiB by default, or the repository's `content-length-max` or `max_request_body_bytes` when lower. A `WARN` record (`event.action: npm_audit`, logger `com.auto1.pantera.npm`) names the repository, the cap and the bytes declared or read. Also the `413` of an `npm-group` whose every proxy member (every member, in a group without one) answered `413`, with a `WARN` (`event.action: group_audit`) naming each member and what it answered (v2.2.21+). |
| `audit_members_failed` | An `npm-group` answered an `npm audit` with `502` (`{"error":"no member of the group could run the audit"}`): no proxy member (no member, in a group without one) answered, none refused the caller, and not every one found the body too large; each failed, could not be reached or did not answer within 30 seconds. A `WARN` record (`event.action: group_audit`, logger `com.auto1.pantera.npm`) names the group and each member with what it answered, or `no answer` (v2.2.21+). |
| `login_delayed` | Logins of that user are delayed after failed logins (403 with `Retry-After`). No provider was asked. See [Failed Logins](failed-logins.md) (v2.2.15+). |
| `second_factor_failed` | The identity provider accepted the password, but the second factor was not confirmed: the push was denied or not answered, or the code was wrong (401, the generic "Sign-in failed"). Not a failed login; it counts toward the pause (v2.2.15+). |
| `sign_in_paused` | Password sign-in of that user is paused after sign-ins whose second factor was not confirmed (403 with `Retry-After`). No provider was asked and no push was sent (v2.2.15+). |
| `account_locked` | The user is locked after failed logins (403). No provider was asked. |
| `identity_provider_unavailable` | The login could not be checked: the identity provider cannot be reached, limits the rate or fails (503). It is not a failed login of the user. |
| `directory_account_locked`, `password_expired`, `sign_in_not_completed` | The identity provider did not reject the password as wrong, but the sign-in did not complete: the directory account is locked, its password expired, or a later step after the second factor failed (401). Not counted. |
| `sign_in_field_missing` | A token request (`POST /api/v1/auth/token`) lacks `name` or `pass`, or one is empty, `null` or not a string (400 `BAD_REQUEST`, the message names the field). An `INFO` record (`event.action: api_request`, logger `com.auto1.pantera.api.v1`). No provider was asked and nothing counts as a failed login (v2.2.21+). |
| `env_ignored_with_database` | Not a request: the one `WARN` at start (`event.action: auth_init`, logger `com.auto1.pantera.settings`) that a `type: env` entry of `credentials` is ignored because `artifacts_database` is set. Remove the entry and sign in as a database user (v2.2.21+). See [The env user with a database](authentication.md#the-env-user-with-a-database). |
| `revocation_key_missing` | Not a request: a `WARN` (`event.action: pgp_key_revocation`, `event.outcome: failure`, logger `com.auto1.pantera.security.pgp`) when a PGP key is stored or changed in a scope and carries a revocation by one of its designated revokers whose key the scope does not hold. The revocation cannot be verified and is ignored until the revoker's key is added to the scope; the message names the scope, the key and the revoker's fingerprint (v2.2.21+). See [Key validity](pgp-keyring.md#key-validity-as-gnupg-applies-it). |
| `sign_in_busy` | Another login of the same user was being checked for more than 30 seconds (503). |
| `mfa_required` | The identity provider asked for a second factor for a repository login. Nobody can answer one there, so the login is refused with 401 and no factor is verified (v2.2.15+). The client needs an API key. |
| `api_key_expired`, `api_key_revoked`, `api_key_refused`, `api_key_unknown` | An API key was rejected (401): it is past its expiry date, was revoked or removed, is valid but was not accepted (its owner is disabled, or it came with another user name), or was not signed by this installation. The [Sign-in Failures Report](sign-in-failures.md) names the owner and the client (v2.2.15+). |
| `cache_write_failed`, `storage_unavailable`, `index_unavailable`, `deadline_exceeded`, `internal_error`, ... | A failure inside Pantera (the tokens of the 5xx cause records below). |
| `not_found`, `authentication_required`, `forbidden`, `method_not_allowed`, `bad_request`, `conflict`, `rate_limited`, `client_error`, `bad_gateway`, `service_unavailable`, `gateway_timeout`, `server_error` | Nothing more specific is known: the token only names the status. `not_found` on a hosted repository is a path that is not in storage. On a 5xx it means the code that produced the answer did not say why; the cause record below may still have it. |

When several things happened to one request, the one that explains most is reported: a failure, before a request Pantera refused to forward (`circuit_open`, `bulkhead_full`, `cooldown_unavailable`), before `cooldown_active`, before `negative_cache`, before an upstream 4xx, before `upstream_status_404`. So a group's 404 reads `negative_cache` if any of its members answered from its negative cache, and `upstream_status_404` only if every proxy member asked its upstream. A 401 or 403 that a group relays keeps the reason of the member that gave it.

Reasons are specific for Maven and Gradle proxies, npm, PyPI and Go proxies, file proxies, Composer dist archives, Docker blob and manifest downloads, and groups of any of them. The other paths report the status name.

**A proxy answers 404 only when its upstream said the file does not exist** (v2.2.14+; Maven and npm proxies did so before). What the upstream did decides the status, for Go, PyPI, file, Composer and Docker proxies alike:

| The upstream | Pantera answers | `event.reason` |
|--------------|-----------------|----------------|
| answered 404 or 410 | 404 | `upstream_status_404`, `upstream_status_410` |
| answered another 4xx (401, 403, 400, ...) | 404, never negative-cached | `upstream_status_<code>` |
| answered 429, or 503 with `Retry-After` | 503 with that `Retry-After` | `upstream_status_<code>` |
| answered any other 5xx | 502 | `upstream_status_<code>` |
| was not asked: its circuit breaker is open | 502 with `Retry-After` and `X-Pantera-Circuit-Open` | `circuit_open` |
| could not be reached, or the connection was lost | 502 | `connection_refused`, `read_timeout`, `connection_closed`, ... |

One exception: a Docker registry that answers 401, 403 or 412 for a manifest does not host that image, and the answer stays a plain 404 (`not_found`) without a log record; a Docker proxy with several remotes gets that answer from every remote but one on each pull.

Before 2.2.14 the Go and PyPI proxies answered 404 in every one of these cases (the Go proxy logged `artifact_not_found`), the PyPI proxy also remembered that 404 in its negative cache, and the file and Docker proxies answered 404 with the failure as its reason. A client reads a 404 as "this dependency does not exist" and stops; a 5xx it repeats.

**A group's 404 with a failure as its reason** (v2.2.14+). A proxy member that could not answer does not fail the group: when another member said "not found", the group answers 404 and the access record names what happened to the proxy (`circuit_open`, `idle_timeout`, `upstream_status_503`, ...). The 404 is not negative-cached. The group keeps a 5xx when a hosted member failed, when no member answered at all, or when a proxy had no free bulkhead permit. See [What a group answers when a member cannot be reached](../configuration-reference.md#what-a-group-answers-when-a-member-cannot-be-reached).

```text
event.action:"http_request" AND http.response.status_code:404 AND event.reason:("circuit_open" OR "idle_timeout" OR "connection_closed" OR "upstream_status_503")
```

**A 404 with `upstream_status_401` (or `_403`, `_400`).** The upstream refused the request Pantera sent, which says nothing about the client's own credentials: relaying the 401 would make the client ask its user for a password. The client gets 404, and in a group the walk goes on to the next member. Such a 404 is never negative-cached, by the proxy or by a group, so it stops the moment the upstream accepts the request. A steady rate of it on one proxy repository usually means that the upstream credentials configured for that repository are missing, wrong or expired, or that the upstream answers 401 instead of 404 for paths it does not serve (private registries often do). To find the repository:

```text
event.action:"http_request" AND http.response.status_code:404 AND event.reason:"upstream_status_401"
```

aggregated by `repository.name`. A group's 404 carries this reason when one of its members got the 401 and no member had the file.

```text
# cached "not found" answers per repository
event.action:"http_request" AND http.response.status_code:404 AND event.reason:"negative_cache"

# everything that was not the upstream's own answer
event.action:"http_request" AND http.response.status_code>=400 AND NOT event.reason:upstream_status_4*
```

### Management API refusals for a password change

The management API (`/api/v1/*`) writes no access record. A request it refuses because its user must change the password first (`403 PASSWORD_CHANGE_REQUIRED`, v2.2.21+; see [Authentication](authentication.md#what-the-api-answers-until-the-password-is-changed)) leaves one `INFO` record of its own: logger `com.auto1.pantera.api.v1`, `event.action: api_request`, `event.category: authentication`, `event.outcome: failure`, `event.reason: password_change_required`, with `user.name`, `http.request.method`, `url.path`, `http.response.status_code: 403`, `trace.id` and `client.ip`.

When the flag cannot be read because the database fails, the request is let through, and a `WARN` record names the user: `event.action: password_change_check`, `event.outcome: failure`, with `error.*` (logger `com.auto1.pantera.api.v1`). A node that already holds a flag for the user keeps refusing; the failed read that keeps it is a `WARN` of the same action (logger `com.auto1.pantera.auth`). After 10 minutes without a request from the user, a restart or an eviction the node holds no flag, and the user is let through with the first `WARN`.

```text
# scripts and sessions of users who must change the password
event.action:"api_request" AND event.reason:"password_change_required"

# flags that could not be read
event.action:"password_change_check"
```

### The cause record of a 5xx

Besides `event.reason` on the access record, a 5xx has a cause record with the detail. The access record's `message` names the status: `Bad gateway` (502), `Service unavailable` (503), `Gateway timeout` (504), `Not implemented` (501), `Internal server error` (500 and any other 5xx). The cause is on a separate application record with the same `trace.id`, written where the 5xx was decided. Every 5xx Pantera answers has at least one such record; a group's 502 has one per failed member.

| Field | Meaning |
|-------|---------|
| `event.reason` | Short cause token, for aggregation (tokens below). |
| `http.response.status_code` | The status Pantera answered (not the upstream's). |
| `url.full`, `destination.address` | The upstream URL and host, when an upstream was involved. Credentials in the URL are masked. |
| `error.type`, `error.message`, `error.stack_trace` | Present when a throwable caused the answer. `error.type` is the real cause, not the `CompletionException` wrapper; the wrapper chain stays in `error.stack_trace`. A plain upstream 5xx answer has no `error.*` fields. |
| `repository.name`, `url.path`, `event.action` | Where it happened (actions below). |

**`event.reason` tokens:**

| Token | Cause |
|-------|-------|
| `upstream_status_<code>` | The upstream answered `<code>` (e.g. `upstream_status_503`). |
| `circuit_open` | The outbound circuit breaker fast-failed the call (`X-Pantera-Circuit-Open`), or every remaining group member was skipped: its breaker is open, or its bulkhead had no free permit. |
| `connection_refused`, `connect_timeout`, `read_timeout`, `idle_timeout`, `request_timeout`, `unknown_host`, `tls_error`, `connection_closed`, `egress_denied` | Transport failure of the upstream call. |
| `request_rejected` | The HTTP client refused the request locally (e.g. Jetty's per-destination request queue is full). |
| `upstream_request_failed` | npm proxy: the coalesced upstream fetch threw; the throwable is on the `proxy_request` record of the request that led the fetch. |
| `cache_write_failed` | The upstream answered 200 but the body could not be cached (no throwable captured); when the throwable is known its own token is used instead. |
| `storage_unavailable` | A local temp file or storage write failed. |
| `bulkhead_full` | No permit of the repository's bulkhead came free within 20 s, or 1000 requests were already waiting for one (503 + `Retry-After` + `X-Pantera-Bulkhead-Overflow`). A request that merely waits is not logged. |
| `index_timeout`, `index_unavailable` | The group's artifact-index query timed out or failed (500). |
| `member_status_<code>` | A group member answered `<code>` and the walk moved on. |
| `all_members_unavailable` | No member of a docker group could list tags or the catalog (503 + `Retry-After`). |
| `upstream_unavailable` | Go `@v/list` / `@latest` or PyPI JSON API metadata: nothing cached and the upstream could not answer; the throwable, if any, is on the shared fetch's `metadata_base_fetch` (Go) or `json_base_fetch` (PyPI) record. |
| `route_pattern_mismatch` | A request path did not match its route (500, a routing misconfiguration). |
| `io_error`, `internal_error` | Another I/O failure / any other exception. |
| `internal_error`, `unavailable`, `not_implemented` | REST API 5xx answered with a fixed message (the lower-cased `error.code`); an API 5xx caused by an exception carries that exception's token instead. |

**`event.action` of the cause records:** `proxy_upstream` (proxy fetch), `cache_write` (cache commit / verify-and-serve), `proxy_cache` and `proxy_fetch_coalesced_error` (Maven-style cache fill), `proxy_request` (npm), `bulkhead_dispatch` (per refused request), `bulkhead_overflow` (per repository, see Levels), `group_member_fallthrough` (per failed group member), `group_sibling_pin_failed`, `group_targeted_read_failed`, `group_all_members_circuit_open`, `group_index_timeout`, `group_index_error`, `group_all_members_unavailable` (docker group tags/catalog), `group_race` (a remote of a multi-remote proxy threw), `http_request_send` (outbound HTTP client), `response_stream` (body failed while streaming to the client), `request_routing`, `proxy_download` (Composer dist archive), `sumdb_fetch` (Go checksum database), `metadata_fetch` (Go / PyPI cooldown metadata), `artifact_serve` (hosted read of a `cache.mode: index` repository), `artifact_upload`, `package_search`, `metadata_merge`, `import_artifact`, `api_request` (REST API).

**Levels.** Upstream and transient causes are `WARN`; unexpected internal failures are `ERROR`. Two per-request causes are `DEBUG`, because their state transitions are logged on their own: `circuit_open` (the breaker logs `circuit_breaker_trip` / `circuit_breaker_probe` / `circuit_breaker_close` at `WARN`/`INFO`) and `bulkhead_full` (the bulkhead logs `bulkhead_overflow` at `WARN`, at most once in 10 s per repository, with the number of requests refused since its previous record; each one is counted by `pantera_bulkhead_overflow_total`). Enable `DEBUG` on the adapter logger to see each refused request. Group-level records that name `circuit_open` (`group_sibling_pin_failed`, `group_all_members_circuit_open`) stay at `WARN`.

**A download that ends early leaves one record.** When a response body does not reach the client in full, the server writes exactly one `response_stream` record (logger `com.auto1.pantera.vertx`) under the request's own `trace.id`, with `http.request.method`, `url.path`, `http.response.status_code` (the status already sent), `http.response.body.bytes` (bytes written) and the declared length in `message`:

| Level | `event.reason` | Meaning |
|---|---|---|
| `WARN` | `client_disconnected` | The client closed the connection (HTTP/1.x) or reset the stream (HTTP/2) before the body was complete: an aborted download, a client-side timeout, a cancelled build. Nothing failed in Pantera. |
| `ERROR` | `io_error`, `connection_closed`, ... (the cause tokens above) | The body failed on the server side — storage or the upstream broke off mid-body. The connection is closed (HTTP/2: the stream is reset) so the client does not take the truncated body for a complete one. |

```
# clients that give up on downloads, by path
event.action:"response_stream" AND event.reason:"client_disconnected"
```

**An answer before the request body was read closes the connection (HTTP/1.1, v2.2.21+).** When the head of an answer is written while the request body is not read to its end (a `413` decided from the declared `Content-Length`, a `401` or `403` to a large upload, a failure before the body was read), the answer carries `Connection: close`. Once the answer is written, the server reads the rest of the body and throws it away, then closes the connection when the body ends, or after 30 seconds if it has not ended by then. A client that sends the whole body before it reads the answer gets the answer. A client still sending after 30 seconds sees the connection reset. A request sent after the body on that connection is never served. Each such close writes a `DEBUG` record (`event.action: request_body_unread`, logger `com.auto1.pantera.vertx`) with `http.request.method`, `url.path`, `http.response.status_code`, `http.request.body.bytes` (body bytes read, thrown away included) and, in `message`, whether the body ended or the 30 seconds ran out. The answer itself is in the access record. A body read to its end keeps the connection, and so does a body whose declared bytes all arrived before the repository let go of it (an upload to S3 storage). HTTP/2 connections are never closed this way.

**Credentials withheld from an untrusted host.** Upstream credentials are sent only to the upstream host and to hosts in `upstream_credential_allow_hosts`. When a bearer-token realm (`event.action: bearer_realm_untrusted`, logger `com.auto1.pantera.http.client.auth`) or a PyPI file mirror (`event.action: mirror_credentials_withheld`, logger `com.auto1.pantera.pypi`) is on another host, the request goes out anonymously and one `WARN` is written for the first occurrence per upstream host and untrusted host (`destination.address`), then at most once an hour with the number of occurrences in between. The message names the setting to change. For Docker Hub the realm host is `auth.docker.io`: list it for authenticated pulls. A public mirror such as `files.pythonhosted.org` needs nothing.

**One stack trace per failure.** A transport failure produces two records: the outbound client's single-line `http_request_send` record (`WARN`, `url.full`, `destination.address`, `event.reason`, `error.type` and `error.message`, no stack trace) and the answering slice's record with the full `error.stack_trace`. Both carry the same `trace.id`.

**Repeated upstream requests.** When an upstream closes a connection before answering, the outbound client sends a `GET` or `HEAD` again (see [Upstream Connection Retry](performance-tuning.md#upstream-connection-retry-v2212)). The failed attempt leaves its `http_request_send` record (`WARN`, `event.reason: connection_closed`), followed by one `INFO` record per repeat: `event.action: http_request_retry`, with `destination.address`, `http.request.method` and `url.path`, under the same logging context as the first attempt. When a repeat succeeds there is no 5xx and no further record. To see how often an upstream drops connections:

```
event.action: "http_request_retry"
```

To find the cause of a 502, take the `trace.id` of its access-log line and search the application logs for it:

```
trace.id: "4bf92f3577b34da6a3ce929d0e0e4736" and not log.logger: "http.access"
```

To rank causes across all 5xx: aggregate `event.reason` over `event.outcome: "failure" and http.response.status_code >= 500 and not log.logger: "http.access"`.

The cause is logged only. Response bodies carry fixed generic text (`Upstream temporarily unavailable`, `Internal server error`) and never exception messages, stack traces, internal host names or paths. The `X-Pantera-Circuit-Open` marker and `Retry-After` headers are unchanged.

---

## HTTP/3 Settings

HTTP/3 is not available in 2.2.x or 2.3.0. A setting that turns it on is ignored and logged as a `WARN` under logger `com.auto1.pantera`, with `event.action: http3_unavailable`, `event.category: configuration` and `event.outcome: failure`:

| Setting | When | `repository.name` | `message` |
|---|---|---|---|
| `http3: true` of a repository | At every start of the repository: server start, and each time it is added or changed at runtime | The repository | `HTTP/3 is not available in this version; repository <name> is served over HTTP/1.1 and HTTP/2 only` |
| `http_client.http3: true` of a repository | At every start of the repository | The repository | `HTTP/3 is not available in this version; outbound requests use HTTP/1.1` |
| `meta.http_client.http3: true` of `pantera.yml` | Once, at server start | -- | `HTTP/3 is not available in this version; outbound requests use HTTP/1.1` |

The repository is served over HTTP/1.1 and HTTP/2 on its port. Remove the setting to stop the `WARN`; see [HTTP/3 Protocol Support](../configuration-reference.md#26-http3-protocol-support).

A repository with `http3: true` whose `port` is also the main port, the API port, the metrics port or the `port` of another repository is not started. It is logged as an `ERROR` under logger `com.auto1.pantera`, with `event.action: repo_start`, `event.outcome: failure`, `event.reason: http3_port_shared`, `repository.name`, `destination.port`, and a `message` that names what else uses the port (`the main port`, `the API port`, `the metrics port` or `repository <name>`), at every start of the repository. Everything else starts.

```
event.action:"http3_unavailable" OR event.reason:"http3_port_shared"
```

---

## Removal of Old Failed Logins

Every 5 minutes at most, each node removes up to 1000 rows of failed logins that hold nothing that counts any more (see [Several Nodes](failed-logins.md#several-nodes)). A run that removes rows logs an `INFO` under logger `com.auto1.pantera.auth`, with `event.action: failed_logins_purge`, `event.category: authentication`, `event.outcome: success` and a `message` that starts with the number of rows removed; a lock among them that had ended by time is logged first as an automatic unlock (`event.action: account_unlock`, with `user.name`). A run that fails logs a `WARN` with the same action, `event.outcome: failure` and the `error.*` fields; the locks are loaded all the same, and the next run tries again. A run that removes nothing logs nothing.

```
event.action:"failed_logins_purge"
```

---

## Audit Log Immutability and Retention

The `audit_log` table is **write-once as of v2.2.0**. Flyway migration V129 attaches BEFORE UPDATE and BEFORE DELETE triggers that raise `feature_not_supported` on any mutation attempt — a SOC2 / ISO 27001 requirement.

**Operational implications:**

- `UPDATE audit_log SET ...` will fail. Do not script audit-table cleanup with `UPDATE` or `DELETE`.
- Retention is owned by **partition rotation** (recommended) or `TRUNCATE` (allowed; bypasses the triggers but takes an `ACCESS EXCLUSIVE` lock — schedule for a maintenance window).
- Backups against `audit_log` are append-only friendly; incremental archives only need the rows beyond `MAX(id)` from the last snapshot.

To rotate retention:

1. Create a monthly partition (`audit_log_YYYY_MM`) ahead of time via a `pg_cron` job.
2. Detach + drop partitions older than the retention horizon.
3. Test cases that need to reset the table between cases (`SettingsLayerIntegrationTest`, etc.) should `TRUNCATE`, not `DELETE`.

---

## Swallowed Exceptions Surfaced

Wave D-5d of the v2.2.0 logging audit reclassified 161 sites that previously swallowed exceptions or logged them at the wrong level. Each site is now one of:

| Classification | Behaviour |
|---|---|
| Genuinely expected | `// EXPECTED: <reason>` comment, no log. |
| Cleanup / secondary failure | `DEBUG` with `eventAction("resource_cleanup_failed")`. |
| Recovered control-flow path | `WARN` with throwable. |
| Truly swallowed failure | `ERROR` with `.error(ex)` and `event.outcome: failure`. |

**Operators may see a small WARN / ERROR uptick the first 24 hours after the v2.2.0 deploy.** This is intentional — these failures were already happening; they were just invisible. Triage them like any other log signal: `error.type` + `error.message` + the surrounding context. If the rate stays elevated past the first day, treat it as a real signal and escalate.

---

## External Configuration

Mount a custom `log4j2.xml` to override the default logging configuration.

The bundled configuration sets the logger `io.micrometer.core.instrument.MeterRegistry` to `error`: Vert.x registers its pool gauges more than once and Micrometer warns about the repeat (`This Gauge has been already registered`), although the first gauge stays in place. Copy that line into a custom configuration to keep the warning out.

### Docker Compose

```yaml
services:
  pantera:
    volumes:
      - ./log4j2.xml:/etc/pantera/log4j2.xml
    environment:
      - LOG4J_CONFIGURATION_FILE=/etc/pantera/log4j2.xml
```

### Docker Run

```bash
docker run -d \
  -v /path/to/log4j2.xml:/etc/pantera/log4j2.xml \
  -e LOG4J_CONFIGURATION_FILE=/etc/pantera/log4j2.xml \
  pantera:2.0.0
```

### JAR Deployment

```bash
java -DLOG4J_CONFIGURATION_FILE=/etc/pantera/log4j2.xml \
  -cp pantera.jar:lib/* \
  com.auto1.pantera.VertxMain --config-file=/etc/pantera/pantera.yml
```

---

## Hot Reload

Log4j2 supports hot reload of the configuration file without restarting Pantera. Set the `monitorInterval` attribute in the `<Configuration>` element:

```xml
<Configuration status="WARN" monitorInterval="30">
```

With `monitorInterval="30"`, Log4j2 checks the configuration file every 30 seconds and reloads if changed. This allows you to change log levels in production without any downtime.

### Example log4j2.xml

```xml
<?xml version="1.0" encoding="UTF-8"?>
<Configuration status="WARN" monitorInterval="30">
  <Appenders>
    <Console name="Console" target="SYSTEM_OUT">
      <EcsLayout serviceName="pantera" serviceVersion="2.0.0"/>
    </Console>
  </Appenders>
  <Loggers>
    <Logger name="com.auto1.pantera" level="INFO"/>
    <Logger name="com.auto1.pantera.npm" level="DEBUG"/>
    <Logger name="security" level="INFO"/>
    <Logger name="io.vertx" level="WARN"/>
    <Logger name="org.eclipse.jetty" level="WARN"/>
    <Logger name="software.amazon.awssdk" level="WARN"/>
    <Root level="INFO">
      <AppenderRef ref="Console"/>
    </Root>
  </Loggers>
</Configuration>
```

---

## Available Loggers

Configure log levels per subsystem by adding `<Logger>` entries to your `log4j2.xml`:

### Application Loggers

| Logger Name | Default Level | Covers |
|-------------|---------------|--------|
| `com.auto1.pantera` | INFO | All Pantera application code |
| `com.auto1.pantera.asto` | INFO | Storage operations (S3, filesystem) |
| `com.auto1.pantera.http.client` | INFO | Outbound HTTP client (proxy requests) |
| `com.auto1.pantera.scheduling` | INFO | Scheduled tasks and background jobs |
| `security` | INFO | Authentication and authorization events |

### Adapter Loggers

| Logger Name | Default Level | Format |
|-------------|---------------|--------|
| `com.auto1.pantera.maven` | INFO | Maven |
| `com.auto1.pantera.npm` | INFO | npm |
| `com.auto1.pantera.docker` | INFO | Docker |
| `com.auto1.pantera.pypi` | INFO | PyPI |
| `com.auto1.pantera.helm` | INFO | Helm |
| `com.auto1.pantera.debian` | INFO | Debian |
| `com.auto1.pantera.rpm` | INFO | RPM |
| `com.auto1.pantera.composer` | INFO | Composer |
| `com.auto1.pantera.nuget` | INFO | NuGet |
| `com.auto1.pantera.gem` | INFO | RubyGems |
| `com.auto1.pantera.conda` | INFO | Conda |
| `com.auto1.pantera.conan` | INFO | Conan |
| `com.auto1.pantera.go` | INFO | Go |
| `com.auto1.pantera.hexpm` | INFO | Hex |

### Framework Loggers

| Logger Name | Default Level | Covers |
|-------------|---------------|--------|
| `io.vertx` | INFO | Vert.x framework |
| `org.eclipse.jetty` | INFO | Jetty HTTP client |
| `software.amazon.awssdk` | INFO | AWS SDK (S3 operations) |
| `io.netty` | INFO | Netty async I/O |
| `org.quartz` | INFO | Quartz scheduler |

### Enabling Debug Logging

To enable DEBUG logging for a specific adapter (e.g., npm):

```xml
<Logger name="com.auto1.pantera.npm" level="DEBUG"/>
```

To enable DEBUG for all proxy HTTP client requests:

```xml
<Logger name="com.auto1.pantera.http.client" level="DEBUG"/>
```

To enable DEBUG for S3 storage operations:

```xml
<Logger name="com.auto1.pantera.asto" level="DEBUG"/>
```

---

## Viewing and Filtering Logs

### Docker Logs

```bash
# View all logs
docker logs pantera

# Follow logs in real time
docker logs -f pantera

# Last 100 lines
docker logs --tail 100 pantera
```

### Filtering with jq

Since logs are JSON, use `jq` for powerful filtering:

```bash
# Filter by log level
docker logs pantera 2>&1 | jq 'select(.["log.level"] == "ERROR")'

# Filter by event category
docker logs pantera 2>&1 | jq 'select(.["event.category"] == "authentication")'

# Filter by repository adapter
docker logs pantera 2>&1 | jq 'select(.["logger_name"] | startswith("com.auto1.pantera.npm"))'

# Filter errors with stack traces
docker logs pantera 2>&1 | jq 'select(.["error.type"] != null)'

# Show only timestamp, level, and message
docker logs pantera 2>&1 | jq '{time: .["@timestamp"], level: .["log.level"], msg: .message}'

# Filter HTTP 4xx/5xx errors with structured fields
docker logs pantera 2>&1 | jq 'select(.["http.response.status_code"] >= 400)'

# Filter by specific repository
docker logs pantera 2>&1 | jq 'select(.["repository.name"] == "pypi-proxy")'

# Show request details for slow requests (>1s)
docker logs pantera 2>&1 | jq 'select(.["event.duration"] > 1000) | {method: .["http.request.method"], path: .["url.original"], status: .["http.response.status_code"], duration_ms: .["event.duration"]}'

# Filter group lookup failures (artifact not found in any member)
docker logs pantera 2>&1 | jq 'select(.["event.action"] == "group_lookup_miss")'

# Filter authentication events
docker logs pantera 2>&1 | jq 'select(.["event.category"] == "authentication" and .["event.outcome"] == "failure")'
```

### Elasticsearch / Kibana Queries

When using Kibana Discover or ES|QL:

```
# All HTTP errors
http.response.status_code >= 400

# Group lookup misses (real 404s, not fanout noise)
event.action: "group_lookup_miss"

# Authentication failures
event.category: "authentication" AND event.outcome: "failure"

# Slow requests (>2 seconds)
event.duration > 2000

# Specific package operations (cooldown checks are now event.category: "database")
package.name: "pydantic" AND event.category: "database"
```

> **Note:** Individual group member 404s during fanout are logged at `DEBUG` level with `event.action: "group_fanout_miss"`. These are expected behavior and not visible at default INFO level. Only the aggregate "not found in any member" is logged at `WARN` with `event.action: "group_lookup_miss"`.

### Log Aggregation

For production deployments, ship logs to a centralized system:

- **Elasticsearch + Kibana** -- Native ECS support; logs index directly with correct field mappings.
- **Splunk** -- Use the JSON source type for automatic field extraction.
- **Datadog** -- Configure the Docker log integration with JSON parsing.
- **Grafana Loki** -- Use the Docker log driver or Promtail for log collection.

---

## GC Logs

GC logs are written to `/var/pantera/logs/gc.log` by default (configured in JVM_ARGS). They use the JDK Unified Logging format:

```
-Xlog:gc*:file=/var/pantera/logs/gc.log:time,uptime:filecount=5,filesize=100m
```

This creates up to 5 rotated GC log files, each up to 100 MB. Analyze GC logs with tools like GCViewer or GCEasy.

---

## Heap Dumps

Heap dumps are automatically generated on OutOfMemoryError:

```
-XX:+HeapDumpOnOutOfMemoryError
-XX:HeapDumpPath=/var/pantera/logs/dumps/heapdump.hprof
```

The container start command adds the start time and host name to the file name
(`heapdump-20261028-090100-<host>.hprof`), so a later out-of-memory exit does not
find an existing dump and skip writing its own.

Analyze heap dumps with Eclipse MAT, VisualVM, or JProfiler.

---

## Related Pages

- [Configuration](configuration.md) -- Logging-related configuration
- [Environment Variables](environment-variables.md) -- LOG4J_CONFIGURATION_FILE and JVM_ARGS
- [Monitoring](monitoring.md) -- Complementary metrics-based observability
- [Troubleshooting](troubleshooting.md) -- Using logs to diagnose issues
- [Performance Tuning](performance-tuning.md) -- JVM settings including GC logging
