# Upgrade Procedures

> **Guide:** Admin Guide | **Section:** Upgrade Procedures

This page covers the process for upgrading Pantera to a new version, including pre-upgrade checks, upgrade steps, database migrations, and rollback procedures.

---

## Version-Specific Notes

### Upgrading to 2.3.0

2.3.0 contains everything shipped up to 2.2.14. The upgrade path depends on the release you run:

- **Coming from 2.2.14:** no database action. The notes below (migration `V148`, repository delete answering `202`) are already in effect.
- **Coming from 2.2.10 to 2.2.13:** read [Upgrading to 2.2.14](#upgrading-to-2214) first: migrations `V147` and `V148` run at start, and its notes on repository rename and delete apply.
- **Coming from 2.2.9 or earlier:** read [Upgrading to 2.2.10](#upgrading-to-2210) first — every note there applies to an upgrade straight to 2.3.0, including the `V116` checksum fix for a database that first ran `V116` under 2.2.9 (run the `UPDATE` before starting 2.3.0) and the `immutable` default for YAML-only deployments. Coming from 2.2.8 or earlier, skip 2.2.9.

**No database migration of its own.** 2.3.0 adds no Flyway migration beyond 2.2.14's `V148` (the highest version is `V148`), and an existing `pantera.yml`, repository YAMLs and environment load unchanged. The storage and download features are opt-in per storage/repository:

- **Index-accelerated S3 cache** (`cache.mode: index`) — serves cache hits from an in-memory index with async durable write-back and byte-bounded LRU/LFU eviction. Default is unchanged (`mode: disk`, the prior disk cache). See [Index Cache Mode](storage-backends.md#index-cache-mode-cachemode-index).
- **S3-API-compatible backends** — the S3 backend also targets MinIO, Cloudflare R2, Backblaze B2, Wasabi, Ceph/RADOS Gateway, or GCS's S3-interop endpoint via `endpoint`/`region`/`path-style`/`credentials`; `storage-class` selects the object storage class. See [S3-API-Compatible Object Stores](storage-backends.md#s3-api-compatible-object-stores).
- **Presigned direct-download** — a per-repository `download-mode` (`stream` default / `redirect` / `auto`) can `302` binary artifact GETs on hosted repositories to a time-limited object-store URL (`presign-ttl-seconds`, default `600`), removing Pantera from the byte path; metadata is never redirected, `conan` and all proxy/group repositories keep streaming, and a redirect falls back to streaming when the object is not durably stored or the storage has no presigner. Clients must be able to reach the object store directly before you enable it. See [Presigned Direct-Download](storage-backends.md#presigned-direct-download-ws17).

Leave these keys unset to upgrade with no functional change. Behavior that changes without any configuration:

- **Maven/Gradle release immutability follows the repository's `immutable` setting** (default on, as in 2.2.10). `releaseImmutable`, the Maven-only key of 2.3.0 pre-releases, is still read as a deprecated alias, but only when `immutable` is absent; replace `releaseImmutable: false` with `immutable: false` (the UI does this when the repository is saved). `verifyPgp` (PGP-verified quarantine against the `/api/v1/admin/pgp-keys` keyring) stays off unless enabled.
- **Docker manifest `GET`/`HEAD` honour the client's `Accept` header** and answer `406` when the stored manifest's media type is not acceptable; an absent `Accept` or `*/*` is unaffected. Registry API deletes (shipped in 2.2.10) also maintain the OCI 1.1 referrers index: deleting a referrer manifest by digest removes it from `GET .../referrers/<digest>`.
- **`go-proxy` proxies the Go checksum database** (`/sumdb/...`) to its upstream, so clients can keep `GOSUMDB` at its default; `go` and `go-group` repositories answer `404` for `/sumdb/`.
- **Per-node event draining.** Each node drains its own artifact-events queue and proxy package processors on a local scheduler instead of the cluster-shared Quartz job store; a Quartz firing that lands on a node without the job's dependencies is skipped and logged (`event.action=job_skip_unresolved`) rather than deleting the job. No operator action is required.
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

Or build from source:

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
