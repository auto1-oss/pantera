# Upgrade Procedures

> **Guide:** Admin Guide | **Section:** Upgrade Procedures

This page covers the process for upgrading Pantera to a new version, including pre-upgrade checks, upgrade steps, database migrations, and rollback procedures.

---

## Version-Specific Notes

### Upgrading to 2.3.0

2.3.0 contains everything shipped up to 2.2.21. At start Flyway runs every migration the database has not run yet: 2.2.10 ends at `V146`, 2.2.11 to 2.2.13 at `V147`, 2.2.14 at `V148`, 2.2.15 to 2.2.20 at `V153`, and 2.2.21 at `V159`. The notes to read depend on the release you run:

- **Coming from 2.2.21:** no database action. The 2.2.x notes below are already in effect.
- **Coming from 2.2.16 to 2.2.20:** read [Upgrading to 2.2.21](#upgrading-to-2221) first: migrations `V154` to `V159` run at start, and its notes apply.
- **Coming from 2.2.14 or 2.2.15:** read [Upgrading to 2.2.16](#upgrading-to-2216) and [Upgrading to 2.2.21](#upgrading-to-2221) first: migrations `V149` (from 2.2.14) or `V154` (from 2.2.15) to `V159` run at start.
- **Coming from 2.2.10 to 2.2.13:** read [Upgrading to 2.2.14](#upgrading-to-2214) first: its migrations (`V147` from 2.2.10, then `V148`) run at start, and its notes on repository rename and delete apply. Then follow the bullet for 2.2.14 or 2.2.15.
- **Coming from 2.2.9 or earlier:** read [Upgrading to 2.2.10](#upgrading-to-2210) first — every note there applies to an upgrade straight to 2.3.0, including the `V116` checksum fix for a database that first ran `V116` under 2.2.9 (run the `UPDATE` before starting 2.3.0) and the `immutable` default for YAML-only deployments. Coming from 2.2.8 or earlier, skip 2.2.9.

**No database migration of its own.** 2.3.0 adds no Flyway migration beyond 2.2.21's `V159` (the highest version is `V159`), and an existing `pantera.yml`, repository YAMLs and environment load unchanged. The storage and download features are opt-in per storage/repository:

- **Index-accelerated S3 cache** (`cache.mode: index`) — serves cache hits from an in-memory index with async durable write-back and byte-bounded LRU/LFU eviction. Default is unchanged (`mode: disk`, the prior disk cache). See [Index Cache Mode](storage-backends.md#index-cache-mode-cachemode-index).
- **S3-API-compatible backends** — the S3 backend also targets MinIO, Cloudflare R2, Backblaze B2, Wasabi, Ceph/RADOS Gateway, or GCS's S3-interop endpoint via `endpoint`/`region`/`path-style`/`credentials`; `storage-class` selects the object storage class. See [S3-API-Compatible Object Stores](storage-backends.md#s3-api-compatible-object-stores).
- **Presigned direct-download** — a per-repository `download-mode` (`stream` default / `redirect` / `auto`) can `302` binary artifact GETs on hosted repositories to a time-limited object-store URL (`presign-ttl-seconds`, default `600`), removing Pantera from the byte path; metadata is never redirected, `conan` and all proxy/group repositories keep streaming, and a redirect falls back to streaming when the object is not durably stored or the storage has no presigner. Clients must be able to reach the object store directly before you enable it. See [Presigned Direct-Download](storage-backends.md#presigned-direct-download-ws17).

Leave these keys unset to upgrade with no functional change. Behavior that changes without any configuration:

- **Maven/Gradle release immutability follows the repository's `immutable` setting** (default on, as in 2.2.10). `releaseImmutable`, the Maven-only key of 2.3.0 pre-releases, is still read as a deprecated alias, but only when `immutable` is absent; replace `releaseImmutable: false` with `immutable: false` (the UI does this when the repository is saved). `verifyPgp` (PGP-verified quarantine against the `/api/v1/admin/pgp-keys` keyring) stays off unless enabled.
- **Docker manifest `GET`/`HEAD` honour the client's `Accept` header** and answer `406` when the stored manifest's media type is not acceptable; an absent `Accept` or `*/*` is unaffected. Registry API deletes (shipped in 2.2.10) also maintain the OCI 1.1 referrers index: deleting a referrer manifest by digest removes it from `GET .../referrers/<digest>`.
- **`go-proxy` proxies the Go checksum database** (`/sumdb/...`) to its upstream, so clients can keep `GOSUMDB` at its default; `go` and `go-group` repositories answer `404` for `/sumdb/`.
- **Per-node event draining.** Each node drains its own artifact-events queue and proxy package processors on a local scheduler instead of the cluster-shared Quartz job store; a Quartz firing that lands on a node without the job's dependencies is skipped and logged (`event.action=job_skip_unresolved`) rather than deleting the job. No operator action is required.

### Upgrading to 2.2.21

- **A user who must change the password is refused on the API, API tokens included.** Before 2.2.21 only the UI enforced the change; from 2.2.21 the server refuses every `/api/v1/*` request of such a user with `403 PASSWORD_CHANGE_REQUIRED`, except `GET /api/v1/auth/me`, `POST /api/v1/auth/refresh` and the change of the own password (see [Authentication](authentication.md#what-the-api-answers-until-the-password-is-changed)). Repository requests are not affected. Before the upgrade, find these users:

  ```sql
  SELECT username FROM users WHERE must_change_password;
  ```

  A script or integration that uses one of them on the API stops working until the password is changed: sign in to the UI as that user, or call the change with the current password. The change takes the database user's current password as `old_pass`:

  ```bash
  curl -X POST http://pantera-host:8086/api/v1/users/admin/password \
    -H "Authorization: Bearer $TOKEN" \
    -H "Content-Type: application/json" \
    -d '{"old_pass": "<current password>", "new_pass": "<new password>"}'
  ```

  The change revokes the user's tokens, as every password change does: give the script a new API token made after it. Each refused request logs an `INFO` record with `event.reason: password_change_required` and the user's name (see [Logging](logging.md#management-api-refusals-for-a-password-change)).
- **Users of `security/users` that 2.2.0 to 2.2.20 imported into the database.** On a server with a database, those versions stored the password of a `type: plain` user file as a bcrypt hash of its own bcrypt hash, so the user could not sign in, and a `type: sha256` user so that the digest in the file signed in instead of the password. 2.2.21 imports both right, but the import runs once per database. So at each start 2.2.21 checks the users of `security/users` against what that import stored, until a check finds every user matching:
  - A `sha256` user whose file holds a digest (64 lower-case hex characters) that the stored hash matches signs in with the password from then on, and with the digest as before. The stored hash is not changed, so 2.2.20 nodes still accept the digest; migration `V159` adds the column `users.digest_hash`, which 2.2.20 does not read. One `WARN` (`event.action: imported_password_repair`) names these users, at the start that marks them.
  - Signing in with the digest is deprecated and will be removed in a later release. Each such sign-in logs a `WARN` (`event.action: digest_sign_in`, with `user.name`), at most once an hour per user and node: move these clients to the password.
  - No password is reset. One `WARN` per start (`event.action: imported_password_check`) names the users whose stored password does not match their file: a `plain` user of the earlier import, a `sha256` file whose `pass` is not 64 lower-case hex characters (what it holds keeps signing in, as before), or a user whose password was set again since.

  For each user it names who cannot sign in, an administrator sets the password again: **Reset password** on the user's page in the UI, or:

  ```bash
  curl -X POST http://pantera-host:8086/api/v1/users/alice/password \
    -H "Authorization: Bearer $TOKEN" \
    -H "Content-Type: application/json" \
    -d '{"new_pass": "<new password>"}'
  ```

  The new password must meet the password policy. A user who is no longer needed can be deleted instead. With a database the file of a user is read only by the import, which does not run again, and by this check, so changing the file changes no password: once the password is set, remove the file from `security/users` to leave the user out of the warning. A `sha256` user named because the file holds no digest may keep signing in with what the file holds, as before.

  **If no administrator can sign in**, for example when the only one is `security/users/admin.yaml` with a `plain` password: a start creates the bootstrap administrator only when no user is named `admin` and no user holds the `admin` role. Delete each administrator who cannot sign in from the database (their role assignments go with them), then restart one node:

  ```sql
  DELETE FROM users WHERE username = 'admin';
  ```

  That start creates `admin` with the password from `PANTERA_BOOTSTRAP_ADMIN_PASSWORD`, or a generated one in `<pantera.home>/bootstrap-admin-password` (see [Authentication](authentication.md)), to be changed at the first sign-in. Then set the other passwords again, and create the deleted users again in the UI or the API: the import does not run again. An administrator who signs in through SSO can set the passwords too.
- **A user file with `enabled: false` was imported as an enabled user.** 2.2.21 imports it disabled, and an import never enables a user the database has disabled, but on a database an earlier version imported the users keep their state. List those files and disable the users in the UI or with `POST /api/v1/users/<name>/disable`:

  ```bash
  grep -il 'enabled: *false' /var/pantera/security/users/*.y*ml
  ```
- **A database that 2.0 or 2.1 imported is imported again once.** Its stored import version is lower than that of 2.2, so the first 2.2 start imports `security/users` again. 2.2.21 adds the users of new files and keeps the password and the enabled state of the users it finds, where 2.2.0 to 2.2.20 overwrote them. The email, the provider and the roles a file gives are still written to a user it finds. A local user that the database holds without a password stays without one, whatever its file holds: no password signs it in, the empty one included. The import names each such user in a `WARN` of its own (`event.action: imported_password_check`, with `user.name`), and so does the check at start above for a user of `security/users` that an earlier import stored without a password. Set the password of each user it names: **Reset password** on the user's page in the UI, or `POST /api/v1/users/<name>/password`.
- **Rolling back to 2.2.20.** Nothing that 2.2.21 stores stops a user from signing in on 2.2.20: a `plain` password is one bcrypt hash, which 2.2.20 reads, and a `sha256` user keeps the hash 2.2.20 reads, so the digest signs in there and the password does not, as before. 2.2.20 ignores `users.digest_hash`, and its Flyway skips `V158` to `V160`, which it does not know. A password that 2.2.20 sets for a `sha256` user ends signing in with the digest on 2.2.21, which then checks that password. During a rolling upgrade the same holds per node: a `sha256` user signs in with the password only on 2.2.21 nodes.
- **Cooldown of `file-proxy` files after a rollback to 2.2.20.** 2.2.20 looks a file up under `latest` only. An unblock holds: one made before the upgrade is kept under `latest` by `V158`, and one made on 2.2.21 is written under `latest` as well. A block that 2.2.21 wrote, under the file name, is not seen by 2.2.20: on its next cache miss of that file, 2.2.20 checks the file again from its release date and blocks it under `latest` while it is still inside the cooldown window, as for any file it has no row for. The admin cooldown list and history of 2.2.20 show the file name as the version of the rows 2.2.21 wrote or `V158` renamed.
- **Do not start 2.2.20 and 2.2.21 nodes at the same time on an empty database.** Both import `security/users`, and for each user the last write wins: a `plain` user that a 2.2.20 node writes last cannot sign in. If that node also writes the end of the import last, 2.2.21 names the user at each start; if a 2.2.21 node writes it last, nothing names the user. Start a new installation with 2.2.21 nodes only, or with one node first.
- **Migration `V158` reads the whole cooldown history once.** It renames the cooldown blocks and history of `file-proxy` repositories from the version `latest` to the file name, and copies their manual unblocks under the file name, keeping them under `latest` as well. The live blocks are few, but the history table (`artifact_cooldowns_history`) has no index on the repository type, so the first node to start 2.2.21 scans it once, and holds the migration lock while it does. On a large history, plan the first start for a quiet time; the other nodes wait for the lock and then skip the migration.
- **Migration `V160` builds an index on `login_failures`.** It is built without `CONCURRENTLY`, so while it builds, sign-ins that record or clear a failed login wait. The table holds a row for every name and address that failed to sign in and has not signed in successfully since (2.2.21 is the first version that also removes rows by time), so the build time is proportional to its size: a moment on most installs. Check `SELECT count(*) FROM login_failures;` and, on a large table, plan the first start for a quiet time.
- **With a database the `env` provider is ignored.** Before the upgrade, create a database user for whoever signs in with `PANTERA_USER_NAME` and `PANTERA_USER_PASS`, or use the bootstrap administrator, and remove `type: env` from `credentials`. While the entry is there, the start logs a `WARN` with `event.reason: env_ignored_with_database`. A passwordless database user of that name no longer gives roles.
- **A port that cannot be bound ends the process with status 1.** Check that the API port (`--api-port`, default `8086`), the configured metrics port and every repository `port` are free on each node. 2.2.20 ran without the listener; 2.2.21 logs an `ERROR` (`event.action: server_start`, `event.outcome: failure`, `url.port`; a repository port logs `event.action: repo_start` with `repository.name` and `destination.port`) and exits, and a restart policy restarts it until the port is free.
- **During a rolling upgrade, 2.2.20 nodes still block `file-proxy` files under `latest`.** Each node looks a file up under its own name only: 2.2.21 under the file name, 2.2.20 under `latest`, so a file can be blocked twice, once per version, and such a block written by a 2.2.20 node shows the version `latest` in the admin cooldown list. Unblock on a 2.2.21 node: an unblock there, by the file name or by `latest`, releases both blocks, and writes the unblock under the name that has no row yet, so it holds on every node, and after a rollback. An unblock on a 2.2.20 node releases only the `latest` block: 2.2.21 nodes keep refusing the file until it is unblocked again on a 2.2.21 node.
- **npm and PyPI files cached inside the cooldown window before the upgrade stay cached.** Up to 2.2.20 an npm tarball or a PyPI file asked for before its version list (as `npm ci` and `uv sync` do from a lock file) was fetched without a release date and cached, and a cached file is served without a check. 2.2.21 judges such a file before fetching it, but does not look at what is cached already. This lists the cached versions that a version list blocks now (index rows carry the [repository key](repository-lifecycle.md#repository-key)); it holds only versions that a client asked a version list for:

  ```sql
  SELECT c.repo_name, c.artifact, c.version, to_timestamp(c.blocked_until / 1000) AS blocked_until
  FROM artifact_cooldowns c
  JOIN repositories r ON r.name = c.repo_name
  JOIN artifacts a ON a.repo_name = r.repo_key AND a.name = c.artifact AND a.version = c.version
  WHERE c.status = 'ACTIVE'
  ORDER BY c.repo_name, c.artifact;
  ```

  Delete the ones you do not want served with [`DELETE /api/v1/repositories/:name/artifacts`](../rest-api-reference.md#delete-apiv1repositoriesnameartifacts); the next request for the file is judged again.
- **HTTP/3 is removed.** HTTP/3 is not available in 2.2.x: 2.2.21 has neither the HTTP/3 listener of a repository nor the HTTP/3 option of the outbound HTTP client. The settings are ignored: a repository's `http3: true` and its `http_client.http3: true` log a `WARN` (`event.action: http3_unavailable`, with `repository.name`) at every start of the repository, and `meta.http_client.http3: true` of `pantera.yml` logs one at server start; `http3_ssl` is not read. Before or after the upgrade:
  - Find the repositories that set it, for example `grep -lE '^\s*http3:' /var/pantera/repo/*.y*ml` on a server without a database, or the repository configurations in the admin UI, and remove `http3`, `http3_ssl` and `http_client.http3`. Remove `http3` from `meta.http_client` of `pantera.yml`.
  - A repository that had `http3: true` was served on its `port` over UDP only. From 2.2.21 it is served on the same port over TCP, in cleartext HTTP/1.1 and HTTP/2, as every repository port: publish and allow that port for TCP, terminate TLS in front of it (a load balancer TLS listener or a reverse proxy), and point clients at that address.
  - A repository with `http3: true` whose `port` is also the main port, the API port, the metrics port or the `port` of another repository is not started on that port: the number was a UDP port beside a TCP one, and now both would be TCP. Pantera logs an `ERROR` (`event.action: repo_start`, `event.reason: http3_port_shared`) that names the other user of the port, and starts everything else. Give the repository a port of its own before the upgrade.
  - The UDP port mapping, firewall or security group rule, and load-balancer UDP listener opened for HTTP/3 can be removed, and so can a raised `net.core.rmem_max` that was there only for HTTP/3. See [HTTP/3 Protocol Support](../configuration-reference.md#26-http3-protocol-support).
- **The image runs on Debian 13 and has no shell.** The base moves from Alpine (`eclipse-temurin:21.0.13.1_2-jre-alpine`) to `dhi.io/eclipse-temurin:21.0.13.1-debian13`, Eclipse Temurin JRE 21 from Docker Hardened Images, the same JDK release. Unchanged: the user and group (`2021:2020`, pantera:pantera), so volumes need no `chown`; the volumes, the ports, `JVM_ARGS`, `ULIMIT_NOFILE`, `ULIMIT_NPROC` and the heap dump name; Java is process 1. Check before the upgrade:
  - Anything that runs a shell or a shell tool in the container fails: `docker exec pantera sh`, `docker exec pantera cat ...`, `curl` in a health check, a `command: ["sh", "-c", ...]` override, an init or sidecar script that runs inside the Pantera container. Use `["CMD", "pantera-health"]` as the Docker health check and an `httpGet` probe on Kubernetes; `jattach` stays for thread dumps, heap dumps and `jcmd`; read files with `docker cp`, and run other tools in a debug container (`docker run --network container:pantera ...`, `kubectl debug`). See [No Shell in the Container](installation.md#no-shell-in-the-container).
  - A command override keeps the argument `"$JVM_ARGS"`, which the entrypoint replaces with the words of `JVM_ARGS` (see [Dockerfile Default Command](../configuration-reference.md#dockerfile-default-command)). An entrypoint override skips the limits and the heap dump name.
  - The Temurin start script is gone: `USE_SYSTEM_CA_CERTS` and certificates mounted on `/certificates` no longer reach the trust store, so an upstream signed by your own certificate authority fails with `PKIX path building failed` (`502`). Build a trust store from the image's certificate authorities plus yours, mount it, and name it in `JAVA_TOOL_OPTIONS`, as the start script did: see [Trusting Your Own Certificate Authorities](installation.md#trusting-your-own-certificate-authorities). The store replaces the JDK's set: one with your authority alone breaks every public upstream. Flags put in `JVM_ARGS` replace its defaults unless you repeat them.
  - `JAVA_HOME` is `/usr/lib/jvm/temurin-21` (was `/opt/java/openjdk`); `jattach` is 2.2 (was 2.1).
  - Building the image from source needs `docker login dhi.io` with a Docker account.

### Upgrading to 2.2.16

- **Role grants left by earlier renames and deletes stay as they are.** On 2.2.14 and 2.2.15 a rename, delete or restore of a repository did not change role grants. The upgrade does not rewrite them: a role can still grant on the old name of a renamed repository, which a repository created later under that name inherits, and on a deleted repository. This query lists the grants to check; move or remove them in the role editor:

  ```sql
  SELECT r.name AS role, t.key AS permission_type, g.key AS granted_on
  FROM roles r
  CROSS JOIN LATERAL jsonb_each(COALESCE(r.permissions -> 'permissions', r.permissions)) AS t(key, value)
  CROSS JOIN LATERAL jsonb_each(CASE WHEN jsonb_typeof(t.value) = 'object' THEN t.value ELSE '{}'::jsonb END) AS g(key, value)
  WHERE g.key NOT LIKE '%*%'
    AND (g.key NOT IN (SELECT name FROM repositories)
         OR g.key IN (SELECT repo_key FROM repositories WHERE name <> repo_key))
  ORDER BY 1, 2, 3;
  ```

### Upgrading to 2.2.14

- **Migration `V148`** adds `repositories.repo_key`, `repository_tombstones`, `repository_aliases` and `repo_jobs`. Every existing repository gets `repo_key = name`; no data moves and no index row changes. The migration touches only the `repositories` table (one row per repository) and is quick whatever the size of the artifact index.
- **Do not rename or delete a repository while nodes of different versions are running.** A 2.2.13 node does not know repository keys: a rename it performs copies the data to a directory named after the new name, which 2.2.14 nodes do not read. Finish the rolling upgrade first.
- **Repository delete answers `202`, never `200`** (with a database), and its data is purged in the background after a restore window of 24 hours (`PANTERA_REPO_DELETE_RETENTION_HOURS`). Scripts that waited for `200` to know the data is gone must follow the purge job instead (`GET /api/v1/repository-jobs/:id`), and pass `retention_hours=0` to purge at once. A delete of a repository that is a member of a group now answers `409` unless `force=true` is given.
- **Rollback.** Before rolling the application back, rename back every repository that was renamed under 2.2.14 (`SELECT name, repo_key FROM repositories WHERE name <> repo_key`): 2.2.13 looks for a repository's data in the directory named after it. Let running purge jobs finish, or restore the deleted repositories.
- After the upgrade, scan for files left by earlier deletes: **Repository Jobs → Unowned storage directories → Scan storages**, or `GET /api/v1/repository-orphans`. See [Repository rename and delete](repository-lifecycle.md#unowned-storage-directories).

### Upgrading to 2.2.10

**Coming from 2.2.8 or earlier: skip 2.2.9.** The 2.2.9 image cannot start against a database created by an earlier release: it shipped a comment edit inside the already-applied migration `V116`, and Flyway stops with `Migration checksum mismatch for migration version 116`. 2.2.10 restores the original file, so upgrade from 2.2.8 directly to 2.2.10 with no database action.

**Coming from 2.2.9:** a database that first ran `V116` under 2.2.9 (a fresh 2.2.9 install, or one where the checksum was rewritten to get 2.2.9 started) recorded the 2.2.9 checksum and fails the same validation against 2.2.10. Before starting 2.2.10, set it back to the original value:

```sql
UPDATE flyway_schema_history SET checksum = -1980887255
 WHERE version = '116' AND checksum = -1336931361;
```

The statement is a no-op on every other database. See [Troubleshooting](troubleshooting.md#startup-failure-migration-checksum-mismatch-for-migration-version-116).

**Overwrite behaviour: the new `immutable` repository setting.** 2.2.10 adds a per-repository `immutable` flag (see [Immutable artifacts](../configuration-reference.md#immutable-artifacts)). A missing key means `true`: a stored artifact is never overwritten. Hosted `maven`, `gradle`, `php`, `go`, `pypi` and `nuget` repositories already refused overwrites, so the default changes nothing for them. Hosted `file`, `npm`, `gem`, `conda`, `deb`, `helm`, `rpm`, `hexpm` and `conan` repositories overwrote on a re-upload (`rpm` with `?override=true`, `hexpm` with `?replace=true`), so:

- **Database-backed deployments:** migration `V146` runs automatically at startup and adds `"immutable": false` to every stored repository of those types that has no `immutable` key, so they keep overwriting. Repositories created after the upgrade are immutable unless created with `immutable: false`. To make an existing repository immutable, tick **Immutable artifacts** on its *Publishing* card in the UI, or send `"immutable": true` in `PUT /api/v1/repositories/:name`. To list the repositories the migration left mutable:

  ```sql
  SELECT name, type FROM repositories WHERE config->'repo'->>'immutable' = 'false';
  ```

- **YAML-only deployments (no database):** there is no migration. Repositories of those types become immutable on upgrade, and a re-upload of an existing artifact is refused (`409 Conflict` for most, `422` for Hex, `404` from Conan's `upload_urls`). Before upgrading, add `immutable: false` under `repo:` in each repository file that must keep accepting overwrites:

  ```yaml
  repo:
    type: npm
    immutable: false
    storage:
      type: fs
      path: /var/pantera/data
  ```

- A `PUT /api/v1/repositories/:name` replaces the whole configuration. Automation that writes repository configurations must include `"immutable": false` where it is wanted, or the repository becomes immutable on the next write.

**`delete` now covers HTTP `DELETE` on repository URLs.** Users holding `delete` (or `*`) in `adapter_basic_permissions` on a repository can now delete artifacts with `DELETE /<repo>/<path>` on local repositories, and evict cached files with the same request on `file`, `maven`, `gradle`, `npm`, `pypi`, `go` and `php` proxies, which answered `405` before. Review roles that grant `delete` or `*` on repositories, in particular `"*": ["*"]`.

**Docker roles with `*` gain `delete`.** The new `delete` action in `docker_repository_permissions` enables `DELETE /v2/<repo>/<image>/manifests/<reference>` and `.../blobs/<digest>` on local `docker` repositories. `*` includes it, so a role granted `["*"]` can now delete images and tags. Replace `*` with `["pull", "push", "overwrite"]` in roles that must not delete. `docker-proxy` and `docker-group` repositories still answer `405 UNSUPPORTED` to these requests.

**UI:** deploy the 2.2.10 `pantera-ui` together with the backend. Older UI builds do not show the *Publishing* card, and their role editor does not offer the Docker `delete` action.

---

## Pre-Upgrade Checklist

Before upgrading, complete the following:

| Step | Action | Verified |
|------|--------|----------|
| 1 | Review the release notes for the target version | |
| 2 | Back up the PostgreSQL database (see [Backup and Recovery](backup-and-recovery.md)) | |
| 3 | Back up configuration files (pantera.yml, repo YAMLs, security files) | |
| 4 | Test the upgrade in a staging environment first | |
| 5 | Verify sufficient disk space for database migrations | |
| 6 | Schedule a maintenance window (if zero-downtime is not possible) | |
| 7 | Note the current version for potential rollback | |
| 8 | Verify health check passes on current version | |

### Pre-Upgrade Database Backup

```bash
pg_dump \
  -h pantera-db -p 5432 \
  -U pantera -d pantera \
  -Fc --no-owner --no-acl \
  -f pantera-pre-upgrade-$(date +%Y%m%d-%H%M%S).dump
```

### Note Current Version

```bash
curl http://localhost:8080/.version
# Record the current version for rollback reference
```

---

## Upgrade Steps

### Docker Compose Upgrade

**Step 1: Pull the new image.**

```bash
docker pull pantera:2.0.0
```

Or build from source (from 2.2.21 the base images come from Docker Hardened Images: `docker login dhi.io` once, with a Docker account):

```bash
cd pantera
git fetch --all
git checkout v2.0.0
mvn clean package -DskipTests
cd pantera-main
docker build -t pantera:2.0.0 --build-arg JAR_FILE=pantera-main-2.0.0.jar .
```

**Step 2: Update the .env file.**

```bash
# In your docker-compose directory
sed -i 's/PANTERA_VERSION=.*/PANTERA_VERSION=2.0.0/' .env
```

**Step 3: Stop the current instance.**

```bash
docker compose stop pantera
```

**Step 4: Start the new version.**

```bash
docker compose up -d pantera
```

**Step 5: Verify the upgrade.**

```bash
# Health check
curl http://localhost:8080/.health

# Version check
curl http://localhost:8080/.version

# API health check
curl http://localhost:8086/api/v1/health

# Check logs for startup errors
docker logs --tail 50 pantera
```

### Docker Standalone Upgrade

```bash
# Stop the current container
docker stop pantera
docker rm pantera

# Start with the new image (use your existing run command with new tag)
docker run -d \
  --name pantera \
  -p 8080:8080 -p 8086:8086 -p 8087:8087 \
  -v /path/to/pantera.yml:/etc/pantera/pantera.yml \
  -v /path/to/data:/var/pantera \
  -v /path/to/jwt-private.pem:/etc/pantera/jwt-private.pem:ro \
  -v /path/to/jwt-public.pem:/etc/pantera/jwt-public.pem:ro \
  -e JWT_PRIVATE_KEY_PATH=/etc/pantera/jwt-private.pem \
  -e JWT_PUBLIC_KEY_PATH=/etc/pantera/jwt-public.pem \
  pantera:2.1.2
```

### JAR Upgrade

```bash
# Stop the current instance
systemctl stop pantera

# Replace JAR and dependencies
cd pantera
git fetch --all
git checkout v2.0.0
mvn clean package -DskipTests
cp pantera-main/target/pantera-main-2.0.0.jar /usr/lib/pantera/pantera.jar
cp -r pantera-main/target/dependency/* /usr/lib/pantera/lib/

# Start the new version
systemctl start pantera
```

### HA (Rolling Upgrade)

For zero-downtime upgrades in HA deployments:

1. Remove Node 1 from the load balancer.
2. Stop Pantera on Node 1.
3. Deploy the new version on Node 1.
4. Start Pantera on Node 1.
5. Verify health check passes on Node 1.
6. Add Node 1 back to the load balancer.
7. Repeat for Node 2, Node 3, etc.

Database migrations run on the first node that starts with the new version. Subsequent nodes detect that migrations have already been applied and skip them.

**Token revocations while versions are mixed (upgrading to 2.2.9 from an earlier release).** Revocations (sign-out, password change, `revoke-user`, API-token revoke) keep propagating in both directions during the rollout: a 2.2.9 node publishes each revocation in both the 2.2.9 message format and the earlier one, and it still applies messages from nodes not yet upgraded. The earlier release handles what it receives its own way: it records the revocation at the time it receives the message and keeps it for 2 hours, and it rejects every session of a revoked user on that node for those 2 hours, including one opened after the revocation. When a 2.2.9 node restarts, it reloads each user revocation that an earlier release wrote to Valkey as a revocation of every token issued before the restart. To keep this window short, finish the rollout promptly.

**Valkey cache keys while versions are mixed (upgrading to 2.2.14 from an earlier release).** 2.2.14 writes the cooldown-filtered metadata envelopes and the negative (404) cache under new keys (`metadata:...:{variant}.v2:{package}` with the index `metadata-idx:{package}`; `negative2:...` with the index `negative2-idx:{name}`) and does not read the keys an earlier release wrote: both caches start cold on the upgraded nodes, and the old keys expire by their TTL — no manual cleanup is needed. Invalidations keep reaching both key sets during the rollout: a 2.2.14 node also deletes the earlier release's keys of the package or artifact it invalidates (for the negative cache with the keyspace `SCAN` the earlier release used, for 24 hours after the first 2.2.14 node started; for metadata envelopes by key name, for the repositories that node has served), and it applies the invalidations that nodes not yet upgraded publish. Finish the rollout within 24 hours; after that, no upload or metadata refresh scans the Valkey keyspace.

---

## Database Migrations

Pantera uses Flyway for automatic database schema migrations. Migrations are applied at startup before the application begins serving requests.

### Migration Files

Migrations are located in `pantera-main/src/main/resources/db/migration/`:

| Migration | Description |
|-----------|-------------|
| `V100__create_settings_tables.sql` | Creates `repositories`, `users`, `roles`, `user_roles`, `storage_aliases`, `auth_providers` tables |
| `V101__create_user_tokens_table.sql` | Creates `user_tokens` table for API token management |
| `V102__rename_artipie_auth_provider_to_local.sql` | Renames legacy auth provider values |
| `V103__rename_artipie_nodes_to_pantera_nodes.sql` | Renames node registry table |
| `V104__performance_indexes.sql` | Adds performance indexes identified by production audit |

### How Migrations Work

1. On startup, Pantera checks the `flyway_schema_history` table in PostgreSQL.
2. Any migrations not yet recorded are applied in version order.
3. Each migration runs within a transaction -- it either succeeds completely or rolls back.
4. After successful migration, the version is recorded in `flyway_schema_history`.
5. If a migration fails, Pantera will not start. Check the logs for the specific error.

### Checking Migration Status

Connect to the database and query:

```sql
SELECT version, description, installed_on, success
FROM flyway_schema_history
ORDER BY installed_rank;
```

### Migration Failure Recovery

If a migration fails:

1. Check the Pantera startup logs for the specific SQL error.
2. Fix the underlying issue (e.g., insufficient disk space, permission problems).
3. If the migration is partially applied, you may need to restore from the pre-upgrade backup.
4. After fixing the issue, restart Pantera to retry the migration.

---

## Rollback Procedures

### Rolling Back the Application

If the new version has issues, roll back to the previous version:

**Docker Compose:**

```bash
# Update .env to the previous version
sed -i 's/PANTERA_VERSION=.*/PANTERA_VERSION=1.21.0/' .env

# Restart
docker compose stop pantera
docker compose up -d pantera
```

**Docker Standalone:**

```bash
docker stop pantera
docker rm pantera
# Start with the previous image tag
docker run -d --name pantera ... pantera:1.21.0
```

### Rolling Back Database Migrations

If the new version applied database migrations that are incompatible with the previous version:

1. **Stop Pantera.**
2. **Restore the database from the pre-upgrade backup:**

```bash
# Drop and recreate the database
dropdb -h pantera-db -U pantera pantera
createdb -h pantera-db -U pantera pantera

# Restore from backup
pg_restore \
  -h pantera-db -p 5432 \
  -U pantera -d pantera \
  --no-owner --no-acl \
  pantera-pre-upgrade-backup.dump
```

3. **Start the previous version of Pantera.**

Most Pantera migrations are additive (adding tables, columns, or indexes) and do not break backward compatibility. Check the release notes to determine if a database rollback is necessary.

---

## Version Compatibility

### General Compatibility Rules

- **Minor version upgrades** (e.g., 1.21.0 to 2.0.0): Generally safe. Migrations are additive. The previous version usually works with the new schema.
- **Major version upgrades** (e.g., 1.x to 2.x): May include breaking schema changes. Always test in staging and keep a database backup.
- **Skipping versions**: Flyway applies all missing migrations in order. Skipping from 1.19.0 to 2.0.0 applies V100 through V104 sequentially.

### Configuration Compatibility

New versions may introduce new configuration keys with sensible defaults. Existing `pantera.yml` files generally work without modification. Review release notes for:

- New required configuration keys (rare)
- Deprecated keys that should be updated
- Changed default values

### JWT Token Compatibility

> **Breaking change in v2.1.0:** JWT signing has switched from HS256 (shared secret) to RS256 (asymmetric key pair). All existing tokens are invalidated on upgrade. See the [JWT Migration Steps](#jwt-migration-hs256-to-rs256) section below for the required configuration changes.

> **v2.2.5 requires a DB migration and a UI redeploy.** `V137__client_base_url_settings.sql` adds the `trust_forwarded_headers` / `client_base_host_allowlist` admin settings (additive; runs automatically at startup like any other Flyway migration). `pantera-ui` must be redeployed alongside the backend — the new Settings page card (forwarded-header trust / host allowlist) requires the matching UI build; running the 2.2.5 backend against an older UI build simply hides the new card, it is not unsafe, but the setting is only reachable via the raw `GET`/`PUT /api/v1/admin/client-base-url-settings` API until the UI catches up.


> **v2.2.6 needs no migration, but redeploy `pantera-ui` with the backend.** The
> repository form previously rebuilt each repo's config from the fields it
> modelled, so saving a repository through the old UI dropped keys it did not
> show (`url`, `path`, the `deb`/`rpm` `settings` block) -- an older UI build
> against a 2.2.6 backend still does. Redeploying the UI is the fix; to find
> repositories whose `url:` was lost or points at a stale host, run
> `scripts/audit-repo-base-urls.sh` (reports by default, `--apply` to clear).
> Hosted `npm` repositories no longer require `url:` -- existing ones keep
> working unchanged, since a configured `url:` still wins.

> **v2.2.10 needs no migration.** Hosted `php` and `php-proxy` repositories no
> longer require `url:`: served `dist.url`, `metadata-url` and `available-packages-url` are
> re-rooted at the base resolved per request, including `dist.url` values
> stored earlier under another host, so no metadata has to be rewritten.
> Repositories with a `url:` (or the older `settings.url`) keep serving that
> host. To move Composer clients off a stale host, clear (or update) it on the
> hosted `php` repository and on the `php-group` clients address; the next
> `composer update` writes the new links into `composer.lock`.

---

## JWT Migration (HS256 to RS256)

Pantera v2.1.0 replaces HMAC-SHA256 (HS256) JWT signing with RSA-SHA256 (RS256). This is a **hard cutover** -- the old `meta.jwt.secret` field is no longer recognized and will cause a startup failure.

### Why a Hard Cutover?

The HS256 shared secret in the open-source repository defaulted to `"some secret"`, meaning any user familiar with the public codebase could forge arbitrary JWTs. Keeping HS256 alive during a transition period would maintain this vulnerability. All pre-upgrade tokens must therefore be invalidated.

### Migration Steps

**Step 1: Generate an RSA key pair (on the Pantera host or a secure machine).**

```bash
openssl genrsa -out /etc/pantera/jwt-private.pem 2048
openssl rsa -in /etc/pantera/jwt-private.pem -pubout -out /etc/pantera/jwt-public.pem
chmod 600 /etc/pantera/jwt-private.pem
chmod 644 /etc/pantera/jwt-public.pem
```

For HA deployments, copy both PEM files to all nodes (or mount from shared storage).

**Step 2: Update `pantera.yml`.**

Remove the old field:

```yaml
# REMOVE THIS:
meta:
  jwt:
    secret: ${JWT_SECRET}
    expires: true
    expiry-seconds: 86400
```

Add the new fields:

```yaml
meta:
  jwt:
    private-key-path: ${JWT_PRIVATE_KEY_PATH}
    public-key-path: ${JWT_PUBLIC_KEY_PATH}
    access-token-expiry-seconds: 3600
    refresh-token-expiry-seconds: 604800
```

**Step 3: Update environment variables.**

| Old variable | New variables |
|---|---|
| `JWT_SECRET` | `JWT_PRIVATE_KEY_PATH`, `JWT_PUBLIC_KEY_PATH` |

For Docker Compose, in `.env`:

```ini
# Remove:
# JWT_SECRET=your-old-secret

# Add:
JWT_PRIVATE_KEY_PATH=/etc/pantera/jwt-private.pem
JWT_PUBLIC_KEY_PATH=/etc/pantera/jwt-public.pem
```

And mount the key files in `docker-compose.yml`:

```yaml
services:
  pantera:
    volumes:
      - /path/to/jwt-private.pem:/etc/pantera/jwt-private.pem:ro
      - /path/to/jwt-public.pem:/etc/pantera/jwt-public.pem:ro
```

**Step 4: Notify users.**

All existing tokens (HS256-signed) are invalid after the upgrade. Users must:

1. Log in again via `POST /api/v1/auth/token` or the Management UI.
2. Re-generate API tokens for CI/CD pipelines: `POST /api/v1/auth/token/generate`.
3. Update stored tokens in Maven `settings.xml`, `.npmrc`, `pip.conf`, Docker credential stores, etc.

Send users the updated [Getting Started](../user-guide/getting-started.md) guide before the maintenance window.

**Step 5: Verify.**

After starting the new version, confirm RS256 is active:

```bash
# The alg header in the token should be "RS256", not "HS256"
curl -s -X POST http://localhost:8086/api/v1/auth/token \
  -H "Content-Type: application/json" \
  -d '{"name":"admin","pass":"changeme"}' | jq -r '.token' | \
  cut -d. -f1 | base64 -d 2>/dev/null | jq .
# Expect: {"alg":"RS256","typ":"JWT"}
```

---

## Post-Upgrade Verification

After upgrading, verify the following:

```bash
# 1. Health checks
curl http://localhost:8080/.health
curl http://localhost:8086/api/v1/health

# 2. Version
curl http://localhost:8080/.version

# 3. Authentication
curl -X POST http://localhost:8086/api/v1/auth/token \
  -H "Content-Type: application/json" \
  -d '{"name":"admin","pass":"changeme"}'

# 4. Repository listing
curl http://localhost:8086/api/v1/repositories \
  -H "Authorization: Bearer $TOKEN"

# 5. Search
curl "http://localhost:8086/api/v1/search?q=test" \
  -H "Authorization: Bearer $TOKEN"

# 6. Artifact access (test a known artifact)
curl -I http://localhost:8080/maven-central/org/example/lib/1.0/lib-1.0.jar

# 7. Check for errors in logs
docker logs --tail 100 pantera | jq 'select(.["log.level"] == "ERROR")'
```

---

## Related Pages

- [Backup and Recovery](backup-and-recovery.md) -- Backup procedures required before upgrade
- [Installation](installation.md) -- Initial deployment reference
- [Troubleshooting](troubleshooting.md) -- Diagnosing post-upgrade issues
- [Monitoring](monitoring.md) -- Verify metrics are flowing after upgrade
