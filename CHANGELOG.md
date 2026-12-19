# Changelog

## Version 2.3.0

### 🌟 New features

- **Docker registries implement the OCI 1.1 Referrers API** (`GET .../referrers/<digest>`, `subject`/`OCI-Subject`), so cosign, notation, `oras attach`/`discover`, and SBOM attachment work against hosted repos. Deleting a referrer manifest by digest removes it from the listing, and a blob a referrer uses counts as in use for blob `DELETE`. ([@aydasraf](https://github.com/aydasraf))
- **A `docker-group` answers `tags/list` with the union of its members' tags.** ([@aydasraf](https://github.com/aydasraf))
- **PyPI hosted repositories serve PEP 658 core metadata and the legacy JSON API** — `twine upload` extracts the distribution's `METADATA`/`PKG-INFO` and serves it at `<file>.metadata`, advertised through the PEP 714 `core-metadata` key / `data-core-metadata` attribute (the legacy `dist-info-metadata` forms are kept for older clients), and `GET /pypi/<package>/json` is synthesized from the same persisted files for poetry and pip-tools. ([@aydasraf](https://github.com/aydasraf))
- **The Go proxy forwards checksum-database (`sumdb`) lookups** upstream (cached, offline-safe), so `go get` can keep `GOSUMDB` on; a group forwards them through its `go-proxy` member and a local repository answers `404`. ([@aydasraf](https://github.com/aydasraf))
- **`releaseImmutable` is accepted as a deprecated alias of `immutable`** on hosted `maven`/`gradle` repositories: it is read only when `immutable` is absent, and the UI replaces it with `immutable` on save. ([@aydasraf](https://github.com/aydasraf))
- **Presigned direct-download for all formats** — a per-repo `download-mode` (`stream`/`redirect`/`auto`) `302`s the immutable artifact byte to a time-limited object-store URL for Docker, npm, PyPI, conda, Go, Gem, RPM, Helm, Debian, generic files, Maven/Gradle, NuGet, Composer, and Hex; metadata is never redirected, and streaming stays the default and automatic fallback. A redirected download counts in `pantera_artifact_downloads_total` of the repository the client asked, without bytes, since the storage sends them. ([@aydasraf](https://github.com/aydasraf))
- **Cross-node invalidation for `cache.mode: index`** — a write/delete on one node drops peers' stale disk-cache entries over pub/sub instead of waiting out the TTL. ([@aydasraf](https://github.com/aydasraf))
- **Maven signature verification reads the scoped PGP keyring** — `verifyPgp` checks `.asc`/`.sig` signatures against the trusted keys of scope `maven` in the keyring of 2.2.21, found by the id of a key or of any of its subkeys. The keys are managed on the one *PGP Keyring* admin page and with `/api/v1/admin/pgp-keys` (a key added without a scope goes to `maven`); a change counts at once on the node that made it and, with Valkey, on every other node, else within 30 seconds. Keys a 2.3.0 pre-release stored once per key and per subkey stay trusted, each row for its own key only, and dropping such a key also drops its other pre-release rows. ([@aydasraf](https://github.com/aydasraf))
- **S3 storage gains a configurable `storage-class`** and moves behind a backend-agnostic `BlobStore`/`Presigner` layer, the basis of presigned downloads and `cache.mode: index` on AWS S3 and S3-compatible endpoints (MinIO, Cloudflare R2, Backblaze B2, Wasabi, Ceph). ([@aydasraf](https://github.com/aydasraf))

### ⚡ Performance

- **Opt-in index-accelerated S3 cache (`cache.mode: index`)** — an in-memory `StorageIndex` answers `exists`/`metadata`/`list` and a disk hit's `value()` with zero S3 round-trips (vs 1–2 HEADs per hit), single-flighting cold misses. ([@aydasraf](https://github.com/aydasraf))
- **`cache.mode: index` async durable write-back** — `save()` is acked from local disk and uploaded to S3 by a bounded, retrying, crash-replaying pool (a saturated queue `503`s; `cache.write-through: true` restores synchronous), with write-back/eviction metrics + a `PanteraWriteBackQueueNearCapacity` alert. ([@aydasraf](https://github.com/aydasraf))
- **`cache.mode: index` byte-bounded eviction** — an in-memory byte counter with LRU/LFU watermark eviction (`cache.max-disk-bytes`, `cache.eviction-*`), no `Files.walk`, sharded across a 2-level fan-out. ([@aydasraf](https://github.com/aydasraf))
- **The PyPI proxy legacy JSON API is TTL-cached** with single-flight and serve-stale, so an upstream blip no longer breaks `poetry` resolution of cached packages. ([@aydasraf](https://github.com/aydasraf))
- **PyPI `/simple/` cooldown-filtered index is cached, not recomputed per request** — materialised into the shared cooldown cache (self-busting on content change, reusing every existing invalidation hook), so a hot package isn't re-filtered each time. ([@aydasraf](https://github.com/aydasraf))

### 🔧 Bug fixes

- **Clustered deployments no longer drop artifact events or proxy index/audit records** — the per-node event drain and the per-format proxy index/audit processors (Maven, npm, PyPI, Go, Composer) ran through cluster-shared Quartz, which could fire them on the wrong node or delete another node's job; they now run on each node's own scheduler. ([@aydasraf](https://github.com/aydasraf))
- **Docker manifest `GET`/`HEAD` honour `Accept`** — a `406` when the client accepts none of the manifest's media types (wildcards respected), instead of an unparseable body. ([@aydasraf](https://github.com/aydasraf))
- **Docker proxy caches manifests per negotiated `Accept`-variant** — the client's `Accept` is forwarded upstream and keys the cache, so a multi-variant tag no longer cross-serves the wrong media type. ([@aydasraf](https://github.com/aydasraf))
- **PyPI uploads verify the client's `sha256_digest`** — a `twine upload` whose declared digest does not match the uploaded bytes is refused with `400`. ([@aydasraf](https://github.com/aydasraf))
- **Go dependency resolution survives upstream outages** — `@v/list` and `@latest` on a proxy are TTL-cached, single-flighted, and serve the last fetched copy when upstream is unreachable; cooldown evaluation of `@v/list` is bounded to the newest 50 versions (older versions are always listed). ([@aydasraf](https://github.com/aydasraf))
- **Hosted `maven-metadata.xml` no longer drops versions under concurrent deploys** (per-GA lock with bounded retry), and proxy artifact responses carry the full conditional/validator header set. ([@aydasraf](https://github.com/aydasraf))
- **Composer `packages/list.json` and `p2/available-packages.json` are served** on hosted repositories (and forwarded upstream on proxies) instead of answering `404`. ([@aydasraf](https://github.com/aydasraf))
- **A PyPI proxy hides a version's PEP 658 `.metadata` while cooldown cannot check it** — `404` with `X-Pantera-Cooldown: unavailable`, without asking the upstream, as it does for a blocked version; pip falls back to the file, which a cached copy serves and a new one refuses with `403` `cooldown_unavailable`. ([@aydasraf](https://github.com/aydasraf))
- **PyPI proxy repositories keep `data-yanked` through the cooldown filter** — a release yanked upstream stays marked `data-yanked` in the filtered `/simple/<pkg>/` HTML and `yanked` in the JSON, so pip's yank handling works for proxied packages. ([@aydasraf](https://github.com/aydasraf))

### 🔒 Security

- **Maven/Gradle PGP verification is enforced, not inert** — `verifyPgp` verifies `.asc` signatures against the admin keyring (`/api/v1/admin/pgp-keys`, scope `maven`): an artifact whose signature does not verify is never kept in the cache, and a hosted primary is quarantined (unresolvable, excluded from `maven-metadata.xml`) until a matching signature verifies, in either upload order. A keyring that cannot be read verifies nothing: a proxied primary is not kept in the cache, and a hosted upload gets `503` `keyring_unavailable` with nothing published, so a retry completes it. ([@aydasraf](https://github.com/aydasraf))
- **Composer proxied dist archives are verified against the packument `dist.shasum`** — the SHA-1 is computed over the streamed bytes before the cache commit; a mismatch is never cached and is audited as `checksum_mismatch` (Composer rejects the mismatching archive client-side as well). ([@aydasraf](https://github.com/aydasraf))
- **Docker proxy repositories verify cached blob integrity** — the cache-store path re-hashes the streamed bytes and rejects a digest mismatch. ([@aydasraf](https://github.com/aydasraf))
- **Authorization and resilience-threshold changes propagate across the cluster** — role/permission, publishing-filter and circuit-breaker threshold edits made on one node invalidate every peer's cache over pub/sub, with the cache TTL as the backstop. ([@aydasraf](https://github.com/aydasraf))
- **Removed a non-functional Go archive integrity claim** — the proxy no longer writes a `.ziphash` sidecar the GOPROXY protocol does not define; genuine verification is the proxied `sumdb`. ([@aydasraf](https://github.com/aydasraf))

## Version 2.2.21

### ⚠️ Breaking changes

- **HTTP/3 is removed.** 2.2.21 has neither the HTTP/3 listener of a repository nor the HTTP/3 option of the outbound HTTP client, both experimental and opt-in in 2.2.20. The settings are ignored with a `WARN` (`event.action: http3_unavailable`): a repository's `http3: true` and its own `http_client.http3: true` at every start of that repository, and `meta.http_client.http3: true` of `pantera.yml` once at start; `http3_ssl` is not read. Clients reach the repositories over HTTP/1.1 and HTTP/2 on the same ports: a repository that had `http3: true`, served over UDP only until now, is served on its `port` over TCP like every other repository, so publish and allow that port for TCP and terminate TLS in front of it. Such a repository whose `port` is also the main port, the API port, the metrics port or another repository's `port` (a UDP number beside a TCP one until now) is not started on it: an `ERROR` with `event.reason: http3_port_shared` names the other user, and everything else starts; give the repository a port of its own. Outbound requests use HTTP/1.1. A UDP listener or load-balancer rule you opened for HTTP/3 can be removed. See [HTTP/3](docs/configuration-reference.md#26-http3-protocol-support) and the [upgrade notes](docs/admin-guide/upgrade-procedures.md#upgrading-to-2221). ([@aydasraf](https://github.com/aydasraf))
- **`anonymous_read` and `anonymous_write` now take effect.** In 2.2.20 the flags were inert: a repository with `anonymous_read: true` answered `401` to a client that sent no credentials, as the authorization check challenged every such request, and uploads to a repository with `anonymous_write: true` were refused the same way. From 2.2.21 such requests are served as `anonymous`. On a group, `anonymous_read` opens reads of every member through the group, whatever the members' own flags say. Configurations that already carry the flags never pass through the new confirmation of the admin UI: list your repositories and groups with these flags before upgrading, and turn off the ones you do not mean. `anonymous_write` never covers a delete: a `DELETE` without credentials (an artifact delete, a proxy eviction) is still refused with `401` and needs a user with the delete permission. Wrong credentials are still refused with `401`. The Docker `/v2/` ping always asks for credentials, on the main port and on a repository's own port, so classic docker clients need `docker login` even on a repository with `anonymous_read: true`; anonymous pulls for them would need a token endpoint, which Pantera does not provide. ([@aydasraf](https://github.com/aydasraf))
- **`anonymous_write` is allowed on hosted repositories only.** The repository API refuses `anonymous_write: true` on a proxy or a group with `400`, and the bulk access policy skips them (`anonymous_write_not_hosted`). A config that already has it on a proxy or a group is loaded with the flag ignored and one `WARN` (`event.action: repository_config_invalid`, `event.reason: anonymous_write_not_hosted`). The flag covers uploads, never delete. An unset `anonymous_read` reads as `false` for every kind in the bulk policy. ([@aydasraf](https://github.com/aydasraf))
- **Locks set before the upgrade become locks at every address.** Failed logins are now counted per user and client address; a lock that existed before 2.2.21 holds at every address until an administrator unlocks the user or the unlock time passes. With several nodes, once a 2.2.21 node has migrated the database (`V154` changes the key of `login_failures`), nodes still on 2.2.20 cannot record failed logins until they are replaced: replace all nodes in one rollout. ([@aydasraf](https://github.com/aydasraf))
- **Behind a reverse proxy, the client address of a repository request is the proxy's unless you say otherwise.** Repository listeners now take the client address from the TCP peer unless `trust_forwarded_headers` is on (or the listener has `proxy_protocol` on). Behind a reverse proxy with the default, access logs, the sign-in failures report and the failed-login lock per address all see the proxy's address: the failed logins of a user from every machine behind it count at that one address, and a lock of that address stops the user on all of them. Turn on `trust_forwarded_headers` when the proxy overwrites `X-Forwarded-For`, or `proxy_protocol` when the load balancer sends the PROXY protocol. ([@aydasraf](https://github.com/aydasraf))
- **While cooldown cannot check a version, only versions already cached are served, for every repository type.** When the cooldown circuit breaker is open, an evaluation fails or a release date cannot be looked up, a version that is not cached yet is refused with `403`, `X-Pantera-Cooldown: unavailable`, `Retry-After: 30` and `event.reason: cooldown_unavailable` (2.2.20 let it through and cached it); cached versions keep being served. A release-date lookup that fails (Maven Central, the Go module proxy, the publish-date table, a file-proxy's `HEAD`, a Docker image config) is a check that cannot be made: only a date source that answers `404` or `410` has no date for the version, while a `429`, another `4xx`, a `5xx` or a timeout is a failed lookup (2.2.20 read a rate-limited or failed Maven Central lookup as "not there", and a Maven proxy then took the upstream's `Last-Modified` instead). A date source that fails refuses only the versions it cannot date: it never opens the cooldown circuit breaker, which only database failures (the publish-date table included) open. Version lists and metadata keep the versions released before the window and the versions without a date, and hide the versions inside the window and those whose date lookup failed (a version whose block an administrator released stays listed, as it is served); a list hidden whole that way answers `X-Pantera-Cooldown: unavailable` instead of `all-blocked`. An npm packument whose cooldown filtering fails (database error, timeout) is decided by its release dates instead of being served unfiltered. A group whose member cannot check goes on to the next member, and refuses only when no member serves. A block that cooldown decided but could not save in the database still blocks (2.2.20 let the version through). A `terraform-proxy` serves a version without a release date, and serves a version whose files are stored while cooldown cannot check. Each refusal is audited as `artifact_access` with reason `cooldown_unavailable`. See [When Cooldown Cannot Check](docs/admin-guide/cooldown.md#when-cooldown-cannot-check). ([@aydasraf](https://github.com/aydasraf))
- **The image runs on Debian 13 from Docker Hardened Images and has no shell.** The base moves from `eclipse-temurin:21.0.13.1_2-jre-alpine` to `dhi.io/eclipse-temurin:21.0.13.1-debian13` (the same JRE release, on glibc, pinned by digest). The image has no shell, `curl`, `cat` or package manager any more: `docker exec pantera sh`, a command override through `sh -c` and a health check that runs `curl` fail. The user (`2021:2020`), the volumes, the ports, `JVM_ARGS`, `ULIMIT_NOFILE`, `ULIMIT_NPROC` and the heap dump name work as before; a new entrypoint, `pantera-start`, does what the shell command did, and Java is still process 1. `jattach` (now 2.2) stays for thread dumps, heap dumps and `jcmd`; `pantera-health` is new, for health checks (`["CMD", "pantera-health"]`). `JAVA_HOME` is `/usr/lib/jvm/temurin-21`, and the Temurin start script that added `USE_SYSTEM_CA_CERTS` and `/certificates` to the trust store is gone: to trust your own certificate authority, mount a trust store that holds the image's certificate authorities and yours, and name it in `JAVA_TOOL_OPTIONS` ([how](docs/admin-guide/installation.md#trusting-your-own-certificate-authorities)). Building the image from source needs `docker login dhi.io`. See the [upgrade notes](docs/admin-guide/upgrade-procedures.md#upgrading-to-2221). ([@aydasraf](https://github.com/aydasraf))
- **A user who must change the password is refused on the API, API tokens included.** Until now only the UI sent the bootstrap administrator, or any user whose `must_change_password` is set, to the password change; the API served such a user. The server now refuses every `/api/v1/*` request made with a session or an API token of that user with `403 PASSWORD_CHANGE_REQUIRED`, except `GET /api/v1/auth/me`, `POST /api/v1/auth/refresh` and `POST /api/v1/users/<own name>/password`; repository requests are not affected, and an `env` user named like a flagged database user (`admin`, say) is refused as well. A script that uses such a user stops working on the API until the password is changed, in the UI or with that call: find these users with `SELECT username FROM users WHERE must_change_password;` before the upgrade. The change revokes the user's tokens, as every password change does, so the script needs a new API token. Each refusal logs an `INFO` record with `event.reason: password_change_required`; the UI goes to the password change page on this answer. See [Authentication](docs/admin-guide/authentication.md#what-the-api-answers-until-the-password-is-changed) and the [upgrade notes](docs/admin-guide/upgrade-procedures.md#upgrading-to-2221). ([@aydasraf](https://github.com/aydasraf))
- **With a database the `env` provider is ignored.** With `artifacts_database` set, a `type: env` entry of `credentials` signs nobody in: Pantera logs one `WARN` at start (`event.reason: env_ignored_with_database`), and `PANTERA_USER_NAME` / `PANTERA_USER_PASS` are refused like any unknown name and password (sign-in form, `POST /api/v1/auth/token` and repository requests, counted as failed logins as usual). 2.2.20 signed the env user in, and a database user of that name without a password gave it roles; that recipe no longer works. No setting turns the provider back on. A database user without a password never signs in with any password, the empty one included; users created by SSO still sign in through their identity provider. Deployments that signed in with the env user switch to a database user, such as the bootstrap administrator (`PANTERA_BOOTSTRAP_ADMIN_PASSWORD`). Without a database nothing changes. ([@aydasraf](https://github.com/aydasraf))

### 🌟 New features

- **Failed logins are counted per user and client address, with a lock at every address.** A delay or lock at one address no longer stops the user signing in from the others; a user with failed logins from 3 distinct addresses (`failed_logins_full_lock_addresses`, 2 to 100; `failed_logins_full_lock_enabled`, `PANTERA_FAILED_LOGINS_FULL_LOCK_*`) is locked at every address (`account_full_lock`). An address counts towards that lock while its lock is in force, or else while its last failure is recent: later than the user's last successful password login or the last unlock of that lock, and less than a day old with *Forget failures after* at 0, its default, else not yet forgotten (we recommend `1440`, see [Failed Logins](docs/admin-guide/failed-logins.md)). A successful password login clears the failures of its own address; at other addresses that are not locked it ends only the part the earlier failures have in that lock, while their counts, delays and locks stay, so a build that signs in every few seconds cannot reset the count of a guesser at another address, and a guesser who moves on after each lock still reaches the lock everywhere. A success ends no lock; unlocking the lock of every address does not bring old failures back into its count. With *Unlock automatically after* at 0, its default, a locked address keeps counting towards the lock at every address until an administrator unlocks it, however old the lock: a forgotten lock and one mistyped password at each of two other addresses lock the user everywhere, so clear stale address locks or set an automatic unlock time. The locked users list shows one row per name and address, with an **All addresses** tag and **Unlock user**; `POST /api/v1/users/:name/unlock` takes an optional `address`. ([@aydasraf](https://github.com/aydasraf))
- **Open files are metered, and a low limit is warned about.** `process_files_open_files` and `process_files_max_files` are exported and charted on the infrastructure dashboard ("Open files", "Used share"). At start Pantera logs a `WARN` (`event.action: file_descriptor_limit_low`) when the limit is below 65536. A failure with `Too many open files` or `No file descriptors available` carries the reason `file_descriptors_exhausted`; an npm cache entry that could not be read for that reason is logged as `ERROR` instead of a `cache_read_race` warning. ([@aydasraf](https://github.com/aydasraf))
- **A `file-proxy` refreshes metadata files in the background.** A file whose path matches a metadata pattern (default `**/index.json`) is served from the cache and, once its cached copy is older than the refresh period (default `PT2H`), fetched again in the background, without waiting for it, by each node on its own; a failed refresh keeps the cached copy and the file is left alone for up to five minutes (`WARN`, `event.action: file_proxy_metadata_refresh`). Metadata paths are not blocked by cooldown. The default pattern applies to every existing `file-proxy` as well: after the upgrade its `index.json` files are refreshed and are no longer held by cooldown. Set the defaults in System Settings (*File proxy metadata*, `GET`/`PUT /api/v1/admin/file-proxy-metadata-settings`, `PANTERA_FILE_PROXY_METADATA_PATHS` / `_MAX_AGE`) and override them per repository with `metadata_paths` and `metadata_max_age`. ([@aydasraf](https://github.com/aydasraf))
- **The admin UI asks before anonymous read is turned on for a group.** A group's `anonymous_read` decides for everything read through it, so the repository form and the bulk **Anonymous access…** dialog list the group's members and ask for a confirmation; **Cancel** leaves the setting off. The anonymous upload checkbox is shown for local repositories only. ([@aydasraf](https://github.com/aydasraf))
- **PGP keyring admin API with scopes, approvals and marks.** Trusted keys are kept per scope (`maven`, `terraform:<registry host>/<namespace>`, case-insensitive). `GET`/`POST /api/v1/admin/pgp-keys` list and add keys, `POST /api/v1/admin/pgp-keys/:keyId/approve` trusts a pending key and `DELETE /api/v1/admin/pgp-keys/:keyId` drops one; the last trusted key of a `terraform:` scope (which pins a new key on first use once it has none) is dropped only with `force=true`. `GET /api/v1/admin/pgp-scopes` lists the scopes waiting for a decision on packages without a signature, and `PUT /api/v1/admin/pgp-scopes/mark` allows them. Only what a key's own primary key signed is stored (at most 64 KiB): certifications by other keys are dropped, and expiry and key flags are read from verified signatures only. A stored key offered again takes its publisher's later expiry, new signing subkey or revocation; a key that verifies nothing is never pinned on first use, and is refused by `POST` and approve (`409 pgp_key_unusable`). Every change is audited (`PGP_KEY_ADD`, `PGP_KEY_APPROVE`, `PGP_KEY_DROP`, `PGP_SCOPE_MARK`) and reaches every node at once over Valkey. The admin UI has a **PGP Keyring** page: keys and scopes waiting for approval first, trusted keys grouped by scope, an Add key dialog, and a confirmation before the last trusted key of a `terraform:` scope is dropped. See [PGP Keyring](docs/admin-guide/pgp-keyring.md). ([@aydasraf](https://github.com/aydasraf))
- **Terraform and OpenTofu registry proxy (`terraform-proxy`).** A repository proxies one registry (`registry.terraform.io` or `registry.opentofu.org`) for the `terraform` and `tofu` CLIs, which point the `providers.v1` and `modules.v1` services of the registry host at it in a CLI `host` block; the type requires `anonymous_read: true` and one remote. Cooldown hides versions inside the window from the versions lists and refuses them when asked for (`cooldown_active`); a version without a release date is allowed. The `SHA256SUMS` of a provider version must be signed by a key trusted for its scope `terraform:<registry host>/<namespace>`: the first key is pinned on first use, a changed key waits as pending in the PGP Keyring until an admin approves it, and a namespace without signatures needs an admin mark and then pins the sum of each package. Provider zips and module archives are checked before they are stored; a package that does not match its sum is never stored and its download is broken off. Modules are served only from `git::https://github.com/<owner>/<repo>?ref=…` sources, re-packed from codeload archives that must be clean `git archive` output. Downloads go only to `download_hosts` (default: `releases.hashicorp.com`, `github.com`, `objects.githubusercontent.com`, `release-assets.githubusercontent.com`, `codeload.github.com`). Artifact rows are one per version (`<ns>/<type>`, `<ns>/<name>/<provider>`). The admin UI offers the type on the create page, in Set Me Up (Terraform and OpenTofu tabs) and in search; the bulk access policy skips it when `anonymous_read` would be turned off (`anonymous_read_required`). See [Terraform and OpenTofu](docs/user-guide/repositories/terraform.md). ([@aydasraf](https://github.com/aydasraf))
- **Signed HashiCorp releases under `/releases/` of a `terraform-proxy`.** `releases.hashicorp.com` files are served only when listed in a `SHA256SUMS` whose signature is made by HashiCorp's key, checked against the trusted keys of the PGP keyring scope `terraform:registry.terraform.io/hashicorp`, the scope `hashicorp/*` providers use (whatever the repository's remote is): an admin pre-seeds the key there or a `hashicorp/*` provider download pins it on first use, and a `/releases/` request itself never offers, pins or stores a key. Release files are cooled down by product and version, listings show the cache, and `index.json` is cached as metadata. ([@aydasraf](https://github.com/aydasraf))

### 🔧 Bug fixes

- **`gem push` and Bundler reach a gem repository on the main port again.** A path `/<repo>/api/...` was read as a global prefix followed by `/api/<repo>`, so `gem push --host http://pantera-host:8080/my-gem` (`POST /my-gem/api/v1/gems`) and Bundler's `/my-gem/api/v1/dependencies` answered `404`. When the first segment names a gem repository and the segment after `/api/` names no repository, the path is the repository's own API and is left as it is. Other types keep the 2.2.20 rewrite of `/<repo>/api/<path>` to `/<repo>/<path>`, which a ChartMuseum-style Helm `DELETE /<repo>/api/charts/<name>/<version>` and a Hex `HEX_API_URL` ending in `/api` rely on. ([@aydasraf](https://github.com/aydasraf))
- **A repository on its own port links its files under its name.** A dedicated port serves a repository below `/<repo>` and trims that segment, but without `url:` the links a repository writes into its answers (an npm `dist.tarball`) were built from the request origin alone, `http://host:port/<path>`, and the next request lost its first segment. The port now links to the origin the client reached (`Host`, with the usual scheme and forwarded-header rules) followed by the segment it sent. It never uses `client_base_url`, which names the main port, where such a repository answers `404`; a configured `url:` still wins. As the links then embed `Host` (and the forwarded headers, when they are trusted), the answer carries `Vary: Host` (and those headers) even while `client_base_url` is set. Conda and Conan, served at the root of their port, are unchanged. ([@aydasraf](https://github.com/aydasraf))
- **`pip` installs a file stored directly in a PyPI package folder.** The PEP 691 JSON index (which current `pip` asks for) linked a file stored as `<package>/<file>`, the layout before version folders, as `<package>/<file>` relative to `/<package>/`, so `pip` asked for `/<package>/<package>/<file>` and got `404`. It is now linked by its file name; files in version folders were already right. ([@aydasraf](https://github.com/aydasraf))
- **A `HEAD` request to a `file-proxy` no longer stores an empty file.** On a cache miss the answer to a `HEAD` was cached as the file, with no content, and later downloads were served that empty file. A `HEAD` miss is now passed to the upstream and nothing is cached. ([@aydasraf](https://github.com/aydasraf))
- **A `file-proxy` listing shows the cache and is never fetched from the upstream.** A path ending with `/` (the root `/` included) was passed to the upstream, and the answer was stored as a file at the key of the directory (`/consul/` as `consul`); nothing below `consul/` could be stored after that. A listing is now answered from the repository's storage: a browser gets the HTML index, any other client the plain-text list of a hosted `file` repository. A `file-proxy` without `storage` caches nothing, so it still passes a listing to the upstream and stores nothing. ([@aydasraf](https://github.com/aydasraf))
- **Uploads at once to a file storage no longer fail now and then with `500`.** An upload is written to the storage's `.tmp` directory and moved into place, and every upload to a file repository takes a lock that it releases with a delete. A delete removes the directories it leaves empty, `.tmp` included, so a delete between another upload's creating `.tmp` and its writing there failed that upload with `NoSuchFileException` and `500`: about one upload in ten when ten uploads of 100 KiB ran at once. An upload now creates its temporary file at once and tries again when a delete gets in between. The Vert.x file storage (`type: vertx-file`), which already created its temporary file at once, failed the same way when the delete got in while it created `.tmp`; it now tries again too. Only that race is tried again: any other error, such as a denied access, fails the upload at once. ([@aydasraf](https://github.com/aydasraf))
- **A stored file that blocks a directory is removed when a file below it is stored.** On a cache miss that will store `a/b/c`, a stored file at `a` or `a/b` (left by an earlier version) is deleted first, with a `WARN` (`event.action: file_proxy_listing_removed`); a directory is never deleted, and a Troubleshoot replay removes nothing. ([@aydasraf](https://github.com/aydasraf))
- **`npm audit` works on an npm repository with `anonymous_read: true`.** The audit requests (`POST /-/npm/v1/security/advisories/bulk`, `/-/npm/v1/security/audits` and `/-/npm/v1/security/audits/quick`) read in meaning, but the gate counted them as writes and answered `401`. They are now treated as reads: served without credentials where the repository (or, through an npm group, the group) allows anonymous reads, refused with `401` otherwise. Every other `POST`, a `PUT` and a `DELETE` still need credentials. ([@aydasraf](https://github.com/aydasraf))
- **`npm whoami` answers `401` for an anonymous caller.** On a repository with `anonymous_read: true` it named the user `anonymous` as if somebody were logged in. ([@aydasraf](https://github.com/aydasraf))
- **A `file-proxy` names the file it refuses, not `latest`.** Cooldown knew a file of a `file-proxy` by its path and the placeholder version `latest`, so a refusal said "/tools/cli-1.0.tar.gz latest cannot be checked…", and its audit record (`package.version`), the stored blocks, the admin cooldown list and the history all said `latest`. The version is now the file name (`cli-1.0.tar.gz`) everywhere, and `V158` renames the blocks and the history a `file-proxy` left the same way, and copies its manual unblocks under the file name, keeping them under `latest` for a 2.2.20 node, so a block still blocks and an unblock still holds, on 2.2.21 and after a rollback. An unblock request for a `file-proxy` that names the version `latest`, as the cooldown guide said, reaches the block of the file; an unblock of a file also releases a `latest` block a 2.2.20 node writes during a rolling upgrade, and when there is none, it writes the unblock under `latest` as well (and under the file name for an unblock of a `latest` block), so a node of either version that asks for the file next finds the unblock. Every install does this, also one that never ran 2.2.20: one unblock of a file leaves two rows under `latest`, a released block (`INACTIVE`, `blocked_by` `system`, not in the blocked list) and a second `MANUAL_UNBLOCK` entry in the cooldown history, by the same administrator, next to the entry of the file (see [Unblock Several Artifacts at Once](docs/admin-guide/cooldown.md#unblock-several-artifacts-at-once)). `V158` reads the cooldown history once at the first start (see the upgrade notes). ([@aydasraf](https://github.com/aydasraf))
- **The users list works on a server without a database, and `/api/v1/auth/me` no longer warns there.** `GET /api/v1/users` answered `500` ("Paged listing not supported") when the users are the files of the policy storage; it now lists, searches, sorts and pages them as the database does. `/api/v1/auth/me` logged a `WARN` that the user has "no DB row" for a user without a user file, such as the env user; without a database that is usual and is logged at `DEBUG` only. ([@aydasraf](https://github.com/aydasraf))
- **A token request without a password is answered `400` and is not a failed login.** `POST /api/v1/auth/token` with `name` or `pass` missing, empty or not a string (a client that sends `password` instead of `pass`, say) is now refused with `400 BAD_REQUEST`, whose message names the missing field (`event.reason: sign_in_field_missing`), before any provider is asked; 2.2.20 counted it as a failed login towards the user's delay and lock, and for a user stored in the database logged an `ERROR` with a `NullPointerException` stack trace. A login without a user name or a password never reaches the sign-in chain from any entry point, and every password provider (database, YAML users, environment, Okta, Keycloak, GitHub, the login cache) takes a missing one as no match. Repository Basic credentials without a `:` are still answered `401` without being counted. ([@aydasraf](https://github.com/aydasraf))
- **A `plain` user of `security/users` signs in on a server with a database.** Since 2.2.0 the import of the user files into the database stored a `plain` password as a bcrypt hash of its own bcrypt hash, so no password signed in. The import now stores one bcrypt hash. A password the earlier import stored cannot be recovered and is never reset: on a database that 2.2.0 to 2.2.20 imported, each start names in one `WARN` (`event.action: imported_password_check`) the users whose stored password does not match their file, until every user matches, for an administrator to set the password again. See the upgrade notes. ([@aydasraf](https://github.com/aydasraf))
- **A `sha256` user of `security/users` signs in with the password on a server with a database.** Since 2.2.0 only the digest in the file signed in. The password now signs in as well, and the digest keeps working: signing in with the digest is deprecated and will be removed in a later release, and logs a `WARN` (`event.action: digest_sign_in`) at most once an hour per user and node. The stored hash stays the one 2.2.20 reads; migration `V159` adds the column `users.digest_hash` that tells these users apart, and on a database an earlier version imported a start marks them (`event.action: imported_password_repair`). A `sha256` file whose `pass` is not 64 lower-case hex characters is stored as before, so what it holds signs in and the password does not, and its user is named at the import or the start. ([@aydasraf](https://github.com/aydasraf))
- **A user file with `enabled: false` is imported as a disabled user.** The import of `security/users` into the database dropped the flag, so the user was stored enabled. An import never enables a user that the database has disabled. Users an earlier version imported keep their state: disable them in the UI or with `POST /api/v1/users/<name>/disable`. ([@aydasraf](https://github.com/aydasraf))
- **The import of a database that 2.0 or 2.1 imported keeps the users' passwords.** On such a database the first 2.2 start imports `security/users` again, and 2.2.0 to 2.2.20 overwrote every password set in the UI or the API since. 2.2.21 adds the users of new files and keeps the password and the enabled state of the users it finds. ([@aydasraf](https://github.com/aydasraf))

### 🔒 Security

- **The client address of a repository request is no longer taken from a client-sent `X-Forwarded-For`.** Repository listeners now follow `trust_forwarded_headers`: with it on, the right-most `X-Forwarded-For` entry is the client address; with it off, the connection peer. A listener with `proxy_protocol` on always uses the address the load balancer reports, and repository ports created at runtime now honour `proxy_protocol` too. ([@aydasraf](https://github.com/aydasraf))
- **Pantera drops internal headers a client sends.** An `X-Pantera-Anonymous` header from a client is removed, and the npm proxy no longer forwards internal `X-Pantera-*` request headers to its upstream on search, dist-tags, provenance and audit requests. ([@aydasraf](https://github.com/aydasraf))
- **A Maven key added by hand on 2.2.20 trusts only the key its row is keyed by.** Such a row of `pgp_keyring` may hold a whole exported block; after the upgrade it trusts the key with its id (with its subkeys, when that is a primary key) and never another key of the block, and a row whose id is not 16 upper-case hex digits trusts nothing, as on 2.2.20. Dropping a key also drops the rows of this kind that share a key with it; the `409 last_trusted_key` check runs under the scope's lock, and the `PGP_KEY_DROP` audit lists every row removed (`dropped`). Adding a key again over a row that holds several keys keeps that key alone. See [PGP Keyring](docs/admin-guide/pgp-keyring.md#maven-keys-from-2220-or-a-230-pre-release). ([@aydasraf](https://github.com/aydasraf))
- **A signing subkey verifies only with its back-signature.** A subkey that may sign is used only when its binding carries the subkey's own back-signature over the primary key (an embedded primary key binding signature, RFC 4880 §5.2.1), as GnuPG requires; before, anyone could publish a key that binds another publisher's public signing subkey and have that key's signatures verified in a scope that trusts theirs. A signing subkey without one is left out, the key's other keys still verify, and the first read of its scope logs a `WARN` (`event.action: pgp_key_read`, `event.reason: subkey_not_cross_certified`) naming the scope, the key and the subkeys, once per node and process for that key. Keys pinned or added before keep their state and their primary key. A subkey for encryption only needs no back-signature, nor does a subkey bound with no key flags whose algorithm cannot sign. The keys of HashiCorp, OpenTofu and Apache Commons carry them. Exporting a key again adds no back-signature: the owner of the subkey runs `gpg --edit-key <key>`, `cross-certify`, `save`, exports the key, and the admin adds it again; for a publisher's key, ask the publisher. See [PGP Keyring](docs/admin-guide/pgp-keyring.md#signing-subkeys-need-their-back-signature). ([@aydasraf](https://github.com/aydasraf))
- **`npm audit` on an npm proxy or group checks its credentials.** An audit without credentials of an `npm-proxy` or `npm-group` without `anonymous_read` was already answered `401`, but an audit with any `Authorization` header, valid or not, was forwarded upstream. The audit requests (`POST /-/npm/v1/security/...`) now go through the same credential check as reads of the repository: credentials that do not authenticate get `401`, and a user who may not read the repository gets `403`. A group audit now reaches each member as a read of that member, as an install does: a member that refuses the user (`401`, `403`) or the size of the audit (`413`) is left out of the report with a `WARN` (`event.action: group_audit_member_refused`) naming the group and the member. Only a proxy member (or a nested group with one) has advisories. A hosted member always answers an empty report, so the proxy members decide what a group answers: when no proxy member answers and a member refused, the group answers that refusal (`401` if any member answered `401`, else `403`), and when every proxy member found the body too large, `413`, instead of an empty report that reads as clean. A user who may read a group and its hosted member but not its proxy member gets `403`. A group without a proxy member answers its hosted members' empty report. A group's `anonymous_read` still opens its members to the audit. ([@aydasraf](https://github.com/aydasraf))
- **The body of an `npm audit` on an npm proxy or group is capped at 16 MiB.** A proxy or group reads the audit body whole and posts it to each of its remotes or members, and it was bounded only by the request-size limit (10 GiB by default). An audit body above 16 MiB (`PANTERA_NPM_AUDIT_MAX_BODY_BYTES`; never above the repository's `content-length-max` or `max_request_body_bytes`) is now answered `413` with `{"error":"audit request body is too large"}`: unread when its `Content-Length` declares it, cut off at the cap otherwise. ([@aydasraf](https://github.com/aydasraf))
- **The first-login password change is enforced by the server.** The bootstrap administrator's generated or configured password, and the password of any user flagged `must_change_password`, gave the whole management API to whoever held it or an API token made with it, as long as the UI was not used. Such a user now reaches only the change of the own password, the own profile and the session refresh, until the password is changed. ([@aydasraf](https://github.com/aydasraf))
- **A PyPI upload with a filename longer than 255 bytes is refused.** The upload answers `400` (`Filename is longer than 255 bytes (<n> bytes)`) before the archive is read, and the temporary upload is deleted; 255 bytes is the name limit of common file systems, and valid PyPI filenames are ASCII. The wheel filename pattern no longer repeats a group inside a repetition: python tags are separated by a required dot, so a tag set has exactly one split. ([@aydasraf](https://github.com/aydasraf))

### 📚 Documentation

- **The `env` credential provider grants no permissions of its own, and the docs now say so.** They said it created a user with full admin permissions. With a database that user has none: repository requests are answered `403` and its API tokens `401`, until a database user of the same name, without a password, gives it roles. Without a database the policy files give them (`users/<name>.yaml`, or `roles/default/env.yaml` for every `env` sign-in), and without a `policy` section every request is denied. See [Environment Variables Provider](docs/admin-guide/authentication.md#environment-variables-provider-type-env). ([@aydasraf](https://github.com/aydasraf))

## Version 2.2.20

### ⚠️ Breaking changes

- **Requests per repository have their own metric names.** Requests per repository are now `pantera_repo_requests_total` and `pantera_repo_request_duration_seconds` (tags `repo_name`, `repo_type`, `method`, `status_code`; on the transfer bucket ladder). `pantera_http_requests_total` and `pantera_http_request_duration_seconds` count all traffic with `method` and `status_code` only. Queries and alerts that filter those two by `repo_name` or `repo_type` move to the new names. ([@aydasraf](https://github.com/aydasraf))

### 🔧 Bug fixes

- **Per-repository request counts and latency reach Prometheus.** The repository wrapper recorded `pantera_http_requests_total` and `pantera_http_request_duration_seconds` with `repo_name` and `repo_type` tags, while the server recorded the same names without them; Prometheus keeps one set of tag keys per name, so whichever registered second was dropped without a trace. ([@aydasraf](https://github.com/aydasraf))
- **A repository's numbers count what clients asked of it.** A group's calls to its members were counted as requests to the members as well, so a request through a group counted two or more times and the numbers did not add up across repositories. Every call a group makes to a member (file walks, metadata merges, Composer and npm lookups, npm audit) is now marked internal and not counted for the member; what each member answered stays in `pantera_group_member_*` where the group records it. ([@aydasraf](https://github.com/aydasraf))
- **Downloads, uploads and their bytes are counted once.** A `GET` added its bytes to `pantera_repo_bytes_downloaded_bytes_total` twice, a hosted Maven download was counted twice and a Maven upload three times, a `HEAD` counted the bytes it did not send, and a refused upload counted as an upload. A download that came without a `Content-Length` was not counted at all: every npm tarball and every first download through a proxy (an upstream answer relayed on a cache miss). A download is now a `GET` answered 2xx, counted once with the bytes its body carried; an upload is a `PUT`, `POST` or `PATCH` answered 2xx with a body, counted once with the bytes read, so Docker layer pushes count too. npm audit, npm login and other npm registry calls, the conda sign-in and the Conan request for upload URLs store nothing and are no longer counted as uploads. ([@aydasraf](https://github.com/aydasraf))
- **A group request is counted once, with the group's real answer.** `pantera_group_requests_total` counted every group request as `result="success"` when it started, then again when it finished, and recorded every answer that was not a success as `not_found`, failures included. `result` is now `success` (2xx, 304), `not_found` (404, 410), `refused` (another 4xx, such as a cooldown block) or `error` (5xx). ([@aydasraf](https://github.com/aydasraf))
- **Ten meters that nothing recorded are gone**, among them `pantera_upstream_available`, `pantera_cache_errors_total`, `pantera_group_drain_dropped_total` and the cooldown evaluation and cache-load timers, together with the dashboard panels that charted them. ([@aydasraf](https://github.com/aydasraf))
- **The Grafana dashboards chart what Pantera exports, correctly.** Every metric family has a panel; the repository dashboard charts requests, errors and latency per repository; panels of rare events also show the count since start, so a first event is not lost to `rate()`; time since the last breaker trip, the blocked share of cooldown checks, cooldown L2 hits and the group result filter now show what their titles say; panels of meters that appear only after their first event say so. The monitoring guide's HTTP panels and alerts use metrics that exist. The local Prometheus scrapes Pantera every 15 s, longer than the 10 s the endpoint caches a scrape. ([@aydasraf](https://github.com/aydasraf))

## Version 2.2.19

### 🌟 New features

- **The Sign-in failures page says what each name is.** The report counts a failed sign-in under the name the client sent, so its lists mix users with short forms of user names, unfilled build-file placeholders and names of nobody, all looking alike, and the locked users list offered **Unlock** for each without telling them apart. Every name on the page (locked users, rejected API keys, failed password logins, second factor) now links to the user's page when it is a Pantera user, is marked **Disabled** for a disabled user and **No Pantera user** for a name no user has, matched whatever the case. The API gives the same as `account_status` and `account_name` on every item of `GET /api/v1/locked-users` and of the three `GET /api/v1/sign-in-failures/*` lists. ([@aydasraf](https://github.com/aydasraf))
- **The sign-in failures lists can be sorted and filtered by reason, and rejected keys start with the keys issued here.** A click on a column head sorts a list on the server by count, refused, first or last event, user or client address (`sort`, `order`); a **Reason** filter (`reason`) shows one reason. **Rejected API keys** starts with the keys this installation issued, each with an owner to tell; the tokens it did not issue, which name no owner, are one click away under **Keys: Not issued here** (`verified=false`) without the key columns they have no value for. The locked users list can be filtered by a part of the name, address or client program and sorted by column. ([@aydasraf](https://github.com/aydasraf))

## Version 2.2.18

### 🔧 Bug fixes

- **Cooldown blocks follow a change of the cooldown settings.** A block kept the end it was given when it was made. After the window was changed, or cooldown was switched off for one repository, the Blocked list went on showing the old blocks with the old dates; only switching cooldown off globally or for a repository type released blocks, and that also released the blocks of a type or repository whose own override kept cooldown on. Saving the settings now brings the stored blocks in line before it answers, at every level (global, repository type, repository, SNAPSHOT policy, a repository's own `cooldown.duration`): the blocks cooldown no longer applies to are released and recorded as an unblock by the administrator who saved, and every block whose release date is known ends that date plus the window in force, closed as expired when that has passed. A manual unblock is kept for the whole of a longer window. A block stored without a release date keeps its end. ([@aydasraf](https://github.com/aydasraf))
- **The records of a cooldown settings change and of an unblock name the administrator who did it.** They took `user.name` from the thread they were written on, which could still hold the user of an earlier request, so a record could name another user than the one in its text. ([@aydasraf](https://github.com/aydasraf))
- **The record of a cooldown settings change says what changed.** It listed the global values only, and the record of a reload counted repository-type overrides only, so a change for one repository could not be read from the logs. The record of a save (`cooldown_policy_update`) now names every setting that changed with its value before and after and says how many blocks were released, expired and recalculated; the record of a reload counts the overrides of both levels. ([@aydasraf](https://github.com/aydasraf))

## Version 2.2.17

### 🔧 Bug fixes

- **A registry that refuses a token is answered as "not found", not as a server error.** When a registry asks for a token, the proxy requests one from the registry's token service. gcr.io, ghcr.io and dhi.io refuse it for an image they do not have (`DENIED`, `NAME_INVALID`), and Pantera answered such a request with `502` (`internal_error`). In a group of proxies, every request for an image another member serves, or that exists nowhere, then produced server errors and counted as a failure of each such member, which could open the group's circuit breaker for it. The refusal is now handled like the registry's own `401`: a Docker proxy answers that it does not have the image, the proxies of the other formats answer `404` without remembering it, and the group asks its next member. ([@aydasraf](https://github.com/aydasraf))

## Version 2.2.16

### 🔧 Bug fixes

- **Renaming, deleting and restoring a repository changes the role grants that name it.** Since 2.2.14 a rename was to move a role's grant on the repository to the new name, a delete to take it out and a restore to give it back, but they looked for grants at the wrong level of the role as Pantera stores it and never found one (the response's `roles_updated` was always empty). After a rename, roles kept granting on the old name: their users lost access to the renamed repository, and a repository created later under the old name inherited the grant. A delete left the grant in place. Grants left by renames and deletes made before the upgrade are not rewritten: see [Upgrading to 2.2.16](docs/admin-guide/upgrade-procedures.md#upgrading-to-2216) for how to find them. ([@aydasraf](https://github.com/aydasraf))

## Version 2.2.15

### ⚠️ Breaking changes

- **The Login Throttling card is gone; Failed logins decides on every failed sign-in.** The sign-in form's own limit of 2.2.9 (**System Settings → Login Throttling**, `login_throttle_max_failures`, `login_throttle_window_seconds`, `PANTERA_LOGIN_THROTTLE_*`, `GET`/`PUT /api/v1/admin/login-throttle-settings`) counted attempts per user and client address in the memory of each node, for the form only, and answered `429`. Wrong passwords are now counted only by the login delay and the account lock, for every way of signing in and on all nodes; its one remaining job, limiting sign-ins whose second factor is not confirmed, is the new pause of the *Failed logins* card. The upgrade removes the old settings; remove `PANTERA_LOGIN_THROTTLE_*` from your deployment. The sign-in form no longer answers `429`. ([@aydasraf](https://github.com/aydasraf))

### 🌟 New features

- **Login delay and account lock.** Failed logins are counted per user and answered in two stages, as in JFrog Artifactory: from the second failure logins of that user are refused for a time that grows with every failure (`403` with `Retry-After`), and after three failures the user is locked (`403` "Account locked") until an administrator unlocks it. During a delay or a lock Pantera asks no identity provider, so a tool that repeats a wrong password cannot pile failed logins onto the user's directory account. A sign-in whose password was right but whose second factor was not confirmed (an Okta push denied or not answered, a wrong code) is counted apart and is never a failed login: after five of them, each within 15 minutes of the previous one, password sign-in of the user is paused for 15 minutes (`403` `SIGN_IN_PAUSED`) and no further push is sent. The counts are in the database, shared by all nodes and kept across restarts, and cover the sign-in form, the token API and repository clients alike. Every value is an admin setting (**System Settings → Failed logins**, `failed_logins_*`): the delay, the lock limit, an automatic unlock time, a time after which old failures are forgotten, whether rejected API keys count (sent as a password or as a Bearer token), whether a lock blocks every credential or password sign-in only, and the limit and length of the second-factor pause. See the new *Failed Logins* page of the admin guide. ([@aydasraf](https://github.com/aydasraf))
- **Unlock a user, or all.** The users list shows a **Locked** tag, a **Locked only** filter, **Unlock** per user and **Unlock all**; a user's page shows the failed logins on record and where the last one came from; the *Sign-in failures* page lists every locked name and unlocks it. The sign-in page tells a locked user that the account is locked, and a delayed one how long to wait. Over the API: `POST /api/v1/users/:name/unlock`, `POST /api/v1/users/unlock-all` and `GET /api/v1/locked-users`, which also shows the client address and program of the last failed login. For the case that no administrator can sign in, removing the user's row from `login_failures` unlocks it on every node within 15 seconds. ([@aydasraf](https://github.com/aydasraf))
- **Sign-in failures report.** A new **Sign-in failures** page answers who fails to sign in, with what, and from where. *Rejected API keys* lists every key that was rejected with its owner, its name, the reason (expired, revoked, not accepted, not issued by this installation), how often, and the client address and program that still send it: a key is checked for its signature apart from its expiry date, so an expired or revoked key still names its owner. *Failed password logins* shows failed and refused logins per user and client address with the user's delay, lock and last unlock. *Second factor* shows the sign-ins whose second factor was not confirmed and the pauses they started. Every user sees their own rejected keys on the profile page. Over the API: `GET /api/v1/sign-in-failures/api-keys`, `/passwords`, `/second-factor` and `GET /api/v1/auth/rejected-keys`. A failure is noted in memory and written once a minute as one line per user, address and key; lines are kept 90 days. Recording and retention are admin settings (**System Settings → Sign-in report**, `sign_in_report_*`). ([@aydasraf](https://github.com/aydasraf))
- **A rejected API key says why.** The `401` for a rejected key reads "API key expired", "API key revoked", "API key not accepted" or "API key not valid here", and the access record carries the reason (`api_key_expired`, `api_key_revoked`, `api_key_refused`, `api_key_unknown`). `pantera_auth_api_key_rejected_total` counts them by reason; `pantera_auth_second_factor_failures_total` and `pantera_auth_sign_in_pauses_total` count the unconfirmed second factors and the pauses. All are on the Sign-in dashboard. ([@aydasraf](https://github.com/aydasraf))
- **An administrator decides where an identity provider takes passwords.** **Password sign-in** on the Okta, Keycloak and GitHub provider cards (`PUT /api/v1/admin/password-sign-in-settings`; fallback `PANTERA_PASSWORD_SIGN_IN_<TYPE>`) has three modes: the sign-in form and repository requests (the default, as before), the sign-in form only, or off. With "sign-in form only" a directory password sent by a build tool is refused without asking the provider, so a stored wrong password can no longer cause failed logins in the directory; people still sign in on the form, with a second factor where the provider asks for one. The provider's sign-in button and API keys are not affected. A change applies to the next login on every node, without a restart. ([@aydasraf](https://github.com/aydasraf))
- **Routing rules are checked when a group is saved, and can be tried on a path.** Saving a group through the UI or the REST API refuses a rule that cannot work, with the number of the rule: a pattern that is not a regular expression, a rule for a repository that is not a member, for a nested group or for one of its repositories, a rule with both `prefix` and `pattern`, a repeated rule. Until now such a rule was saved and the group then answered `404` for every path, or the rule had no effect. `POST /api/v1/repositories/:name/routing/test` says which repositories a group would ask for a path, also for rules that are not saved yet, and lists the rules that come from nested groups. A member skipped by its rules is named in the Troubleshoot trace with the reason `skipped_by_routing_rule`. ([@aydasraf](https://github.com/aydasraf))
- **Sign-in metrics and dashboard.** `pantera_auth_provider_checks_total` counts every password sent to Keycloak, Okta or GitHub by outcome; `pantera_auth_login_refused_total`, `pantera_auth_account_locks_total` and `pantera_auth_account_unlocks_total` count what the delay and the lock do. The new **Pantera - Sign-in** dashboard charts them, and the admin guide states which credentials reach an identity provider. ([@aydasraf](https://github.com/aydasraf))

### 🔒 Security

- **A remembered password no longer stands in for a second factor.** A sign-in on the sign-in form or with `POST /api/v1/auth/token` was answered from the credential cache when the same name and password had signed in on the same node within the lifetime of the credential cache, so it skipped the second factor the identity provider asks for. Such a sign-in is now never answered from the cache and never stored in it: the identity provider is asked every time. Repository requests keep the cache. ([@aydasraf](https://github.com/aydasraf))

- **An API key is never passed to an identity provider.** With an Okta or Keycloak password provider configured, an API key that Pantera rejected (expired, revoked, or issued by another installation) went on to that provider as if it were the user's password, and a client that repeated the request added failed logins to the user's directory account. A credential that has the form of an API key is now checked as an API key only, in whatever order the providers are configured, and a rejected one is answered with `401`. ([@aydasraf](https://github.com/aydasraf))

### 🔧 Bug fixes

- **Cooldown dates a Maven artifact by its release, not by the day another repository cached it.** A Maven or Gradle proxy took the upstream's `Last-Modified` as the release date. An upstream that is itself a caching repository (Artifactory, Nexus) reports the day it cached the file, so releases that were months old were blocked as new. For an upstream that is not Maven Central the release date is now looked up at Maven Central, once per version; the upstream's own date is used only when Maven Central does not have the artifact. Versions blocked by a wrong date before the upgrade stay blocked until their block ends or an administrator unblocks them. ([@aydasraf](https://github.com/aydasraf))
- **A Troubleshoot check no longer changes the proxy it asks.** The check replays the request, and a proxy that did not hold the file fetched and stored it like for any client. That added the artifact to the search index under that proxy, and a group then asked that proxy first: the check changed the answers of the requests after it. A proxy of any format (Maven, Gradle, npm, PyPI, Go, Composer, Docker, file) now asks its upstream and answers, but stores no file and no metadata document, writes no index row and starts no background refresh. A Maven or Gradle proxy answers `200` with a short note in place of the file; the others hand on what the upstream sent. ([@aydasraf](https://github.com/aydasraf))
- **Routing rules follow a member that is renamed, deleted or restored.** Renaming a repository changed its name in the member list of its groups but not in their routing rules, so the rules stopped limiting it and it was asked for every path. Deleting a member left its rules in the group. A rename now renames the member in the rules too; a delete takes the member's rules out with it, and a restore puts them back under the name the repository is restored with. ([@aydasraf](https://github.com/aydasraf))
- **A group no longer lets one proxy answer for a file another member serves.** The artifact index knows packages by name, not by version. When it named a proxy member, the group asked only that proxy, as an ordinary request, and took its answer as final: its cooldown block (`403`), or `502`/`503` when its upstream was down, also for a version an earlier member has, and a `5xx` instead of `404` for a file that exists nowhere. A proxy the index names is now asked for its cache only; when the file is not cached there, the group walks its members in the normal order. ([@aydasraf](https://github.com/aydasraf))
- **An identity provider that cannot be reached is not a wrong password.** A login that Keycloak or Okta could not check (unreachable, rate limited, failing) was answered `401` like wrong credentials, and an unreachable Keycloak made the request fail with `500`. Such a login is now answered `503` "Sign-in is temporarily unavailable" with `event.reason: identity_provider_unavailable`, and is not counted as a failed login. A directory account that is locked or whose password expired, and a sign-in that fails after the password was accepted, get reasons of their own as well. ([@aydasraf](https://github.com/aydasraf))
- **A repository login never starts an Okta Verify push.** When a build tool signed in with a directory password and Okta asked for a second factor, every request sent a push to the user's phone and held a sign-in thread for up to 30 seconds. Such a login is now refused with `401`, no factor is verified, and the application log and the access record say `mfa_required`. A sign-in through the form keeps the push and the code. ([@aydasraf](https://github.com/aydasraf))
- **Sign-in log records name the user, client address and trace of their own request.** After a rejected API key, the password check started from a shared thread that still held the logging context of an earlier request, so the failed-login records of one user could carry another user's name, client address and trace id. The password check and the token check now run under the context of the login they check, and the thread gets back the context it had. ([@aydasraf](https://github.com/aydasraf))
- **A Docker proxy no longer stores or indexes an image version that cooldown blocks.** A docker-proxy copied every manifest it fetched into its cache, and the tag into the search index, before cooldown decided on it: a blocked tag, digest or image index was refused but stored, and the blocked tag appeared in search. A `HEAD` of a manifest was not decided on at all, so containerd (Kubernetes), which resolves a tag with `HEAD`, stored and indexed a blocked version on every pull. Cooldown now decides before the copy, for `GET` and `HEAD`; what clients are answered is unchanged. ([@aydasraf](https://github.com/aydasraf))
- **A Docker proxy follows a tag the upstream moves.** A docker-proxy served a tag it had cached (`latest`, `20`) from its cache for ever, so clients never got the image the upstream rebuilt under it. A cached tag is now served from the cache for the tag refresh age; the first request after that asks the upstream for the tag's digest with a `HEAD` (no download; Docker Hub does not count it against its pull limit). The same digest keeps the cache; a new one is downloaded, stored and indexed; while cooldown blocks the new image, clients keep getting the cached one; an upstream that cannot be reached is answered from the cache. A digest is never re-checked. The age is the admin setting *Docker Proxy Tags* (`docker_tag_refresh_seconds`, default 3600 seconds, `0` checks on every request, `GET`/`PUT /api/v1/admin/docker-settings`), which a repository overrides with `tag_refresh_seconds`. ([@aydasraf](https://github.com/aydasraf))
- **Every distribution file of a PyPI proxy is a file.** `.tgz`, `.tar.bz2`, `.tbz`, `.tar.xz`, `.txz`, Windows installers, RPM, DMG and Debian packages were handled like project pages: held whole in memory, not checked by cooldown, missing from the search index, and answered `404` from the cache when over 10 MB; an egg was indexed with its Python tag as its version. They are now served, cached, checked and indexed like wheels and `.tar.gz` files, and `HEAD` answers `405` for them as for those, instead of downloading the whole file. The indexing job no longer reads a stored file into memory. ([@aydasraf](https://github.com/aydasraf))
- **A PyPI project without files is not found, and large project pages keep working.** A project page that the upstream served without a single file was answered `502`, and a group counted it as a failure of the member; it is now `404` with `event.reason: upstream_no_files`. A project page over 10 MB was answered `404` on every cache hit, and its file links bypassed the proxy; pages up to 64 MiB are now rewritten, and a larger one is served as the upstream sent it. ([@aydasraf](https://github.com/aydasraf))
- **A php repository no longer writes when it is read.** A php proxy wrote the root `packages.json` and the package document twice for every metadata request it fetched from the upstream; it now writes the package document once. A hosted php repository wrote and read back `packages.json` on every `GET /packages.json`; it now builds it without touching the storage. On S3 that is up to three PUTs and two GETs fewer per metadata miss, and a PUT and a GET fewer per `composer install`. ([@aydasraf](https://github.com/aydasraf))
- **A file fetched by a PyPI proxy is stored even when its client hangs up at the end.** The stream-through cache deleted its copy when the client's transfer was cancelled, also after the last byte when the save had already started; the file was then not stored, not indexed, and fetched from the upstream again on the next request. On the local stack that happened to about one download in three of the file types that newly go through it (`.tar.bz2`, `.msi`, `.exe`); wheels and `.tar.gz` files take another write path. ([@aydasraf](https://github.com/aydasraf))
- **An unowned storage directory is listed once.** The scan on the *Repository Jobs* page took two repositories whose storage configs name the same place in different words (a path with and without a trailing slash, an S3 bucket with other credentials or options) for two storages, and listed each unowned directory once per spelling. A storage is now known by its location: the normalized path of a file storage, the endpoint and bucket of an S3 storage. ([@aydasraf](https://github.com/aydasraf))
- **A Go proxy passes on the checksum database's current tree head.** With an upstream that proxies the checksum database (`/sumdb/<name>/supported` answers `200`; `proxy.golang.org` does not), the first `/sumdb/<name>/latest` was kept and served from then on; it is now asked for on every request. The headers of a `.mod` or `.info` file fetched from the upstream are no longer dropped. ([@aydasraf](https://github.com/aydasraf))

## Version 2.2.14

### ⚠️ Breaking changes

- **Deleting a repository answers `202` and purges its data in the background.** With a database, `DELETE /api/v1/repositories/:name` no longer answers `200` once the data is gone: the repository disappears at once and the answer names the purge job. The data is removed after a restore window of 24 hours (`PANTERA_REPO_DELETE_RETENTION_HOURS`; `retention_hours=0` on the request purges at once). A script that waited for `200` follows `GET /api/v1/repository-jobs/:id` instead. Deleting a repository that is a member of a group answers `409` unless `force=true` is given. ([@aydasraf](https://github.com/aydasraf))
- **Go, PyPI, file, Composer and Docker proxies answer `502`/`503` when the upstream fails.** They answered `404` for an upstream `5xx`, `429`, timeout or lost connection. They now answer `404` only when the upstream says the file does not exist, and `502` or `503` (with `Retry-After` when the upstream gave one) otherwise, with the cause in `event.reason`. A Maven or Gradle group answers `502`/`503` for `maven-metadata.xml` instead of `404` when a hosted member failed or no member answered at all. ([@aydasraf](https://github.com/aydasraf))
- **A group answers `404`, not `502`/`503`, when a proxy member cannot be reached and another member said "not found".** An upstream that failed, timed out or whose circuit breaker was open made the group fail the request, and with it the build, for every file the remaining members did not have. The group now answers `404` as Artifactory and Nexus do, does not remember it, and names the cause in `event.reason`. It keeps a `5xx` when a hosted member failed, when no member answered at all, and when a proxy had no free bulkhead permit. Maven remembers a `404` for a release until its update interval ends: after an upstream outage a build may need `-U`. A proxy repository addressed directly still answers `502`/`503`. ([@aydasraf](https://github.com/aydasraf))
- **Finish a rolling upgrade before renaming or deleting a repository.** A node still on 2.2.13 does not know repository keys; see the upgrade notes in the admin guide. ([@aydasraf](https://github.com/aydasraf))

### 🌟 New features

- **Renaming a repository is instant, whatever its size.** A repository keeps the storage directory and the search-index identity it was created with, so a rename changes its name and moves no file and rewrites no index row: it takes the same moment for ten files or hundreds of millions, on a filesystem or on S3, and does not interrupt requests in flight. Until now every object was downloaded and uploaded again inside the request, the UI gave up after ten seconds while the server went on, and files uploaded during the copy were lost. Group member lists, role grants that name the repository, its storage aliases, cooldown exemptions and blocks follow the new name in the same step. ([@aydasraf](https://github.com/aydasraf))
- **The old name can keep working after a rename.** **Keep the old name working for N days** (`keep_old_name_days`, up to 365) keeps client URLs with the old name serving the repository for that time, and no other repository can take the name meanwhile. ([@aydasraf](https://github.com/aydasraf))
- **Deleting a repository is instant, and can be undone.** The repository stops being served and searchable on every node at once. Its files, index rows and cooldown history are removed by a background job after the restore window; until that job starts, **Restore** on the new **Repository Jobs** page brings the repository back with its data, grants, aliases and group memberships. The purge reads the storage page by page (S3: one `DeleteObjects` request per 1000 keys, unfinished multipart uploads aborted), slows down when S3 asks it to, and continues on another node from where it stopped when a node goes away. Until now a delete removed one object at a time, held the whole listing in memory, and stopped for good at the first error or restart. ([@aydasraf](https://github.com/aydasraf))
- **Repository Jobs page.** Lists deleted repositories with **Restore** and **Purge now**, and the background jobs with their phase, progress, node and last error; a job that failed repeatedly is retried with one click and continues where it stopped. `GET /api/v1/repository-jobs` and `GET /api/v1/deleted-repositories` give the same over the API. ([@aydasraf](https://github.com/aydasraf))
- **Files left behind by earlier deletes can be found and removed.** **Unowned storage directories** on the Repository Jobs page (`GET /api/v1/repository-orphans`) lists storage directories that hold files and belong to no repository: what a failed or interrupted delete, or a rename, left behind before this release. Nothing is removed until an administrator purges a named directory. ([@aydasraf](https://github.com/aydasraf))
- **Group routing rules.** `routing` in a group's configuration limits a member to the paths it can have: a member named by a rule is asked only for the paths its rules match (`prefix` or a regular expression `pattern`). Use it to keep internal coordinates away from public upstreams and to ask a slow upstream only for the group ids it hosts. The key was parsed before but had no effect. ([@aydasraf](https://github.com/aydasraf))
- **A repository created under a name that was used before starts empty.** It no longer sees files that an earlier repository of that name left in the storage: it gets a directory of its own. Role grants that named a deleted repository are removed with it, so a later repository of the same name does not inherit them. ([@aydasraf](https://github.com/aydasraf))

### ⚡ Performance

- **A Maven or Gradle group remembers that no member has a `maven-metadata.xml`.** Builds ask every configured repository for snapshot and plugin metadata, and a group walked all its members for each such request, up to several seconds each time. It now answers the repeat for 10 minutes without asking its members, and forgets the miss as soon as the metadata is uploaded or a proxy member fetches it. ([@aydasraf](https://github.com/aydasraf))
- **Cache invalidation no longer scans the whole Valkey keyspace.** Every metadata refresh, upload, cooldown block and unblock walked all keys to find the cached entries of one package; with a large keyspace the scan timed out and stale cooldown-filtered metadata stayed until it expired. The entries of a package are now tracked in an index and removed directly. Both caches start empty on the first start of 2.2.14. ([@aydasraf](https://github.com/aydasraf))

### 🔧 Bug fixes

- **The upstream circuit breaker protects against an upstream that answers its front page while artifact requests hang.** The recovery probe asked for `/`, which such an upstream answers, so the breaker closed again after two seconds, at its shortest block, and every request went back into the upstream's timeout. The probe now asks for the path that last failed, requests stay refused until the probe is answered, and the block grows on each relapse until the upstream has stayed healthy for ten windows. ([@aydasraf](https://github.com/aydasraf))
- **One unreachable remote no longer takes a multi-remote proxy out of its groups.** When one remote of a proxy failed and another answered "not found", the group counted the proxy's `502` against the whole member and skipped it, for up to five minutes at a time, including everything its healthy remotes serve. Such a `502` is no longer counted against the member. ([@aydasraf](https://github.com/aydasraf))
- **A Go version list with thousands of versions no longer floods the upstream or lets every version through.** One `@v/list` request for a module such as `golang.org/toolchain` asked the upstream for the release date of each of its 4,900 versions at once; the lookups timed out together, every version was allowed, and each failure was logged. Cooldown now evaluates the newest 50 versions of a list, as it does for the other formats. ([@aydasraf](https://github.com/aydasraf))
- **Failed release-date lookups are logged once per package and minute**, with the number of failures not logged, instead of once per version. ([@aydasraf](https://github.com/aydasraf))
- **The records of a shutdown are no longer lost.** Logging stopped in parallel with the shutdown, so the log ended at "Stopping Pantera" and did not show whether the stop finished. Every step is now logged, the last record gives the time the stop took, and logging stops after it. ([@aydasraf](https://github.com/aydasraf))
- **A node that shuts down gives back the repository job it was working on**, so another node continues it at once instead of waiting for the lease to run out. ([@aydasraf](https://github.com/aydasraf))
- **The Docker image no longer prints a BouncyCastle stack trace at shutdown.** The library's native code is built for glibc and cannot load on the Alpine image; the image now selects the Java implementation. ([@aydasraf](https://github.com/aydasraf))
- **Quieter logs.** Cooldown's per-version evaluation and block lookup are `DEBUG`: a block is reported once by the request it refuses (`event.reason=cooldown_active`) and by the summary of a filtered version list. The per-request record of the Go proxy and the per-batch and per-artifact records of the proxy indexers (Go, Maven, npm, PyPI) are `DEBUG` as well; the audit records `artifact_publish` and `artifact_access` are unchanged. A Docker manifest that a repository does not have is `DEBUG` instead of `WARN`: in a group it is the normal answer of every member but one. The bundled `log4j2.xml` no longer shows Micrometer's warning about a pool gauge that Vert.x registers twice. ([@aydasraf](https://github.com/aydasraf))
- **A Maven proxy stores a checksum file it had to fetch.** When a `.sha1` or `.md5` was not in the storage, every request for it went to the upstream and the answer was never kept, so a build of cached artifacts still depended on the upstream. It is now fetched once and served from the storage afterwards. ([@aydasraf](https://github.com/aydasraf))
- **A Maven proxy's `404` for `maven-metadata.xml` says when the upstream failed.** An upstream `5xx` or an open circuit breaker was answered as a plain `404` with the reason `not_found`, and a group in front remembered the miss for ten minutes past the outage. The `404` now carries the cause and is not remembered. ([@aydasraf](https://github.com/aydasraf))
- **A group's `503` for a skipped member says `circuit_open`.** The access record named whatever another member had answered, such as `upstream_status_401`, when the cause was a member whose circuit breaker was open. ([@aydasraf](https://github.com/aydasraf))
- **Okta username and password sign-in works with database-backed authorization.** The provider needed a YAML policy storage and was dropped at every start without one, with a one-line warning. Users are now provisioned in the database, and a provider that cannot be loaded is reported as an error with the reason. `group-roles` is also read in its documented list form. ([@aydasraf](https://github.com/aydasraf))
- **npm proxies no longer treat registry endpoints as packages.** `/-/npm/v1/attestations/...` and `/-/npm/v1/keys` were fetched, cached and filtered as if they were package documents named `-/npm/v1/...`; they are now forwarded to the upstream uncached. ([@aydasraf](https://github.com/aydasraf))
- **A `404` that stands for an upstream `401`, `403` or `400` is no longer remembered.** File, PyPI, Go and Composer proxies, and a group in front of them, could cache it as "not found"; a circuit-breaker fast-fail on those proxies now keeps its marker, so a group skips the member instead of counting a failure. ([@aydasraf](https://github.com/aydasraf))
- **Go, PyPI and Maven proxies no longer retry an index event forever.** When a cached artifact was not in the storage yet, its index event was queued again every second with a warning, without end. The Go proxy now queues the event once the module zip is stored, and a missing artifact is retried at most 8 times with growing pauses, then reported once. ([@aydasraf](https://github.com/aydasraf))
- **Deleting a repository removes its search-index rows on every node.** An upload still queued on another node could write the deleted repository's rows back; an event for a repository that no longer exists is now dropped wherever it is processed. ([@aydasraf](https://github.com/aydasraf))
- **A rename or delete that another node did not hear about is picked up within 30 seconds.** A lost cluster message left that node serving the old state until restart. ([@aydasraf](https://github.com/aydasraf))
- **Renaming a group repository no longer answers `500`.** ([@aydasraf](https://github.com/aydasraf))
- **Log records carry the `trace.id` of their own request.** A record written after a Valkey, upstream or storage answer had no `trace.id`, or the one of an earlier, unrelated request that the shared thread had served: one stale id could appear on thousands of records. Such records now carry their request's id, and a shared thread no longer keeps a finished request's id. ([@aydasraf](https://github.com/aydasraf))
- **A download the client aborts is one warning, not four errors.** A client that closed the connection in the middle of a download produced four `ERROR` records and an "End has already been called" warning, under three different trace ids. It is now one `WARN` with `event.reason: client_disconnected`; a body that fails on the server side is one `ERROR`. Both carry the request's `trace.id`, path and bytes written. ([@aydasraf](https://github.com/aydasraf))
- **Access records carry `repository.name`, `repository.type` and `user_agent.original`.** They were empty on every access record. ([@aydasraf](https://github.com/aydasraf))
- **The warning about withheld upstream credentials is logged once per host, and says what to do.** It was written on every request to a token realm or mirror that is not the upstream host. It is now written once per host and then hourly with a count, and names the setting to change. The documentation said a host under the upstream's parent domain is trusted by default; it is not: an authenticated Docker Hub proxy needs `auth.docker.io` in `upstream_credential_allow_hosts` (`PANTERA_UPSTREAM_CREDENTIAL_ALLOW_HOSTS`), otherwise it pulls anonymously. ([@aydasraf](https://github.com/aydasraf))
- **A Docker manifest lookup that finds nothing no longer warns.** It is a `DEBUG` record that names the repository, image and tag; the anonymous `WARN` it replaces named none of them. More request-path warnings carry `repository.name`. ([@aydasraf](https://github.com/aydasraf))
- **`url.full` of upstream records has no double slash** for a remote configured with a trailing slash. The request itself was always sent with one. ([@aydasraf](https://github.com/aydasraf))
- **Metric filters and the `job` tag apply to every meter.** Vert.x pool and JVM meters were registered before the filters and lacked the `job` tag; the Micrometer warnings at start are gone. JVM meters are registered once: a panel that summed the two former series shows half its previous value. ([@aydasraf](https://github.com/aydasraf))

### 🔒 Security

- **The images run a JDK that carries the fix for CVE-2026-114938, and the build can no longer pick up an older one.** The base image was a floating tag, so a cached layer could build an image on a JDK without the fix. All image definitions are now pinned to Temurin 21.0.13.1; CI rejects an unpinned or older JDK. The `-XX:-UseBASE64Intrinsics` workaround is no longer passed by the image; keep it if you run the jar on an older JDK. ([@aydasraf](https://github.com/aydasraf))

## Version 2.2.13

### 🌟 New features

- **Opening Pantera from the Okta dashboard signs the user in.** When an identity provider opens the UI with an `iss` parameter, as the Okta dashboard tile does, the UI starts the sign-in at the configured provider by itself. Until now it showed the sign-in page and waited for a click on **Continue with okta**. The sign-in starts only when that provider is the issuer named; any other value leaves the sign-in page as it is. See [Authentication](docs/admin-guide/authentication.md#sign-in-from-the-okta-dashboard) for the Okta application settings. ([@aydasraf](https://github.com/aydasraf))

## Version 2.2.12

### 🌟 New features

- **Every request that is not answered 2xx says why in its access record.** The `http_request` record of a status of 400 or above now carries `event.reason`: `negative_cache`, `upstream_status_404`, `connection_closed`, `read_timeout`, `bulkhead_full`, `circuit_open`, `cooldown_active` and so on. Until now a 404 from the negative cache looked like the upstream's own 404, and a 502 showed its cause only on a second record that had to be found by `trace.id` and was written at debug level for a refused request, so most of them showed none. A 404 that a Docker or file proxy answers because the fetch failed now names the failure. ([@aydasraf](https://github.com/aydasraf))

### 🔧 Bug fixes

- **Maven and Gradle proxies serve large files outside the primary artifact types again.** A `-bin.tar.gz`, `.tgz`, `.tar.bz2`, native library or any other file that is not a `.pom`, `.jar`, `.war`, `.aar`, `.ear`, `.zip` or `.module` answered `502 All upstream remotes failed` on every request once it was more than a few hundred kilobytes: writing it to the cache failed, so it was never stored. Before 2.2.11 the same failure answered `404`. ([@aydasraf](https://github.com/aydasraf))
- **Every download carries a `Last-Modified` header.** Artifact responses of most repository types (`maven`, `gradle`, `go`, `pypi`, `helm`, `php`, `file`, hosted `npm`) had none, so generic HTTP clients failed or downloaded again on every run; the Jenkins Extra Tool Installers plugin stopped with `missing Last-Modified header value`. `GET` and `HEAD` now report the time the artifact was stored in Pantera, for hosted, proxy and group repositories alike; a proxy response that already relays the upstream's date keeps it. Docker registry responses are unchanged. See [Response Headers](docs/user-guide/response-headers.md#last-modified). ([@aydasraf](https://github.com/aydasraf))
- **A proxy no longer unpacks a `.gz` or `.tgz` file that the upstream labels with a gzip content-coding.** A web server that announces the encoding of its `.gz` files (Apache `AddEncoding x-gzip .gz .tgz`, an object store whose object carries `Content-Encoding: gzip`) had its archive gunzipped on the way in: the proxy cached and served the inner tar under the `.tar.gz` name, with the wrong size and checksum. Such files are now fetched and stored byte for byte. Copies cached by an earlier version stay until evicted, see [Troubleshooting](docs/admin-guide/troubleshooting.md#a-proxied-targz-or-tgz-is-not-a-gzip-file). ([@aydasraf](https://github.com/aydasraf))
- **A Maven proxy no longer answers waves of `502` while many builds download at once.** Each proxy repository limits the requests it runs at the same time. The limit was lowered whenever one download took longer than a second, down to 5, and every request beyond it was refused at once; a proxy with several remotes reported the refusal as `502 All upstream remotes failed`, and a group counted it against the member until the member's circuit breaker opened. A burst of first-time downloads through a healthy upstream thereby failed builds for as long as it lasted. A request beyond the limit now waits for its turn and is served, and the limit only grows. A request that cannot be served within 20 seconds is answered `503` with `Retry-After`, which Maven 3.9 and later repeats by itself, through proxies and groups alike. `http_client.bulkhead.target_p99_ms` and `http_client.bulkhead.ramp_down_factor` are still accepted and have no effect; requests waiting for their turn are shown by the new gauge `pantera_bulkhead_waiting` and the **Bulkhead waiting requests** panel. ([@aydasraf](https://github.com/aydasraf))
- **A file that does not exist no longer makes a proxy answer `404` for the rest of its version.** A proxy remembered an upstream `404` for the artifact version as a whole. A build that asked for a file no artifact has (the Maven Site plugin looks for `<artifact>-<version>-site.xml` next to every parent POM) thereby made a Maven or Gradle proxy answer `404` for the POM and every other file of that version, for up to 24 hours and without asking the upstream; Maven then kept the "not found" in its local repository. A `404` is now remembered per file, as groups already did; the same holds for the files of a PyPI release. ([@aydasraf](https://github.com/aydasraf))
- **Troubleshoot shows what happened to the request, and no longer blames its own check.** The page replayed the request and then listed the "not found" entries that this replay had just cached as the problem, with a button to clear them; the actual cause was not stated. It now replays the request once and shows a verdict in one sentence and a resolution trace: what each repository on the way answered, why (`negative_cache`, `upstream_status_404`, `connection_refused`, `bulkhead_full`, ...), the upstream it asked and how long it took. Cached entries are read before the replay, and what the replay caches is removed again. ([@aydasraf](https://github.com/aydasraf))
- **Changing a bulkhead setting no longer leaves proxy repositories without a limit.** After a change of an `http_client.bulkhead.*` key the repositories ran without any limit until they were reloaded or the server restarted, and the **Bulkhead permits** panel kept showing the old value. The new values now apply at once. The reported defaults of `initial_permits` and `ramp_up_step` are the ones in effect, 40 and 4 (was 10 and 1). ([@aydasraf](https://github.com/aydasraf))
- **An upstream `4xx` no longer blocks a group member.** A Maven proxy answers an upstream `409` or `400` with an uncached `404` instead of a `502`, and a group skips any member `4xx` other than `429` without counting it against the member's circuit breaker, so a few refused requests can no longer turn every miss in the group into a `503`. ([@aydasraf](https://github.com/aydasraf))
- **A download whose upstream fails in the middle is broken off at once.** When the upstream of a proxy closed its connection after the response to the client had started, Pantera ended that response without the missing bytes and kept the connection open: the client waited for the rest of the declared `Content-Length` until the idle timeout closed the connection, and a chunked response looked complete although it was truncated. Pantera now closes the connection (HTTP/1.1) or resets the stream (HTTP/2), so the client sees the failure at once and repeats the download. ([@aydasraf](https://github.com/aydasraf))
- **A download no longer fails because the upstream closed a kept-alive connection.** Registries and their load balancers close idle connections, and a close can cross a request that is already on its way. Pantera failed that request instead of sending it again: a Docker layer was answered `404` and `docker pull` stopped with `not found`, although the registry was healthy. A `GET` or `HEAD` to an upstream is now sent again, up to two more times, when the connection is closed before any answer arrives; each repeat is logged (`event.action: http_request_retry`). Applies to every proxy format. ([@aydasraf](https://github.com/aydasraf))
- **Hosted `php`, `helm`, `gem`, `rpm`, `deb` and `hexpm` repositories answer `HEAD`.** A `HEAD` of a file that `GET` serves answered `404` (`405` on `helm`), so `curl -I` and tools that probe a download before fetching it failed: Composer package metadata, `packages.json` and dist archives, Helm `index.yaml` and charts, gems, RPM and Debian packages and repository metadata, Hex packages and tarballs. `HEAD` now returns the status and headers of the matching `GET`, without the body. ([@aydasraf](https://github.com/aydasraf))
- **Deleting several versions of one Helm chart at once no longer leaves one of them in `index.yaml`.** The versions to remove were collected concurrently into a set that is not safe for it, so one could be lost: its chart file was deleted while its index entry stayed. ([@aydasraf](https://github.com/aydasraf))
- **`Last-Modified` of `maven-metadata.xml` is a valid HTTP date on the first nine days of a month.** The day was written without its leading zero (`Tue, 3 Nov 2026 ...`), which clients that parse the date strictly reject. ([@aydasraf](https://github.com/aydasraf))

### 🔒 Security

- **The image starts the JVM with the mitigation for CVE-2026-114938 ("Java2Shell").** The Base64 decoder of OpenJDK 17.0.6 and later can write past its buffer on x86-64 processors with AVX-512 VBMI, and Pantera decodes Base64 from the `Authorization` header of a request before it knows who sent it. The image now passes `-XX:-UseBASE64Intrinsics` after `JVM_ARGS`, so a custom `JVM_ARGS` keeps it. A deployment that runs the JAR on its own JDK needs the same flag, or a JDK build that carries the fix; see the installation guide. ([@aydasraf](https://github.com/aydasraf))
- **A request with an unknown HTTP method is answered `405`.** It was answered `500`, and every distinct method name added its own series to the HTTP server metrics. The `method` label now holds the standard methods and `_other`. ([@aydasraf](https://github.com/aydasraf))
- **The network and parsing libraries are on their current releases.** Vert.x 4.5.36, Netty 4.1.141, Jetty 12.1.15, Jackson 2.23.0, Apache HttpClient 5.6.5 and HttpCore 5.4.4, Bouncy Castle 2.73.13, Guava 33.8.0, org.json 20260814 and, in the UI, follow-redirects 1.16.2. The updates close published vulnerabilities in HTTP/1.1 and HTTP/2 request handling, PROXY protocol decoding, JSON number parsing and ASN.1 parsing, among them CVE-2026-42585, CVE-2026-59899, CVE-2026-50560, CVE-2026-55851, CVE-2026-89407, CVE-2026-13506, CVE-2026-6790, CVE-2026-59171 and CVE-2026-116689. The c3p0 connection pool that came with Quartz, which Pantera never used, is no longer shipped. The image ships Elastic APM agent 1.57.1. ([@aydasraf](https://github.com/aydasraf))
- **The other libraries are on their current releases as well.** Micrometer 1.17.2 closes CVE-2026-40984 in its HTTP server instrumentation, which Pantera does not use. Metric names, labels and histogram buckets are unchanged; two JVM counters are new (`jvm_classes_loaded_count_classes_total`, `process_cpu_time_ns_total`), and at start-up Micrometer now logs warnings that a meter filter was configured after a meter was registered, which describes how the registry was always set up. Also updated: AWS SDK 2.59.3, Lettuce 6.9.0, HikariCP 7.1.0, Flyway 13.12.2, Quartz 2.5.2, Log4j 2.26.1, PostgreSQL driver 42.7.14, Caffeine 3.3.1, SnakeYAML 2.7, Groovy 5.1.3 and Jython 2.7.4 for scheduled scripts and, in the UI, Vue 3.5.45, Vue Router 5.5.1, Pinia 4.1.0, Vite 8.3.8 and axios 1.21.1. ([@aydasraf](https://github.com/aydasraf))
- **The UI image is built on nginx 1.30.6.** nginx 1.30.2 to 1.30.6 fix several memory-safety and TLS session defects, among them CVE-2026-93479 and CVE-2026-97629. A deployment that serves the UI bundle from its own nginx should run 1.30.6 or later as well. ([@aydasraf](https://github.com/aydasraf))

## Version 2.2.11

### 🌟 New features

- **Cooldown exemptions per proxy repository.** List packages or Docker images that cooldown never blocks in a repository: an exact name or a prefix ending in `*` (`@myorg/*`, `com.example.*`, `library/nginx*`), each with an optional expiry and reason. Edit them in the repository's **Cooldown** card or with `GET`/`PUT /api/v1/repositories/:name/cooldown/exemptions`. Saving releases the package's current blocks and applies on every node. The check runs in memory before any cooldown lookup, so it adds no work to other packages. ([@aydasraf](https://github.com/aydasraf))

### ⚡ Performance

- **npm packuments are streamed, never held in memory.** A packument of tens of MB (`@prisma/client`, `renovate`, `next`) used to be read whole and parsed several times per request. Now cooldown decides on a small skeleton of the document (`name`, `dist-tags`, `time`, version keys), the filtered-metadata cache stores that verdict instead of the whole filtered document, and the response is streamed from storage through it, for full, abbreviated and single-version (`GET /<pkg>/<version>`) requests. A filtered packument is now compact JSON with an `ETag` derived from the stored content hash and the verdict, so clients revalidate once after upgrading. ([@aydasraf](https://github.com/aydasraf))
- **Proxy cache fills stream into storage.** Committing an artifact fetched from upstream used to read the whole file into memory first; it is now copied to storage in 64 KiB chunks. ([@aydasraf](https://github.com/aydasraf))
- **A cache hit on a proxy with several remotes is served by one remote.** Every remote of a `maven` proxy used to serve the same cached file in parallel, and each losing response was read whole into memory before being dropped. A cached file is now served once; the remotes still race on a cache miss, and losing responses are drained without buffering for every proxy format. ([@aydasraf](https://github.com/aydasraf))
- **npm packuments are streamed on ingest too.** A packument fetched from upstream goes through the tarball-URL rewrite into a temporary file and is abbreviated with a streaming parser, instead of being held as several whole copies. Stored `meta.json` bytes and their ETags do not change. Packuments are staged under `java.io.tmpdir`. ([@aydasraf](https://github.com/aydasraf))
- **HTTP response compression runs at level 1 instead of 6.** On npm packuments it is about 1.7 times faster for about 20% larger output; binary artifacts stay uncompressed as before. ([@aydasraf](https://github.com/aydasraf))

### 🔧 Bug fixes

- **HTTP/2 uploads no longer hang until the idle timeout.** An upload over HTTP/2 could stall and fail after 60 s (curl `(16) Error in the HTTP2 framing layer`, nothing logged on the server) when the storage writer asked for more data just as the request body ended. Request-body demand is now handled on the request's own event loop, so it can no longer reach a finished HTTP/2 stream. ([@aydasraf](https://github.com/aydasraf))
- **npm proxies no longer cache a truncated or malformed packument.** An upstream `200` whose body is not one JSON object is now an upstream failure (logged with `event.reason` `invalid_upstream_document`) instead of being stored and served until the next refresh, so a cached copy stays in service and a first fetch answers `502`. ([@aydasraf](https://github.com/aydasraf))
- **One `artifact_access` audit record per download.** A `maven` proxy with several remotes wrote one record per remote for each cached download. ([@aydasraf](https://github.com/aydasraf))
- **The cooldown filtered-metadata cache is bounded by size.** It was bounded only by entry count, so large packuments could take gigabytes of heap. It now also holds at most 1 GiB of entries (`PANTERA_COOLDOWN_METADATA_L1_MAX_BYTES`). ([@aydasraf](https://github.com/aydasraf))
- **The "In-flight HTTP requests" panel shows real values.** It charted `pantera_http_active_requests`, a gauge nothing updated, so it always read 0. The panel now charts Vert.x's `vertx_http_server_active_requests` and the unused gauge is removed. ([@aydasraf](https://github.com/aydasraf))
- **Manage Repositories stays in repository management.** A row opens the repository's edit page instead of the browse view; the per-row menu is gone (rename and delete are on the edit page, delete also as a bulk action; browsing and Set Me Up stay under **Repositories**). The edit page has one **Cooldown** card, shown for proxy repositories only, instead of two that could overwrite each other, a save bar that stays in view, and a link back to the list that keeps its filters. The repository cooldown window is written as `30d` instead of `P30D`. ([@aydasraf](https://github.com/aydasraf))
- **Every 5xx answer logs its cause.** A `502`/`503`/`500` from a proxy, a group or the REST API is now paired with an application record carrying the request's `trace.id`, the answered status, an `event.reason` such as `upstream_status_503`, `connect_timeout` or `circuit_open`, the upstream URL when there is one, and the exception when there is one. Response bodies no longer include exception messages, and the access-log message names the status (`Bad gateway`, `Service unavailable`) instead of `Internal server error` for every 5xx. ([@aydasraf](https://github.com/aydasraf))
- **A Maven proxy no longer answers 404 when it cannot cache a fetched file.** If the upstream served a file outside the primary artifact types (`.pom`, `.jar`, `.module`, ...) but writing it to the cache failed, the client got `404` for a file that exists; it now gets the stale cached copy or `503` with the cause logged. ([@aydasraf](https://github.com/aydasraf))
- **Every out-of-memory exit keeps its heap dump.** The JVM never overwrites an existing dump, so after the first one a restarted container left no dump at the same `-XX:HeapDumpPath`. The image's start command now adds the start time and host name to a `-XX:HeapDumpPath` ending in `.hprof` (`heapdump.hprof` becomes `heapdump-20261028-090100-<host>.hprof`), also when `JVM_ARGS` is overridden. ([@aydasraf](https://github.com/aydasraf))
- **An npm `GET` no longer inherits a concurrent `HEAD`'s 404.** A `GET` of a tarball arriving while a `HEAD` of the same path was in flight, or had just finished, joined it and got its `404` even though upstream serves the file. `HEAD` requests are now coalesced separately. ([@aydasraf](https://github.com/aydasraf))

### 🔒 Security

- **npm cooldown fails closed when it cannot evaluate a packument.** A cooldown-filtered npm proxy answers `502` instead of serving the packument unfiltered; only a cooldown database failure or timeout still falls back to the unfiltered document. ([@aydasraf](https://github.com/aydasraf))

## Version 2.2.10

### ⚠️ Breaking changes

- **Without a database, hosted `file`, `npm`, `gem`, `conda`, `deb`, `helm`, `rpm`, `hexpm` and `conan` repositories now refuse to overwrite an existing artifact.** The new per-repository `immutable` setting defaults to on. On a database-backed installation migration `V146` sets `immutable: false` on existing repositories of these types, so their behaviour does not change; a deployment that reads repositories from YAML only must add `immutable: false` to each repository file that should keep accepting overwrites. See the upgrade notes. ([@aydasraf](https://github.com/aydasraf))
- **`*` in `docker_repository_permissions` now includes the new `delete` action**, so roles granted `["*"]` can delete manifests and blobs through the registry API. List the actions explicitly (`pull`, `push`, `overwrite`) to withhold it. ([@aydasraf](https://github.com/aydasraf))
- **The repository `delete` permission now also applies to `DELETE` requests on the repository URL.** On a hosted repository it deletes the path; on a `file`, `maven`, `gradle`, `npm`, `pypi`, `go` or `php` proxy it evicts the cached copy (these proxies answered `405` before). Review roles that grant `delete` or `*` in `adapter_basic_permissions`. ([@aydasraf](https://github.com/aydasraf))

### 🌟 New features

- **Per-repository `immutable` setting.** When on (the default), an existing artifact is never overwritten, not even with RPM `?override=true` or Hex `?replace=true`. Each format keeps its own refusal (`409 Conflict` for most, PyPI `400 File already exists`, Hex `422`), and an identical re-upload is still accepted for Maven/Gradle, Composer, Go, PyPI and generic files. When off, users with `write` can overwrite, and the format's metadata and the search index follow the new content. Maven `-SNAPSHOT` versions and `maven-metadata.xml`, Composer dev branches and server-maintained index files stay writable either way; Docker tag moves stay governed by the `overwrite` action. Set it on the repository's *Publishing* card in the UI, as `repo.immutable` in YAML, or in the `PUT /api/v1/repositories/:name` body (a non-boolean value answers `400`). ([@aydasraf](https://github.com/aydasraf))
- **`DELETE /<repo>/<path>` on every hosted repository**, as in JFrog Artifactory: a file path deletes the file, a directory path deletes its subtree. It needs the repository's `delete` permission and answers `204`, `404` when nothing is stored or indexed there, and `400` for an unsafe path or the repository root. The search index, the format's metadata (`maven-metadata.xml`, npm packument, Composer, Go `@v/list`, NuGet, Hex, RubyGems specs, Conda `repodata.json`, Helm `index.yaml`) and the `artifact_delete` audit record are updated exactly as by the REST delete. Native deletes keep working: npm unpublish and dist-tags, the Helm chart API, PyPI, RPM and Debian. ([@aydasraf](https://github.com/aydasraf))
- **`dotnet nuget delete` and `mix hex.publish --revert` work.** NuGet's `DELETE /package/<id>/<version>` and Hex's `DELETE /packages/<name>/releases/<version>` remove the version, update `index.json` or the Hex registry record and answer `204` (`404` when the version is not stored). Both need the repository's `delete` permission; NuGet accepts the API key as for a push. ([@aydasraf](https://github.com/aydasraf))
- **Proxy cache eviction.** `DELETE /<repo>/<path>` on a `file`, `maven`, `gradle`, `npm`, `pypi`, `go` or `php` proxy removes the cached file or subtree with its sidecars, its search index rows and the repository's negative-cache and metadata-cache entries for it, without contacting the upstream; the next request fetches it again. `docker-proxy` and group repositories still answer `405`. ([@aydasraf](https://github.com/aydasraf))
- **Unblock several cooldown-blocked artifacts at once.** The Cooldown page lets you tick rows and release them with one click; `POST /api/v1/cooldown/unblock` takes up to 500 `{repo, artifact, version}` items across repositories and reports which were released and which failed (unknown repository, missing `write` grant). ([@aydasraf](https://github.com/aydasraf))
- **Redesigned Manage Repositories page.** Search as you type, filter by format and mode, sort by name, format or last update, and see each repository's mode, storage, anonymous-access flags and last editor at a glance. Rows get a menu (Browse, Edit, Set Me Up, Rename, Delete) and a selection bar offers **Anonymous access…** and **Delete…** for several repositories at once. Creating a repository starts from a format picker with live name validation; editing keeps you on the page with one Save, a Reset and an unsaved-changes prompt. `GET /api/v1/repositories` returns the new `mode`, `storage`, `anonymous_read`, `anonymous_write`, `immutable`, `updated_at` and `updated_by` fields and accepts `mode`, `sort` and `order`. ([@aydasraf](https://github.com/aydasraf))
- **Docker registry API deletes on hosted repositories.** `DELETE /v2/<name>/manifests/<tag>` removes that tag (the image stays pullable by digest), `DELETE /v2/<name>/manifests/<digest>` removes the manifest and every tag pointing at it (so `skopeo delete` works), and `DELETE /v2/<name>/blobs/<digest>` removes a blob that only `<name>` references (`404 BLOB_UNKNOWN` when no manifest of `<name>` references it, `409 DENIED` when another image does); successful deletes answer `202`. They need the new `delete` action in `docker_repository_permissions`, which `pull`, `push` and `overwrite` do not imply; the role editor offers it. `docker-proxy` and `docker-group` repositories answer `405 UNSUPPORTED`. ([@aydasraf](https://github.com/aydasraf))

- **`url:` is optional for Composer `php` and `php-proxy` repositories; served links follow the host the client used** — `packages.json` and every `p2/<vendor>/<package>.json` are served with `dist.url`, `metadata-url` and `available-packages-url` rooted at the base resolved per request (the same three tiers as npm), so one repository serves several hostnames and a group serves its members' archives under the group, proxied ones included. A `dist.url` stored under an older host or imported from another registry is re-rooted on the way out; dists hosted elsewhere are left alone. A configured `url:` (or the older `settings.url` of a hosted repository) still pins every client to that host.
  ([@dmitry-auto1](https://github.com/dmitry-auto1))

### ⚡ Performance

- **Link rewriting in served JSON metadata is stream-through** — hosted npm packuments and Composer metadata have their `dist` links substituted as the bytes flow, without buffering or parsing the document; the second full parse of every served npm packument is gone.
  ([@dmitry-auto1](https://github.com/dmitry-auto1))

### 🔒 Security

- **Repository paths inside the storage lock namespace are refused.** Storage-backed locks keep their entries under `.pantera-locks/` in the repository storage; a request addressing that prefix on any repository, with any method, now answers `404` instead of reaching storage, so a client can no longer plant or remove lock entries. ([@aydasraf](https://github.com/aydasraf))

### 🔧 Bug fixes

- **Two concurrent uploads of the same artifact can no longer both succeed on an immutable repository.** For `npm`, `file`, `go`, `php`, `maven`, `rpm` and `pypi` the existence check and the write now run under one lock kept in the repository storage, keyed by package or file, so the second upload sees the files of the first and is refused, on one instance and across instances sharing the storage. The other formats already held such a lock. ([@aydasraf](https://github.com/aydasraf))
- **A hosted npm packument cached under one host no longer revalidates as unchanged from another.** The packument ETag now covers the client-facing base its tarball links are rooted at, so a client switching host, port or scheme gets the new links instead of `304` and its stale ones. ([@aydasraf](https://github.com/aydasraf))
- **Selecting one repository on the Manage Repositories page no longer selects every row.** ([@aydasraf](https://github.com/aydasraf))
- **The repository list no longer reads every repository's configuration on each request.** Listing and searching are a single database query, so the admin page stays fast on installations with many repositories. ([@aydasraf](https://github.com/aydasraf))
- **Upgrading from 2.2.8 or earlier no longer fails Flyway validation** — 2.2.9 shipped a comment edit inside the already-applied `V116` migration, so it could not start against an existing database (`Migration checksum mismatch for migration version 116`); the file is restored byte-for-byte. Upgrade from 2.2.8 directly to 2.2.10; a database that first ran `V116` under 2.2.9 needs the one-line checksum fix in the upgrade notes. ([@aydasraf](https://github.com/aydasraf))
- **Debian uploads no longer lose packages.** Re-uploading a package to the same path no longer deletes the package just uploaded, and a refused upload no longer deletes the package already stored at that path. ([@aydasraf](https://github.com/aydasraf))
- **Re-pushing a Helm chart version updates `index.yaml`.** On a repository that allows overwrites, the entry's digest, creation time and URLs now describe the new archive instead of the replaced one. ([@aydasraf](https://github.com/aydasraf))
- **Deleting a file from a generic `file` repository removes its search index row**, which was previously left behind. ([@aydasraf](https://github.com/aydasraf))
- **A refused NuGet push no longer leaves a temporary file in the repository's storage.** ([@aydasraf](https://github.com/aydasraf))
- **NuGet no longer refuses a new version whose number starts like a stored one.** On S3-backed repositories, publishing `1.2.3` after `1.2.30`, or `1.0.0` after `1.0.0-beta`, answered a false `409 Conflict`. ([@aydasraf](https://github.com/aydasraf))
- **PyPI, RPM and Debian deletes remove the artifact from search.** Their native `DELETE` left the search index row behind. ([@aydasraf](https://github.com/aydasraf))
- **RPM `DELETE` no longer requires a checksum header.** A plain `DELETE` of the file removes the package; an `X-Checksum-<algorithm>` header is optional verification (a mismatch or unknown algorithm answers `400`), `?force=true` is no longer needed, and a file that is not stored answers `404` instead of `400`. ([@aydasraf](https://github.com/aydasraf))
- **Inconsistent npm publish payloads are refused with `400`.** A payload that declares no version, or whose `versions` has no entry for the version it publishes, is rejected on every repository; on immutable repositories so is a payload whose `name` differs from the URL's package or whose tarball attachment is not `<name>-<version>.tgz`. The npm CLI is unaffected. ([@aydasraf](https://github.com/aydasraf))
- **The RPM and Hex *Set Me Up* hints for replacing a package now say that it works only when the repository's *Immutable artifacts* setting is off.** ([@aydasraf](https://github.com/aydasraf))

## Version 2.2.9

This release contains security hardening and a broad set of bug fixes across formats. Upgrading is recommended. Some specifics of the hardening are intentionally withheld here to protect deployments that have not yet upgraded; the operational changes an administrator must be aware of are listed below. For coordinated-disclosure details, contact the maintainers.

### ⚠️ Breaking changes

- **The bundled bootstrap administrator is no longer created with a fixed default password.** On a database-backed first start the password is taken from `PANTERA_BOOTSTRAP_ADMIN_PASSWORD`, or a random one is generated and written to an owner-only file (`<pantera.home>/bootstrap-admin-password`, default `/var/pantera`); the startup log records only that file's location, never the password. The administrator must change it at first sign-in and then delete the file. Existing installations are unaffected; automation that assumed the old default must set the variable.
  ([@aydasraf](https://github.com/aydasraf))
- **Filesystem repository roots must sit under an approved base directory.** The approved roots (default `/var/pantera/data`) are an admin setting (Settings → *Request & Storage Limits*, or `PUT /api/v1/admin/request-limits-settings`), with `PANTERA_FS_STORAGE_ROOTS` as the fallback while none is saved. They are enforced when a repository is created, or its path changed, through the API or UI: an `fs` or `vertx-file` path, or a storage alias (global or per-repository) resolving to one, outside them (symlinks followed) is rejected with `400` until a root covering it is added. Existing repositories keep serving and stay editable as long as their path is unchanged.
  ([@aydasraf](https://github.com/aydasraf))
- **Direct download tokens are now single-use and are re-checked against the issuer’s repository permission at redemption.** `PANTERA_DOWNLOAD_TOKEN_SECRET`, when set, must be at least 32 bytes; when unset, a database-backed deployment generates and shares a key across nodes and a database-less one uses a per-process key.
  ([@aydasraf](https://github.com/aydasraf))
- **Changing or resetting a password now ends that user’s existing sessions and API tokens**, including the caller’s own session on a self-service change. Refresh tokens are single-use, are accepted only at `/auth/refresh` and no longer work as repository credentials; only a signed-in session can mint API tokens, however the request path is spelled.
  ([@aydasraf](https://github.com/aydasraf))
- **The SSO callback (`/auth/callback`) now requires the `state` parameter**; the bundled UI already sends it. Pending logins are shared across cluster nodes over Valkey, so the callback may land on any node. Only explicitly mapped identity-provider groups grant roles.
  ([@aydasraf](https://github.com/aydasraf))
- **The dev Docker Compose stack no longer ships fixed secrets.** Set `KEYCLOAK_CLIENT_SECRET` and `PANTERA_DEV_SSO_USER_PASSWORD` before starting it. The nginx TLS material is generated on first container start. A stack brought up from an older checkout should be re-provisioned and its Keycloak client secret rotated.
  ([@aydasraf](https://github.com/aydasraf))
- **A request-body size cap now applies to every request**, measured on the bytes actually received (so chunked uploads are bounded too). The cap is an admin setting (Settings → *Request & Storage Limits*, or `PUT /api/v1/admin/request-limits-settings`), default 10 GiB, with `PANTERA_MAX_REQUEST_BODY_BYTES` as the fallback while none is saved; raise it if you publish larger artifacts. A per-repository `content-length-max`, where configured, also applies to chunked bodies.
  ([@aydasraf](https://github.com/aydasraf))
- **Outbound connections are subject to an egress policy.** Link-local and cloud-metadata addresses are always refused. The admin setting *Outbound Egress Policy* (or `PUT /api/v1/admin/egress-settings`) can extend this to loopback and private ranges with per-host exceptions, and lists the hosts that may receive an upstream's credentials beyond its own host; `PANTERA_EGRESS_BLOCK_PRIVATE`, `PANTERA_EGRESS_ALLOW_HOSTS` and `PANTERA_UPSTREAM_CREDENTIAL_ALLOW_HOSTS` are the fallback while nothing is saved. The metrics listener bind address is configurable via `PANTERA_METRICS_BIND`.
  ([@aydasraf](https://github.com/aydasraf))

- **Published releases are immutable.** Re-uploading a released file with different content is refused: Maven/Gradle, Composer and Go answer `409 Conflict` (Go also refuses a changed `.info` once the version's `.zip` is stored), and PyPI answers `400 File already exists`. The original is kept, identical re-uploads are still accepted, and Maven `-SNAPSHOT` versions, `maven-metadata.xml` and Composer dev branches stay writable. A client-uploaded Maven checksum that does not match the stored artifact is refused with `400`. The import endpoint (`/.import`) honours immutability too: an identical re-import is accepted, differing content for an existing file answers `409`, and imports into proxy or group repositories are refused.
  ([@aydasraf](https://github.com/aydasraf))
- **Deleting a repository deletes its stored data and search-index rows.** `DELETE /api/v1/repositories/:name` removes the repository's own data (including repositories created through the API or UI and those on a storage alias) before its configuration, so re-creating the name starts empty; other repositories on the same storage root are untouched. A large repository answers `202` while the removal finishes on the server, and a repeated delete does not start a second one.
  ([@aydasraf](https://github.com/aydasraf))
- **Docker proxy repositories are read-only, and moving an existing tag needs `overwrite`.** Blob uploads and manifest pushes to a `docker-proxy` answer `405 UNSUPPORTED` without contacting the upstream, and pushes to a `docker-group` report `UNSUPPORTED`. Re-pushing an existing tag with a different manifest requires the `overwrite` action in `docker_repository_permissions` (`push` alone gets `403 DENIED`); grant it to CI users that re-push mutable tags such as `latest`.
  ([@aydasraf](https://github.com/aydasraf))
- **Hex registry records name the Pantera repository instead of `pantera`.** Re-register clients with `mix hex.repo add <repository-name> <url> --public-key <key>`, taking the key from `<url>/public_key`.
  ([@aydasraf](https://github.com/aydasraf))
- **Debian uploads must target the package file path**, `pool/<component>/<file>.deb`. A bare component path such as `/main`, or any non-`.deb` path, now answers `400` instead of overwriting the previously uploaded package.
  ([@aydasraf](https://github.com/aydasraf))

### 🌟 New features

- **The 2.2.9 security limits are database-backed admin settings, editable in the UI** — three new Settings cards (*Request & Storage Limits*, *Outbound Egress Policy*, *Login Throttling*) with matching `GET`/`PUT /api/v1/admin/request-limits-settings`, `/egress-settings` and `/login-throttle-settings` endpoints. Changes apply on the next request on every node without a restart; the corresponding `PANTERA_*` variables remain as the fallback while no value has been saved. Login throttling (failures per user and client IP, and the window) is tunable for the first time.
  ([@aydasraf](https://github.com/aydasraf))
- **Set Me Up replaces Quick Setup** — ready-to-paste client configuration for every supported format, from the sidebar (`/setup`), a repository's detail page or the repository list. Pick the repository to resolve from and a local repository to publish to; generate a short-lived API token inline (or paste your own) and it is filled into every snippet without being stored in the browser. Most formats offer several clients (for example npm, pnpm and Yarn; pip, uv and Poetry; Docker and Podman), each with Configure / Resolve / Publish / Verify steps, copy and download buttons, and shareable deep links.
  ([@aydasraf](https://github.com/aydasraf))
- **Cache troubleshooting tools.** The Negative Cache page is rebuilt on a cluster-wide view: entries from the shared Valkey tier and this node, free-text package search that matches any spelling, per-entry and per-package clear on every node, a URL check that lists every key a request can be shadowed by, and exact counts. The Cooldown page gains an **Inspect package** tab that compares each version's cooldown state with what every proxy and group actually serves, flags versions that are released but still hidden, and can refresh a package's cached metadata on every node; it finds packages by any part of their name, across all formats, with type-ahead suggestions and "did you mean" alternatives. A new **Troubleshoot** page explains why a repository URL fails or is stale (group member walk, negative cache, cooldown, metadata visibility, circuit breakers) with one-click fixes; its package field offers the same type-ahead suggestions as the inspector and opens the picked package there.
  ([@aydasraf](https://github.com/aydasraf))

### 🔧 Bug fixes

- **Manual cooldown unblocks are durable and apply promptly.** An unblock now holds until the version's cooldown window would have ended (it was previously undone within the hour) and reaches the caches clients are served from, so the full npm packument (`npm show`, `npm view`) and `npm install` no longer disagree over an unblocked version. Unblocked entries are kept as released (hidden from the blocked list, recorded in history) and cleaned up once the window ends (migration V144 schedules that with pg_cron); an unblock is visible through proxies immediately and through groups on the next request (previously up to 1 hour and 12 hours). The `{"artifact":"groupId:artifactId"}` form releases Maven/Gradle blocks, and a repository's own `cooldown.duration` takes effect on create/edit without a restart, re-evaluating only that repository's cached decisions.
  ([@aydasraf](https://github.com/aydasraf))
- **Cooldown keys a whole version as one entry across all its files and spellings.** Maven/Gradle `.module` files and classifier jars (`-sources`, `-javadoc`, …) share the main jar's key so one unblock releases them all; timestamped SNAPSHOTs of hyphenated artifactIds are keyed correctly and snapshot-level `maven-metadata.xml` is filtered under the same package. A Go version (`v1.2.3`) is one entry across `@v/list`, `@latest` and downloads; a Docker image is one entry whatever the spelling (`nginx` / `library/nginx`), a fresh tag is blocked from its image date on the first pull, and unblocking a tag releases the manifest and per-platform digests it points to; a Composer `~dev` or mixed-case package is one entry across metadata and dist.
  ([@aydasraf](https://github.com/aydasraf))
- **Blocked artifacts return the cooldown response across every format, and groups treat it as final.** A block answers `403` with `version in cooldown` / `blocked_until` / `Retry-After` instead of a bare `404` — npm tarballs, PyPI wheels/sdists, Composer, Go, Docker (no empty manifest body) and file-proxy (a `403`, not a `500`); genuine upstream refusals still fall through to other remotes. A group treats a member's cooldown answer as final: a later member cannot serve a version an earlier member has blocked, the answer is never negative-cached (so it cannot outlive an unblock), and when every version is blocked the group relays the member's `403` instead of stale metadata or a `404`.
  ([@aydasraf](https://github.com/aydasraf))
- **Composer proxies keep every version's fields intact for packagist's minified metadata.** Versions other than the newest lost inherited fields such as `name`, `require` and `dist` when the metadata was merged or filtered; minified documents are now expanded first. Dev-branch dist downloads also resolve again (they were looked up in the stable metadata file only).
  ([@aydasraf](https://github.com/aydasraf))
- **`npm unpublish <pkg>@<version>` no longer fails with `409 Conflict` after removing the version** — the CLI finishes a single-version unpublish by deleting the version’s tarball at `<pkg>/-/<file>.tgz/-rev/<revision>`, and that request was handled by the whole-package unpublish path, which read the tarball path as the package name, computed a revision for a package that does not exist, and rejected the client’s current revision as stale. The preceding PUT had already removed the version from the packument, so the CLI reported failure while the registry had in fact unpublished the version and left the tarball blob orphaned in storage. The tarball step is now recognised, validated against the real package’s revision with the same 409/428/404 semantics as force-unpublish, and removes only that blob.
  ([@aydasraf](https://github.com/aydasraf))
- **Set Me Up instructions use the client-facing registry address.** Snippets are built from the configured Registry URL (server setting, else the UI's `REGISTRY_URL`) with the first global path prefix appended, or from a repository's own `url`, instead of the UI's address; when no registry URL is configured a banner says so. `GET /api/v1/settings/ui` now returns the global prefixes.
  ([@aydasraf](https://github.com/aydasraf))
- **The *Binary* repository type is no longer offered when creating or filtering repositories**; the server never supported it.
  ([@aydasraf](https://github.com/aydasraf))
- **Group resolution keeps declared member order and serves fresh state.** A missing `-sources.jar`, `.module` or classifier file no longer makes other files of the same version return `404` through a group, and local Go, PyPI and npm versions are no longer hidden after the group served an upstream version of the same package. Fresh uploads are visible immediately (not `404` for a few seconds, or longer if an earlier `404` had been cached). If the member that served a version fails or its upstream circuit is open, the group serves the remaining files from the other members without asking the failing member twice; Go groups merge `@v/list` across members and respect the group member circuit breaker. PyPI groups serve `/simple/<Name>/` with mixed case or separators instead of `500`, and a member redirect no longer counts toward the member's circuit breaker.
  ([@aydasraf](https://github.com/aydasraf))
- **Uploads to proxy repositories answer `405 Method Not Allowed`.** PUT or DELETE to a maven, gradle, npm, go, file, pypi or php proxy returns `405` as the guides state, instead of an empty `404`.
  ([@aydasraf](https://github.com/aydasraf))
- **File-proxy serves cache hits locally.** Cached files are served with `200` before any cooldown check or upstream call; before, repeat requests returned `502` (`500` through a group), made an unneeded upstream request and could trip the group member breaker. With the member breaker open, a file-proxy serves only what it has cached. Composer and PyPI proxies no longer make an upstream request on cache hits either.
  ([@aydasraf](https://github.com/aydasraf))
- **File repository listings, HEAD and download names.** For a path ending with `/`, curl and other non-browser clients get a plain-text listing while browsers keep the HTML index, whose links keep the repository path and are URL-encoded. HEAD on local files returns the real `Content-Length`, `?meta=true` works on storage without recorded checksums, and `Content-Disposition` follows RFC 6266 (`filename*` for non-ASCII names).
  ([@aydasraf](https://github.com/aydasraf))
- **Range downloads past the first 128 KiB no longer hang.** Resumes such as `curl -C -` now receive data, a range end past the end of the file is clamped and answered `206`, and suffix ranges (`bytes=-N`) are supported.
  ([@aydasraf](https://github.com/aydasraf))
- **HTTP request handling edge cases.** Paths with `%23`, `%3F`, `%20` or `%25` behind a global URL prefix are stored and served under the right name; small uploads with `Expect: 100-continue` get the `100` at once, so Maven deploys no longer stall; rejecting an oversized HTTP/2 body resets only that stream; creating or updating a repository with a dedicated `port` at runtime no longer freezes an event loop.
  ([@aydasraf](https://github.com/aydasraf))
- **Client errors instead of `500`s.** A path with a `..` segment returns `400`, an upload that clashes with an existing file or directory returns `409`, and an upload to the repository root returns `400`, without ERROR stack traces. Uploads to `vertx-file` storage return `201` and are indexed instead of `500` after the file was stored.
  ([@aydasraf](https://github.com/aydasraf))
- **REST artifact and package deletes keep every format's index and metadata consistent.** A delete removes the matching search rows and the format-index entry for every format — local conda, gem, npm, helm, NuGet, Go and Hex (gems fall `latest_specs` back to the highest remaining version) — and drops deleted versions from local `maven-metadata.xml` (with checksums and sidecars), Composer `p2` metadata and PyPI simple indexes, writing an `artifact_delete` audit record. conda, gem, helm and Hex index updates no longer race with concurrent uploads; deleting a path whose files are already gone removes its search rows, and a path that is neither stored nor indexed answers `404`. Debian and RPM packages are deleted with an HTTP `DELETE` on the repository so their indexes update.
  ([@aydasraf](https://github.com/aydasraf))
- **REST API corrections.** Creating or updating a repository with an unsupported type (e.g. `binary`) answers `400`; a JSON `null` in a settings `PUT` answers `400` instead of `500`; `GET /api/v1/repositories/:name/members` lists a group's members; pull instructions give `docker pull <host>/<repo>/<image>:<tag>`; `search/locate` finds locally deployed Maven artifacts; Go modules are indexed and searchable under their real mixed-case path, including by the backfill CLI.
  ([@aydasraf](https://github.com/aydasraf))
- **Maven metadata checksums match the served metadata.** `maven-metadata.xml.sha1/.md5/.sha256/.sha512` on Maven/Gradle proxies and groups are the digest of the served, cooldown-filtered metadata, so strict-checksum builds (`mvn -C`, Gradle verification) resolve version ranges again.
  ([@aydasraf](https://github.com/aydasraf))
- **Maven HEAD requests.** HEAD on a cooldown-blocked artifact of a Maven/Gradle proxy answers the same `403` as GET; local and proxy HEAD responses carry the real `Content-Length`; `.module`, checksum and signature files are served with a proper `Content-Type`.
  ([@aydasraf](https://github.com/aydasraf))
- **npm login, whoami and group endpoints.** `npm login` and `npm adduser` work against local, proxy and group repositories and return a revocable, expiring Pantera API token; `npm whoami` and `npm profile get` return the user on proxy and group repositories. Through a group, `npm dist-tag ls`, `npm search` and `npm audit signatures` include local members and answer `503` with `Retry-After` when no member is reachable.
  ([@aydasraf](https://github.com/aydasraf))
- **npm search, revalidation and dist-tags.** `npm search` on a local repository no longer crashes the CLI (one entry per package with maintainers, description and keywords; oversized `size`/`from` are clamped); local packuments keep a stable `time.modified` and ETag so `If-None-Match` returns `304`; a package with only prereleases keeps a `latest` tag, so `npm install` no longer fails with ETARGET; a force-unpublish without a revision answers `428`, and `409`/`428` carry a JSON reason.
  ([@aydasraf](https://github.com/aydasraf))
- **Composer proxies and groups behave during outages.** `/packages.json` on a php-proxy returns the proxy's own root instead of `502`; cached p2 metadata is served cache-first and refreshed in the background, so an upstream outage no longer turns older cached packages into `404`; an unreachable or malformed upstream gives `502` from a php-proxy and `503` with `Retry-After` from a php-group; a php-group relays a member's `403` instead of `404`.
  ([@aydasraf](https://github.com/aydasraf))
- **Composer dists and uploads.** Proxied dev-branch dists are keyed by their source reference, so a moved branch installs the new commit; proxied dists are recorded with their real size when the upstream sends no `Content-Length`; unreadable archives and invalid `composer.json` return `400` instead of `500`.
  ([@aydasraf](https://github.com/aydasraf))
- **Docker registry conformance, catalogs and paging.** Proxy `tags/list` no longer answers `401` to authenticated users and groups no longer return an empty list; chunked or resumed blob uploads with several `PATCH` requests work (an out-of-order chunk gets `416` with the held `Range`). `/v2/<repo>/_catalog` lists full nested image names for path-routed repositories, and a group's catalog is the union of all its members (proxies included) under the group name. Unknown names give `404 NAME_UNKNOWN` — a hosted repository returns it for an image it does not hold on every tags page, so group paging continues across members — malformed digests give `400 DIGEST_INVALID`, an out-of-range `last` or invalid `n` gives `400` instead of `500`, full catalog and tag pages carry `Link: rel="next"`, and `401`/`405`/`413` return OCI JSON bodies. Manifest and blob `DELETE` answer `405 UNSUPPORTED`; tags are deleted through the UI or REST API.
  ([@aydasraf](https://github.com/aydasraf))
- **Docker proxy audit records** — a proxied tag produces one `artifact_publish` record, written after it is cached, instead of one per pull while it is being cached.
  ([@aydasraf](https://github.com/aydasraf))
- **PyPI yank and index fixes.** Yank and unyank update the served simple index immediately, work on alias-backed storage and answer `404` for an unknown repository or version; a yank without a reason renders as `yanked: true` in PEP 691 JSON so pip skips it; hosted JSON indexes include the PEP 700 `versions` and `size` fields; the index honours Accept q-values and the `latest` aliases and sends `Vary: Accept`; the name redirect keeps the path prefix and trailing slash.
  ([@aydasraf](https://github.com/aydasraf))
- **PyPI uploads, JSON API and search.** Uploads to any sub-path, including twine's `/legacy/`, are stored at the repository root and no longer hide earlier releases; a filename/metadata mismatch returns an explanatory `400`; proxies serve `/pypi/<pkg>/<ver>/json` with a cooldown check; `pip search` reports the real latest version, needs only read permission, and returns an XML-RPC fault on group and proxy repositories instead of crashing pip.
  ([@aydasraf](https://github.com/aydasraf))
- **Go module versions stay consistent.** Parallel publishes of one module no longer drop `@v/list` entries or fail with `500`, and the next publish repairs missing or duplicate lines; `@latest` uses Go version ordering and ignores versions without a `.zip`; HEAD on `.info`, `.mod`, `.zip`, `@v/list` and `@latest` answers `200` on local and group repositories; a retried publish repairs its search-index entry.
  ([@aydasraf](https://github.com/aydasraf))
- **Proxy metadata on S3 expires after its TTL**, so new upstream releases of composer, PyPI and Go packages show up.
  ([@aydasraf](https://github.com/aydasraf))
- **Hex, Conda and Conan work end to end.** The Hex registry is signed and serves its key at `/public_key`, so `mix deps.get` works without `HEX_UNSAFE_REGISTRY`, and `mix hex.publish` is accepted. Conda downloads, `/t/<token>/` URLs and HEAD work on the main port and `anaconda upload` works again. Conan repositories without a dedicated port are reachable at `<registry>/<repository>` with download and upload URLs that point back into it.
  ([@aydasraf](https://github.com/aydasraf))
- **Empty repositories and other format fixes.** `helm repo add`, `apt-get update` and `dnf makecache` work before the first upload; a Helm repository whose last chart was deleted no longer answers `500`; reading a new Debian or RPM repository during its first upload no longer drops that package from the index. `dotnet nuget push --api-key <token>` authenticates with a Pantera token. Gems without `homepage` or `description` upload, and failed gem uploads leave no temporary files.
  ([@aydasraf](https://github.com/aydasraf))
- **Import CLI uploads work again.** `pantera-import-cli` sends the headers the server expects, imports php, deb, gem, conda, conan and hex export folders into repositories of their format, and imports into repositories without a `url` no longer fail with `500`. A `POST /.merge/<repo>` with nothing staged no longer logs cleanup warnings. `artifact_publish` records from every format carry `client.ip` and `trace.id`, and PyPI proxy cache-miss records carry the real user.
  ([@aydasraf](https://github.com/aydasraf))
- **Access log shows the verified user.** Bearer-authenticated requests are no longer logged as anonymous, and failed logins are no longer logged under the claimed username.
  ([@aydasraf](https://github.com/aydasraf))
- **Settings and user-management UI report server rejections.** Save no longer claims success when a section is rejected — failed sections, including Runtime Tuning, keep their edits and show the server's message — and Discard reverts every card. Create User shows the password rules as you type. `PUT /api/v1/roles/:name` answers `400` for unregistered permission keys instead of storing a role that grants nothing, and the role editors show the reason.
  ([@aydasraf](https://github.com/aydasraf))
- **Client guides match the product.** The Gradle guide and Set Me Up route plugins through Pantera via `pluginManagement`; the cooldown guides list the real Maven/Gradle `403` symptom, reason codes and Docker `/v2/<repo>/<image>/...` commands, and `meta.cooldown` is described as the release-age gate; the Go guides no longer suggest `GOINSECURE`, and the Go sample builds zips that pass `go mod verify`.
  ([@aydasraf](https://github.com/aydasraf))

- **Groups follow their members and report outages correctly.** Re-pointing, editing or deleting a member takes effect in every group that contains it without re-saving the group. A proxy member whose upstream circuit is open keeps the circuit-open marker, so its groups answer `503` with `Retry-After` and do not count the fast-fail against the member; a proxy member's upstream failure answers `502` instead of `500 storage-unavailable`. `HEAD` of a PyPI project page works through proxies and groups, `405` answers carry an `Allow` header, the upstream breaker closes when its recovery probe gets `501`, and the member breaker trips on schedule after an idle period.
  ([@aydasraf](https://github.com/aydasraf))
- **Indexing and repository deletes stay consistent.** An artifact event that cannot be indexed (for example one carrying a NUL byte) is dead-lettered after a bounded number of attempts instead of being retried forever. Uploads still being indexed when a repository or package is deleted no longer leave index rows behind, while keeping their publish audit record. Deletes on filesystem storage also remove the directories they leave empty, never removing a symlinked directory, and the repository-delete audit record carries the client IP.
  ([@aydasraf](https://github.com/aydasraf))
- **Bad requests and invalid uploads are client errors.** A request path containing an encoded control character (NUL, CR, LF) answers `400`; an upload whose path runs through an existing file at any depth answers `409` on `fs` and `vertx-file` storage and in Go repositories (including any path beneath `@v/list`); a file that is not a valid conda, gem or Debian package answers `400` with the reason, and a Debian package for an architecture the repository does not serve names both architectures.
  ([@aydasraf](https://github.com/aydasraf))
- **Conan, conda and Hex clients work end to end.** `conan upload` works on repositories served on the main port, with upload URLs signed for the requesting user. `anaconda upload` and conda `/t/<token>/` channels work with the real clients, and conda downloads accept the `Authorization: token` header. `mix hex.publish` reports success, and publishing an existing Hex version without `--replace` answers `422`.
  ([@aydasraf](https://github.com/aydasraf))
- **npm, PyPI, Maven and Go client details.** `npm logout` answers the same `404 not_implemented` on every npm repository, and single-version unpublish checks the packument revision on every step. A PyPI re-upload with different content answers `400 File already exists` in the status line (so `twine upload --skip-existing` skips it), and `latest+html` index requests get the `v1+html` media type; the proxy root `/simple/` index answers `404 not_implemented` instead of `500`. Maven proxies answer the same `Content-Type` from upstream and from cache. Go `@v/list` stays in semver order and cannot be overwritten by an upload.
  ([@aydasraf](https://github.com/aydasraf))
- **Import, audit and settings details.** Imported artifacts are recorded under the same package name and version as a native publish; PyPI proxy access records carry the artifact size, and cache hits now write an `artifact_access` record too; a Composer stale-metadata background refresh logs under the triggering request's `trace.id`; bulkhead permit settings are validated together (`min <= initial <= max`); deleting an unknown user answers `404`; and `login_throttled` is logged when an attempt is first refused.
  ([@aydasraf](https://github.com/aydasraf))
- **Audit records carry their own request's correlation.** Records written on pooled worker threads always carry the originating request's `trace.id`, `client.ip`, user and package fields, instead of values left over from an earlier request on the same thread (seen on php-proxy metadata listings and pypi-proxy cache misses).
  ([@aydasraf](https://github.com/aydasraf))
- **Search reindex does real work.** `POST /api/v1/search/reindex` now removes index rows of deleted repositories and rebuilds file-system repositories from storage, dropping rows for files that are gone; a concurrent request answers `409`, and the new `GET /api/v1/search/reindex` reports progress. The backfill CLI jar is now `pantera-backfill-<version>-cli.jar`.
  ([@aydasraf](https://github.com/aydasraf))
- **Negative-cache and PyPI metadata staleness across nodes.** Uploading an artifact on one node now clears matching negative-cache entries another node wrote to Valkey instead of leaving the 404 until its TTL, and a refreshed PyPI simple index now invalidates the project's cooldown-filtered metadata so newly visible versions appear right away.
  ([@aydasraf](https://github.com/aydasraf))

- **Renaming a repository onto a name that already exists is refused with `409`**, and the rename now completes on the server before the API responds.
  ([@aydasraf](https://github.com/aydasraf))
- **Saving a storage alias without re-entering its masked secret keeps the stored credential.** Editing an alias (global or per-repository) from the UI no longer overwrites the backend credential with the mask placeholder.
  ([@aydasraf](https://github.com/aydasraf))
- **Group repositories stream large artifacts straight through instead of buffering them in memory.** A group used to read a whole response into memory before sending it, causing high memory use and gateway timeouts (`502`) when pulling large artifacts — most visibly multi-hundred-megabyte Docker layers through a `docker-group`. Group responses are now relayed to the client as they arrive; concurrent pulls of the same artifact are still de-duplicated at the proxy layer, and cached files are renamed atomically so a concurrent reader never observes a half-written file.
  ([@aydasraf](https://github.com/aydasraf))
- **Large upstream artifacts no longer time out mid-download.** The connection-acquire timeout (default 120 s) was applied as a *total* request deadline, so any upstream fetch that took longer than it was aborted mid-stream — a multi-hundred-megabyte Docker layer pulled through a proxy or group would stall and fail partway (`Total timeout … elapsed`). It now bounds only connection acquisition; once a connection is established the body streams for as long as it keeps making progress, and a genuinely stalled stream is still aborted by the idle timeout.
  ([@aydasraf](https://github.com/aydasraf))

### 🔒 Security

- **Hardening across authentication, authorization, input validation, request-egress, resource limits, and output encoding**, addressing issues raised in an external review. Each fix ships with a regression test. Deployments should upgrade; details are withheld pending broad adoption.
  ([@aydasraf](https://github.com/aydasraf))
- **Search statistics are scoped to the caller.** `GET /api/v1/search/stats` counts only the artifacts in repositories the caller may read (an admin or wildcard-read caller still sees the global total), matching the scoping already applied to search results.
  ([@aydasraf](https://github.com/aydasraf))
- **Repository storage paths cannot overlap.** Creating or moving an `fs`/`vertx-file` repository whose path nests inside — or contains — another repository's storage path is refused; repositories sharing the same approved root (namespaced by name) and sibling directories are unaffected.
  ([@aydasraf](https://github.com/aydasraf))
- **Password and token handling.** A self-service password change needs the real current password (a session token is no longer accepted in its place), and no longer needs the `change_password` grant. Tokens carry a millisecond issue time, so a session issued just before a password change or revoke is rejected while the re-login right after it works. Revocations survive restarts and rolling upgrades: nodes reload them from Valkey and the database at startup and peers keep each for its full lifetime.
  ([@aydasraf](https://github.com/aydasraf))
- **User management has a privilege ceiling.** A caller without `all_permission` can no longer reset, edit, strip the roles of, or change the identity provider of an administrator or of a user holding roles the caller lacks; `sso_subject` and `auth_provider` are ignored in request bodies. A weak password on update gets `400` before anything is written, conflicting `pass`/`password` values are refused, and a reset applies in one transaction.
  ([@aydasraf](https://github.com/aydasraf))
- **Login throttling holds against spoofed addresses.** Behind a trusted proxy the limit keys on the address the nearest proxy recorded (the last `X-Forwarded-For` entry, or `X-Real-IP` only without one), never on a client-supplied value. It is shared by all API workers on a node, counted before the credential check, capped per username across addresses, and `Retry-After` gives the remaining window.
  ([@aydasraf](https://github.com/aydasraf))
- **Credentials stay out of logs and client-set identity headers are ignored.** A scheme-less `Authorization` header (hex, gem and conda clients) gets `401` instead of `500` and is no longer written to the error log; the anaconda upload token is masked. A client-sent `pantera_login` or internal `X-Pantera-Internal` header is dropped, so only the authenticated user reaches repository handlers. Import audit records name the authenticated caller, including imports without an artifact name.
  ([@aydasraf](https://github.com/aydasraf))
- **Tighter per-format access checks.** Conan upload URLs are signed for one repository, expire after an hour and need write permission; the `anaconda upload` staging URL is short-lived, bound to one package, needs WRITE and is single-use (cluster-wide with Valkey); the service index of a private NuGet repository requires credentials; removing an RPM package requires the delete permission. The npm login endpoint issues only a policy-bounded API token, never echoes credentials as a token, and caps its body at 64 KiB.
  ([@aydasraf](https://github.com/aydasraf))
- **Outbound egress policy closes remaining gaps.** IPv6 and Alibaba Cloud metadata addresses and trailing-dot metadata hostnames are always refused, and `egress_allow_hosts` can no longer exempt metadata or link-local addresses; strict mode also covers `fc00::/7` and `100.64.0.0/10`. Behind an outbound HTTP proxy the policy checks the real target and every redirect hop, and Composer dist URLs follow the admin-configured policy. An upstream's credentials are sent only to the upstream's exact host or a host listed in `PANTERA_UPSTREAM_CREDENTIAL_ALLOW_HOSTS`; a sibling subdomain on a shared registry domain must be listed explicitly.
  ([@aydasraf](https://github.com/aydasraf))
- **php-group dependency confusion prevented.** A php-group no longer looks up package names owned by a local member on its proxy members, so an upstream cannot inject `dev-*` versions into a private package and private names are not sent upstream.
  ([@aydasraf](https://github.com/aydasraf))
- **Composer archive integrity.** Uploaded archives are listed with `dist.shasum`, so Composer detects a dist that changed after locking, and the re-upload comparison streams both archives with bounded work so a highly compressible archive cannot exhaust server memory.
  ([@aydasraf](https://github.com/aydasraf))
- **Credentials in request URLs are masked in logs.** The token in `npm logout`'s `/-/user/token/<token>`, conda `/t/<token>/` segments, `user:password@` userinfo and JWTs, including fragments of a token a client split across path segments, are masked in URL fields, messages and other logged string fields.
  ([@aydasraf](https://github.com/aydasraf))

## Version 2.2.8

### 🌟 New features

- **`client_base_scheme` controls the scheme in emitted URLs** — a new admin setting (`auto` / `http` / `https`, DB-backed and hot-reloaded like its siblings, env fallback `PANTERA_CLIENT_BASE_SCHEME`, admin UI card). `auto` keeps today's behaviour of deriving from `X-Forwarded-Proto`. That derivation cannot work behind a TLS-terminating **layer-4** load balancer — an AWS NLB with a TLS listener forwarding to a TCP target group gives Pantera neither a TLS connection of its own nor a forwarded-proto header, so every emitted link said `http` with no way to correct it short of pinning `client_base_url`, which also fixes the host. Setting this to `https` fixes the scheme while the host keeps deriving per request, so several client-facing DNS names each keep their own URLs. `ClientBaseUrl` now also logs a warning (once per cause) when it falls back on the scheme or the host, instead of degrading silently.
  ([@aydasraf](https://github.com/aydasraf))

### 🔧 Bug fixes

- **Client-facing URLs are correct for HTTP/2 clients** — HTTP/2 forbids a `Host` header and carries the authority in the `:authority` pseudo-header, which Vert.x keeps out of the request's header map. Every base-URL derivation reads `Host`, so an h2 request looked hostless and fell through to a literal `localhost`, publishing unreachable `http://localhost/...` links in package metadata — including on correctly configured, allowlisted hostnames, since the host allowlist was never reached. Only clients that negotiated h2 were affected, which is what made it look intermittent. The authority is now restored as a `Host` header at the edge, so every slice behaves the same on both protocols.
  ([@aydasraf](https://github.com/aydasraf))

- **Browsing from a search result lands on the artifact's real directory for every remaining format** — 2.2.5 gave search results a `path_prefix` (the writer's real storage key) and taught the UI to prefer it, but only the proxy cache-write paths and three local formats (gem, hex, conda) ever recorded one. Every other upload path passed `null`, so the field was absent and the UI fell back to guessing from the display name. For generic-file repositories that name is the storage path with every separator flattened to a dot — unreversible, since filenames and versions contain dots of their own — leaving no directory to browse to and sending every result to the repository root. All fifteen upload paths now record the key (maven, npm, pypi, go, composer, debian, docker, helm, nuget, rpm, generic files, conan, the docker proxy cache and both importer paths), and the UI consults it for file, docker and helm/debian/rpm results instead of guessing. Rows indexed earlier keep the old fallback until re-indexed.
  ([@aydasraf](https://github.com/aydasraf))
- **`pantera-backfill` records the real storage key for generic-file, helm, debian and docker repositories** — `FileScanner` flattened the on-disk path into the dotted display name and discarded the original, so no amount of re-indexing could repair an affected row; the helm and debian scanners recorded nothing at all. All three now record it (helm from the index entry's `urls`, resolving the per-chart layout and falling back to the flat one; debian from the stanza's `Filename:` pool path; docker from the tag's manifest link, which carries the `docker/registry/v2` layout prefix that no amount of guessing from an image name can reconstruct). Docker keys are additionally resolved through the registry rather than built from the request's own image name: a path-hosted repository strips its name prefix before touching storage, so `docker_local/auto1/hello` on the wire is `auto1/hello` on disk, and a key built from the request pointed at a directory that does not exist, and each records a key only when it resolves to a file that is actually present — a fabricated path browses to nothing, which is the bug being fixed. This is what makes existing rows recoverable: re-run the backfill and their browse links resolve. The upsert is a `COALESCE`, so a re-run never clears a key another writer recorded.
  ([@aydasraf](https://github.com/aydasraf))

## Version 2.2.7

### ⚡ Performance

- **Filtered-metadata envelopes are gzip-compressed in Valkey, and the L2 read no longer gives up after 100 ms** — a multi-megabyte envelope (a full npm packument runs to tens of MB) could never arrive inside the old timeout, so every serve paid the full stall, discarded the in-flight transfer, re-ran the filter and re-wrote the value. Compression (5–10x on packument JSON) plus a 500 ms ceiling makes those reads complete; a read breaker skips L2 for 10 s after three consecutive failures so a degraded Valkey never adds latency to every metadata serve. Pre-existing uncompressed entries remain readable.
  ([@aydasraf](https://github.com/aydasraf))

### 🔒 Security

- **Error responses no longer disclose exception detail** — any request that failed server-side answered with the rendered throwable in the response body, disclosing internal class names, package layout and absolute filesystem paths to the client. The same held, in smaller form, for ten slice-level error paths that appended the exception message (routinely an absolute path) to their 500 body — artifact serving, directory browsing, maven group metadata, hexpm upload, npm auth config and the proxy bulkhead fallback. Every error body now names only the operation that failed; the detail goes to the ERROR log. Two npm auth paths and the hexpm upload path were not logging their failure at all, so that detail was previously lost entirely once removed from the body — they now log it.
  ([@aydasraf](https://github.com/aydasraf))

### 🔧 Bug fixes

- **A failed request is now visible in the access log** — the access record for a request that ended in an unhandled server-side error carried no `http.response.status_code`, so it never matched a 5xx query and was emitted below ERROR. Every dashboard and alert counting server errors from the access log therefore read zero during an outage. The record now carries status 500 and `event.outcome: failure`.
  ([@aydasraf](https://github.com/aydasraf))

- **An npm install-v1 (abbreviated) metadata request can no longer be answered with the full packument, or vice versa** — both body shapes of a package shared one filtered-envelope cache key, so whichever was filtered first was served to both kinds of request for the envelope's TTL. Envelope keys now carry a variant segment (`full` / `abbreviated`), and block-state changes invalidate every variant of the package.
  ([@aydasraf](https://github.com/aydasraf))

- **Proxy metadata no longer serves a stale cooldown-filtered listing after the underlying metadata refreshes** — invalidating the shared filtered-metadata envelope by package name only deleted Valkey (L2) entries whose in-memory (L1) twin was still present, so after a background refresh pulled a changed npm packument the pre-refresh version list kept being served out of Valkey for up to the full L2 TTL (and in L2-only mode the invalidation did nothing at all). The L2 sweep now runs independently of L1 via cursor-based SCAN, and every dropped key is broadcast to peer instances over the existing `cooldown-envelope` pub/sub channel. The same fix applies to the upload path used by all format adapters, so publishing to a local repository reliably drops group/proxy envelopes again.
  ([@aydasraf](https://github.com/aydasraf))
- **Maven proxies now drop the cooldown-filtered envelope when upstream `maven-metadata.xml` changes** — the metadata cache fires a refreshed-content hook on every 200 that replaces cached bytes (never on a 304), invalidating the package's filtered envelope and materialised filtered outputs. Previously nothing on the maven proxy path invalidated envelopes after a refresh, so a new upstream version could stay hidden behind the previously cached filtered listing until its TTL expired.
  ([@aydasraf](https://github.com/aydasraf))
- **An upstream 404 during an npm background metadata refresh is no longer treated as "not modified"** — it previously bumped the refresh timestamp, silently re-arming the metadata TTL on stale content with no log trace. The 404 now keeps the cached packument (fail-open), leaves the timestamp untouched so the next request retries, and is logged.
  ([@aydasraf](https://github.com/aydasraf))
- **A hung background metadata refresh can no longer permanently block refreshes for its package** — the npm and pypi proxies deduplicate in-flight refreshes with a guard that treats entries older than ten minutes as abandoned and lets the next request take over; previously a refresh that never reached a terminal event pinned its package until restart.
  ([@aydasraf](https://github.com/aydasraf))
- **Background metadata refreshes are visible in logs** — npm logs each refresh outcome (`content_changed`, `not_modified`, `full_refetch`) and pypi logs replaced indexes and non-success upstream statuses (previously swallowed silently); envelope invalidations log their L1 and L2 outcomes. The whole stale-while-revalidate pipeline was previously DEBUG-only or unlogged, which is what made stale-metadata incidents undiagnosable from the log stream.
  ([@aydasraf](https://github.com/aydasraf))

## Version 2.2.6

### 🌟 New features

- **`url:` is now optional for hosted (`npm`) repositories** — the client-facing base for `dist.tarball` and for the `.npmrc` the `/.auth` endpoint emits is resolved per request (the base stamped for the repository the client addressed, else the canonical `client_base_url` setting, else the request's own origin), so one hosted repository can serve several hostnames and hand each client links under the name it used. A configured `url:` still wins and still pins every client to that host.
  ([@aydasraf](https://github.com/aydasraf))
- **The repository form exposes the client-facing base URL** — `repo.url` is now editable in the admin UI (its own "Client-Facing Base URL" card, deliberately separate from a proxy's upstream `remotes`), and clearing the field removes the key.
  ([@aydasraf](https://github.com/aydasraf))
- **`scripts/audit-repo-base-urls.sh` finds repositories pinned to a stale host** — reports every configured `url:` (optionally filtered by hostname), refuses to touch the types whose adapters still require one (`helm`, `php`, `nuget`, `conda`), and with `--apply` clears the clearable keys after writing a revert script. Useful after importing configs from another registry, where the old base URL comes across verbatim.
  ([@aydasraf](https://github.com/aydasraf))

### 🔧 Bug fixes

- **Log4j2 artifacts are all on one version again (2.25.5).** The tree had drifted to `log4j-api` 2.25.3 + `log4j-core` 2.25.4 + `log4j-slf4j2-impl` 2.25.3 (and 2.24.3 for two of the three in `pantera-backfill`). Log4j2 does not support mixing its own artifact versions, and the API/core pairing is exactly where that surfaces as a runtime `NoSuchMethodError` rather than a build failure.
  ([@aydasraf](https://github.com/aydasraf))
- **Saving a repository from the admin UI no longer deletes config keys the form does not show** — repository configs are stored as one JSONB document that `PUT` replaces wholesale, and the form rebuilt that document from the handful of fields it models, so opening a repository and saving it (without editing anything) silently dropped `url`, `path` and the `deb`/`rpm` `settings` block. Unmodelled keys are now round-tripped verbatim, and a storage-less group repository no longer gains an invented `storage` block.
  ([@aydasraf](https://github.com/aydasraf))

### 🔒 Security

- **`brace-expansion` updated to 5.0.9 / 2.1.4 (UI build dependency), clearing three high-severity denial-of-service advisories** — `GHSA-3jxr-9vmj-r5cp`, `GHSA-mh99-v99m-4gvg`, `GHSA-rgw5-rvv9-x895`. `npm audit` on `pantera-ui` goes from one high finding to zero. Build-time only; it is not part of any shipped artifact.
  ([@dependabot](https://github.com/dependabot))
- **Routine dependency updates**, none of which address an advisory in the version they replace: `axios` 1.18.0, `postcss` 8.5.26, `nanoid` 3.3.18 (UI), PostgreSQL JDBC driver 42.7.12, Log4j2 2.25.5.
  ([@dependabot](https://github.com/dependabot))

## Version 2.2.5

### ⚠️ Breaking changes

- **npm version and dist-tag removal now require the `delete` permission instead of `write`** — grant `delete` to any role that needs to run `npm unpublish <pkg>@<version>` or `npm dist-tag rm`.
  ([@aydasraf](https://github.com/aydasraf))
- **`npm unpublish --force` (whole-package removal) now requires a current packument `_rev`** — a mismatched revision is rejected with `409`, a missing or literal `undefined` value with `428`, and an unknown package with `404`. The npm CLI satisfies this automatically by reading the packument first; hand-rolled requests must read `_rev` and send it too.
  ([@aydasraf](https://github.com/aydasraf))
- **`npm profile set` now requires the `write` permission instead of `read`.**
  ([@aydasraf](https://github.com/aydasraf))

### 🌟 New features

- **npm local repositories sign published packages** (ECDSA, served at `/-/npm/v1/keys`), store `--provenance` attestations (`/-/npm/v1/attestations/<spec>`), and support `npm profile` and single-version fetches. *(Correction: this entry originally also claimed `npm token` support — `npm token` is not supported; see the npm user guide.)*
  ([@aydasraf](https://github.com/aydasraf))
- **Forwarded-header trust is now a DB-backed, hot-reloadable admin setting** — `trust_forwarded_headers` (`GET`/`PUT /api/v1/admin/client-base-url-settings`, admin UI Settings page card) replaces the old env-only `PANTERA_TRUST_FORWARDED_HEADERS` flag, which is now only the fallback tier; a change applies to the very next request on the node that received it, no restart required.
  ([@aydasraf](https://github.com/aydasraf))
- **npm proxy misses caused by a non-`404` upstream response now name the real status in an `X-Pantera-Upstream-Status` response header** — the response itself stays `404` so multi-remote races and group walks still fall through correctly, but a legally blocked package (upstream `451`) or a throttled one is now distinguishable from one that genuinely doesn't exist.
  ([@aydasraf](https://github.com/aydasraf))
- **A canonical `client_base_url` admin setting supersedes Host-based URL derivation entirely** — once set, it enforces the origin for every repository without its own `url:`, structurally ignoring `Host`/`X-Forwarded-*` rather than just filtering them, and fixes a shipped-nginx `$host` port-stripping bug that broke `COREPACK_NPM_REGISTRY` through the sample dev proxy; a repository's own `url:` still wins, and leaving it unset keeps today's derivation unchanged.
  ([@aydasraf](https://github.com/aydasraf))

### 🔧 Bug fixes

- **npm cooldown no longer hides an unblocked version behind a stale `304`** — the packument `ETag` is computed from the filtered bytes served, not the raw upstream hash.
  ([@aydasraf](https://github.com/aydasraf))
- **npm `dist-tag`, `deprecate`, and single-version `unpublish` work** for published packages (dist-tags persist in a durable sidecar; unpublish removes the version).
  ([@aydasraf](https://github.com/aydasraf))
- **`npm search` returns real results** — `/-/v1/search` queries the shared artifact index instead of an always-empty in-memory one, and npm-proxy repositories forward search/dist-tag lookups upstream instead of `404`ing them.
  ([@aydasraf](https://github.com/aydasraf))
- **npm `ping`, `GET /npm`, `HEAD`, and proxied `search`/`dist-tag ls` work, and `npm audit` is honest** (real zero-vuln / empty bulk-advisory response).
  ([@aydasraf](https://github.com/aydasraf))
- **npm proxy conditional refresh works and cooldown-filtered metadata stays coherent** — the ETag round-trips, a changed refresh invalidates the filtered envelope, and prerelease tarballs key correctly.
  ([@aydasraf](https://github.com/aydasraf))
- **corepack works against npm proxy and group repositories** — `GET /<pkg>/<version>` (and `/<pkg>/<tag>`, including `/latest`) now returns a full version manifest instead of a `{name, modified}` stub that `200`d with no `dist`, which crashed corepack's `dist.tarball` destructuring.
  ([@aydasraf](https://github.com/aydasraf))
- **npm tarball URLs are rooted at the repository the client addressed** — a group repository no longer hands out its winning member's URLs, so corepack and other clients that reject responses from an unexpected registry now work through npm groups and proxies.
  ([@aydasraf](https://github.com/aydasraf))
- **An npm proxy repository with no configured `url:` no longer throws on its first request** — repository construction read the throwing config accessor even though the client-facing base is optional there and derives from the request when unset.
  ([@aydasraf](https://github.com/aydasraf))
- **`GET /<pkg>/latest` on an npm proxy no longer returns raw upstream tarball URLs** — the manifest is rewritten to point back at Pantera, so the download goes through Pantera's cache and audit trail instead of bypassing it (and works in air-gapped deployments).
  ([@aydasraf](https://github.com/aydasraf))
- **npm scoped-package packuments (`GET /@scope/pkg`) no longer `404` on local repositories** — the single-version route regex ambiguously matched a bare scoped package name as package+version; routing now mirrors the parser's own disambiguation, so `/@scope/pkg` serves the packument and `/@scope/pkg/<version>` still serves the version manifest.
  ([@aydasraf](https://github.com/aydasraf))
- **`HEAD` on an npm proxy/group tarball no longer poisons the shared negative cache for every subsequent `GET`** — the tarball route now accepts `HEAD`, and a probe response can never write a negative-cache entry, closing a path where any HTTP proxy, scanner, or client issuing a routine existence check durably broke that exact artifact for every other client.
  ([@aydasraf](https://github.com/aydasraf))
- **`npm ping` and the registry-root endpoint now work on npm proxy and group repositories, not just local** — both answer directly from Pantera without an upstream round-trip; the registry-root route previously matched only the coincidence of a repository literally named `npm`.
  ([@aydasraf](https://github.com/aydasraf))
- **npm proxy/group `404`s for an unresolved package version carry an honest JSON body** (`{"error":"version not found: ...","package":"..."}`) instead of an empty one, matching local repositories.
  ([@aydasraf](https://github.com/aydasraf))
- **npm packuments now carry a deterministic `_rev`**, so `npm unpublish --force` validates the caller's revision instead of accepting any value (see Breaking changes above).
  ([@aydasraf](https://github.com/aydasraf))
- **Unimplemented npm endpoints (currently `npm token`, `npm hook`, `npm team`, `npm org` writes) answer a fast `404` with `X-Pantera-Reason: not_implemented`** instead of a `5xx` that npm clients retried for roughly 70 seconds — npm's retry logic only backs off on `4xx`, so even a semantically-correct `501` would have been retried just as long.
  ([@aydasraf](https://github.com/aydasraf))
- **A `HEAD` probe against any group repository can no longer poison the negative cache for every subsequent `GET`** — `GroupResolver`, the shared resolution path for every group type (Maven, npm, PyPI, Docker, Composer, Go, Gem, generic files), wrote a negative-cache entry off a member's `404` regardless of request method; only a `GET`'s `404` is now trusted, closing the same class of bug already fixed for the npm proxy above.
  ([@aydasraf](https://github.com/aydasraf))
- **Proxy repositories no longer stall for 60 seconds on an upstream status Pantera didn't recognise** (`410`, `422`, `428`, `451`, `507`) before failing with a `502` — such responses now resolve immediately. This affected every proxy format, not just npm; `451` in particular is what npmjs.org returns for a legally blocked package, so a single blocked transitive dependency could previously stall an entire install.
  ([@aydasraf](https://github.com/aydasraf))
- **`PANTERA_UPSTREAM_BREAKER_*` env vars are no longer silently shadowed by the migration that seeds their defaults, and are honoured on DB-less boots too** — V136 unconditionally wrote `upstream_breaker_*` rows into `auth_settings`, so the DB row was always present and an operator's env vars were ignored from the moment they upgraded; a follow-up migration removes only the rows still holding their untouched default (an admin's own customised value is left alone), and `UpstreamBreakerSettingsLoader` now installs unconditionally at boot like every other DB→env→default settings loader.
  ([@aydasraf](https://github.com/aydasraf))
- **`PANTERA_CIRCUIT_BREAKER_*` env vars (the group-member breaker) are no longer silently shadowed by the migration that seeds their defaults, and are honoured on DB-less boots too** — the same V136 bug, but for V122's `circuit_breaker_*` rows: a follow-up migration removes only the rows still holding their untouched default, and `CircuitBreakerSettingsLoader` now installs unconditionally at boot instead of only when a shared `DataSource` is configured.
  ([@aydasraf](https://github.com/aydasraf))
- **Clicking "Browse" from a search result no longer lands in a non-existent directory** — the UI guessed that dots in a flat artifact name were directory separators, so a version like `1.0.0-SNAPSHOT` was split into fake nested folders; it now trusts the artifact's real stored path instead of guessing.
  ([@aydasraf](https://github.com/aydasraf))
- **Browsing from a search result works for Helm, Debian and RPM repositories too** — those types fell through to a branch that emitted a relative parent directory (`charts` instead of `/charts`), so the browse link resolved against the wrong base.
  ([@aydasraf](https://github.com/aydasraf))
- **Browsing from a search result now works for Conan, Gem, Hex and Conda** — Conan browsed to the artifact's own file instead of its parent directory; Gem/Hex storage is flat and Conda's indexed name is a synthetic composite, so none of the three had a real directory to browse to at all. Search now exposes the writer's real storage key when one was recorded, and the UI browses to its parent instead of guessing; Conan and newly-uploaded Gem/Hex/Conda artifacts are fixed immediately, existing Gem/Hex/Conda rows pick it up once `pantera-backfill` is re-run against their storage.
  ([@aydasraf](https://github.com/aydasraf))
- **Browsing from a search result lands on the artifact's version directory for Maven and Gradle again** — every Maven and Gradle result browsed to the repository root instead, because the indexed name is a dotted GAV coordinate (`com.fasterxml.jackson.core.jackson-databind`) rather than a storage path, so taking its parent directory yielded nothing. The real stored key is used when the writer recorded one — the only source that is correct when the artifactId itself contains dots — and hosted repositories, which record none by design, expand the coordinate and append the version as its own segment.
  ([@aydasraf](https://github.com/aydasraf))

### 🔒 Security

- **npm registry keys and user/token records are never served over HTTP** — a reserved-key guard `404`s `.registry-keys.json`, `_users/`, and `_tokens/` ahead of any content route, so the registry's ECDSA signing key and user/token records can't be fetched.
  ([@aydasraf](https://github.com/aydasraf))
- **Internal client-base headers can no longer be spoofed by a client** — `X-Pantera-Client-Base` and `X-Original-Path` are stripped from inbound requests at the edge, and `X-Forwarded-Proto`/`-Host`/`-Prefix` are honoured only when explicitly enabled via the `trust_forwarded_headers` setting (default `false` — see the New features entry above), closing a path where a crafted request could make Pantera emit and cache tarball URLs pointing at an attacker-controlled host.
  ([@aydasraf](https://github.com/aydasraf))
- **A new `client_base_host_allowlist` admin setting closes the remaining `Host`-header path to the same class of attack** — even with forwarded headers untrusted, a raw client-supplied `Host` was still used verbatim to build cached absolute URLs (e.g. `curl -H 'Host: evil.tld' <repo>/pnpm` poisoning `dist.tarball`); a configured allowlist now rejects a non-matching `Host` exactly like an absent one. Empty/unset stays permissive by design (an existing deployment must not suddenly reject every `Host` on upgrade) and logs a startup `WARN`.
  ([@aydasraf](https://github.com/aydasraf))

## Version 2.2.4

### 🔧 Bug fixes

- **Maven/Gradle proxy repositories no longer return `502` for directory listings and version-range coordinates.** On the uncacheable-path fetch (`fetchDirect` — taken for directory-style requests with a trailing `/` and Gradle/Ivy dynamic version ranges such as `…/[,7.2084)/…jar`), an upstream `404` subscribed the single-subscriber upstream response body **twice** — once to seed the negative cache, once to build the `404` — throwing `IllegalStateException: JettyContentSourcePublisher is single-subscriber`. The error funnel collapsed that into a `503`, which the group/race layer surfaced to clients as `502`. The body is now drained **once** (mirroring the cache-first `handle404` path): the negative cache is seeded and the `404` returned from a single subscription. This was the single largest source of proxy `502`s in production (present since 2.2.0).
  ([@aydasraf](https://github.com/aydasraf))
- **PyPI and npm proxies no longer emit spurious `404`s / errors when a cached entry is evicted mid-read.** An entry present at the `exists()` check could be evicted (DiskCache LRU / rollback) before the value/metadata read, throwing `ValueNotFoundException` (wrapping `IOException` → `NoSuchFileException`). Three fixes: the shared read-through cache's TOCTOU recovery now walks the full cause chain and recognises this wrapped shape (it previously matched only a top-level or one-level `NoSuchFileException`, mislabelling a recovered race as a read failure); the PyPI simple-index path refetches from upstream on such a race instead of returning `404`; and the npm background package-indexer treats it as a benign skip at `DEBUG` rather than `ERROR` (the download had already been served to the client).
  ([@aydasraf](https://github.com/aydasraf))
- **Authentication-outcome logs are stable and groupable again.** The `Failed to authenticate user` / `Successfully authenticated user` messages embedded the auth filter-chain's `toString()` — including a per-instance object hashcode — directly in the `message` field, defeating log aggregation across a fleet. The message is now a fixed string; the provider detail remains available in the dedicated `event.provider` field.
  ([@aydasraf](https://github.com/aydasraf))
- **Access logs record `http.request.method` on every request.** The field was emitted only on the internal-error path, never on normal responses, so 4xx/5xx access lines (e.g. `405`s) could not be told apart by verb in Kibana. The method is now emitted for all access-log records.
  ([@aydasraf](https://github.com/aydasraf))

## Version 2.2.3

### 🔧 Bug fixes

- **Group repositories no longer serve stale `404`s for packages that exist.** A negative-cache entry recorded during a transient window could outlive the artifact becoming available, so `GET /npm_group/<pkg>` (and other group types) kept returning `404` for a package with versions already in the index until the entry was manually invalidated. Three causes are fixed: (1) package-level **metadata** requests (npm packument, `maven-metadata.xml`, PyPI simple index, Go `@latest`) — whose absence is inherently dynamic — are no longer hard-negative-cached, only immutable versioned coordinates are; (2) the **proxy fetch-and-store** path now invalidates the negative caches when an artifact lands in the index (previously only synchronous hosted publishes did, so proxy-ingested artifacts stayed shadowed by a stale `404`); and (3) an npm proxy that launders an upstream rate-limit (`403`/`429`) into a `404` for its multi-remote fall-through now marks that `404` non-authoritative so a fronting group does not cache it. The artifact-index negative tier is invalidated on the same path.
  ([@aydasraf](https://github.com/aydasraf))

## Version 2.2.2

### 🔧 Bug fixes

- **`docker login` (and every package manager) accepts API tokens as the Basic password again.** Registry and package-manager clients can only submit credentials via Basic auth, so API tokens arrive as the password — and the 2.2.0 authoritative-provider hardening rejected the token string against the account's password hash before any token-aware provider could validate it, locking token-based CI out of Docker, Maven, npm, and PyPI repositories. Token-shaped Basic passwords are now validated as JWTs first (bound to the claimed username, with full revocation/expiry checks) and fall back to the regular password check; the bare Docker `/v2/` ping accepts Bearer tokens consistently with all other registry endpoints; and the blocking credential check is kept off the Vert.x event loop.
  ([@aydasraf](https://github.com/aydasraf))
- **Cooldown is now exclusively enforced by proxy repositories — groups never run a redundant second filter.** The group-level cooldown metadata filter age-gated every version flowing through Maven/Gradle groups — including releases just published to the organisation's own hosted members, which became unresolvable through the group for the full cooldown window. An initial fix made the group-level filter winner-aware (skip hosted winners), but it still ran a second cooldown pass on proxy winners and recorded any block under the **group's own** repo identity rather than the winning member's — polluting the cooldown admin view with phantom group-level entries. Maven/Gradle groups no longer run cooldown themselves: each `-proxy` member already filters its own metadata and records blocks under its own identity; the group only relays the winning member's response verbatim.
  ([@aydasraf](https://github.com/aydasraf))
- **npm `dist-tags.latest` is no longer rewritten to a version the package author never promoted.** When the cooldown filter blocked fresh versions it recomputed `latest`, and two things went wrong: (a) a fixed keyword list (alpha, beta, rc, …) misclassified unknown prerelease qualifiers — e.g. nx's `23.1.0-pr.36127.e594f53` — as stable, and (b) the surviving pointer was chosen by publish date, so a lower-major backport released minutes after a higher stable (nx's `22.7.6` after `23.0.1`) could win `latest`. Now: an **unblocked upstream `latest` is preserved verbatim** — cooldown only re-points `latest` when its own target is blocked, and then to the highest surviving stable **at or below** it by the format's version comparator (never a newer major the author had not promoted, never a prerelease). Prerelease detection is format-aware — for npm, any dash-suffixed version is a prerelease per SemVer (build metadata `+…` alone is not); Maven keeps the keyword heuristic (dash suffixes are often classifiers like `-jre`/`-android`) and its `<release>` pointer is still recomputed from the filtered list.
  ([@aydasraf](https://github.com/aydasraf))
- **Malformed version-range paths no longer count as group-member failures.** A misconfigured Gradle dependency can request a Maven version range as a literal artifact path (e.g. `graphql-utils-[,7.2079-test-1).jar`); the range metacharacters `[ ] ( )` are never a valid coordinate, but the group walk forwarded them to members, which returned `502` on the unescaped brackets — and the walk then recorded that as a member failure, feeding the group-member circuit breaker on fabricated evidence and inflating all-members-unavailable `503`s. Such paths are now answered with `404` at the group entrypoint, before any member is queried or upstream contacted. Scoped to Maven/Gradle groups only — the same entrypoint is shared by every group type, and a `file`/PHP group upload can legitimately contain these characters (e.g. `backup[v2].zip`).
  ([@aydasraf](https://github.com/aydasraf))
- **Cooldown's `latest` recompute could still promote a newer major in a rare edge case.** When a package's designated `latest` was blocked and no earlier release on the same line survived (e.g. the first release on a new maintenance branch), the fallback fell through to the newest unblocked version overall — crossing into a major the author never promoted as `latest`. The ceiling is now absolute in every fallback tier: with nothing to fall back to at or below it, the pointer is left untouched (self-corrects once the block expires) rather than crossed.
  ([@aydasraf](https://github.com/aydasraf))
- **Consolidated Basic-auth's three duplicate thread pools into one, and fixed a token-validation-failure log losing its trace correlation.** `BasicAuthScheme`, `CombinedAuthScheme`, and `CombinedAuthzSlice` each maintained an independent unbounded thread pool for the identical blocking password-check workload. Separately, the warn log emitted when Basic-auth token validation errored ran on an async hop that bypassed this codebase's MDC-propagation convention, so its `trace.id`/`client.ip` could reflect an unrelated request rather than the one that actually failed; both now correctly correlate.
  ([@aydasraf](https://github.com/aydasraf))

### 🔒 Security

- **Cooldown request attribution is no longer read from thread-local MDC.** The metadata filter's per-version cooldown evaluation attributed the requesting user via `MDC.get("user.name")` on a shared pipeline worker thread, which could be stale or unbound and attribute the request to whichever user last used that thread. Attribution now flows from the request-captured owner threaded through the filter context. (The primary `artifact_publish`/`access`/`delete`/`resolution` audit records were already sourced from the request-captured owner and were unaffected — this hardens the secondary cooldown-request attribution.)
  ([@aydasraf](https://github.com/aydasraf))
- **php-proxy repositories now validate credentials.** Requests carrying an `Authorization` header bypassed the deny-by-default anonymous gate (which only challenges credential-less requests) into a chain that never authenticated them — any non-empty credentials could read through a php-proxy. The php-proxy chain now carries the same combined Basic/Bearer authorization wrapper as every other proxy type, with read-permission enforcement.
  ([@aydasraf](https://github.com/aydasraf))

## Version 2.2.1

### 🔧 Bug fixes

- **Directory-listing pages render styled again under the hardened security headers.** The 2.2.0 `Content-Security-Policy: default-src 'self'` blocked the browse pages' own inline CSS/JS, leaving listings unstyled with dead sort controls. Browse responses now declare a per-route CSP that allowlists exactly their inline style/script blocks by SHA-256 hash, and the sort controls bind their listeners CSP-compatibly instead of using inline `onclick` attributes.
  ([@aydasraf](https://github.com/aydasraf))

## Version 2.2.0

### ⚠️ Breaking changes
  
- **Sequential-only group resolution.** Members are tried in declared order; the first 2xx response wins, and remaining members are consulted only on 404. Parallel fanout has been removed — sequential is now the **only** mode (Nexus / JFrog style). The legacy `members_strategy` YAML key is silently ignored regardless of value (a one-time WARN per group is emitted at boot, naming the deprecated key, then the key is dropped from the effective config). Order `members:` lists with the most-likely-to-have-the-artifact entry first (typically hosted before proxy).
  ([@aydasraf](https://github.com/aydasraf))
- **No metadata union-merge across group members.** `maven-metadata.xml` and `packages.json` group lookups now return the first member's 200 response verbatim. Configs that need union semantics should split into multiple group repos.
  ([@aydasraf](https://github.com/aydasraf))
- **Speculative prefetch removed.** The dependency-prefetch subsystem and its admin surface are gone. The prefetch admin UI panel, the `GET /api/v1/repositories/{name}/prefetch/stats` REST endpoint, and every `prefetch.*` runtime setting are removed; a database migration drops any persisted prefetch settings rows.
  ([@aydasraf](https://github.com/aydasraf))

### 🌟 New features

- **DB-backed publish-date registry** replaces per-adapter cooldown inspectors. Built-in upstream sources cover Maven Central and Go modules (npm / PyPI / Packagist / RubyGems sources were dropped before final 2.2.0 — see Performance below — because their release dates are already inline in the upstream metadata).
  ([@aydasraf](https://github.com/aydasraf))
- **Outbound-traffic observability.** Per-upstream-host request counts, error counts, and the outbound/inbound amplification ratio are exported as Prometheus metrics. Recording rules and Grafana-compatible alert definitions ship under `pantera-main/docker-compose/prometheus/rules/`.
  ([@aydasraf](https://github.com/aydasraf))
- **Official Docker images on GHCR.** Releases publish multi-arch (`amd64` + `arm64`) images for both the backend (`ghcr.io/auto1-oss/pantera`) and the management UI (`ghcr.io/auto1-oss/pantera-ui`, nginx + static bundle); release artifacts (JAR, full distribution, UI bundle) ship with `SHA256SUMS` and build-provenance attestations.
  ([@aydasraf](https://github.com/aydasraf))
- **Observability pack for the perf surface.** Two new Grafana dashboards ship under `pantera-main/src/main/resources/grafana/` — one for the per-host upstream circuit breaker (state, trip counts, fast-fail rate, time-since-last-trip) and one for proxy-phase latency (stacked p99 by phase and repo, the canonical view for cold-bench debugging). Recording-rule alerts cover the 2.2.0 perf-pack (circuit-breaker-open, bulkhead overflow, sustained upstream 429s, low conditional-GET hit rate) with matching runbooks under `docs/runbooks/`.
  ([@aydasraf](https://github.com/aydasraf))
- **Per-repo anonymous-access controls.** A new `anonymous_read` / `anonymous_write` flag per repo decides whether unauthenticated requests get challenged. **Deny-by-default for every repo type** — admins explicitly opt in (e.g. `anonymous_read: true` on a public OSS-mirror proxy). Absent credentials return `401` with a `WWW-Authenticate: Basic realm="pantera"` header so every package manager prompts. The admin UI exposes both flags as checkboxes on the per-repo "Access" card, plus a bulk-update action on the admin repository-management view for rolling the policy across many repos at once (audit-logged with a shared `bulk_request_id`).
  ([@aydasraf](https://github.com/aydasraf))
- **Trace propagation completed across every async hop on the request path.** A single `trace.id` now connects an inbound request to its outbound HTTP calls, the Valkey pub/sub envelope (v2; v1 still parsed for rolling-deploy compatibility), Quartz job execution, and every internal `CompletableFuture` continuation. `transaction.id` is now a first-class MDC key. Audit-log entries inherit the originating request's `trace.id` so an artifact upload and its HTTP session join in Kibana with a single field.
  ([@aydasraf](https://github.com/aydasraf))
- **Structured artifact audit taxonomy.** Four consistent events — `artifact_publish`, `artifact_access`, `artifact_delete`, `artifact_resolution` — across all 15 format adapters, each carrying `client.ip` and `trace.id`. Cooldown-blocked requests are audited for the first time (`event.outcome=failure`, `event.reason=cooldown_active`), and artifact sizes log as plain integers.
  ([@aydasraf](https://github.com/aydasraf))
- **Both circuit breakers are admin-tunable at runtime.** The outbound HTTP breaker (per upstream `scheme://host:port`) joins the group-member breaker as a DB-backed setting: failure-rate threshold, minimum calls, window length, and backoff seed/cap are editable from the admin Settings page as two clearly separated sections, apply without restart, and fall back to `PANTERA_UPSTREAM_BREAKER_*` env vars or hardcoded defaults when unset.
  ([@aydasraf](https://github.com/aydasraf))
- **Grafana dashboards cover every exposed metric.** Bulkhead permits/overflows, upstream request/latency/429/rate-limit gates, cache operation latency/dedup/errors, storage executor pools, events queues, Jetty connection pool, group resolution latency, and cooldown evaluation latencies all gained panels; stale references to renamed metrics were fixed, and the circuit-breaker and proxy-phase dashboards are now provisioned into the local compose stack.
  ([@aydasraf](https://github.com/aydasraf))
- **Latency quantile panels render.** `PANTERA_METRICS_PERCENTILES_HISTOGRAM` now publishes curated SLO bucket ladders — 16 boundaries up to 30 s for control-plane timers, 18 up to 20 min for transfer timers whose durations include large-artifact body streaming — instead of Micrometer's ~70 auto buckets (~6× fewer series at equal dashboard value). The local compose stack enables the flag so every p95/p99 panel works out of the box.
  ([@aydasraf](https://github.com/aydasraf))
- **Admin UI: unified save bar on System Settings.** One sticky **Save changes (N)** bar replaces nine per-section save buttons; changed sections show as chips flagged hot-reload vs. restart-required, with one-click save-all and discard. The Cooldown admin view gains an in-page refresh that preserves filters and pagination.
  ([@aydasraf](https://github.com/aydasraf))

### ⚡ Performance

- **Maven and Gradle cooldown enforcement.** Cooldown rules now block fresh `.jar`/`.pom`/`.module` admissions and strip blocked versions from `maven-metadata.xml` responses, including rewrite of `<latest>` and `<release>`. SNAPSHOT artifacts are evaluated per-timestamp.
  ([@aydasraf](https://github.com/aydasraf))
- **Per-repo-name and per-repo-type cooldown overrides** (enable/disable + minimum_allowed_age) are honored everywhere with `per-repo-name → per-repo-type → global` precedence. Operator changes via the admin UI take effect for both admission decisions and metadata filtering.
  ([@aydasraf](https://github.com/aydasraf))
- **SNAPSHOT cooldown knob** — separate `snapshots:` block under `cooldown:` (global) and `cooldown.repo_names.<repo>` for setting a stricter (or laxer) cooldown for SNAPSHOT artifacts than for releases. Configurable from the admin Settings page (global) and RepoEditView (per repository), permission-gated on `api_cooldown_permissions:write`.
  ([@aydasraf](https://github.com/aydasraf))
- **Cooldown filter no longer fires per-version upstream HEAD calls.** Inline release dates are read from the upstream metadata response directly; ecosystems without inline dates (Maven/Gradle) fall back to the cached publish-date registry. The 1.7s per-version upstream timeout that `npm install` fan-outs used to multiply is gone.
  ([@aydasraf](https://github.com/aydasraf))
- **Removed unused publish-date HTTP sources** for npm/PyPI/Composer/Gem. Their release dates are already inline in the upstream metadata response. Go and Maven head-fallback sources are kept.
  ([@aydasraf](https://github.com/aydasraf))
- **Filtered metadata response carries Pantera-computed `ETag` and `Last-Modified`**; upstream validators no longer leak through the transform. Inbound `If-None-Match` matching the computed ETag returns 304.
  ([@aydasraf](https://github.com/aydasraf))
- **Cooldown configuration is fully DB-driven.** The legacy per-repo YAML `cache.cooldown.enabled` key is no longer consulted; `cooldown.enabled`, `cooldown.repo_types.<type>`, and `cooldown.repo_names.<repo>` from the admin UI / DB are the single source of truth.
  ([@aydasraf](https://github.com/aydasraf))
- **`CachedNpmProxySlice`** no longer emits body-less 200 responses on the tarball metadata-cache hit path.
  ([@aydasraf](https://github.com/aydasraf))
- **Outbound HTTP/1.1 with a keep-alive connection pool (the Nexus / JFrog Artifactory pattern).** The v2.2.0 perf-pack briefly defaulted the upstream client to HTTP/2; during the release stabilisation pass we hit Jetty issue [#12776](https://github.com/jetty/jetty.project/issues/12776) (ByteBufferPool corruption on stream cancel), which manifested as `EOFException: Stream has been reset` bursts against `proxy.golang.org` under multi-module `go get`. 2.2.0 final ships outbound HTTP/1.1 only — every artifact registry Pantera proxies accepts HTTP/1.1 with keep-alive, so HTTP/2 is unnecessary and actively unsafe for this workload. The per-destination keep-alive pool size is sourced from `meta.http_client.max_connections_per_destination` in `pantera.yml`; there is no runtime protocol selector.
  ([@aydasraf](https://github.com/aydasraf))
- **Response-body streaming refactor: eager pre-drain + bounded staging buffer.** `JettyClientSlice` now bridges Jetty's `Content.Source` to Reactive Streams through `JettyContentSourcePublisher`, replacing the old `UnicastProcessor + StreamingDemander` pattern. The bridge pre-drains chunks on the Jetty I/O thread, copies each into a heap `ByteBuffer`, and releases the pooled buffer back to the `ArrayByteBufferPool` immediately — that is what lets HTTP/1.1 keep-alive reclaim connections even when downstream never reads the body. The staging queue caps at 64 chunks; subscribers consume from staging first, then pull further chunks from the source. The previous `UnicastProcessor` had an unbounded internal queue (no end-to-end backpressure) and the per-chunk heap copy through `StreamingDemander` was the single hottest allocation site under load.
  ([@aydasraf](https://github.com/aydasraf))
- **Adaptive per-repo bulkhead.** The fixed-permits bulkhead has been replaced by a controller that grows or shrinks the per-repo permit count from observed p99 latency. Defaults: `initial_permits=40`, `min_permits=5`, `max_permits=100`, `target_p99_ms=500`, `window_seconds=5`, `ramp_up_step=+4`, `ramp_down_factor=×0.5`, master switch `adaptive=true` (burst-friendly defaults via `V135`; manual admin overrides preserved). Every parameter is a DB-backed runtime setting editable from the admin Settings UI — no restart needed, and every edit is written to `audit_log` with old + new values. `pantera_bulkhead_permits_current` joins the existing `_overflow_total` counter for steady-state observability.
  ([@aydasraf](https://github.com/aydasraf))
- **Production-tuned cache profile for 1000 req/s + 5 M artifacts.** A new `pantera-main/docker-compose/pantera/pantera-performance-tuned.yaml` ships alongside the default `pantera.yml`, sized for the `cache.r6g.large` Valkey + 15 vCPU / 20 GiB JVM reference deployment: 500 K `cooldown-metadata` L2, 3 M `repo-negative` L2, 5 M `artifact-index-positive` L2 (full-catalog coverage), HikariCP pool 80/20, `http_client.max_requests_queued_per_destination=4096`, and 60 s idle timeout. `pantera.yml` itself was re-shaped to the new key vocabulary (`repo-negative`, `cooldown-metadata`, `artifact-index-*`, `policy-*`, `filters`) so a fresh deploy picks up the consolidated names; the legacy `negative` / `cooldown` keys still parse for in-place upgrades.
  ([@aydasraf](https://github.com/aydasraf))
- **Per-host outbound rate limit and 429 back-off.** A token-bucket governor caps the rate at which Pantera issues upstream requests. Defaults are conservative (Maven Central 20 req/s, npm public registry 30 req/s) and configurable per host. On an upstream 429 or 503-with-`Retry-After`, Pantera holds back outbound traffic for that host until the deadline passes and propagates the same `Retry-After` to the calling client.
  ([@aydasraf](https://github.com/aydasraf))
- **Per-upstream circuit breaker + per-repo bulkhead.** Every upstream (keyed `scheme://host:port`) has a state-machine circuit breaker in front of the Jetty client: it opens when the failure rate over a 30 s sliding window reaches 50% across at least 10 calls — 5xx / non-rejection exceptions only (401 / 407 are credential failures and `429` stays the rate-limiter's responsibility — none of those trip the breaker) — with Fibonacci backoff from a 2 s seed to a 60 min cap and a daemon HEAD probe at expiry. While the breaker is open the client sees a fast-fail `502` (`X-Pantera-Circuit-Open: true` + `Retry-After`) and the broken upstream is left alone. In parallel, every `*-proxy` repo has its own bounded semaphore (defaults: 10 concurrent / 200 ceiling under adaptive control, with a 1000 queue) so a saturated repo can no longer steal concurrency budget from its neighbours; refusals return `503` with a `Retry-After` header and increment a `pantera_bulkhead_overflow_total` counter. Both surfaces are observable via Prometheus (`pantera_circuit_breaker_state`, `_trips_total`, `_fastfail_total`, `pantera_bulkhead_permits_current`).
  ([@aydasraf](https://github.com/aydasraf))
- **Single-flight coalescing on cache-miss.** Concurrent client requests for the same uncached artifact share one upstream fetch instead of firing independent calls.
  ([@aydasraf](https://github.com/aydasraf))
- **Single-flight cooldown evaluation.** Concurrent `evaluate()` calls for the same `(repoType, repoName, artifact, version)` collapse to a single downstream inspector lookup with a short TTL (30 s) on top of the existing 3-tier cooldown cache. Burst cache-miss patterns no longer fan a hundred lookups onto the publish-date registry for the same tuple.
  ([@aydasraf](https://github.com/aydasraf))
- **Stream-through cache writes.** The client receives the first byte as upstream emits it; integrity verification runs on stream completion before the cache commits. In v2.2.0 the same stream-through path is now applied to PyPI, Composer, Go and any other npm-shape adapter that has no sidecar primary/sig contract. Maven keeps its sidecar-verifying path (the digest pairing is load-bearing). Docker, files-proxy and local-only adapters retain their existing serve paths — documented as deliberate exceptions in the migration matrix.
  ([@aydasraf](https://github.com/aydasraf))
- **Conditional GET + stale-while-revalidate on Maven metadata.** `MetadataCache` now persists `ETag` / `Last-Modified` validators and emits `If-None-Match` / `If-Modified-Since` on refresh — a `304` bumps `lastVerified` without rewriting the blob. Within the soft TTL (default 30 s) hits are served straight from cache; between soft and hard TTL (default 2 h) the cached bytes serve immediately while a single-flighted background refresh runs. After hard TTL the call blocks on the upstream.
  ([@aydasraf](https://github.com/aydasraf))
- **Maven proxy fetches only `.sha1` alongside the primary** on cache-miss. `.md5`, `.sha256`, and `.sha512` are proxied on demand only.
  ([@aydasraf](https://github.com/aydasraf))
- **Maven cooldown is evaluated at response-header time on the single upstream GET.** The per-artifact pre-fetch HEAD probe is gone — one upstream call per cold artifact instead of two. Blocked artifacts still return `403` and never land in storage; cold `mvn dependency:resolve` through a group recovers most of its overhead vs. direct Maven Central.
  ([@aydasraf](https://github.com/aydasraf))
- **Logging hot path retuned.** The logging audit collapsed log-and-rethrow chains, removed duplicate-error sites, sanitised secret-adjacent emissions and migrated the remaining `System.out`/SLF4J writers (backfill CLI included) to the structured `EcsLogger`. The net effect on the request path is fewer allocations per emission and zero stderr leakage from the SAX parser, library bootstrap, or CLI flows.
  ([@aydasraf](https://github.com/aydasraf))

### 🔧 Bug fixes

- **A single upstream 5xx can no longer cascade into group-wide "not found" answers.** The outbound circuit breaker now trips on failure rate over a sliding window (50% of at least 10 calls in 30 s, 2 s initial backoff) instead of a single 5xx, and is keyed per `scheme://host:port` instead of bare hostname, so unrelated registries on one host no longer share a failure domain. Its fast-fail marker (`X-Pantera-Circuit-Open`) now survives the npm and maven adapters, so the group resolver skips the member without convicting its health window on fabricated evidence.
  ([@aydasraf](https://github.com/aydasraf))
- **A group whose members are all temporarily unavailable answers `503` + `Retry-After`, never a negative-cached `404`.** Previously "every member circuit-open" was recorded as "artifact does not exist" in the shared negative cache and outlived the outage by the cache TTL. Circuit-open members also still serve artifacts already in their warm cache before being skipped, and breaker trips, failed recovery probes, and recoveries are now logged.
  ([@aydasraf](https://github.com/aydasraf))
- **Per-member group metrics and artifact counters record again.** `pantera_group_member_requests`/`_latency` lost their recording call sites in the sequential-resolution rewrite, and `pantera_artifact_downloads`/`_uploads`/`_size` never had any — the group and repository dashboards' panels charting them could not render. Group members now record outcome and latency on every walk step (including circuit-open skips), and artifact counts/sizes are recorded alongside the existing per-repo byte counters.
  ([@aydasraf](https://github.com/aydasraf))
- **npm proxy: an unreadable cache entry is now treated as a miss, not a 5xx.** Under concurrent load, a request could observe a cache entry whose stream-through save was still mid-commit (the dedup gate releases followers when the leader's response resolves — before the tee finishes writing); the failed read surfaced as a 502 that fed the group's circuit breaker. The storage layer now degrades that race to a cache miss and refetches from upstream.
  ([@aydasraf](https://github.com/aydasraf))
- **Concurrent same-artifact requests through a group no longer race on cache commits.** Parallel resolves of one artifact (`gradle build`, `mvn dependency:resolve` fan-out) could 500 when stream-through commits clobbered the same path mid-read; the group entrypoint now coalesces concurrent same-path requests into a single resolve.
  ([@aydasraf](https://github.com/aydasraf))
- **Maven/Gradle no longer 5xx on first fetch after enabling cooldown.** The HTTP client's abandoned-body safety timer (5 ms) could fire before the async cooldown evaluation subscribed the response body, failing the cache write; the timer is now 30 s, preserving cleanup of genuinely abandoned bodies.
  ([@aydasraf](https://github.com/aydasraf))
- **PyPI proxy is `uv`-compatible: PEP 691 content negotiation.** JSON and HTML simple-index variants are served per the client's `Accept` header with separate cache keys and `upload-time` preserved (uv's `exclude-newer` works through the proxy); hosted PyPI repos now answer `HEAD` probes; negative-cache keys no longer collide between a package's index and its files, so a single 404 can't poison every wheel of the package.
  ([@aydasraf](https://github.com/aydasraf))
- **PyPI cooldown no longer fail-opens on fresh versions.** Release dates are read from the PEP 691 JSON index (the HTML variant carries no `upload-time`), and a missing inline date falls back to the publish-date registry instead of silently allowing.
  ([@aydasraf](https://github.com/aydasraf))
- **HTTP reason phrases added for 502/503/504.** Upstream Bad Gateway / Service Unavailable / Gateway Timeout responses were logged as `PanteraHttpException: Unknown`, which materially slowed incident diagnosis.
  ([@aydasraf](https://github.com/aydasraf))
- **Proxy audit no longer records an `artifact_publish` on cache-hit re-serves.** Composer, npm, Go, and PyPI proxies emitted a publish event (and a DB index upsert) every time an already-cached artifact was re-downloaded, and dropped `client.ip`/`trace.id` on the way to the audit log. Publish now fires only on a genuine first-time fetch; cache hits, upstream fetches, and cooldown blocks emit `artifact_access` with full request correlation.
  ([@aydasraf](https://github.com/aydasraf))
- **npm cooldown now blocks fresh tarball downloads.** The storage probe and the upstream fetch were fused in a single call, so the cooldown gate only ran after a blocked version had already been fetched, cached, and served with `200`. Blocked versions now return `403` without contacting upstream or touching the cache.
  ([@aydasraf](https://github.com/aydasraf))
- **`artifact_resolution` fires on every metadata listing view.** Cache-hit serves, cooldown-disabled repos, ETag `304` revalidations, parse-failure fallbacks, and all-versions-blocked denials previously produced no audit record. Every metadata view across all proxy formats (Maven/Gradle, npm, PyPI, Go, Composer, Docker) now emits exactly one resolution record per request, and the filtered-version list is preserved across cache hits.
  ([@aydasraf](https://github.com/aydasraf))
- **npm proxy audit records are no longer emitted twice per request.** The request-dedup layer traversed the origin slice twice on the success path (a probe plus a re-fetch), doubling every audit record and metric. The dedup leader now serves its own response — one origin traversal per request, and one upstream round-trip saved.
  ([@aydasraf](https://github.com/aydasraf))
- **Upstream non-2xx responses propagate with correct status.** 429 (with `Retry-After`), 401, 403, and 503-with-`Retry-After` are no longer collapsed to 404. Transient 5xx no longer pollutes the artifact index cache, so a brief upstream outage does not produce long-lived false negatives.
  ([@aydasraf](https://github.com/aydasraf))
- **Group resolver falls through only on genuine 404s.** Transient member errors (5xx, timeouts) retry the next member instead of stopping the walk.
  ([@aydasraf](https://github.com/aydasraf))
- **Cooldown unblock invalidates the metadata cache** so re-enabled `(artifact, version)` pairs are immediately visible to clients.
  ([@aydasraf](https://github.com/aydasraf))
- **Vert.x temporary cache directories are swept at startup.** Pantera now cleans up stale per-PID `tmp-<uuid>` directories older than one hour before booting, preventing slow accumulation on long-lived hosts.
  ([@aydasraf](https://github.com/aydasraf))
- **`COMMENT IS` migration concatenation collapsed (V130).** The `audit_log` column comment string is now a single literal — Flyway's parser tripped on the previous multi-line `||` concatenation and failed the migration on fresh installs.
  ([@aydasraf](https://github.com/aydasraf))
- **Settings-layer integration test cleanup.** `SettingsLayerIntegrationTest` now `TRUNCATE`s `audit_log` between cases instead of `DELETE` — the v2.2.0 write-once triggers on `audit_log` refuse `DELETE` by design.
  ([@aydasraf](https://github.com/aydasraf))
- **Upstream mid-body body-streaming failures map to 502, not 500.** Any `IOException`-rooted failure on the body-streaming path (Jetty `Content.Source` errors, upstream connection close while we are relaying bytes) is now rendered as `502 Bad Gateway` with `Retry-After: 2`. `VertxSliceServer.ResponseTerminator.fail` walks the cause chain up to 8 hops so wrapped Reactive-Streams / CompletableFuture failures still match. The change makes Go's `cmd/go`, the Maven Resolver, and the Docker daemon apply their built-in idempotent retry instead of treating the failure as fatal. Previously these surfaced as `500 Internal Server Error`, which most package managers treat as terminal.
  ([@aydasraf](https://github.com/aydasraf))
- **Negative cache invalidated on upload across every adapter.** A late artifact upload no longer continues to return `404` from the shared `NegativeCache`. Every upload slice — Maven, npm, PyPI, Helm, Debian, RPM, Conda, Hex, Gem, NuGet, Go, files — now calls `NegativeCacheRegistry.invalidateAfterUpload(...)` after the storage commit; the invalidation broadcasts over `CacheInvalidationPubSub` so peer nodes drop their L1 entries too. Local repos invalidate as well — they were the most common silent-404-after-publish source.
  ([@aydasraf](https://github.com/aydasraf))
- **Filtered metadata cache (`cooldown-metadata`) invalidated on upload and cooldown unblock.** The same registry pattern as negative-cache: every adapter upload slice and the cooldown unblock / unblock-all paths invalidate the filtered-metadata cache through `FilteredMetadataCacheRegistry`, so post-unblock and post-upload reads see the new artifact set instead of the pre-event filtered view.
  ([@aydasraf](https://github.com/aydasraf))
- **Circuit breaker no longer trips on `401` / `407` / `429`.** The breaker exists to protect upstreams from a thundering herd against a genuinely-broken backend; `401` and `407` are credential problems (operator misconfig, not upstream health), and `429` is the rate limiter's job. Only `5xx` and non-rejection exceptions trip the breaker now; `401` / `407` surface to the caller and are recorded in metrics, but the breaker stays closed and the next request reaches the upstream unimpeded.
  ([@aydasraf](https://github.com/aydasraf))
- **Cooldown admission inspector keyed against the actual `repo_type`** in every adapter (maven, npm, PyPI, Go, Composer, files). Previously these slices built their `RegistryBackedInspector` with hardcoded literals that didn't match the suffixed `repo_type` that `DbConsumer` writes to `artifact_publish_dates` (e.g. `gradle-proxy`, `maven-proxy`), so the registry lookup missed and the gate fell through to the no-date path even when a date was on file. Each constructor now flows the slice's `repoType` parameter into the inspector.
  ([@aydasraf](https://github.com/aydasraf))
- **Filtered-metadata envelope cache wipes L2 on cooldown policy changes.** `FilteredMetadataCache.clear()` now deletes both the in-memory L1 (Caffeine) and the Valkey L2 `metadata:*` keys. A new boot-time listener on the `cooldown` settings prefix runs `CooldownSupport.loadDbCooldownSettings` to re-apply the new policy to the in-memory `CooldownSettings` snapshot (the generic `PUT /api/v1/settings/cooldown` path only persists to the DB), invokes `MetadataFilterService.clearAll()`, and broadcasts an `invalidateAll` envelope over `CacheInvalidationPubSub` whenever an admin toggles `enabled`, changes `minimum_allowed_age`, edits a repo-type / repo-name override, or updates the SNAPSHOT knob — so the next metadata fetch re-runs the filter against the new policy instead of serving up to 12 h of stale envelope bytes.
  ([@aydasraf](https://github.com/aydasraf))
- **Publish-date source map keyed by suffixed repo types.** Maven, Gradle, and Go publish-date sources are now registered under both bare and suffixed names (`maven` + `maven-proxy`, `gradle` + `gradle-proxy`, `go` + `go-proxy`). After the 2.2.0 inspector keying fix routed lookups through the actual `repoType` (suffixed), the source map's bare-only keys produced a `source_miss` on every proxy lookup and the admission gate fell through to the no-date branch — so the first-fetch upstream HEAD never ran, regardless of the head-fallback flag. First-fetch cooldown enforcement is now restored.
  ([@aydasraf](https://github.com/aydasraf))
- **Maven `head_fallback` publish-date source defaults to ON.** `PANTERA_PUBLISH_DATE_HEAD_FALLBACK_ENABLED` now defaults to `true` so first-fetch cooldown enforcement works out of the box for Maven and Gradle proxies — without the HEAD source, the first asker of a freshly published version downloads the bytes before any subsequent request sees the publish-date row. Operators with extreme cold-walk concerns can disable via the env var.
  ([@aydasraf](https://github.com/aydasraf))

### 🔒 Security

- **RS256 JWT migration completed.** Every token-validation path requires RS256; HS256 fallback paths removed.
  ([@aydasraf](https://github.com/aydasraf))
- **Authentication-policy settings are server-enforced**, not just UI-displayed. `api_token_max_ttl_seconds` and `api_token_allow_permanent` round-trip through the admin settings API and are honoured at token-mint time.
  ([@aydasraf](https://github.com/aydasraf))
- **Path-traversal guard + Authorization stripping at the proxy entry point.** A canonicalising guard sits at the top of `BaseCachedProxySlice.response()` and rejects (with `400`) raw `..`, percent-encoded `%2e%2e` / `%252e`, NUL bytes, control characters, Windows-style backslash probes, and malformed percent-encoding — no per-adapter shortcut can bypass it. The upstream-header whitelist (User-Agent + Accept only) is now pinned by an explicit test, and `LogSanitizer` masks `Authorization`, `Cookie`, `X-API-Key`, `X-Auth-Token`, and `Proxy-Authorization` in every emitted log.
  ([@aydasraf](https://github.com/aydasraf))
- **TLS 1.2+ enforcement with Mozilla "intermediate" cipher suites** on every inbound TLS listener and every outbound HTTPS call. SSLv2 / SSLv2Hello / SSLv3 / TLS 1.0 / TLS 1.1 are rejected at the handshake stage; the cipher list excludes RC4, 3DES, NULL, EXPORT, and anonymous suites. Hostname verification is explicitly enabled on the outbound Jetty client to prevent a future code change from silently disabling it.
  ([@aydasraf](https://github.com/aydasraf))
- **Hardened response headers on every Pantera HTTP response.** `SecurityHeadersSlice` wraps the outermost server slice and injects HSTS (TLS listeners only), `X-Content-Type-Options`, `X-Frame-Options`, `Referrer-Policy`, CSP and Permissions-Policy baselines. Routes that need a relaxed value (UI's `SAMEORIGIN`, per-route CSP) keep winning — the slice yields to any header the inner slice has already emitted.
  ([@aydasraf](https://github.com/aydasraf))
- **Insert-only audit log with DB-enforced immutability.** V129 hardens `audit_log` with BEFORE UPDATE / BEFORE DELETE triggers (raise `feature_not_supported`), adds `details JSONB` / `success` / `ip_address` columns, and ships the `AuditEvent` / `AuditService` abstraction. Cooldown unblock, cooldown unblock-all, repo create/update/delete and negative-cache invalidation all write through the pipeline. Entries inherit the originating request's `trace.id`. Operators can no longer rewrite history by mistake — see the admin guide for how to rotate retention by truncating partitions.
  ([@aydasraf](https://github.com/aydasraf))
- **PGP signature verifier + keyring (scoped subset).** `PgpVerifier` (Bouncy Castle LTS), `KeyringStore` interface with `JdbcKeyringStore` (V131 `pgp_keyring` table) and `InMemoryKeyringStore` (tests, no-DB boots). Five-state `Result` (`VERIFIED` / `TAMPERED` / `UNTRUSTED_KEY` / `MISSING_SIGNATURE` / `MALFORMED`) maps cleanly to HTTP + audit outcomes. The admin REST endpoint for keyring management is deferred to a follow-up.
  ([@aydasraf](https://github.com/aydasraf))
- **Logging audit closes the secret-adjacent perimeter.** Every `EcsLogger` emission now carries a `log.source` field (`audit` / `application` / `http`) so the shipper routes each line to the right Elasticsearch index; non-ECS extension fields under `auto1.*` were renamed or dropped (`audit.action` → `event.action`, `audit.actor` → `user.name`, `repository.member` → `member.name`); the bootstrap default-credential string no longer appears in the WARN body. Defensive sanitisation pinned at every credential-bearing log site (`YamlSettings`, `JwtPasswordAuth`, `Login`, `OAuthLoginSlice`, `AdminAuthHandler`). Browser-side telemetry (`authError.ts`, OAuth callback view) sends a `{ status, code }` shape instead of dumping raw `AxiosError` / IdP error payloads. Previously-swallowed exceptions are now surfaced at `WARN` or `ERROR` with `event.outcome: failure` — operators may see a brief uptick post-deploy; this is intentional.
  ([@aydasraf](https://github.com/aydasraf))

---


## Version 2.1.4 (Hotfix)

### 🔧 Bug fixes

- **Read-only users locked out of all token-TTL options except 30 / 90 days.** `AppHeader.vue`'s token-generation dialog fetched `api_token_max_ttl_seconds` and `api_token_allow_permanent` via `GET /admin/auth-settings` on mount, but that endpoint is admin-gated — non-admin users got 403, the catch block swallowed it, and the expiry dropdown silently fell back to a hardcoded `[30, 90]` list. `/api/v1/auth/me` now embeds the two public auth-settings fields in the response under an `auth_settings` object; `AppHeader.vue` reads them from the auth store via a `watch` on `auth.user?.auth_settings` — no extra network call, no admin gate. The write-path (`PUT /admin/auth-settings`) remains admin-only.
  ([@aydasraf](https://github.com/aydasraf))
- **Auth-settings toggle was cosmetic — server never enforced it.** `AuthHandler.generateTokenEndpoint` ignored `api_token_allow_permanent` entirely, so a user could `POST /api/v1/auth/token/generate` with `{"expiry_days": 0}` and mint a permanent token even with the admin toggle off. Separately, the endpoint read the legacy `max_api_token_days` key for the TTL cap while the admin UI wrote `api_token_max_ttl_seconds` — the two never met, so flipping the slider in SettingsView had no server-side effect. Both gaps closed: permanent requests now return `400 PERMANENT_TOKENS_DISABLED` when the toggle is off; the UI-managed `api_token_max_ttl_seconds` takes precedence, falling back to the legacy key only when the UI key is unset. **Existing permanent tokens are NOT retroactively invalidated** when the toggle flips — tokens are validated against `user_tokens.expires_at`, not against the current setting. To revoke already-issued permanent tokens, use `DELETE /api/v1/auth/tokens/{id}` or `POST /api/v1/admin/revoke-user/{username}`.
  ([@aydasraf](https://github.com/aydasraf))

## Version 2.1.3

### 🔧 Bug fixes

- `.yaml` (and every other non-whitelisted file extension) Maven artifacts returned 502/404 from group repositories. `ArtifactNameParser.parseMaven` gated on a hardcoded extension whitelist (`jar|pom|xml|war|aar|ear|module|sha1|sha256|sha512|md5|asc|sig`); `.yaml`, `.json`, `.zip`, `.properties`, `.tgz`, and any future type produced a mangled artifact name that missed the index, causing full proxy fanout that couldn't find the locally-uploaded artifact. Replaced with structural detection: Maven URLs always follow `{groupId}/{artifactId}/{version}/{artifactId}-{version}[-classifier].ext`, so if the final segment starts with `{artifactId}-` it's a filename. Validated against 451,673 production artifacts including non-digit versions (Spring release trains `Arabba-SR10`, git SHAs, word versions) and Scala cross-version artifactIds (`chill_2.12`).
  ([@aydasraf](https://github.com/aydasraf))
- Nested group leaf repos (e.g. `groovy-plugins-release` inside `remote-repos` inside `libs-release`) were unreachable via index hit when Pantera had no explicit repo config for the leaf. `buildLeafMap`/`collectLeaves` silently dropped unconfigured leaves, so the `leafToMember` lookup produced an unmappable name, `targeted` came back empty, and the request fell to proxy-only fanout — skipping hosted members that actually had the artifact. Replaced the static map with `GroupMemberFlattener` which enumerates leaves at construction time and lets `locateByName()` return repo names that match the flattened member list directly. No runtime nested-group recursion, no mapping table to drift.
  ([@aydasraf](https://github.com/aydasraf))
- Circuit breaker at the group level manufactured false 5xx responses. When the index returned `groovy-plugins-release` for an artifact but that member's circuit was OPEN, the resolver skipped the member — even though the bytes were local — and returned 503 to the client. 7,733 such circuit-open/503 entries were observed in 30 minutes of production logs. Circuit breaker now only runs on the fanout path (protects upstreams from thundering herd); the targeted local read path always queries the member the index points to.
  ([@aydasraf](https://github.com/aydasraf))
- `DbArtifactIndex.locateByName` returned `List.of()` for both "row not found" and "DB error", so a transient database outage made every group request fall to proxy-only fanout and return 404 for artifacts that exist in hosted members. Return type changed to `CompletableFuture<Optional<List<String>>>` — `Optional.empty()` on `SQLException` triggers full two-phase fanout as a safety net, `Optional.of(List.of())` is the confirmed-miss case that still goes proxy-only.
  ([@aydasraf](https://github.com/aydasraf))
- `locateByName` SQL had no statement timeout. Under DB pressure or missing-index pathology the query could hang indefinitely, starving the index connection pool at 250+ req/s. Added `SET LOCAL statement_timeout = '500ms'` (configurable via `PANTERA_INDEX_LOCATE_TIMEOUT_MS`) using the same transaction-guard pattern as `searchWithLike`. Timeout surfaces as `SQLException` which already maps to `Optional.empty()` → full fanout safety net.
  ([@aydasraf](https://github.com/aydasraf))
- 3,345 "Internal server error" log entries per 30 minutes had zero stack traces, no `user.name`, no `client.ip`, no `trace.id` — admins saw a generic error message with no way to diagnose or attribute it. All error-path logging in `GroupSlice` now uses `EcsLogger.error(...).error(throwable)` to capture `error.type`/`error.message`/`error.stack_trace`, and MDC fields (user/IP/trace) propagate across async `thenCompose`/`whenComplete` callbacks via new `MdcPropagation` wrappers (CompletableFuture callbacks previously ran on pool threads with empty MDC).
  ([@aydasraf](https://github.com/aydasraf))
- Internal group-to-member fanout queries emitted 105,796 access log entries per 30 minutes — 26% of all log volume, indistinguishable from real client requests but with no `user.name`/`client.ip`/`trace.id`. `GroupSlice` now adds an `X-Pantera-Internal: true` marker header when dispatching to members; `EcsLoggingSlice` checks the header and skips access log emission (internal routing is still captured as DEBUG application logs in `GroupSlice`). The marker does not leak to upstream — all proxy slices pass `Headers.EMPTY` to the upstream HTTP client.
  ([@aydasraf](https://github.com/aydasraf))
- `event.duration` had inconsistent units — some code paths wrote nanoseconds, others wrote microseconds, others milliseconds. Both `EcsLogger.duration(long ms)` and `EcsLogEvent.duration(long ms)` removed their `* 1_000_000` conversion; every log entry now emits `event.duration` in milliseconds (Pantera convention). See logging admin guide §event.duration for the Kibana query migration (`> 5000000000` → `> 5000`).
  ([@aydasraf](https://github.com/aydasraf))
- `event.category` values used throughout the codebase (`repository`, `group`, `cache`, `cooldown`, `pypi`, `storage`, `scheduling`, etc.) were not in the ECS allowed-values list, causing dashboards filtering on ECS categories to return empty. 488 call sites across 121 files migrated: repository/http/server/docker/group/pypi/npm/maven → `web`, cache/cooldown/search/index → `database`, storage → `file`, scheduling/metrics → `process`, cluster/system → `host`, user/admin → `iam`, security → `authentication`, webhook → `network`, factory → `configuration`. See the migration table in the logging admin guide.
  ([@aydasraf](https://github.com/aydasraf))
- `DRAIN_EXECUTOR` queue overflow (4 threads, 200-entry bounded queue) logged dropped tasks at DEBUG level — silent in production where DEBUG is disabled. Each dropped drain is a potential member-response body leak. Now logged at WARN with a `DRAIN_DROP_COUNT` atomic counter exposed via `drainDropCount()` for metrics integration.
  ([@aydasraf](https://github.com/aydasraf))

### ⚡ Performance

- **Regex patterns hoisted to static finals in `ArtifactNameParser`.** Composer, Helm, Hex, Gem, PyPI filename parsers and `normalizeType` were calling `Pattern.compile(...)` / `String.replaceAll(regex, ...)` inside method bodies — on every `GroupSlice.locateByName` lookup. At 1000 req/s across mixed repo types this was roughly 500–600 ms CPU/s per core (~6–7 % CPU tax). All 6 sites replaced with `private static final Pattern` constants (three callers share a single `^(.+)-\d` pattern); behaviour verified by the full 155-case `ArtifactNameParserTest` suite.
  ([@aydasraf](https://github.com/aydasraf))
- **Jackson `ObjectMapper` / `JsonFactory` singletons in the Conda adapter.** `MergedJson.Jackson`, `JsonMaid.Jackson`, `MultiRepodata.Unique`, `CondaRepodata.Remove`/`Append`, and `AstoMergedJson` constructed `new ObjectMapper()` / `new JsonFactory()` inside request-handling loops (8 call sites). Mapper construction costs ~1–10 ms plus transient allocation for module loading and type factory setup — non-trivial on repodata paths. Replaced with `static final` singletons (Jackson documents mappers as thread-safe once configured); `JsonFactory` exposed as a constant on the `CondaRepodata` interface and reused across `MultiRepodata` and `AstoMergedJson`.
  ([@aydasraf](https://github.com/aydasraf))
- **PyPI cache-hit artifact path streams directly — no `readAllBytes()`.** `ProxySlice.afterHit` materialised every cached artifact into a `byte[]` via `stream.readAllBytes()` before wrapping it in `Content.From(data)` for the response — a 700 MB `torch` wheel hit the heap per request on cache-serve. The dead `remoteSuccess=true` save-to-storage branch (all callers pass `false`) and the `ContentAndCoords` helper are removed; the streaming `Content` is passed to `ResponseBuilder.body(...)` directly, with `Content-Length` taken from `content.size()`. Validated by the 19-case `ProxySliceTest` plus the 124-case full pypi-adapter suite. The remote-fetch leg is unchanged; it already persists inside `cache.load(...)`.
  ([@aydasraf](https://github.com/aydasraf))
- **Pre-warmed shared Jetty clients at startup.** `SharedClient.client()` called `startFuture.join()` to wait for async Jetty initialisation (SSL context, socket setup; ~100–500 ms). When the first request per upstream arrived on a Vert.x event-loop thread, the join blocked that loop for the full init — starving thousands of other requests sharing it. Added `SharedJettyClients.awaitAllStarted(Duration)` and `RepositorySlices.warmUp(Duration)`; `VertxMain` calls `slices.warmUp(Duration.ofSeconds(30))` after config load and before the first `listenOn`, so every configured repo's SharedClient is fully started before traffic is accepted. Runtime repo additions via the UPSERT event still take the lazy path; a follow-up will route that through `executeBlocking`.
  ([@aydasraf](https://github.com/aydasraf))

### 📊 Observability (log-audit hardening)

Driven by a structured audit of the production container log stream (~33K entries across `http.access`, `artifact.audit`, and application loggers). Target: no log dropped by Elasticsearch, every HTTP request correlatable end-to-end, every audit entry queryable in Kibana.

- **`event.category` normalised to ECS array on every emitter.** The codebase had two emission shapes — typed `.eventCategory(value)` (array `["web"]`) and raw `.field("event.category", value)` (string `"web"`). In the sampled logs, 8,719 of 32,865 entries (26 %) used the string shape — all from `AuditLogger`, `SpanContext.SRE2042`, and the duplicate `event.outcome` override in `OperationControl`. Elasticsearch's dynamic mapping binds the field to whichever type indexes first; the minority type then fails with `mapper_parsing_exception` and is dropped. All remaining raw-string sites switched to typed `.eventCategory(...)`. `OperationControl` also had a duplicate `.field("event.outcome", "allowed"/"denied")` overwriting `.eventOutcome(success/failure)` with non-ECS values — the allowed/denied detail is preserved as `event.reason`.
  ([@aydasraf](https://github.com/aydasraf))
- **`event.action` emitted on every `http.access` entry.** All 535 sampled access-log entries had `event.action: null` because `EcsLogEvent`'s constructor set `event.category` and `event.type` but not action. Default `event.action: "http_request"` now set in the constructor, with an overridable `action(String)` builder for specific cases (health probes, admin endpoints). Makes Kibana saved queries like `event.action: "group_lookup_miss"` usable against access logs.
  ([@aydasraf](https://github.com/aydasraf))
- **MDC propagation across `cooldown.metadata` + `npm` adapter async boundaries.** `CooldownMetadataServiceImpl.computeFilteredMetadata` and `DownloadAssetSlice.checkCacheFirst` crossed async boundaries (`CompletableFuture.supplyAsync`, RxJava `Maybe.map`) without restoring MDC. Result in sampled logs: `com.auto1.pantera.cooldown.metadata` had 0 % `trace.id` coverage on 1,459 entries; `com.auto1.pantera.npm` had 30 % on its 4,579 `cache_hit` entries. Added `MdcPropagation.withMdcSupplier(Supplier)` and `MdcPropagation.withMdcRxFunction(io.reactivex.functions.Function)` wrappers — both capture the caller's MDC and reinstall it around the callback on the worker thread. Applied at 3 continuations in `CooldownMetadataServiceImpl` and 2 in `DownloadAssetSlice`.
  ([@aydasraf](https://github.com/aydasraf))
- **SAX parser no longer leaks `[Fatal Error]` to stderr.** `UploadSlice.fixMetadataBytes` parses `maven-metadata.xml` via `jcabi-xml`'s `XMLDocument` which used the default SAX handler — that handler prints `[Fatal Error] :1:1: Content is not allowed in prolog.` to stderr before the caller's `IllegalArgumentException` fallback catches and logs the structured WARN. Two such lines were observed in sampled container stderr. Replaced with a helper that parses via `DocumentBuilder` with a silent `ErrorHandler`, then wraps in `XMLDocument`. DOCTYPE + external-entity expansion disabled as a defensive measure (XXE / billion-laughs). Catch widened to cover `SAXException` / `IOException` / `ParserConfigurationException`.
  ([@aydasraf](https://github.com/aydasraf))
- **`artifact_resolution` audit events now carry `package.name`.** `AuditLogger.resolution()` took no arguments and relied on MDC for every field; the 3 call sites in `pypi/SliceIndex` fire during RxJava render pipelines where MDC is detached from the request scope, so 6 of 8,719 sampled audit entries had null `package.name`/`repository.name`/`user.name`. Signature changed to `resolution(String packageName)`; method short-circuits when the name is empty (repo-level index queries are not audited). Call sites pass the already-in-scope `packageName` variable.
  ([@aydasraf](https://github.com/aydasraf))
- **Audit log entries now inherit the originating HTTP request's `trace.id`.** Audit events are emitted by `DbConsumer` on a background scheduler thread with a fresh MDC, so in sampled logs the 575 distinct `trace.id`s had ZERO overlap between `http.access` (535 entries) and `artifact.audit` (93 trace-carrying entries) — joining an artifact upload to its HTTP session in Kibana was impossible. Added `ArtifactEvent.traceId()` that auto-captures `MDC.get(TRACE_ID)` at construction time (zero change across the ~40 `new ArtifactEvent(...)` call sites in adapters). `DbConsumer.logArtifactPublish` restores the captured trace.id into MDC around the `AuditLogger.publish` call, with `try/finally` to leave no residue on the pooled DB-consumer thread.
  ([@aydasraf](https://github.com/aydasraf))
- **`package.checksum` (SHA-256) populated on Maven publish audits.** Previously 0 of 8,719 audit entries had `package.checksum`. `UploadSlice.generateChecksums` now returns the SHA-256 hex instead of `Void` while still writing all 4 sidecar files. `ArtifactEvent.withChecksum(String)` produces an immutable copy with the digest attached, and `AuditLogger.publish` emits the hex as `package.checksum` when non-null. Other adapters remain on the existing code path (checksum null for their publishes); extending each is a follow-up.
  ([@aydasraf](https://github.com/aydasraf))

### 🌟 New features

- **Stale-while-revalidate for proxy artifact binaries.** Enabled by default. When a proxy member's upstream fails (timeout, 5xx, connection refused) and the cached bytes are within `staleMaxAge` (default 1 hour), the proxy serves the cached artifact with `200 OK` + `X-Pantera-Stale: true` + `Age: <seconds>` (RFC 7234) headers. Age is tracked via a new `savedAt` timestamp in the metadata sidecar JSON — backwards-compatible with pre-2.1.3 sidecars (missing `savedAt` is treated as fresh on first read). Operators disable per-repo via `cache.stale_while_revalidate.enabled: false` in YAML.
  ([@aydasraf](https://github.com/aydasraf))
- **Negative cache for proxy fanout (renamed in WI-06).** Prevents thundering-herd: when all proxy members return 404 for a missing artifact, the `(scope, repoType, artifactName, artifactVersion)` tuple is cached for a short TTL (default 5 minutes) so subsequent requests return 404 instantly without a second fanout. Two-tier L1 Caffeine + L2 Valkey via the existing `NegativeCacheConfig` pattern; configurable per-deployment under `meta.caches.repo-negative` in `pantera.yml` (covers hosted/proxy/group after the WI-06 consolidation). The earlier name `meta.caches.group-negative` is still accepted with a deprecation WARN at boot — admins should rename to `repo-negative` to silence the warning; the legacy key will be removed in a future release. Falls back to in-memory L1 only (matching historical behaviour) when neither config key is present.
  ([@aydasraf](https://github.com/aydasraf))
- **Concurrent request coalescing.** When N requests arrive simultaneously for the same missing artifact, only one fanout runs — the N-1 followers wait on an `inFlightFanouts` gate and, on leader completion, re-enter `proxyOnlyFanout` to hit the freshly-populated negative cache (instant 404) or the cached proxy response. Combined with the negative cache, fully eliminates the thundering herd for missing artifacts.
  ([@aydasraf](https://github.com/aydasraf))
- **`staleMaxAge` enforcement.** `BaseCachedProxySlice.tryServeStale` now computes `age = now - savedAt` from the metadata sidecar and refuses to serve stale bytes older than `ProxyCacheConfig.staleMaxAge()`. Previously the feature was partial — age was not checked, so arbitrarily old cached bytes could be served when upstream was down. Legacy sidecar files without `savedAt` get `Instant.now()` as a fallback (treated as fresh on first read), enabling rolling upgrades without data migration.
  ([@aydasraf](https://github.com/aydasraf))
- **Token expiry dropdown in the avatar menu popup.** The "Generate API Token" dialog in `AppHeader.vue` previously used a numeric input field (0-365 days, 0 = permanent). Replaced with a `<Select>` dropdown matching `ProfileView.vue`'s pattern: 30 / 90 / 180 / 365 days / Permanent. Respects admin settings: `api_token_max_ttl_seconds` gates the numeric options, `api_token_allow_permanent` gates the Permanent option.
  ([@aydasraf](https://github.com/aydasraf))

### 🏗️ Architectural changes

- **Group resolution redesigned around a 5-path decision tree.** Previous code had tight coupling between parser accuracy, the `leafToMember` map, and the circuit breaker — any single failure produced false 5xx. New flow:
  1. **Unparseable URL** (metadata endpoints, root paths) → full two-phase fanout (hosted first, then proxy cascade).
  2. **Index DB error** → full two-phase fanout (safety net; we don't know what's in the index).
  3. **Index confirmed miss** → proxy-only fanout (hosted repos are fully indexed, so absence from index = absence from hosted). Checks negative cache first.
  4. **Index hit** → targeted local read against the member(s) the index returned. No circuit breaker (the bytes are local; skipping a known-good location creates false 5xx). No fallback fanout on 5xx (no other member has the bytes).
  5. **Index-hit orphan** (index returned a repo name not in the flattened member list) → full fanout as safety net.

  HTTP status codes: `500` for local read failure (targeted path), `502` for upstream gateway failure (fanout path), `404` for confirmed not-found. **No `503` from group resolution.** Circuit-breaker state is logged as structured application logs, never returned as HTTP status.
  ([@aydasraf](https://github.com/aydasraf))
- **Token generation UI consolidated.** Removed the generation form from the Profile page — token creation is now exclusively available via the avatar-menu popup. The Profile page retains the Active Tokens list (view / revoke existing tokens).
  ([@aydasraf](https://github.com/aydasraf))

### 🧹 Cleanup

- Deleted `leafToMember` map and its `buildLeafMap`/`collectLeaves` helpers in `RepositorySlices` — replaced by construction-time `GroupMemberFlattener.flatten()` which enumerates leaves once with cycle detection.
- Deleted `MAVEN_FILE_EXT` regex whitelist in `ArtifactNameParser` — replaced by structural filename-prefix detection.
- Deleted `RequestContext.addTo()` — a pass-through no-op retained after an earlier MDC cleanup. All 10 call sites simplified from `ctx.addTo(EcsLogger.warn(...)).log()` to direct `EcsLogger.warn(...).log()`. `RequestContext` trimmed from 4 fields to 1 (`packageName`).
- Deleted the legacy `queryAllMembersInParallel` and `queryMember` helpers — dead after the 5-path rewrite.
- Renamed `pantera-core/.../com.auto1.pantera.http.group.GroupSlice` to `RaceSlice` to resolve the naming clash with `pantera-main/.../com.auto1.pantera.group.GroupSlice`. The two classes served different purposes (low-level first-response-wins utility vs. hot-path group resolver); the rename makes intent explicit. 9 files updated (6 proxy adapters + 1 IT case + the class + its test).

### 📚 Documentation

- Logging admin guide (`docs/admin-guide/logging.md`) updated with the new ECS-compliant `event.category` value set, a migration table mapping old Pantera categories to ECS allowed values, and a note that `event.duration` is now in milliseconds (with a Kibana query conversion example — `> 1000000000` for 1s becomes `> 1000`).
- Group resolution redesign spec (`docs/superpowers/specs/2026-04-14-group-resolution-redesign.md`) documents the 5-path flow, the circuit breaker strategy, the negative cache configuration, the stale-while-revalidate design, the ECS category migration, and the deferred items (non-Maven metadata caching, cross-type repo verification).

### ✅ Testing

- `ArtifactNameParserMavenStructuralTest` (47 parameterised tests) covers `.yaml`, `.json`, `.zip`, Spring release trains, git SHAs, Scala cross-version artifactIds, classifiers, checksums, metadata endpoints, and short paths.
- `GroupSliceFlattenedResolutionTest` covers all 5 resolution paths plus the critical "index hit + member 5xx → 500 (no fanout)" invariant, concurrent-miss coalescing, and the X-Pantera-Internal marker propagation.
- `BaseCachedProxySliceStaleTest` covers stale-serve on upstream timeout/5xx, stale refusal beyond `staleMaxAge`, absent-metadata existence fallback, and SWR-disabled propagation.
- `NegativeCacheConfigTest` covers the new `fromYaml(caches, subKey)` overload for per-group config sections.

### ⚠️ Breaking changes

- `event.duration` is now emitted in **milliseconds**, not nanoseconds. Kibana saved queries comparing to nanosecond thresholds (e.g. `event.duration > 5000000000` for 5s) must be updated to the ms equivalent (`> 5000`). See logging admin guide for the migration table.
- `event.category` values migrated to the ECS allowed-values set. Dashboards and alerts filtering on old Pantera-specific categories (`repository`, `group`, `cache`, `cooldown`, `pypi`, etc.) must be updated. Mapping table in logging admin guide.
- `ArtifactIndex.locateByName` signature changed from `CompletableFuture<List<String>>` to `CompletableFuture<Optional<List<String>>>`. External implementers of `ArtifactIndex` must adopt the new return type (`Optional.of(repos)` on success, `Optional.empty()` on DB error).
- No `503` responses from group resolution. Clients that retried on `503` will now see `404` (miss), `500` (local error), or `502` (gateway error). Maven/Gradle build tooling is unaffected — they already retry on 5xx.

---

## Version 2.1.2

### 🔒 Security

- `jwt-password` and `local` auth providers were silently disabled on every request on deployments that never had their rows in the `auth_providers` table. The v2.1.0 changelog promised they are "mandatory and cannot be removed" but no Flyway migration seeded them — so `DbGatedAuth` saw the row absent, returned `false` from `isEnabled()`, and every UI-generated API token used in Basic auth failed verification *before* reaching the RS256 validator. Symptom: `/pypi` and every other main-port repo request returned 401 with a single `Failed to authenticate user` WARN showing `CachedUsers(size=0)` — no indication that `jwt-password` even existed. Fixed with V118 `seed_mandatory_auth_providers.sql` using `ON CONFLICT DO NOTHING` so existing deployments auto-heal on restart without clobbering operator choices.
  ([@aydasraf](https://github.com/aydasraf))
- Conan adapter's `ItemTokenizer` signed and verified per-item tokens with a hardcoded HMAC secret (`"some secret"`, committed to source since the Artipie fork). Anyone with repo access could forge Conan upload/download URL tokens. Migrated to RS256 using the same cluster-wide key pair as the main auth flow — keys are threaded through `RepositorySlices` from the `JwtTokens` instance, so HA nodes that share the pair continue to verify each other's tokens without any additional config.
  ([@aydasraf](https://github.com/aydasraf))
- `jwt-password` auth provider silently validated tokens against a hardcoded fallback HMAC secret. The v2.1.0 switch to RS256 asymmetric signing removed `meta.jwt.secret`, but `JwtPasswordAuthFactory` kept the old HS256 code path — when `secret` came back `null` it fell back to the literal string `"jwt-password-fallback-secret"` and only emitted a WARN. UI-generated API tokens (signed with the real RSA private key) never verified against that fallback, so every Basic-auth attempt using a UI-generated token failed, and the provider's security model was effectively a shared, publicly-known HMAC key. Factory now loads `meta.jwt.public-key-path` and builds an RS256 `JWTAuth` — same key pair as `JwtTokens`, so API tokens the user generates via the UI authenticate correctly. Missing `public-key-path` now fails fast at startup with an actionable error instead of deferring to a broken fallback.
  ([@aydasraf](https://github.com/aydasraf))
- Profile → **Active Tokens** UI leaked the user's refresh-token JTI. Every login / SSO callback / refresh cycle wrote a row to `user_tokens` with `token_type = 'refresh'` and `label = "Refresh Token"`, but `UserTokenDao.listByUser` had no `token_type` filter — so the list returned every type and the UI rendered a revocable "Refresh Token" entry alongside the user's real API tokens. A user could click the trash icon and kill their own session; worse, anyone with access to the DB-facing audit trail could infer refresh JTIs from the response. Filter is now `token_type = 'api'`. The self-service `DELETE /api/v1/auth/tokens/:id` endpoint is hardened with the same scope so the UUID cannot be used to revoke a refresh token even if guessed — refresh revocation remains available via logout and the admin revoke-user path.
  ([@aydasraf](https://github.com/aydasraf))

### 🔧 Bug fixes

- `JwtPasswordAuthFactory` double-nested `cfg.yamlMapping("meta")` but `initAuth()` already passes the `meta` mapping as `cfg`. The factory looked for `meta.meta.jwt` — which doesn't exist — got `null`, and threw `"public-key-path is not configured"` at startup. The catch in `initAuth` swallowed it as a WARN, so `jwt-password` was silently never added to the auth chain and every API-token-as-password request returned 401. Fix: `JwtSettings.fromYaml(cfg)` (no extra nesting).
  ([@aydasraf](https://github.com/aydasraf))
- Version-repair CLI (`--mode version-repair`) crashed on `artifacts_repo_name_name_version_key` unique constraint when the same artifact name had both a `version='UNKNOWN'` row and an already-correct versioned row. The batch UPDATE now includes a `NOT EXISTS` guard that skips conflicting rows instead of aborting the entire batch.
  ([@aydasraf](https://github.com/aydasraf))
- `JwtPasswordAuth` catch-all swallowed every JWT verification failure (wrong signature, expired, key mismatch) with no log. Added DEBUG-level logging with the exception message so operators can diagnose failures via `-Dlog4j.logger.com.auto1.pantera.auth=DEBUG`.
  ([@aydasraf](https://github.com/aydasraf))
- API listener fails ALB health checks when `meta.http_server.proxy_protocol: "true"` is enabled. ALB does not emit PROXYv2 (it terminates L7 and adds `X-Forwarded-For` instead), so plain `GET /` health-probe bytes were being misparsed by Pantera's PROXY decoder and the connection closed with `HAProxyProtocolException`. The target group then marked the API port unhealthy with no useful Pantera log entry. Fixed by introducing a per-listener PROXYv2 toggle for the API port — see `meta.http_server.api_proxy_protocol` below.
  ([@aydasraf](https://github.com/aydasraf))

### 🌟 New features

- New `meta.http_server.api_proxy_protocol` flag controls PROXYv2 on the API listener (typically port 8086) independently from the main + per-repo listeners. Defaults to the value of `meta.http_server.proxy_protocol` for backward compatibility — pre-2.1.2 deployments that set a single `proxy_protocol: true` keep their existing behaviour. Operators with a mixed topology (NLB → main port + ALB → API port) set `api_proxy_protocol: "false"` to keep PROXYv2 on for the NLB-fronted listeners while disabling it on the ALB-fronted API port.
  ([@aydasraf](https://github.com/aydasraf))

### 🧹 Cleanup

- Removed `JwtPasswordAuth.fromSecret(Vertx, String)` — the pre-2.1.0 HS256 entry point. Production no longer calls it (the factory now builds an RS256 `JWTAuth` directly), and the pre-2.1.2 test that exercised it was masking the broken-factory regression. `JwtPasswordAuthTest` rewritten against the committed RSA key-pair fixtures so a future sign/verify mismatch cannot hide.
  ([@aydasraf](https://github.com/aydasraf))
- Removed the HS256 `JWTAuthHandler` fallback in `AsyncApiVerticle` (`unifiedAuth == null` branch). Dead in production since 2.1.0, but a latent trap — a misconfigured deploy without RS256 keys now fails fast with an actionable error instead of silently routing every request through an unconfigured HMAC validator.
  ([@aydasraf](https://github.com/aydasraf))
- Swept docs/operator configs still referencing the removed `meta.jwt.secret` / `JWT_SECRET`: `README.md`, `docs/ha-deployment/pantera-ha.yml`, `docs/ha-deployment/docker-compose-ha.yml`, `docs/admin-guide/installation.md`, `docs/admin-guide/upgrade-procedures.md`, `docs/admin-guide/troubleshooting.md`. All now show `private-key-path` / `public-key-path` (and the matching `JWT_PRIVATE_KEY_PATH` / `JWT_PUBLIC_KEY_PATH` env vars). A fresh 2.1.2 deploy following any of these docs no longer fails at startup.
  ([@aydasraf](https://github.com/aydasraf))
- Stale Javadoc on `JwtPasswordAuth` and `JwtPasswordAuthFactory` updated from HS256 / `meta.jwt.secret` wording to the RS256 key-path configuration.
  ([@aydasraf](https://github.com/aydasraf))

### 📚 Documentation

- Configuration reference §1.8 expanded with the new `api_proxy_protocol` key and a topology note explaining why ALB and PROXYv2 are mutually exclusive.
  ([@aydasraf](https://github.com/aydasraf))
- Admin-guide configuration page gained a "Mixed NLB + ALB topology" section walking operators through the symptom (ALB target group reports unhealthy with no Pantera log) and the fix.
  ([@aydasraf](https://github.com/aydasraf))

---

## Version 2.1.1

### 🔧 Bug fixes

- Startup fails with `algid parse error, not a sequence` when the JWT private key is PEM-encoded as PKCS#1 (`-----BEGIN RSA PRIVATE KEY-----`). `RsaKeyLoader` now detects the format from the PEM header and wraps PKCS#1 in a PKCS#8 envelope in-memory; PKCS#8 keys continue to load unchanged. Supports 2048- and 4096-bit RSA. The misleading `openssl genrsa` hint in the missing-key error message has been replaced with the PKCS#8-producing `openssl genpkey` form.
  ([@aydasraf](https://github.com/aydasraf))
- `proxy_protocol: true` silently downgraded to plain HTTP because `netty-codec-haproxy` was not on the classpath. Vert.x logged `Proxy protocol support could not be enabled` at startup and then served NLB-wrapped traffic as malformed HTTP, breaking every connection behind a PROXY-v2 load balancer. Added `io.netty:netty-codec-haproxy` to `pantera-main` (version aligned with the `vertx-dependencies` BOM, currently 4.1.132.Final).
  ([@aydasraf](https://github.com/aydasraf))
- Elastic ingest pipeline rejects logs with `Duplicate field 'service.version'`. The `EcsLayout` serializer already emits `service.version`, `process.thread.name`, and the other service metadata fields; three call sites were adding them again via `.field()` and producing duplicate JSON keys. Removed the redundant emits at startup log, scheduler queue log, and blocked-thread diagnostics; the blocked-thread diagnostic now reports the target thread name in the message and under `pantera.blocked_thread.name`.
  ([@aydasraf](https://github.com/aydasraf))

### 📚 Documentation

- Configuration reference now covers scheduled scripts (`meta.crontab`), experimental HTTP/3 support, and repository filter blocks — previously only documented under the admin guide.
  ([@aydasraf](https://github.com/aydasraf))
- Admin-guide configuration page collapsed to a slim overview that defers to the reference for full key lists, eliminating duplicated YAML samples.
  ([@aydasraf](https://github.com/aydasraf))
- Design/planning documents removed from `docs/plans/`.
  ([@aydasraf](https://github.com/aydasraf))

### ✅ Testing

- `RsaKeyLoaderTest` rewritten with committed PKCS#1/PKCS#8 fixture pairs at 2048 and 4096 bits; asserts both formats yield identical key material and that the DER long-form length path is exercised for 4096-bit keys.
  ([@aydasraf](https://github.com/aydasraf))
- `ProxyProtocolV2Test` added: stands up a Vert.x HTTP server with `setUseProxyProtocol(true)`, writes a Netty-encoded PROXYv2 header over a raw socket (TCP4 + TCP6), and asserts the handler sees the client IP from the header rather than the loopback address. Double-guards the classpath — if `netty-codec-haproxy` is ever dropped, the test class itself won't load.
  ([@aydasraf](https://github.com/aydasraf))

---

## Version 2.1.0

### ⚠️ Breaking changes

- All previously issued tokens are invalidated due to signing scheme change
  ([@aydasraf](https://github.com/aydasraf))
- `meta.jwt.secret` replaced by `meta.jwt.private-key-path` + `meta.jwt.public-key-path`
  ([@aydasraf](https://github.com/aydasraf))
- Login and callback endpoints return `{ token, refresh_token, expires_in }`
  ([@aydasraf](https://github.com/aydasraf))
- Fresh installs bootstrap a default admin account requiring password change on first sign-in
  ([@aydasraf](https://github.com/aydasraf))
- `local` and `jwt-password` auth providers are mandatory and cannot be removed
  ([@aydasraf](https://github.com/aydasraf))
- UI dependencies pinned to exact versions — developers must use `npm ci`
  ([@aydasraf](https://github.com/aydasraf))

### 🌟 New features

- RS256 asymmetric JWT signing replaces the previous shared-secret scheme
  ([@aydasraf](https://github.com/aydasraf))
- Access + refresh + API token architecture with configurable lifetimes
  ([@aydasraf](https://github.com/aydasraf))
- Multi-node token revocation via blocklist with cluster-wide propagation
  ([@aydasraf](https://github.com/aydasraf))
- JTI ownership validation and token-type scope enforcement
  ([@aydasraf](https://github.com/aydasraf))
- Admin UI for auth settings and per-user token revocation
  ([@aydasraf](https://github.com/aydasraf))
- Schema-driven provider configuration UI for Okta and Keycloak
  ([@aydasraf](https://github.com/aydasraf))
- Provider lifecycle (create, enable, disable, delete) takes effect at runtime without restart
  ([@aydasraf](https://github.com/aydasraf))
- Priority-driven provider ordering with deterministic chain evaluation
  ([@aydasraf](https://github.com/aydasraf))
- Group-to-role mapping for SSO providers, independent from access-control gate
  ([@aydasraf](https://github.com/aydasraf))
- Default admin account bootstrapped on fresh installs with mandatory password change
  ([@aydasraf](https://github.com/aydasraf))
- Unified password complexity policy (server-side + client-side), minimum 12 characters
  ([@aydasraf](https://github.com/aydasraf))
- Self-service password change from user profile for local accounts
  ([@aydasraf](https://github.com/aydasraf))
- Admin password reset without requiring the target user's current password
  ([@aydasraf](https://github.com/aydasraf))
- Per-request user-enabled check in JWT filter — disabled users lose all access immediately
  ([@aydasraf](https://github.com/aydasraf))
- Structured search query syntax — `name:`, `version:`, `repo:`, `type:`, AND/OR, parentheses
  ([@aydasraf](https://github.com/aydasraf))
- Server-side search, sort, and pagination for users and roles
  ([@aydasraf](https://github.com/aydasraf))
- Quick Setup page for first-time configuration
  ([@turanmahmudov-auto1](https://github.com/turanmahmudov-auto1))
- Registry URL editable from admin settings (DB-persisted, used by Quick Setup)
  ([@aydasraf](https://github.com/aydasraf))
- Sort artifacts by name in repository browser
  ([@turanmahmudov-auto1](https://github.com/turanmahmudov-auto1))
- Filter and sort on backend for artifact listings
  ([@turanmahmudov-auto1](https://github.com/turanmahmudov-auto1))
- `Dockerfile.dev`, `docker-compose.dev.yaml`, `Makefile`, `.env.dev` for local development
  ([@turanmahmudov-auto1](https://github.com/turanmahmudov-auto1))
- PEP 691 JSON Simple API with PEP 700 upload-time metadata
  ([@aydasraf](https://github.com/aydasraf))
- PEP 503 full data attributes on hosted-repo HTML indexes
  ([@aydasraf](https://github.com/aydasraf))
- Dual-format index persistence — HTML and JSON written side-by-side on upload
  ([@aydasraf](https://github.com/aydasraf))
- Self-healing JSON cache for legacy packages without JSON index
  ([@aydasraf](https://github.com/aydasraf))
- Self-healing sidecar metadata from storage file timestamps for pre-upgrade artifacts
  ([@aydasraf](https://github.com/aydasraf))
- Yank/unyank API endpoints (PEP 592) and UI controls in artifact detail dialog
  ([@aydasraf](https://github.com/aydasraf))
- One-time metadata backfill CLI for existing packages
  ([@aydasraf](https://github.com/aydasraf))
- Version inference from dotted artifact names for file/file-proxy repos
  ([@aydasraf](https://github.com/aydasraf))
- Version repair CLI (`--mode version-repair`) for bulk-fixing UNKNOWN versions
  ([@aydasraf](https://github.com/aydasraf))
- Stored `version_sort bigint[]` generated column for natural ordering
  ([@aydasraf](https://github.com/aydasraf))
- Distributed tracing with B3 (openzipkin) and W3C Trace Context support
  ([@aydasraf](https://github.com/aydasraf))
- trace.id, span.id, span.parent.id in all log entries per SRE convention
  ([@aydasraf](https://github.com/aydasraf))
- SRE2042 validation — malformed/all-zero trace/span IDs regenerated with W3C version byte check
  ([@aydasraf](https://github.com/aydasraf))
- traceparent response header on all HTTP responses (both public and API ports)
  ([@aydasraf](https://github.com/aydasraf))
- B3 + W3C header injection into all upstream calls (all proxy adapters via JettyClientSlice, SSO, Okta)
  ([@aydasraf](https://github.com/aydasraf))
- MDC propagation across all 46 `executeBlocking` worker-thread call sites via `MdcPropagation`
  ([@aydasraf](https://github.com/aydasraf))
- Trace context middleware on API port (AsyncApiVerticle) — MDC for trace.id, span.id, client.ip
  ([@aydasraf](https://github.com/aydasraf))
- Artifact audit logging at INFO level — upload, download, delete, resolution events
  ([@aydasraf](https://github.com/aydasraf))
- Dedicated `artifact.audit` logger with ECS-structured fields
  ([@aydasraf](https://github.com/aydasraf))
- Proxy Protocol v2 support for AWS NLB on all ports (main, API, per-repo)
  ([@aydasraf](https://github.com/aydasraf))
- Hosted-first cascade — index-targeted queries try hosted members before proxies
  ([@aydasraf](https://github.com/aydasraf))
- Flyway V100–V117 — all auth, provider, user-lifecycle, cooldown, and sequence repair schema
  ([@aydasraf](https://github.com/aydasraf))
- pg_cron job definitions for materialized view refresh
  ([@aydasraf](https://github.com/aydasraf))

### 🔧 Bug fixes

- Credential cache invalidation is now cluster-wide (L1 + L2) on every password change
  ([@aydasraf](https://github.com/aydasraf))
- Authentication chain respects provider authority for local users
  ([@aydasraf](https://github.com/aydasraf))
- SSO-provisioned accounts remain eligible for SSO sign-in
  ([@aydasraf](https://github.com/aydasraf))
- Persistent inline error messaging on sign-in and SSO callback views
  ([@aydasraf](https://github.com/aydasraf))
- Generic, non-disclosing error messages across all sign-in failure paths
  ([@aydasraf](https://github.com/aydasraf))
- SSO callback view no longer auto-redirects on failure
  ([@aydasraf](https://github.com/aydasraf))
- axios interceptor no longer forces page reload on failed auth-boundary requests
  ([@aydasraf](https://github.com/aydasraf))
- Wrong current password on change-password no longer hangs the UI indefinitely
  ([@aydasraf](https://github.com/aydasraf))
- Typed SortField enum prevents injection on sort parameter
  ([@aydasraf](https://github.com/aydasraf))
- Permission-aware SQL filter replaces overfetch pattern
  ([@aydasraf](https://github.com/aydasraf))
- Proxy cache serves JSON with correct Content-Type on cache hits
  ([@aydasraf](https://github.com/aydasraf))
- Proxy cache rejects JSON responses with empty `files` array (prevents phantom package claims in groups)
  ([@aydasraf](https://github.com/aydasraf))
- Relative URLs in JSON index prevent hostname-resolution errors
  ([@aydasraf](https://github.com/aydasraf))
- PEP 691 yanked field encoding corrected to string|false per spec
  ([@aydasraf](https://github.com/aydasraf))
- Auth failure log levels reclassified — wrong password is WARN, system errors stay ERROR
  ([@aydasraf](https://github.com/aydasraf))
- Okta userinfo endpoint failures reclassified from WARN to ERROR (upstream system error)
  ([@aydasraf](https://github.com/aydasraf))
- Malformed Authorization header returns 401 instead of 500
  ([@aydasraf](https://github.com/aydasraf))
- url.original includes full path + query string, sanitized (extended: password, secret, client_secret)
  ([@aydasraf](https://github.com/aydasraf))
- Hot-path INFO logging downgraded to DEBUG (MemberSlice rewrite, cache hits, slow fetches, FORBIDDEN)
  ([@aydasraf](https://github.com/aydasraf))
- Expired cooldown blocks now invalidate the metadata cache (L1 + L2)
  ([@aydasraf](https://github.com/aydasraf))
- BIGSERIAL sequence repair after bulk backfills (V117)
  ([@aydasraf](https://github.com/aydasraf))
- SAVEPOINT isolation in DbConsumer — single-event failures no longer poison the batch
  ([@aydasraf](https://github.com/aydasraf))
- 404 log noise reduced — per-member 404s at DEBUG, aggregate miss at WARN
  ([@aydasraf](https://github.com/aydasraf))

### 🔒 Security

- UI dependencies pinned to exact versions (supply-chain hardening)
  ([@aydasraf](https://github.com/aydasraf))
- .npmrc enforces save-exact, package-lock, engine-strict
  ([@aydasraf](https://github.com/aydasraf))
- vite upgraded to patched release, clearing dev-server advisories
  ([@aydasraf](https://github.com/aydasraf))
- npm audit reports zero vulnerabilities
  ([@aydasraf](https://github.com/aydasraf))
- Java dependencies refreshed to current stable within major lines
  ([@aydasraf](https://github.com/aydasraf))
- Passwords hashed with bcrypt
  ([@aydasraf](https://github.com/aydasraf))

### 📈 Performance

- Index-miss fanout restricted to proxy-type members only
  ([@aydasraf](https://github.com/aydasraf))

---

## Version 2.0.7

### 🌟 New features

- JWT JTI allowlist — forged tokens rejected even when HMAC secret is known
  ([@aydasraf](https://github.com/aydasraf))
- Per-repo cooldown overrides with three-tier priority (per-repo > per-type > global)
  ([@aydasraf](https://github.com/aydasraf))
- `ArtifactNameParser` drives `locateByName()` for all adapters; `locate()` removed from hot path
  ([@aydasraf](https://github.com/aydasraf))
- Dark/light theme switch with corrected color palette
  ([@turanmahmudov-auto1](https://github.com/turanmahmudov-auto1))
- Sort artifacts by name in repository browser
  ([@turanmahmudov-auto1](https://github.com/turanmahmudov-auto1))

### 🔧 Bug fixes

- Auth redirect loop — API client aligned to localStorage
  ([@aydasraf](https://github.com/aydasraf))
- Dashboard zeros for non-admin users — stats and settings fetched independently
  ([@aydasraf](https://github.com/aydasraf))
- Grafana URL shown to all authenticated users
  ([@aydasraf](https://github.com/aydasraf))
- PHP Composer `DownloadArchiveSlice` returns 404 instead of 500 when artifact missing
  ([@aydasraf](https://github.com/aydasraf))

---

## Version 2.0.5

### 🔧 Bug fixes

- Cooldown unblock now invalidates metadata cache
  ([@aydasraf](https://github.com/aydasraf))
- Maven 500 for repo names containing dots (e.g. `atlassian.com`)
  ([@aydasraf](https://github.com/aydasraf))
- Proxy returns 404 (not 503) when upstream responds with 4xx
  ([@aydasraf](https://github.com/aydasraf))
- Show minutes in cooldown remaining time when < 1h
  ([@aydasraf](https://github.com/aydasraf))
- Persist Grafana URL via settings API
  ([@aydasraf](https://github.com/aydasraf))

### 🌟 New features

- pg_cron hourly DELETE job for expired cooldown rows + partial index
  ([@aydasraf](https://github.com/aydasraf))
- TB and PB tiers in dashboard storage display
  ([@aydasraf](https://github.com/aydasraf))

### 🔒 Security

- log4j 2.25.3, postgresql 42.7.7, jetty 11.0.26, commons-fileupload 1.6.0 (CVE-2025-48976), happy-dom 20.x (RCE fix)
  ([@aydasraf](https://github.com/aydasraf))

---

## Version 2.0.0

### 🌟 New features

- Complete rebrand from Artipie to Pantera — packages, classes, configs, Docker, Grafana
  ([@aydasraf](https://github.com/aydasraf))
- Vue 3 management UI with repository browser, user/role admin, dashboard
  ([@aydasraf](https://github.com/aydasraf))
- PostgreSQL-backed settings with Flyway migrations (replaces YAML-only)
  ([@aydasraf](https://github.com/aydasraf))
- HA clustering with Valkey pub/sub and multi-node state sync
  ([@aydasraf](https://github.com/aydasraf))
- Quartz scheduler for background jobs
  ([@aydasraf](https://github.com/aydasraf))
- ECS-structured JSON logging with Log4j2 EcsLayout
  ([@aydasraf](https://github.com/aydasraf))
- S3 storage optimizations (streaming, multipart upload)
  ([@aydasraf](https://github.com/aydasraf))
- Auth provider renamed from "artipie" to "local" (V102 migration)
  ([@aydasraf](https://github.com/aydasraf))

---

*Prior to v2.0.0, this project was known as [Artipie](https://github.com/artipie/artipie) (releases 0.20–0.23). See the Artipie repository for historical changelogs.*
