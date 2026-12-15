# Environment Variables

> **Guide:** Admin Guide | **Section:** Environment Variables

**This is the authoritative reference for all Pantera environment variables.** All variables are optional unless noted otherwise. When omitted, sensible defaults are used. Variables marked "CPU x N" are computed relative to available processors at startup.

All `PANTERA_*` variables can also be set as Java system properties using the lowercase, dot-separated equivalent (e.g., `PANTERA_DB_POOL_MAX` becomes `-Dpantera.db.pool.max=50`).

---

## Database (HikariCP)

| Variable | Default | Description |
|----------|---------|-------------|
| `PANTERA_DB_POOL_MAX` | `50` | Maximum database connection pool size |
| `PANTERA_DB_POOL_MIN` | `10` | Minimum idle connections |
| `PANTERA_DB_CONNECTION_TIMEOUT_MS` | `3000` | Connection acquisition timeout (ms). v2.2.0 fail-fast default (was `5000`). See [Database](database.md#canary-ramp-guide) for the canary ramp. |
| `PANTERA_DB_IDLE_TIMEOUT_MS` | `600000` | Idle connection timeout (ms) -- 10 minutes |
| `PANTERA_DB_MAX_LIFETIME_MS` | `1800000` | Maximum connection lifetime (ms) -- 30 minutes |
| `PANTERA_DB_LEAK_DETECTION_MS` | `5000` | Connection leak detection threshold (ms). v2.2.0 fail-fast default (was `300000`). A WARN past this threshold is a real held-connection bug -- see [Database](database.md#what-a-hikari-leak-warn-means). |
| `PANTERA_DB_WRITE_POOL_MAX` | `10` | Maximum connections in the dedicated `DbConsumer` write pool |
| `PANTERA_DB_WRITE_POOL_MIN` | `2` | Minimum idle connections in the `DbConsumer` write pool |
| `PANTERA_REPO_DELETE_RETENTION_HOURS` | `24` | Restore window of a deleted repository: hours between `DELETE /api/v1/repositories/:name` and the start of the purge of its data, `0`-`8760`. `0` purges at once. A delete can override it with `retention_hours`. See [Repository rename and delete](repository-lifecycle.md). |

> The `DbConsumer` event batcher is tuned via the YAML `meta.database` keys `buffer_size` (default 50) and `buffer_time_seconds` (default 2), not environment variables.

---

## I/O Thread Pools

| Variable | Default | Description |
|----------|---------|-------------|
| `PANTERA_IO_READ_THREADS` | CPU cores x 4 | Thread pool for storage read operations (exists, value, metadata) |
| `PANTERA_IO_WRITE_THREADS` | CPU cores x 2 | Thread pool for storage write operations (save, move, delete) |
| `PANTERA_IO_LIST_THREADS` | CPU cores x 1 | Thread pool for storage list operations |
| `PANTERA_FILESYSTEM_IO_THREADS` | `max(8, CPU cores x 2)` | Dedicated filesystem I/O thread pool (min: 4, max: 256) |

---

## Cache and Deduplication

| Variable | Default | Description |
|----------|---------|-------------|
| `PANTERA_DEDUP_MAX_AGE_MS` | `300000` | Maximum age of in-flight dedup entries (ms) -- 5 minutes. Stale entries are cleaned up by a background thread. |
| `PANTERA_DOCKER_CACHE_EXPIRY_HOURS` | `24` | Docker proxy cache entry lifetime (hours) |
| `PANTERA_DOCKER_TAG_REFRESH_SECONDS` | `3600` | **Fallback tier only** (since 2.2.15): the primary source is the DB-backed `docker_tag_refresh_seconds` admin setting, editable in the admin UI (System Settings → Docker Proxy Tags) or at `GET`/`PUT /api/v1/admin/docker-settings` -- no restart; a write applies at once on the node that served it and within 30 seconds on the other nodes (see [Configuration Reference](../configuration-reference.md#docker-proxy-tag-refresh-auth_settings-table)). Migration V152 seeds that row with `3600`, so with a database this variable applies only while the row is absent; a database-less boot reads it directly. Seconds a `docker-proxy` repository serves a cached image tag (e.g. `latest`) before it asks the upstream with a `HEAD` whether the tag moved; `0` checks on every request. An integer from `0` to `31536000`; another value is ignored and the default applies. A repository overrides it with its own `tag_refresh_seconds`. |
| `PANTERA_FILE_PROXY_METADATA_PATHS` | `["**/index.json"]` | **Fallback tier only** (since 2.2.21): the primary source is the DB-backed `file_proxy_metadata_paths` admin setting, editable in the admin UI (System Settings → File proxy metadata) or at `GET`/`PUT /api/v1/admin/file-proxy-metadata-settings` -- no restart (see [Configuration Reference](../configuration-reference.md#file-proxy-metadata-refresh-auth_settings-table)). A JSON array of globs (`PathMatcher` syntax, relative to the repository root) of the `file-proxy` paths refreshed in the background; `[]` refreshes nothing. A value that is not a JSON array of valid globs is ignored and the default applies. A repository overrides it with its own `metadata_paths`. |
| `PANTERA_FILE_PROXY_METADATA_MAX_AGE` | `PT2H` | **Fallback tier only** (since 2.2.21), as above for `file_proxy_metadata_max_age`: an ISO-8601 duration; a `file-proxy` metadata path whose cached copy is older is refreshed in the background. Must be positive; another value is ignored and the default applies. A repository overrides it with its own `metadata_max_age`. |
| `PANTERA_COOLDOWN_METADATA_L1_SIZE` | `50000` | Maximum number of entries in the in-memory (L1) cooldown filtered-metadata cache when no YAML `cooldownMetadata` size is configured. |
| `PANTERA_COOLDOWN_METADATA_L1_MAX_BYTES` | `1073741824` (1 GiB) | Maximum total size, in bytes, of the entries in the in-memory (L1) cooldown filtered-metadata cache. Applies on top of the entry-count limit: whichever is reached first evicts. |
| `PANTERA_BODY_BUFFER_THRESHOLD` | `1048576` | Request body size threshold (bytes). Bodies smaller than this are buffered in memory; larger bodies are streamed from disk. The `request_timeout` applies to a request with no body or a declared body below this size, from the moment the body is in. The same on HTTP/3. |
| `PANTERA_MAX_REQUEST_BODY_BYTES` | `10737418240` (10 GiB) | **Fallback tier only** (since 2.2.9): the primary source is the DB-backed `max_request_body_bytes` admin setting, editable in the admin UI's Settings page or at the matching `GET`/`PUT /api/v1/admin/...-settings` endpoint -- hot-reloaded, no restart, applied on every node (see [Configuration Reference](../configuration-reference.md#security-policy-settings-auth_settings-table)). This variable is consulted only while no row has been saved. Hard cap on a single request body, applied to every request regardless of per-repository `content-length-max`. A declared `Content-Length` above it is rejected with `413` before any byte is read; a chunked body is metered as it streams and rejected with `413` once it exceeds the cap. Applies to HTTP/3 the same way. |
| `PANTERA_NPM_AUDIT_MAX_BODY_BYTES` | `16777216` (16 MiB) | Largest body of an `npm audit` request to an `npm-proxy` or `npm-group`, in bytes, at least `1048576` (1 MiB); another value is ignored with a `WARN` (`event.action: npm_audit_cap_load`) and the default applies. A proxy or group reads the audit body whole and posts it to each remote or member, so it is capped before it is read. The cap in force is never above the repository's `content-length-max` or `max_request_body_bytes`. A larger body is answered `413` (`{"error":"audit request body is too large"}` from the audit cap): unread when its `Content-Length` declares it, cut off at the cap otherwise. Read at startup (see [Configuration Reference](../configuration-reference.md#npm-audit-npm-proxy-npm-group)). |

---

## Metrics

| Variable | Default | Description |
|----------|---------|-------------|
| `PANTERA_METRICS_MAX_REPOS` | `50` | Maximum distinct `repo_name` label values in metrics before cardinality limiting kicks in. Repositories beyond this limit are aggregated under an "other" label. |
| `PANTERA_METRICS_PERCENTILES_HISTOGRAM` | `false` | Publish histogram buckets for latency timers (curated SLO ladders: 16 buckets/control-plane, 18/transfer with a 20-min tail for large-artifact streams). Adds roughly `buckets+1` series per timer tag combination (~6-10k series per instance under heavy traffic); recording cost on the request path is negligible. Required for Grafana quantile panels. |

---

## HTTP Client (Jetty)

| Variable | Default | Description |
|----------|---------|-------------|
| `PANTERA_JETTY_BUCKET_SIZE` | `1024` | Jetty buffer pool max bucket size (buffers per size class) |
| `PANTERA_JETTY_DIRECT_MEMORY` | `2147483648` (2 GiB) | Jetty buffer pool max direct memory (bytes) |
| `PANTERA_JETTY_HEAP_MEMORY` | `1073741824` (1 GiB) | Jetty buffer pool max heap memory (bytes) |

---

## Concurrency

Group response-body drain concurrency is sized automatically per repository by the adaptive `RepoBulkhead` — there is no fixed permit environment variable. Storage I/O concurrency is controlled by the `PANTERA_IO_*_THREADS` pools above.

---

## Search

| Variable | Default | Description |
|----------|---------|-------------|
| `PANTERA_SEARCH_MAX_SIZE` | `100` | Maximum results per search page |
| `PANTERA_SEARCH_LIKE_TIMEOUT_MS` | `3000` | SQL statement timeout for LIKE fallback queries (ms). If the tsvector search returns zero results, a LIKE fallback query runs with this timeout. |

> Deep pagination is capped at a fixed offset of 10,000 (`page × size`); a request beyond it is refused with `400`.

---

## Diagnostics

| Variable | Default | Description |
|----------|---------|-------------|
| `PANTERA_DIAGNOSTICS_DISABLED` | `false` | Set to `true` to disable blocked-thread diagnostics (Vert.x blocked thread checker) |
| `PANTERA_BUF_ACCUMULATOR_MAX_BYTES` | `104857600` (100 MB) | Maximum buffer for HTTP header/multipart boundary parsing (bytes). Safety limit to prevent OOM from malformed requests. Not used for artifact streaming. |

---

## Application

| Variable | Default | Description |
|----------|---------|-------------|
| `PANTERA_BOOTSTRAP_ADMIN_PASSWORD` | (none) | Initial password for the auto-created `admin` user, consumed once on the first database-backed start (before any admin exists). If unset, a random password is generated and written to `<pantera.home>/bootstrap-admin-password` (default `/var/pantera/bootstrap-admin-password`, mode 0600); the startup log records only that path, never the password. `must_change_password` is set either way. |
| `PANTERA_USER_NAME` | (none) | Username for the optional `env` auth provider (`type: env`). Not the database bootstrap admin. |
| `PANTERA_USER_PASS` | (none) | Password for the optional `env` auth provider. |
| `PANTERA_INIT` | `false` | Set to `true` to auto-initialize default example configurations on first start |
| `PANTERA_VERSION` | `2.2.9` | Version identifier. Set automatically in the Docker image. |
| `PANTERA_DOWNLOAD_TOKEN_SECRET` | (see description) | HMAC key that signs direct-download tokens (`POST .../artifact/download-token` → `GET .../artifact/download-direct`). Must be **at least 32 bytes of random material**; a shorter value aborts startup. When unset: in DB-backed deployments a random 256-bit key is generated once and persisted in `auth_settings` (`download_token_secret`), so every HA node shares it; in database-less single-instance mode an ephemeral random key is generated per process. The key is never derived from process metadata (before 2.2.9 it fell back to a predictable `pantera-download-<pid>-<user>` value — set this variable or upgrade). Tokens are single-use, expire after 60 s, reject future-dated timestamps, and require the issuing user to still hold repository READ at redemption. |
| `PANTERA_FS_STORAGE_ROOTS` | `/var/pantera/data` | **Fallback tier only** (since 2.2.9): the primary source is the DB-backed `fs_storage_roots` admin setting, editable in the admin UI's Settings page or at the matching `GET`/`PUT /api/v1/admin/...-settings` endpoint -- hot-reloaded, no restart, applied on every node (see [Configuration Reference](../configuration-reference.md#security-policy-settings-auth_settings-table)). This variable is consulted only while no row has been saved. Path-separator-delimited list of directories under which a local-filesystem storage `path` (`fs` or `vertx-file`) submitted through the REST API -- inline in `PUT /api/v1/repositories/<name>` or as a storage alias, and from the admin UI -- is allowed to live. Any other path — including `/` or one that escapes via `..` — is rejected with `400`, so a repository manager cannot mount the host filesystem as a repository. Repositories loaded from YAML files on disk are not affected. Set this when your data directory is elsewhere. |
| `PANTERA_METRICS_BIND` | `0.0.0.0` | Interface the Prometheus metrics listener (`meta.metrics.port`, default `8087`) binds to. The endpoint is unauthenticated, so on a host with a public interface bind it to the private one (or `127.0.0.1` behind a node-local scraper) instead of exposing it. |
| `PANTERA_EGRESS_BLOCK_PRIVATE` | `false` | **Fallback tier only** (since 2.2.9): the primary source is the DB-backed `egress_block_private` admin setting, editable in the admin UI's Settings page or at the matching `GET`/`PUT /api/v1/admin/...-settings` endpoint -- hot-reloaded, no restart, applied on every node (see [Configuration Reference](../configuration-reference.md#security-policy-settings-auth_settings-table)). This variable is consulted only while no row has been saved. Outbound egress policy for every request Pantera makes on its own behalf (proxy upstreams, upstream index links, Bearer token realms, repository `remotes[].url`, storage-alias endpoints). Link-local, any-local and multicast addresses and the cloud metadata service (`169.254.169.254`, `fd00:ec2::254`, `fd20:ce::254`, `100.100.100.200`, `metadata.google.internal`, matched with or without a trailing dot) are always denied. Set `true` to also deny loopback and private ranges (RFC1918, `fc00::/7` unique-local, `100.64.0.0/10` shared address space) — appropriate for hardened deployments whose upstreams are all public; leave `false` when private registries or the local dev stack are proxied. Enforced after DNS resolution on every connect (redirect hops included) and at config write time. Behind an outbound HTTP proxy (`meta.http_client.proxies` or the JVM `http.proxyHost`/`https.proxyHost` properties), each request target and redirect hop is checked by name and against Pantera's own DNS answer before the connection to the proxy opens; the proxy resolves the name itself, so a target Pantera cannot resolve is left to the proxy -- enforce the same deny list on the proxy. |
| `PANTERA_EGRESS_ALLOW_HOSTS` | *(empty)* | **Fallback tier only** (since 2.2.9): the primary source is the DB-backed `egress_allow_hosts` admin setting, editable in the admin UI's Settings page or at the matching `GET`/`PUT /api/v1/admin/...-settings` endpoint -- hot-reloaded, no restart, applied on every node (see [Configuration Reference](../configuration-reference.md#security-policy-settings-auth_settings-table)). This variable is consulted only while no row has been saved. Comma-separated hostnames exempt from the strict-mode loopback/private-range refusal, e.g. a private registry that must be reachable in strict mode. The allowlist never exempts the cloud metadata service, link-local, any-local or multicast destinations, even when an allowlisted name resolves to one. |
| `PANTERA_UPSTREAM_CREDENTIAL_ALLOW_HOSTS` | *(empty)* | **Fallback tier only** (since 2.2.9): the primary source is the DB-backed `upstream_credential_allow_hosts` admin setting, editable in the admin UI's Settings page or at the matching `GET`/`PUT /api/v1/admin/...-settings` endpoint -- hot-reloaded, no restart, applied on every node (see [Configuration Reference](../configuration-reference.md#security-policy-settings-auth_settings-table)). This variable is consulted only while no row has been saved. Comma-separated additional hosts that may receive an upstream's configured credentials. By default credentials are released only to the upstream host itself -- there is no parent-domain rule; a Bearer challenge realm or index/mirror link on any other host is requested anonymously, so a malicious upstream cannot harvest them. **Docker Hub:** the registry is `registry-1.docker.io` but its token realm is `auth.docker.io`, so authenticated pulls need `auth.docker.io` in this list; without it the proxy pulls as anonymous and logs `bearer_realm_untrusted` (once per upstream and realm host, then at most hourly). |
| `PANTERA_FAILED_LOGINS_DELAY_FROM_FAILURE` | `2` | **Fallback tier only** (since 2.2.15): the primary source is the DB-backed `failed_logins_delay_from_failure` admin setting (Settings → Failed logins, or `PUT /api/v1/admin/failed-logins-settings`). Failed login number from which logins are delayed; `0` = no delay. See [Failed Logins](failed-logins.md). |
| `PANTERA_FAILED_LOGINS_FIRST_DELAY_SECONDS` | `1` | **Fallback tier only**: unit of the delay, in seconds (1-60). |
| `PANTERA_FAILED_LOGINS_MAX_DELAY_SECONDS` | `60` | **Fallback tier only**: longest delay, in seconds (1-3600). |
| `PANTERA_FAILED_LOGINS_LOCK_AFTER` | `3` | **Fallback tier only**: failed logins after which a user is locked; `0` = no lock. |
| `PANTERA_FAILED_LOGINS_UNLOCK_AFTER_MINUTES` | `0` | **Fallback tier only**: minutes after which a lock ends by itself; `0` = only an admin unlocks. |
| `PANTERA_FAILED_LOGINS_FORGET_AFTER_MINUTES` | `0` | **Fallback tier only**: minutes without a new failure after which the count starts again; `0` = never. |
| `PANTERA_FAILED_LOGINS_COUNT_REJECTED_KEYS` | `false` | **Fallback tier only**: whether a rejected API key counts as a failed login, sent as a password or as a Bearer token. |
| `PANTERA_FAILED_LOGINS_LOCK_ALL_CREDENTIALS` | `true` | **Fallback tier only**: whether a lock blocks every credential or password sign-in only. |
| `PANTERA_FAILED_LOGINS_FULL_LOCK_ENABLED` | `true` | **Fallback tier only** (2.2.21): whether a user who fails from enough distinct addresses is locked at every address. |
| `PANTERA_FAILED_LOGINS_FULL_LOCK_ADDRESSES` | `3` | **Fallback tier only** (2.2.21): number of distinct addresses with failures that set the lock at every address (2-100). |
| `PANTERA_FAILED_LOGINS_SECOND_FACTOR_LIMIT` | `5` | **Fallback tier only**: sign-ins whose password was right but whose second factor was not confirmed after which password sign-in of the user is paused (0-100); `0` = no pause. Never a failed login. |
| `PANTERA_FAILED_LOGINS_SECOND_FACTOR_PAUSE_MINUTES` | `15` | **Fallback tier only**: length of that pause, in minutes (1-1440); unconfirmed second factors count while each comes within this time of the previous one. |
| `PANTERA_PASSWORD_SIGN_IN_OKTA` | `all` | **Fallback tier only** (since 2.2.15): the primary source is the DB-backed `password_sign_in_okta` admin setting (Settings → Auth Providers, or `PUT /api/v1/admin/password-sign-in-settings`). Where the Okta provider checks a user name and password: `all` (sign-in form and repository requests), `form` (sign-in form only) or `off`. A value that is none of the three is ignored. |
| `PANTERA_PASSWORD_SIGN_IN_KEYCLOAK` | `all` | **Fallback tier only**: the same for the Keycloak provider. |
| `PANTERA_PASSWORD_SIGN_IN_GITHUB` | `all` | **Fallback tier only**: the same for the GitHub provider, which takes a personal access token as the password. |
| `PANTERA_SIGN_IN_REPORT_ENABLED` | `true` | **Fallback tier only** (since 2.2.15): the primary source is the DB-backed `sign_in_report_enabled` admin setting (Settings → Sign-in report, or `PUT /api/v1/admin/sign-in-report-settings`). `false`: sign-in failures are not noted or stored. |
| `PANTERA_SIGN_IN_REPORT_RETENTION_DAYS` | `90` | **Fallback tier only**: days after its last event that a line of the sign-in failures report is kept (1-3650). |
| `PANTERA_CLIENT_BASE_URL` | `` (empty) | **Fallback tier only**, mirrors the DB-backed `client_base_url` admin setting, editable at `GET`/`PUT /api/v1/admin/client-base-url-settings` or the admin UI's Settings page -- hot-reloaded, no restart, broadcast to every cluster node. Canonical origin (+ optional path prefix), e.g. `http://localhost:9999` or `https://reg.example.com/artifactory`, used to build absolute links Pantera emits (npm `dist.tarball`) for every repository on the main port with no explicit `url:` (a repository on its own `port` links to the origin it is served on). Once set, it is ENFORCED for those repositories, not merely a default: `Host` and `X-Forwarded-*` are not consulted at all for them, so a spoofed `Host` cannot steer their links. It does not make `PANTERA_TRUST_FORWARDED_HEADERS`/`PANTERA_CLIENT_BASE_HOST_ALLOWLIST`/`PANTERA_CLIENT_BASE_SCHEME` unnecessary when repositories run on their own ports: those repositories derive their links from the request under these settings. Must parse as an absolute `http`/`https` URL; an invalid value at the admin endpoint is rejected with `400` before anything is written. Empty (the default) leaves the two settings below in effect exactly as before this setting existed. |
| `PANTERA_CLIENT_BASE_SCHEME` | `auto` | **Fallback tier only**, mirrors the DB-backed `client_base_scheme` admin setting, editable at `GET`/`PUT /api/v1/admin/client-base-url-settings` or the admin UI's Settings page -- hot-reloaded, no restart. One of `auto`, `http`, `https`. `auto` derives the scheme from the request (`X-Forwarded-Proto` when forwarded headers are trusted, else `http`). Set to `https` when Pantera is behind a TLS-terminating layer-4 load balancer that forwards neither TLS nor `X-Forwarded-Proto` -- without it every emitted link says `http`. The host keeps deriving per request, so multiple client-facing DNS names each keep their own URLs. An invalid value at the admin endpoint is rejected with `400` before anything is written. |
| `PANTERA_TRUST_FORWARDED_HEADERS` | `false` | **Fallback tier only** (since 2.3.0): the primary source is the DB-backed `trust_forwarded_headers` admin setting, editable at `GET`/`PUT /api/v1/admin/client-base-url-settings` or the admin UI's Settings page -- hot-reloaded, no restart, broadcast to every cluster node. This env var is consulted only when no `auth_settings` row is present (the key name is unchanged from the pre-2.3.0 env-only flag, so an existing deployment's setting keeps working as-is). Set to `true` only when Pantera sits behind a fronting reverse proxy that overwrites `X-Forwarded-Proto`, `X-Forwarded-Host`, and `X-Forwarded-Prefix` on **every** inbound request (e.g. nginx/ALB in front of the backend). These headers are client-suppliable and are used to build the client-facing base URL for absolute links Pantera emits (npm `dist.tarball`); if left trusted without such a proxy, a client can steer those URLs at an arbitrary host and the response is cacheable by the fronting proxy. When `false` (the default), the base URL is derived from the `Host` header only (scheme `http`, subject to `PANTERA_CLIENT_BASE_HOST_ALLOWLIST` below) and `X-Forwarded-Prefix` is ignored. While `PANTERA_CLIENT_BASE_URL` above is set it is ignored on the main port, but it still applies to every repository on its own `port`. See [Configuration Reference](../configuration-reference.md#78-miscellaneous) for how a repository's own `url:` key is the other way to make a reverse-proxy deployment correct. |
| `PANTERA_CLIENT_BASE_HOST_ALLOWLIST` | `` (empty) | **Fallback tier only**, mirrors the DB-backed `client_base_host_allowlist` admin setting (same endpoint as above). Comma-separated `Host` header values permitted when deriving the client-facing base URL, matched case-insensitively including port. **Empty is PERMISSIVE** -- any `Host` is honoured, matching pre-2.3.0 behaviour, so upgrading an existing deployment never breaks it. A non-matching `Host` is treated exactly as an absent one (never emitted verbatim) -- see [Configuration Reference](../configuration-reference.md#78-miscellaneous). Pantera logs a startup WARN (`event.action=client_base_host_allowlist_permissive`) while the resolved allowlist is empty, since that means any `Host` a client sends is currently trusted. While `PANTERA_CLIENT_BASE_URL` above is set it is ignored on the main port, but it still applies to every repository on its own `port`, which links to the `Host` it was reached by: keep it set, listing each such port's client-facing `host:port`. |

---

## JVM and Runtime

| Variable | Default | Description |
|----------|---------|-------------|
| `JVM_ARGS` | (see Dockerfile defaults) | Complete JVM argument string. When set, replaces all default JVM flags. Keep `-XX:HeapDumpPath` on a directory that exists in the image (`/var/pantera/logs/dumps/`) and is backed by a volume with free space at least the size of the heap; otherwise an out-of-memory exit leaves no heap dump. A path ending in `.hprof` gets the container's start time and host name added (`heapdump-20261028-090100-<host>.hprof`), so dumps from successive restarts or several instances sharing one volume never collide. The image runs a JDK that carries the fix for CVE-2026-114938 and no longer passes `-XX:-UseBASE64Intrinsics`. |
| `ULIMIT_NOFILE` | `1048576` | Target file descriptor soft limit. The container entrypoint raises the soft limit to this value or the hard limit, whichever is lower. |
| `ULIMIT_NPROC` | `65536` | Target process/thread soft limit. |

---

## Logging

| Variable | Default | Description |
|----------|---------|-------------|
| `LOG4J_CONFIGURATION_FILE` | (none) | Path to an external Log4j2 configuration file. When set, overrides the built-in logging configuration. |

---

## Secrets (Used in pantera.yml via ${VAR})

These variables are not read directly by Pantera code but are referenced in `pantera.yml` via `${VAR}` substitution:

| Variable | Description |
|----------|-------------|
| `JWT_PRIVATE_KEY_PATH` | Path to RSA private key PEM file for JWT signing (replaces `JWT_SECRET`) |
| `JWT_PUBLIC_KEY_PATH` | Path to RSA public key PEM file for JWT verification |
| `POSTGRES_USER` | PostgreSQL username |
| `POSTGRES_PASSWORD` | PostgreSQL password |
| `KEYCLOAK_CLIENT_SECRET` | Keycloak OIDC client secret |
| `OKTA_ISSUER` | Okta issuer URL |
| `OKTA_CLIENT_ID` | Okta OIDC client identifier |
| `OKTA_CLIENT_SECRET` | Okta OIDC client secret |
| `OKTA_REDIRECT_URI` | OAuth2 callback URL |

> **v2.1.0 change:** `JWT_SECRET` is no longer used. Pantera will fail to start if `meta.jwt.secret` is still present in `pantera.yml`. See [Upgrade Procedures](upgrade-procedures.md#jwt-migration-hs256-to-rs256) for migration steps.

---

## AWS

These variables are consumed by the AWS SDK inside the container:

| Variable | Description |
|----------|-------------|
| `AWS_CONFIG_FILE` | Path to AWS config file inside the container |
| `AWS_SHARED_CREDENTIALS_FILE` | Path to AWS credentials file inside the container |
| `AWS_SDK_LOAD_CONFIG` | Set to `1` to load AWS config |
| `AWS_PROFILE` | AWS named profile |
| `AWS_REGION` | AWS region |

---

## Elastic APM

| Variable | Default | Description |
|----------|---------|-------------|
| `ELASTIC_APM_ENABLED` | `false` | Enable Elastic APM agent |
| `ELASTIC_APM_ENVIRONMENT` | `development` | APM environment label |
| `ELASTIC_APM_SERVER_URL` | -- | APM server URL |
| `ELASTIC_APM_SERVICE_NAME` | `pantera` | Service name in APM |
| `ELASTIC_APM_SERVICE_VERSION` | -- | Application version in APM |
| `ELASTIC_APM_LOG_LEVEL` | `INFO` | APM agent log level |
| `ELASTIC_APM_LOG_FORMAT_SOUT` | `JSON` | APM log output format |
| `ELASTIC_APM_TRANSACTION_MAX_SPANS` | `1000` | Max spans per transaction |
| `ELASTIC_APM_ENABLE_EXPERIMENTAL_INSTRUMENTATIONS` | `true` | Enable experimental instrumentations |
| `ELASTIC_APM_CAPTURE_BODY` | `errors` | When to capture request body |
| `ELASTIC_APM_USE_PATH_AS_TRANSACTION_NAME` | `false` | Use URL path as transaction name |
| `ELASTIC_APM_SPAN_COMPRESSION_ENABLED` | `true` | Enable span compression |
| `ELASTIC_APM_CAPTURE_JMX_METRICS` | -- | JMX metric capture pattern |

---

## Authentication Cache (auth-enabled)

Two-tier cache (L1 Caffeine + L2 Valkey) in front of `LocalEnabledFilter`. See [Cache Configuration](cache-configuration.md#auth-enabled-cachedlocalenabledfilter).

| Variable | Default | Description |
|----------|---------|-------------|
| `PANTERA_AUTH_ENABLED_L1_SIZE` | `10000` | L1 (Caffeine) max entries. |
| `PANTERA_AUTH_ENABLED_L1_TTL_SECONDS` | `300` | L1 TTL in seconds. |
| `PANTERA_AUTH_ENABLED_L2_ENABLED` | `true` | Enable the Valkey L2 tier. Set `false` to run L1-only. |
| `PANTERA_AUTH_ENABLED_L2_TTL_SECONDS` | `3600` | L2 TTL in seconds. |
| `PANTERA_AUTH_ENABLED_L2_TIMEOUT_MS` | `100` | L2 read timeout in milliseconds. |

---

## Group Metadata Stale Cache

Two-tier last-known-good fallback for group repositories. `l2.ttlSeconds = 0` is intentional -- Valkey LRU owns eviction. See [Cache Configuration](cache-configuration.md#group-metadata-stale-groupmetadatacache-stale-fallback).

| Variable | Default | Description |
|----------|---------|-------------|
| `PANTERA_GROUP_METADATA_STALE_L1_SIZE` | `100000` | L1 max entries. |
| `PANTERA_GROUP_METADATA_STALE_L1_TTL_SECONDS` | `2592000` | L1 TTL in seconds (30 days). |
| `PANTERA_GROUP_METADATA_STALE_L2_ENABLED` | `true` | Enable the Valkey L2 tier. |
| `PANTERA_GROUP_METADATA_STALE_L2_TTL_SECONDS` | `0` | L2 TTL in seconds. `0` means no TTL; Valkey LRU evicts. |
| `PANTERA_GROUP_METADATA_STALE_L2_TIMEOUT_MS` | `100` | L2 read timeout in milliseconds. |

---

## HTTP/3

| Variable | Default | Description |
|----------|---------|-------------|
| `PANTERA_HTTP3_PROXY_PROTOCOL` | `false` | When `true`, the HTTP/3 listener expects a PROXY-protocol prelude on every connection (Jetty's `ProxyConnectionFactory`) and takes the client address from it. Leave it off unless something in front of the listener really sends one: UDP load balancers, including an AWS NLB, do not, and every connection would fail. Behind an NLB enable client IP preservation on the UDP target group instead. See [Deployment behind an NLB](deployment-nlb.md). |
| `PANTERA_HTTP3_UDP_RECEIVE_BUFFER` | `7340032` (7 MiB) | Receive buffer, in bytes, the HTTP/3 listener asks for on its UDP socket: `0` keeps the system's, or a whole number of bytes from `1` to `2147483647`. Another value (`7MiB`, `-1`, a larger number) is logged as a `WARN` at start (`event.action: http3_receive_buffer`) and the default is asked for. Linux grants at most `net.core.rmem_max`, a setting of the host or Kubernetes node that a container cannot raise. When the socket gets less than it asked for, Pantera logs a `WARN` at start (`event.action: http3_receive_buffer`). With a small buffer, some clients now and then leave a request unfinished when many connections transfer at once (70 at once in our tests: curl with OpenSSL's QUIC a download that stalls or a connection it breaks off, Jetty's HTTP/3 client an upload that does not finish in time). See [HTTP/3 Protocol Support](../configuration-reference.md#26-http3-protocol-support). |

---

## Scheduler

| Variable | Default | Description |
|----------|---------|-------------|
| `PANTERA_JOB_DATA_REGISTRY_MAX` | `10000` | Sanity cap on entries in `JobDataRegistry`. Exceeding this threshold emits an ECS error log naming a key prefix so operators can locate the leaking scheduler site. Entries are never silently dropped. |

---

## Related Pages

- [Configuration](configuration.md) -- Main pantera.yml configuration
- [Configuration Reference](../configuration-reference.md#7-environment-variables-reference) -- Environment variables in the configuration reference
- [Performance Tuning](performance-tuning.md) -- How to size thread pools and connection pools
- [Installation](installation.md) -- Setting environment variables in Docker
- [Cache Configuration](cache-configuration.md) -- Full cache tier reference
- [Database](database.md) -- Hikari fail-fast and canary ramp
