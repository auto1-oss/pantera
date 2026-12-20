# Troubleshooting

> **Guide:** Admin Guide | **Section:** Troubleshooting

This page covers common problems encountered when operating Pantera, along with diagnostic steps and solutions.

---

## Diagnostic Tools

Before troubleshooting specific issues, familiarize yourself with these diagnostic tools.

### Log Inspection

```bash
# View recent logs
docker logs --tail 200 pantera

# Follow logs in real time
docker logs -f pantera

# Filter for errors
docker logs pantera 2>&1 | jq 'select(.["log.level"] == "ERROR")'

# Filter by event category
docker logs pantera 2>&1 | jq 'select(.["event.category"] == "authentication")'
```

### Health Checks

```bash
# Repository port
curl http://localhost:8080/.health

# API port
curl http://localhost:8086/api/v1/health

# Version
curl http://localhost:8080/.version
```

### Thread Dumps

The image has no shell and no JDK tools; `jattach` stands in for `jstack`, `jmap` and `jcmd`, and Java is process 1.

```bash
# Using jattach (installed in the Docker image)
docker exec pantera jattach 1 threaddump > threaddump.txt

# On Kubernetes
kubectl exec <pod> -- jattach 1 threaddump > threaddump.txt
```

### Heap Dumps

```bash
# Generate heap dump on demand
docker exec pantera jattach 1 dumpheap /var/pantera/logs/dumps/heap.hprof

# Copy heap dump from container
docker cp pantera:/var/pantera/logs/dumps/heap.hprof ./heap.hprof
```

### Java Flight Recorder

```bash
# Start a 60-second recording
docker exec pantera jattach 1 jcmd \
  "JFR.start name=pantera duration=60s filename=/var/pantera/logs/pantera.jfr"

# Dump the recording
docker exec pantera jattach 1 jcmd \
  "JFR.dump name=pantera filename=/var/pantera/logs/pantera.jfr"
```

### Database Inspection

```bash
# Connect to the database
docker exec -it pantera-db psql -U pantera -d pantera

# Check repository count
SELECT count(*) FROM repositories;

# Check artifact count
SELECT count(*) FROM artifacts;

# Check Flyway migration status
SELECT version, description, installed_on, success
FROM flyway_schema_history ORDER BY installed_rank;

# Check active connections
SELECT count(*) FROM pg_stat_activity WHERE datname = 'pantera';
```

### Prometheus Metrics

```bash
# Check specific metrics
curl -s http://localhost:8087/metrics/vertx | grep pantera.pool
curl -s http://localhost:8087/metrics/vertx | grep hikaricp
curl -s http://localhost:8087/metrics/vertx | grep jvm_memory
```

---

## Common Issues

### "Connection refused" on Port 8080

**Symptoms:** `curl: (7) Failed to connect to localhost port 8080: Connection refused`

**Diagnosis:**

1. Verify the container is running:
   ```bash
   docker ps | grep pantera
   ```
2. Check container logs for startup errors:
   ```bash
   docker logs pantera
   ```
3. Verify port mapping:
   ```bash
   docker port pantera
   ```

**Common causes:**

| Cause | Solution |
|-------|----------|
| Container is not running | `docker start pantera` or check why it exited: `docker logs pantera` |
| pantera.yml is missing or invalid | Verify the file is mounted correctly at `/etc/pantera/pantera.yml` |
| Port conflict | Another process holds the main, API or metrics port, or the dedicated port of a repository: Pantera logs an `ERROR` naming the port and exits with status 1. Check with `lsof -i :<port>` |
| Volume permission error | All volumes must be owned by UID 2021, GID 2020: `chown -R 2021:2020 /path/to/data` |
| Startup failure (migration error) | Check logs for Flyway or database errors |

---

### "UNAUTHORIZED" When Accessing Repositories

**Symptoms:** HTTP 401 responses when pushing or pulling artifacts.

**Diagnosis:**

```bash
# Check if the token is valid
curl http://localhost:8086/api/v1/auth/me \
  -H "Authorization: Bearer $TOKEN"

# Generate a fresh token
curl -X POST http://localhost:8086/api/v1/auth/token \
  -H "Content-Type: application/json" \
  -d '{"name":"admin","pass":"changeme"}'
```

**Common causes:**

| Cause | Solution |
|-------|----------|
| JWT token expired | Generate a new token via `POST /api/v1/auth/token` |
| `403` "Account locked" (`event.reason: account_locked`) | The user is locked after failed logins. Unlock it in *Users*, with `POST /api/v1/users/:name/unlock`, or in the database; see [Failed Logins](failed-logins.md). Find the tool that keeps failing first: `GET /api/v1/locked-users` shows its client address and program. |
| `403` "Too many failed logins" (`event.reason: login_delayed`) | Logins of that user are delayed after failed logins. The delay ends by itself (`Retry-After`). |
| `403` "Too many sign-ins without a confirmed second factor" (`event.reason: sign_in_paused`) | Password sign-in of that user is paused after pushes that were not approved. The pause ends by itself (`Retry-After`). If the user did not start those sign-ins, someone else knows the password: have it changed. |
| `503` "Sign-in is temporarily unavailable" (`event.reason: identity_provider_unavailable`) | Keycloak or Okta cannot be reached, limits the rate or fails. No failed login is counted. |
| Username does not match token subject | For jwt-password auth, the username must match the `sub` claim |
| User lacks read permissions | Check user roles and permissions via API or YAML files |
| Keycloak/Okta `user-domains` mismatch | Verify the user's email domain matches the configured domains |
| Wrong JWT keys | All nodes in HA must use the same RS256 key pair (`meta.jwt.private-key-path`, `meta.jwt.public-key-path`). A token signed by one node must be verifiable by every other node. |
| Auth provider disabled | Check `GET /api/v1/auth/providers` for provider status |

---

### Proxy Repository Returns 502/504

**Symptoms:** Proxy repositories return HTTP 502 Bad Gateway or 504 Gateway Timeout.

**Diagnosis:** the access-log line of the request says why in `event.reason` (`upstream_status_503`, `connect_timeout`, `connection_closed`, `circuit_open`, `bulkhead_full`, ...). The application record that shares its `trace.id` adds the detail: `url.full` / `destination.address` name the upstream, `error.*` the exception. See [Logging: Why a Request Was Not Answered 2xx](logging.md#why-a-request-was-not-answered-2xx).

```bash
# Causes of recent 5xx answers, most frequent first
docker logs pantera 2>&1 | jq -r 'select(.["event.outcome"] == "failure" and (.["http.response.status_code"] // 0) >= 500 and .["log.logger"] != "http.access") | .["event.reason"]' | sort | uniq -c | sort -rn

# Test upstream connectivity from the container's network (the image has no
# curl: run one in a container that shares the network of the Pantera container)
docker run --rm --network container:pantera curlimages/curl -I https://repo1.maven.org/maven2

# Check DNS resolution
docker run --rm --network container:pantera busybox nslookup repo1.maven.org

# On Kubernetes: a debug container in the pod
kubectl debug -it <pod> --image=nicolaka/netshoot --target=<container> -- curl -I https://repo1.maven.org/maven2

# Check proxy timeout settings
docker logs pantera 2>&1 | jq 'select(.message | contains("timeout"))'
```

**Common causes:**

| Cause | Solution |
|-------|----------|
| Upstream unreachable | Verify network connectivity from the container |
| DNS resolution failure | Check `/etc/resolv.conf` inside the container; add explicit DNS servers |
| Proxy timeout too short | Increase `proxy_timeout` in `meta.http_client` (default: 120s) |
| Connection pool exhausted | Increase `max_connections_per_destination` or `connection_acquire_timeout` |
| Corporate firewall blocking | Configure HTTP proxy or whitelist upstream domains |
| SSL/TLS certificate issues (`PKIX path building failed` in the log) | The upstream's certificate authority is not in the JVM's trust store. For your own authority, give the JVM a store that holds the image's authorities and yours: see [Trusting Your Own Certificate Authorities](installation.md#trusting-your-own-certificate-authorities) |

---

### Out of Memory (OOM)

**Symptoms:** Container killed by OOM killer, `java.lang.OutOfMemoryError` in logs.

**Diagnosis:**

```bash
# Check if OOM killed the container
docker inspect pantera --format='{{.State.OOMKilled}}'

# Check heap dump (generated automatically on OOM)
ls -la /var/pantera/logs/dumps/

# Check current memory usage
docker stats pantera --no-stream
```

**Common causes:**

| Cause | Solution |
|-------|----------|
| Insufficient container memory | Increase to 6 GB minimum for production |
| Too many threads | Reduce `PANTERA_IO_READ_THREADS` and `PANTERA_IO_WRITE_THREADS` |
| Netty buffer leak | Set `-Dio.netty.leakDetection.level=advanced` temporarily to identify the source |
| Large artifact buffering | Check `PANTERA_BUF_ACCUMULATOR_MAX_BYTES` (default: 100 MB) |
| Unbounded response bodies | Ensure all proxy response bodies are consumed, even on error paths |

**Recovery:**

1. Increase container memory limit.
2. Copy the heap dumps for analysis: `docker cp pantera:/var/pantera/logs/dumps/ ./dumps`. Each dump is named `heapdump-<start time>-<host>.hprof`.
3. Analyze with Eclipse MAT or VisualVM.
4. Restart the container.

---

### Slow Search Queries

**Symptoms:** Search API returns slowly or times out.

**Diagnosis:**

```bash
# Check search index stats
curl http://localhost:8086/api/v1/search/stats \
  -H "Authorization: Bearer $TOKEN"

# Check PostgreSQL query performance
docker exec -it pantera-db psql -U pantera -d pantera \
  -c "SELECT count(*) FROM artifacts;"

# Check for missing indexes
docker exec -it pantera-db psql -U pantera -d pantera \
  -c "SELECT indexname FROM pg_indexes WHERE tablename = 'artifacts';"
```

**Common causes:**

| Cause | Solution |
|-------|----------|
| PostgreSQL under-resourced | Increase CPU and memory for the database |
| Search index stale | Run `POST /api/v1/search/reindex` to rebuild; follow it with `GET /api/v1/search/reindex` (see [Database](database.md#rebuilding-the-search-index)) |
| LIKE fallback timeout | Increase `PANTERA_SEARCH_LIKE_TIMEOUT_MS` (default: 3000 ms) |
| Deep pagination | Limit page depth; pages > 100 degrade performance |
| Missing indexes | Run `V104__performance_indexes.sql` or upgrade to apply it |

---

### Docker Push/Pull Fails with Large Images

**Symptoms:** Docker push or pull operations fail with timeout or connection reset errors for large images.

**Diagnosis:**

```bash
# Check Nginx configuration
docker exec nginx cat /etc/nginx/nginx.conf | grep client_max_body_size

# Check Pantera timeout settings
docker logs pantera 2>&1 | jq 'select(.message | contains("timeout"))'
```

**Common causes:**

| Cause | Solution |
|-------|----------|
| Nginx body size limit | Set `client_max_body_size 0;` in Nginx configuration |
| Nginx timeout | Increase `proxy_read_timeout` and `proxy_send_timeout` to 300s+ |
| S3 multipart disabled | Enable multipart upload in the storage configuration |
| Chunked transfer encoding blocked | Ensure the load balancer supports chunked transfer encoding |
| Request timeout | Increase `meta.http_server.request_timeout` |

---

### Docker Hub Proxy Pulls as Anonymous Although Credentials Are Configured

**Symptoms:** A Docker proxy of `registry-1.docker.io` with a username and password hits Docker Hub's anonymous pull rate limit (`429 Too Many Requests`), or cannot pull private images. The log has a `WARN` with `event.action: bearer_realm_untrusted` and `destination.address: auth.docker.io`.

**Cause:** Docker Hub issues its tokens from `auth.docker.io`, which is not the upstream host. Pantera sends an upstream's credentials only to the upstream host itself and to hosts listed in `upstream_credential_allow_hosts`; there is no parent-domain rule. A token realm on any other host is asked anonymously.

**Fix:** Add `auth.docker.io` to *Settings → Outbound Egress Policy → Credential-trusted realm hosts* (key `upstream_credential_allow_hosts`; the environment variable `PANTERA_UPSTREAM_CREDENTIAL_ALLOW_HOSTS` is its fallback while nothing is saved). The change applies to the next request on every node, no restart. The same applies to any registry whose token service is on a different host than the registry.

The warning is written once per upstream and realm host and then at most once an hour, with the number of occurrences in between -- it does not stop by itself; it stops when the host is listed.

---

### Cooldown Blocking Legitimate Artifacts

**Symptoms:** Builds fail because needed artifacts are blocked by cooldown.

**Resolution:**

```bash
# Check current cooldown config
curl http://localhost:8086/api/v1/cooldown/config \
  -H "Authorization: Bearer $TOKEN"

# View blocked artifacts
curl "http://localhost:8086/api/v1/cooldown/blocked?search=package-name" \
  -H "Authorization: Bearer $TOKEN"

# Unblock a specific artifact
curl -X POST http://localhost:8086/api/v1/repositories/npm-proxy/cooldown/unblock \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"artifact":"package-name","version":"1.0.0"}'

# Unblock all in a repository
curl -X POST http://localhost:8086/api/v1/repositories/npm-proxy/cooldown/unblock-all \
  -H "Authorization: Bearer $TOKEN"
```

To prevent future issues, consider reducing `minimum_allowed_age` or disabling cooldown per repo type.

---

### Valkey Connection Failures

**Symptoms:** Warnings about Valkey connection failures in logs. Cache invalidation not propagating across nodes.

**Diagnosis:**

```bash
# Verify Valkey is reachable from the network of the Pantera container
docker run --rm --network container:pantera nicolaka/netshoot nc -z valkey 6379

# Check Valkey status
docker exec valkey valkey-cli ping

# Check Valkey memory usage
docker exec valkey valkey-cli info memory
```

**Common causes:**

| Cause | Solution |
|-------|----------|
| Valkey not running | Start Valkey: `docker compose up -d valkey` |
| Network unreachable | Check Docker network connectivity |
| Timeout too short | Increase `meta.caches.valkey.timeout` (default: 100ms) |
| Memory limit exceeded | Increase Valkey memory or configure eviction policy |

**Impact:** Pantera operates normally without Valkey. It falls back to local Caffeine cache only. L2 cache and cross-node cache invalidation are disabled until Valkey reconnects.

---

### S3 "SlowDown" Errors

**Symptoms:** S3 storage operations return 503 SlowDown errors.

**Diagnosis:**

```bash
docker logs pantera 2>&1 | jq 'select(.message | contains("SlowDown"))'
```

**Common causes:**

| Cause | Solution |
|-------|----------|
| Too many concurrent S3 requests | Reduce `http.max-concurrency` in S3 storage config |
| S3 request rate limit hit | Use the disk cache to reduce S3 API calls |
| Bucket in a single partition | Use key prefixes that distribute across S3 partitions |

The AWS SDK has adaptive retry built in (enabled by default). For persistent SlowDown errors, enable the S3 disk cache to reduce API calls for hot artifacts.

---

### Startup Failure: "Table already exists"

**Symptoms:** Pantera fails to start with a Flyway migration error about existing tables.

**Cause:** The database was partially migrated or migrated outside of Flyway.

**Resolution:**

```bash
# Check Flyway history
docker exec -it pantera-db psql -U pantera -d pantera \
  -c "SELECT * FROM flyway_schema_history ORDER BY installed_rank;"

# If the table exists but Flyway does not know about it, baseline:
# WARNING: Only do this if you are certain the schema is correct
docker exec -it pantera-db psql -U pantera -d pantera \
  -c "INSERT INTO flyway_schema_history (installed_rank, version, description, type, script, checksum, installed_by, execution_time, success) VALUES (1, '100', 'baseline', 'BASELINE', '<< Flyway Baseline >>', NULL, 'pantera', 0, true);"
```

---

### Startup Failure: "Migration checksum mismatch for migration version 116"

**Symptoms:** Pantera exits during startup with `FlywayValidateException: Validate failed: Migrations have failed validation` and `Migration checksum mismatch for migration version 116`.

**Cause:** Flyway checksums cover every line of a migration file, comments included. 2.2.9 shipped a comment edit inside the already-applied `V116` migration, so the file in that image no longer matches what earlier releases recorded in `flyway_schema_history`. 2.2.10 (and 2.3.0) restore the original file. The failure therefore appears in two situations:

| Database first ran `V116` under | Image being started | Recorded checksum | What to do |
|---|---|---|---|
| 2.2.8 or earlier | 2.2.9 | `-1980887255` | Do not patch the database. Start 2.2.10 or 2.3.0 instead (or roll back to 2.2.8). |
| 2.2.9 | 2.2.10 or later | `-1336931361` | Run the statement below once, then start the new image. |

**Resolution (second row only):**

```bash
docker exec -it pantera-db psql -U pantera -d pantera \
  -c "UPDATE flyway_schema_history SET checksum = -1980887255 WHERE version = '116' AND checksum = -1336931361;"
```

The `AND checksum = -1336931361` guard makes the statement a no-op on any database that does not need it. Do not run a blanket `flyway repair` and do not disable validation: both would also mask genuine migration drift.

---

### Re-uploads Refused After Upgrading to 2.2.10

**Symptoms:** Publishing a version that already exists now fails: `409 Conflict` (npm `E409`, `already exists and the repository is immutable`), `422` from Hex even with `replace=true`, `409` from RPM even with `override=true`, or a `404` from Conan's `upload_urls` naming a stored file.

**Cause:** The repository is immutable (`immutable` absent or `true`). On a database-backed deployment migration `V146` kept existing `file`, `npm`, `gem`, `conda`, `deb`, `helm`, `rpm`, `hexpm` and `conan` repositories mutable, so this usually means a repository read from YAML, a repository created after the upgrade, or a configuration rewritten through `PUT /api/v1/repositories/:name` without the `immutable` key.

**Resolution:** If the repository should accept overwrites, untick **Immutable artifacts** on its *Publishing* card in the UI, send `"immutable": false` in the repository's `PUT` body, or add `immutable: false` under `repo:` in its YAML file. Otherwise publish a new version, or delete the stored artifact first (`DELETE /<repo>/<path>`, needs `delete`). See [Immutable artifacts](../configuration-reference.md#immutable-artifacts).

---

### A Proxied `.tar.gz` or `.tgz` Is Not a Gzip File

**Symptom:** a `.tar.gz` / `.tgz` downloaded through a proxy repository fails with `gzip: stdin: not in gzip format`, is several times larger than the upstream file, or does not match the upstream checksum.

**Cause:** the upstream labels its stored `.gz` files with a gzip content-coding (Apache `AddEncoding x-gzip .gz .tgz`, an object store whose object carries `Content-Encoding: gzip`). Pantera before 2.2.12 undid that coding and cached the inner tar under the archive's name. 2.2.12 fetches such files byte for byte, but a copy cached earlier is still served until it is evicted.

**Fix:** after upgrading, evict the affected paths; the next request fetches the file again.

```bash
curl -u "$USER:$PASS" -X DELETE "https://pantera.example.com/<proxy-repo>/<path>/<file>.tar.gz"
```

To find affected copies on a filesystem cache storage, list the `.gz` / `.tgz` files that do not start with the gzip magic bytes `1f 8b`:

```bash
find /var/pantera/data/<proxy-repo> -type f \( -name '*.gz' -o -name '*.tgz' \) \
  -exec sh -c '[ "$(head -c 2 "$1" | od -An -tx1 | tr -d " \n")" = 1f8b ] || echo "$1"' _ {} \;
```

Registries that serve archives without a content-coding (Maven Central, npmjs, PyPI) were never affected.

### Negative Cache Returning Stale 404s

**Symptoms:** A newly published artifact returns 404 from a proxy repository even though it exists upstream.

**Cause:** The artifact was previously cached as "not found" in the negative cache.

**Diagnosis:** the access-log line of such a 404 has `event.reason: negative_cache`. A 404 the upstream itself gave has `upstream_status_404`.

**Resolution:**

1. In the Management UI, open **Administration > Troubleshoot** and enter the failing URL. It lists every negative-cache key the request maps to (the group's key and each member's) with its L1/L2 state, and offers a one-click fix that clears them on every node.
2. Alternatively open **Administration > Negative Cache**, use **Check a URL** to see which keys shadow the URL, and clear them (per key, or **Clear package** for every entry of the package).
3. Without the UI, use the API: `GET /api/v1/admin/troubleshoot?url=<client URL>` to diagnose, or clear every entry of the package, in all scopes and tiers, on every node with `POST /api/v1/admin/neg-cache/invalidate-package` and `{"artifactName": "<package>", "repoType": "<format>"}`.
4. To reduce future impact, lower the negative cache TTL in `meta.caches.negative.ttl`.

Restarting a node is not a fix: with Valkey the entry lives on in L2 and is
promoted back into the restarted node's L1 on the next request. See the
[REST API Reference](../rest-api-reference.md#20-admin-cache-tools).

### Emitted Links Point at the Wrong Hostname

**Symptoms:** Clients reaching Pantera on one hostname receive absolute links
(npm `dist.tarball`, Composer provider URLs, Helm chart URLs) pointing at a
different host -- often a previous registry's hostname, or one of two DNS names
serving the same instance. `npm install` then fetches tarballs from the wrong
host, and strict clients (corepack) reject the response outright.

**Cause:** The repository has an explicit `url:` in its config. That is tier 1
of the base-URL chain: it beats the `client_base_url` admin setting *and*
`Host`/`X-Forwarded-*` derivation, for every client, whatever hostname they
used. A `url:` carried over by an import from another registry keeps pointing
at the old host indefinitely.

**Resolution:**

1. Find the pinned repositories -- reports only, changes nothing:

   ```bash
   scripts/audit-repo-base-urls.sh --stale-host old-registry.example.com
   ```

2. Clear the ones that can be cleared (the script refuses `helm`, `nuget` and
   `conda`, whose adapters still require a `url:`, and writes a revert script
   before touching anything). For a hosted `php` or `php-proxy` repository, clear the `url:`
   of the group clients address as well: through a group the links are rooted
   at the group's base.

   ```bash
   scripts/audit-repo-base-urls.sh --stale-host old-registry.example.com --apply
   ```

   The same field is editable per repository in the admin UI, under the
   repository's "Client-Facing Base URL" card.

3. Decide what the base should be derived from instead:

   - **One hostname:** set `client_base_url` (Settings -> Client-Facing Base
     URL). It is enforced for every repository on the main port without its
     own `url:`, and `Host`/`X-Forwarded-*` are then not consulted at all for
     them. A repository on its own `port` still links to the origin it is
     served on, under the allowlist, trust and scheme settings: keep
     `client_base_host_allowlist` listing each such port's `host:port`.
   - **Several hostnames:** leave `client_base_url` empty, set
     `trust_forwarded_headers` to `true`, and list every hostname you serve in
     `client_base_host_allowlist`. Host-only derivation forces scheme `http`,
     so HTTPS clients need the forwarded headers -- which means the fronting
     proxy MUST overwrite `X-Forwarded-Proto` and `X-Forwarded-Host` on every
     inbound request, or a client can steer the emitted links itself.

4. Verify against the backend directly (bypassing any caching proxy):

   ```bash
   curl -s -H 'Host: packages.example.com' \
     http://localhost:8088/api/npm/<repo>/<package> \
     | jq -r '.versions[].dist.tarball' | head -3
   ```

Responses that embed a derived base carry `Vary: Host` (plus the
`X-Forwarded-*` triplet when forwarded headers are trusted), so a shared cache
in front of Pantera must honour `Vary` or it will cross-serve one hostname's
links to the other.

---

## Key Metrics for Troubleshooting

| Metric | Alert Threshold | Indicates |
|--------|----------------|-----------|
| `pantera.pool.read.queue` | > 100 | READ pool saturated |
| `pantera.pool.write.queue` | > 50 | WRITE pool saturated |
| `hikaricp_connections_pending` | > 10 | Database pool exhaustion |
| `jvm_memory_used_bytes{area="heap"}` | > 90% of max | OOM risk |
| `http_server_requests_seconds` (p99) | > 10s | Latency degradation |

---

## Related Pages

- [Logging](logging.md) -- Log configuration and filtering
- [Monitoring](monitoring.md) -- Metrics and health checks
- [Performance Tuning](performance-tuning.md) -- Resolving resource constraints
- [Cooldown](cooldown.md) -- Managing the cooldown system
- [High Availability](high-availability.md) -- Multi-node specific issues
