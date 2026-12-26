# Installation

> **Guide:** Admin Guide | **Section:** Installation

This page covers the supported installation methods for Pantera:

- **[Published Docker Images](#published-docker-images-recommended)** (recommended) — prebuilt backend and UI images from GitHub Container Registry
- **[Release Artifacts](#release-artifacts-jar-and-ui-bundle)** — the released JAR distribution run directly on a JDK, plus the UI bundle for any static web server
- **[Docker Standalone](#docker-standalone)**, **[Docker Compose (Production)](#docker-compose-production)**, and **[JAR File](#jar-file)** — deployments built from source

---

## Prerequisites

| Requirement | Minimum | Notes |
|-------------|---------|-------|
| Docker | 24+ | Required for container-based deployment |
| Docker Compose | v2+ | Required for production stack |
| JDK | 21+ (Temurin) | Required only for JAR/dist deployment |
| Maven | 3.4+ | Required only for building from source |
| PostgreSQL | 15+ | Required by all deployments (the Docker Compose stack provisions it) |
| Valkey | 8+ | Optional — required only for [HA clustering](high-availability.md) |

---

## Published Docker Images (Recommended)

Every release publishes prebuilt multi-arch (amd64 + arm64) images to GitHub Container Registry:

| Image | Contents | Container Ports |
|-------|----------|-----------------|
| `ghcr.io/auto1-oss/pantera:<version>` | Backend (artifact registry + REST API) | `8080` repository traffic, `8086` REST API |
| `ghcr.io/auto1-oss/pantera-ui:<version>` | Management UI (nginx + compiled SPA) | `80` |

**Tag policy:** every release is tagged `:<version>` (e.g. `:2.2.0`). The `:latest` tag always points to the most recent final release; pre-releases (RC / beta / alpha) are never tagged `:latest`.

**Provenance:** images and release binaries carry GitHub build-provenance attestations. Verify before deploying:

```bash
gh attestation verify oci://ghcr.io/auto1-oss/pantera:2.2.0 --repo auto1-oss/pantera
```

### Minimal Compose Stack

The backend reads its configuration from `/etc/pantera/pantera.yml` and requires an RS256 JWT key pair at boot. Generate the keys first:

```bash
mkdir -p keys
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out keys/jwt-private.pem
openssl rsa -in keys/jwt-private.pem -pubout -out keys/jwt-public.pem
```

Then wire PostgreSQL, the backend, and the UI:

```yaml
services:
  db:
    image: postgres:17
    environment:
      POSTGRES_USER: pantera
      POSTGRES_PASSWORD: changeme
      POSTGRES_DB: pantera

  pantera:
    image: ghcr.io/auto1-oss/pantera:latest
    depends_on: [db]
    environment:
      JWT_PRIVATE_KEY_PATH: /etc/pantera/keys/jwt-private.pem
      JWT_PUBLIC_KEY_PATH: /etc/pantera/keys/jwt-public.pem
      POSTGRES_USER: pantera
      POSTGRES_PASSWORD: changeme
    volumes:
      - ./pantera.yml:/etc/pantera/pantera.yml
      - ./keys:/etc/pantera/keys:ro
      - pantera-data:/var/pantera
    ports:
      - "8080:8080"   # repository traffic
      - "8086:8086"   # REST API

  ui:
    image: ghcr.io/auto1-oss/pantera-ui:latest
    depends_on: [pantera]
    environment:
      API_UPSTREAM: pantera:8086   # UI nginx proxies /api/v1 to the backend
    ports:
      - "8090:80"

volumes:
  pantera-data:
```

Notes:

- In `pantera.yml`, point `artifacts_database.postgres_host` at the `db` service and reference the mounted JWT keys via `${JWT_PRIVATE_KEY_PATH}` / `${JWT_PUBLIC_KEY_PATH}` — see [Configuration](configuration.md).
- The backend runs as UID `2021`; bind-mounted data directories must be writable by that user (see [Container User](#container-user)).
- `API_UPSTREAM` makes the UI container's nginx proxy `/api/` to the backend, so the browser only needs to reach the UI. All UI runtime variables are described in [UI Deployment](ui-deployment.md).
- Dashboard statistics require the `pg_cron` extension, which the plain `postgres:17` image does not include — see [Database Setup](#database-setup-dashboard-materialized-views).

The `docker run` flags shown under [Docker Standalone](#docker-standalone) apply unchanged to the published image — substitute `ghcr.io/auto1-oss/pantera:<version>` for the locally built tag.

---

## Release Artifacts (JAR and UI Bundle)

Each [GitHub release](https://github.com/auto1-oss/pantera/releases) attaches standalone artifacts for deployments without Docker:

| Artifact | Description |
|----------|-------------|
| `pantera-<version>.jar` | Main application JAR |
| `pantera-<version>-dist.tar.gz` | Complete distribution: `pantera-main-<version>.jar` plus a `dependency/` directory with all runtime jars |
| `pantera-ui-<version>.tar.gz` | Management UI — compiled static files for any web server |
| `SHA256SUMS` | Checksums for all of the above |

Verify downloads before running (binaries carry the same build-provenance attestations as the images):

```bash
sha256sum --check --ignore-missing SHA256SUMS
gh attestation verify pantera-<version>-dist.tar.gz --repo auto1-oss/pantera
```

### Run the Backend

Requires JDK 21+ and PostgreSQL 15+; Valkey is optional (HA clustering only).

```bash
tar xzf pantera-<version>-dist.tar.gz

java \
  -cp 'pantera-main-<version>.jar:dependency/*' \
  com.auto1.pantera.VertxMain \
  --config-file=pantera.yml \
  --port=8080 \
  --api-port=8086
```

**Run a JDK that carries the fix for CVE-2026-114938: 17.0.21.1, 21.0.13.1, 25.0.5.1 or later.** On x86-64 processors with AVX-512 VBMI the Base64 decoder of OpenJDK 17.0.6 and later can write past its buffer, and Pantera decodes Base64 from the `Authorization` header of every request, before authentication. If you have to run an older JDK, add `-XX:-UseBASE64Intrinsics` to the command line; it costs some Base64 throughput and nothing else. The Docker image runs a fixed JDK and does not pass the flag.

The [JAR File](#jar-file) section below covers CLI options, the recommended directory layout, JVM flags, and a systemd unit — all of it applies equally to the released distribution; only the classpath differs.

### Deploy the UI Bundle

`pantera-ui-<version>.tar.gz` contains the compiled single-page application. Extract it into any static web server's document root and configure an `/api/` proxy to the backend — see [UI Deployment](ui-deployment.md#static-files-release-tarball).

---

## Docker Standalone

The Docker image is based on `dhi.io/eclipse-temurin:21.0.13.1-debian13`, the Eclipse Temurin JRE 21 on Debian 13 from Docker Hardened Images (a pinned JDK release, by tag and digest, raised with every JDK security release; Alpine before 2.2.21). It runs as user `2021:2020` (pantera:pantera) and has no shell: see [No Shell in the Container](#no-shell-in-the-container).

### Basic Run Command

```bash
docker run -d \
  --name pantera \
  -p 8080:8080 \
  -p 8086:8086 \
  -p 8087:8087 \
  -v /path/to/pantera.yml:/etc/pantera/pantera.yml \
  -v /path/to/data:/var/pantera \
  -v /path/to/jwt-private.pem:/etc/pantera/jwt-private.pem:ro \
  -v /path/to/jwt-public.pem:/etc/pantera/jwt-public.pem:ro \
  -e JWT_PRIVATE_KEY_PATH=/etc/pantera/jwt-private.pem \
  -e JWT_PUBLIC_KEY_PATH=/etc/pantera/jwt-public.pem \
  -e PANTERA_USER_NAME=env-admin \
  -e PANTERA_USER_PASS=<choose-a-strong-password> \
  pantera:2.2.9
```

This runs without a database (the configuration below). Keep the `env` user's name apart from `admin`, the bootstrap administrator of a database-backed start: see [Environment Variables Provider](authentication.md#environment-variables-provider-type-env).

### Minimal Configuration

Create a minimal `/etc/pantera/pantera.yml` on the host:

```yaml
meta:
  storage:
    type: fs
    path: /var/pantera/repo
  credentials:
    - type: env
  policy:
    type: local
    storage:
      type: fs
      path: /var/pantera/security
```

Without a database, the policy files decide what the `env` user (`PANTERA_USER_NAME` / `PANTERA_USER_PASS`) may do: it has no permissions of its own. To give it every permission, create `/path/to/data/security/roles/default/env.yaml` on the host:

```yaml
permissions:
  all_permission: {}
```

Without a `policy` section every request is denied. See [Environment Variables Provider](authentication.md#environment-variables-provider-type-env).

### Verify the Instance

```bash
curl http://localhost:8080/.health
# {"status":"ok"}
```

### First Login

On a database-backed first start Pantera creates the `admin` user automatically:

| Username | Password |
|---|---|
| `admin` | From `PANTERA_BOOTSTRAP_ADMIN_PASSWORD` if set, else a random password written to `<pantera.home>/bootstrap-admin-password` (default `/var/pantera/bootstrap-admin-password`, mode 0600). |

The startup log records only that file's path, never the password — retrieve it (e.g. `docker cp pantera:/var/pantera/bootstrap-admin-password - | tar -xO`), sign in, then delete the file (e.g. `docker run --rm --volumes-from pantera --user 2021:2020 busybox rm /var/pantera/bootstrap-admin-password`). The `must_change_password` flag is set, so the very first login goes to a forced password-change screen, and until the password is changed the API refuses every other call made with a token of `admin`, API tokens included (`403 PASSWORD_CHANGE_REQUIRED`, see [Authentication](authentication.md#what-the-api-answers-until-the-password-is-changed)). The new password must meet these rules (server-side `PasswordPolicy.java`):

- Minimum 12 characters
- Uppercase + lowercase + digit + special character
- Not equal to the username
- Not a well-known weak password (`admin`, `password`, `changeme`, etc.)

**Set `PANTERA_BOOTSTRAP_ADMIN_PASSWORD` (or retrieve the generated one) and change it on first sign-in.** Any non-compliant password is rejected with HTTP 400 `WEAK_PASSWORD`.

The bootstrap only runs when no `admin` user and no holder of the `admin` role exists, so an existing install is never overwritten. (A DB-less deployment has no bootstrap admin; sign in with the `env` provider credentials `PANTERA_USER_NAME` / `PANTERA_USER_PASS` you set, which have the permissions the policy files give them: see [Minimal Configuration](#minimal-configuration). With a database the `env` provider is ignored and only database users sign in: see [The env user with a database](authentication.md#the-env-user-with-a-database).)

### Ports

| Port | Purpose |
|------|---------|
| `8080` | Repository traffic (artifact push/pull, Docker registry API) |
| `8086` | REST management API |
| `8087` | Prometheus metrics |
| `8090` | Management UI (separate container) |

Pantera does not start when another process holds the main port, the dedicated port of a repository (`port` in its configuration), the API port or, with metrics on, the metrics port, or when the API or the metrics endpoint is not listening within one minute (each): it logs an `ERROR` that names the listener, the port and the cause (`event.action: server_start` with `url.port`; for a repository `event.action: repo_start` with `repository.name` and `destination.port`) and exits with status 1. A failure after the main port listens that is not a port, such as a crontab that does not load, is logged as an `ERROR` and Pantera keeps serving.

> **Keep `8087` off the public network.** The metrics endpoint is
> unauthenticated by design (Prometheus scrapes it) and exposes repository
> names, upstream hosts and request rates. It binds to all interfaces by
> default; set `PANTERA_METRICS_BIND` (e.g. `127.0.0.1` or the pod/VM's
> private address) when the host has a public interface, and never map the
> port in a public-facing load balancer. The same applies to the backend
> port (`8080`, mapped to `8088` in the compose stack) when a reverse proxy
> enforces TLS or rate limits in front of Pantera — expose the proxy, not
> the backend.

### Volumes

| Container Path | Purpose |
|----------------|---------|
| `/etc/pantera/pantera.yml` | Main configuration file |
| `/etc/pantera/log4j2.xml` | Logging configuration (optional) |
| `/var/pantera/repo` | Repository configuration YAML files |
| `/var/pantera/data` | Artifact data storage |
| `/var/pantera/security` | RBAC policy files |
| `/var/pantera/cache` | Cache directory (S3 disk cache, temp files) |
| `/var/pantera/logs` | Log files, GC logs, heap dumps |

### Container User

The container runs as `2021:2020` (pantera:pantera). All mounted volumes must be readable and writable by this UID/GID. Set ownership before starting:

```bash
sudo chown -R 2021:2020 /path/to/data
```

### No Shell in the Container

The image holds Java, Pantera and two tools, `jattach` and `pantera-health`, and no shell, `curl`, `cat` or package manager: `docker exec pantera sh` fails, and so does a command or health check that needs one.

| Task | How |
|---|---|
| Thread dump, heap dump, `jcmd` | `docker exec pantera jattach 1 threaddump` (see [Troubleshooting](troubleshooting.md#thread-dumps)) |
| Health check | `pantera-health` checks `http://127.0.0.1:8080/.health` and exits `0` on a `2xx`, `1` otherwise; another URL can be given as its argument (`http://`, a numeric address or `localhost`). In compose: `test: ["CMD", "pantera-health"]` (exec form: a `CMD-SHELL` or string form needs a shell). On Kubernetes, use an `httpGet` probe on `/.health`. |
| Read a file | `docker cp pantera:/var/pantera/<file> - \| tar -xO` |
| Change a file of a volume | `docker run --rm -it --volumes-from pantera --user 2021:2020 busybox sh` |
| Network checks (`curl`, `nslookup`, `nc`) | A container that shares the network of the Pantera container: `docker run --rm -it --network container:pantera nicolaka/netshoot`. On Kubernetes: `kubectl debug -it <pod> --image=nicolaka/netshoot --target=<container>`. |

To override the command, keep the argument `"$JVM_ARGS"` in it (see [Dockerfile Default Command](../configuration-reference.md#dockerfile-default-command)); a `command: ["sh", "-c", ...]` no longer works.

### Trusting Your Own Certificate Authorities

Pantera checks the TLS certificate of an upstream against the trust store of its JVM, which holds the certificate authorities of the image's JDK. An upstream whose certificate comes from your own certificate authority (an internal registry, a proxy that inspects TLS) needs that authority added. A trust store you give the JVM replaces the JDK's set instead of adding to it, so it must hold both: the image's certificate authorities and yours. A store with only your authority makes every public upstream (Maven Central, npmjs, PyPI) fail with `PKIX path building failed`, which Pantera answers with `502`.

Build the store with the image's own `keytool`, starting from the image's own set, in a directory that holds your certificate (`corp-root.crt`, PEM or DER):

```bash
# 1. The certificate authorities of the image
docker create --name pantera-ca ghcr.io/auto1-oss/pantera:<version>
docker cp pantera-ca:/usr/lib/jvm/temurin-21/lib/security/cacerts ./truststore.p12
docker rm -v pantera-ca

# 2. Your certificate authority; repeat with another alias for each one
docker run --rm -v "$PWD:/tls" --user "$(id -u):$(id -g)" --entrypoint keytool \
  ghcr.io/auto1-oss/pantera:<version> -importcert -noprompt \
  -keystore /tls/truststore.p12 -storepass changeit \
  -alias corp-root -file /tls/corp-root.crt
```

Mount the store read-only and name it in `JAVA_TOOL_OPTIONS`, as the Temurin start script of the images before 2.2.21 did. The JVM reads that variable in addition to its command line, so `JVM_ARGS` keeps its defaults:

```bash
docker run -d --name pantera \
  -v "$PWD/truststore.p12:/etc/pantera/truststore.p12:ro" \
  -e JAVA_TOOL_OPTIONS="-Djavax.net.ssl.trustStore=/etc/pantera/truststore.p12 -Djavax.net.ssl.trustStorePassword=changeit" \
  ... ghcr.io/auto1-oss/pantera:<version>
```

The JVM logs `Picked up JAVA_TOOL_OPTIONS: ...` when it starts. On Kubernetes, put the store in a Secret, mount it and set the same variable. A file mounted with `subPath` does not receive updates when its Secret changes (see the Kubernetes documentation on `subPath`). The JVM reads the trust store only when it starts, so after a new store the pods need a restart either way. The two flags can go into `JVM_ARGS` instead only together with its defaults (the `JVM_ARGS` that `docker image inspect` shows): a `JVM_ARGS` of your own replaces them, G1, the heap dump path and the GC log included. Build the store again from each new image, since a JDK release can add or remove certificate authorities.

### Building the Image

The base images come from Docker Hardened Images, which needs a login with a Docker account:

```bash
docker login dhi.io
cd pantera
mvn clean package -DskipTests
docker build -t pantera:<version> --build-arg JAR_FILE=pantera-main-<version>.jar \
  -f pantera-main/Dockerfile pantera-main
```

---

## Docker Compose (Production)

The production Docker Compose stack provides the full Pantera deployment with all supporting services.

### Quick Start

```bash
git clone https://github.com/auto1-oss/pantera.git
cd pantera/pantera-main/docker-compose
cp .env.example .env   # Edit with your secrets
docker compose up -d
```

> The compose stack is a **development and evaluation** environment. It
> publishes every service port (backend `8088`, metrics `8087`, database,
> Valkey, Keycloak) on the host, so run it only on a private network. For
> production, expose the nginx proxy alone and keep the backend, metrics and
> data services on an internal network.

Fixtures that hold secrets are not committed (2.2.9):

- **TLS**: nginx generates a self-signed key pair into `nginx/ssl/` at
  container start (`10-selfsigned.sh`) when none is present; the directory
  ignores `nginx.key`/`nginx.crt`. Drop your own pair there to use a real
  certificate. Clients that verify the certificate (the `go` command always
  does) need the generated certificate trusted once per generated pair; on
  macOS, from `pantera-main/docker-compose/`:
  `sudo security add-trusted-cert -d -r trustRoot -p ssl -k /Library/Keychains/System.keychain nginx/ssl/nginx.crt`.
  To regenerate it, delete both files and restart the `nginx` container.
- **Keycloak realm**: `keycloak-export/pantera-realm.json` reads the client
  secret from `KEYCLOAK_CLIENT_SECRET` and the sample user's password from
  `PANTERA_DEV_SSO_USER_PASSWORD` (both required in `.env`; the password is
  temporary and must be changed at first login). Keycloak only imports the
  realm when it does not exist yet, so a realm imported from an older
  checkout keeps its old values. Re-import it after upgrading (this resets
  the realm, including the sample user's password):

  ```bash
  docker compose stop keycloak
  docker compose run --rm --no-deps keycloak import --dir /opt/keycloak/data/import --override true
  docker compose start keycloak
  ```

### Stack Services

| Service | Image | Port | Description |
|---------|-------|------|-------------|
| Pantera | `pantera:2.0.0` | `8088` (mapped from 8080) | Artifact registry |
| API | -- | `8086` | REST management API |
| Metrics | -- | `8087` | Prometheus metrics endpoint |
| Nginx | `nginx:latest` | `8081` / `8443` | Reverse proxy (HTTP/HTTPS) |
| PostgreSQL | `postgres:17.8-alpine` | `5432` | Metadata and settings database |
| Valkey | `valkey/valkey:8.1.4` | `6379` | Distributed cache and pub/sub |
| Keycloak | `quay.io/keycloak/keycloak:26.0.0` | `8080` | Identity provider (SSO) |
| Prometheus | `prom/prometheus:latest` | `9090` | Metrics collection |
| Grafana | `grafana/grafana:latest` | `3000` | Monitoring dashboards |
| Pantera UI | Custom build | `8090` | Vue.js management interface |

### Resource Recommendations

For production workloads, allocate the following resources to the Pantera container:

```yaml
services:
  pantera:
    cpus: 4
    mem_limit: 6gb
    mem_reservation: 6gb
    ulimits:
      nofile:
        soft: 1048576
        hard: 1048576
      nproc:
        soft: 65536
        hard: 65536
```

| Resource | Recommended | Notes |
|----------|-------------|-------|
| CPUs | 4+ | Minimum for parallel request handling |
| Memory | 6 GB | Reservation and limit for the Pantera container |
| File descriptors | 1,048,576 | Required for concurrent proxy connections |
| Process limit | 65,536 | Maximum threads/processes |

### Environment File (.env)

The `.env` file configures all stack services. Key variables to set before first start:

| Variable | Example | Description |
|----------|---------|-------------|
| `PANTERA_VERSION` | `2.2.9` | Docker image tag |
| `PANTERA_BOOTSTRAP_ADMIN_PASSWORD` | (set one, or read the generated file) | Initial password for the auto-created `admin` user on the first DB-backed start. If unset, a random one is written to `/var/pantera/bootstrap-admin-password` (mode 0600); the log records only that path. |
| `PANTERA_USER_NAME` | `env-admin` | Username for the optional `env` auth provider (not the database bootstrap admin). Used only without a database; with one the provider is ignored: see [The env user with a database](authentication.md#the-env-user-with-a-database) |
| `PANTERA_USER_PASS` | (set one) | Password for the `env` auth provider |
| `JWT_PRIVATE_KEY_PATH` | `/etc/pantera/jwt-private.pem` | Path to the RSA private key used to sign tokens (RS256). Generate with `openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out jwt-private.pem`. |
| `JWT_PUBLIC_KEY_PATH` | `/etc/pantera/jwt-public.pem` | Path to the matching RSA public key for verification. Generate with `openssl rsa -in jwt-private.pem -pubout -out jwt-public.pem`. |
| `POSTGRES_USER` | `pantera` | Database username |
| `POSTGRES_PASSWORD` | (set a strong password) | Database password |
| `KEYCLOAK_CLIENT_SECRET` | (from Keycloak console) | OIDC client secret; also seeds the bundled dev realm's client on import |
| `PANTERA_DEV_SSO_USER_PASSWORD` | (set one) | Temporary password of the dev realm's sample user, seeded on import (dev stack only) |

For the full list of `.env` variables, see the [Configuration Reference](../configuration-reference.md#8-docker-compose-environment-env).

---

## JAR File

Run Pantera directly from the JAR without Docker. This requires JDK 21+ installed on the host. To skip the build entirely, use the released distribution tarball instead — see [Release Artifacts](#release-artifacts-jar-and-ui-bundle).

### Build from Source

```bash
git clone https://github.com/auto1-oss/pantera.git
cd pantera
mvn clean install -DskipTests -Dexec.skip=true
```

The resulting JAR and dependencies are placed under `pantera-main/target/`. Without `-Dexec.skip=true`, `install` also builds the Docker image when Docker runs on the machine, which needs `docker login dhi.io` (see [Building the Image](#building-the-image)).

### Run Command

```bash
java \
  -XX:+UseG1GC -XX:MaxRAMPercentage=75.0 \
  --add-opens java.base/java.util=ALL-UNNAMED \
  --add-opens java.base/java.security=ALL-UNNAMED \
  -cp pantera.jar:lib/* \
  com.auto1.pantera.VertxMain \
  --config-file=/etc/pantera/pantera.yml \
  --port=8080 \
  --api-port=8086
```

### CLI Options

| Option | Long Form | Default | Description |
|--------|-----------|---------|-------------|
| `-f` | `--config-file` | -- | Path to pantera.yml (required) |
| `-p` | `--port` | `80` | Repository server port |
| `-ap` | `--api-port` | `8086` | REST API port |

### Directory Structure

Create the same directory layout used by the Docker image:

```bash
sudo mkdir -p /etc/pantera /var/pantera/{repo,data,security,cache/tmp,logs/dumps}
sudo chown -R $(whoami) /var/pantera /etc/pantera
```

### Systemd Service (Optional)

For production JAR deployments, create a systemd service unit:

```ini
[Unit]
Description=Pantera Artifact Registry
After=network.target postgresql.service

[Service]
Type=simple
User=pantera
Group=pantera
Environment=JVM_ARGS=-XX:+UseG1GC -XX:MaxRAMPercentage=75.0
ExecStart=/usr/bin/java \
  ${JVM_ARGS} \
  --add-opens java.base/java.util=ALL-UNNAMED \
  --add-opens java.base/java.security=ALL-UNNAMED \
  -cp /usr/lib/pantera/pantera.jar:/usr/lib/pantera/lib/* \
  com.auto1.pantera.VertxMain \
  --config-file=/etc/pantera/pantera.yml \
  --port=8080 \
  --api-port=8086
Restart=on-failure
RestartSec=10
LimitNOFILE=1048576
LimitNPROC=65536

[Install]
WantedBy=multi-user.target
```

---

## Database Setup: Dashboard Materialized Views

The dashboard (artifact count, storage usage, top repositories) reads from two PostgreSQL materialized views. **These views must be refreshed on a schedule via `pg_cron`.** Without this, the dashboard will show zeros.

> **Why pg_cron and not the application?** Pantera deploys one verticle per CPU core. Each verticle previously issued `REFRESH` independently, causing up to 25 simultaneous refresh sessions and severe `Lock:Relation` contention on the database. Delegating to `pg_cron` gives a single, predictable refresh with no application-side locking.

### 1. Enable pg_cron

**Amazon RDS / Aurora** — add to the DB parameter group and reboot:

```
shared_preload_libraries = pg_cron
cron.database_name = <your_database_name>
```

**Self-managed PostgreSQL:**

```bash
# Debian/Ubuntu
apt-get install postgresql-<version>-cron

# RHEL/CentOS
yum install pg_cron_<version>
```

Add to `postgresql.conf`, then restart:

```
shared_preload_libraries = 'pg_cron'
cron.database_name = 'artifacts'
```

### pg_cron is optional

Pantera prefers pg_cron for cooldown cleanup but does not require it.
When the extension is not installed (common on managed Postgres variants
that don't include pg_cron in the preload list), a Vertx-periodic task
inside the application runs the same cleanup logic on the same 10-minute
cadence. No manual intervention is needed.

Check which mode is active in the logs at startup:

    grep 'pantera.cooldown.cleanup' pantera.log | head -5

Expect one of:

- `pg_cron cleanup job is scheduled; skipping Vertx fallback`
- `pg_cron cleanup job not scheduled; starting Vertx fallback`

### 2. Create the Extension

Run once as a superuser against your Pantera database:

```sql
CREATE EXTENSION IF NOT EXISTS pg_cron;
GRANT USAGE ON SCHEMA cron TO pantera;   -- replace 'pantera' with your app user
```

### 3. Schedule Refresh Jobs

Connect as the `pantera` application user (owner of the materialized views):

```sql
-- Refresh global totals every 30 minutes
SELECT cron.schedule(
  'refresh-mv-artifact-totals',
  '*/30 * * * *',
  $$REFRESH MATERIALIZED VIEW CONCURRENTLY mv_artifact_totals$$
);

-- Refresh per-repo stats every 30 minutes
SELECT cron.schedule(
  'refresh-mv-artifact-per-repo',
  '*/30 * * * *',
  $$REFRESH MATERIALIZED VIEW CONCURRENTLY mv_artifact_per_repo$$
);
```

For high-traffic environments reduce to `*/15 * * * *`; for low-traffic increase to `0 * * * *`.

### 4. Trigger an Initial Refresh

The views start empty on first deploy. Populate them immediately:

```sql
REFRESH MATERIALIZED VIEW CONCURRENTLY mv_artifact_totals;
REFRESH MATERIALIZED VIEW CONCURRENTLY mv_artifact_per_repo;
```

### 5. Schedule Cooldown Expiry Cleanup

Expired cooldown blocks (where `blocked_until` is in the past) accumulate in the database because they are only deleted lazily when the specific artifact is next requested. Add a pg_cron job to purge them hourly:

```sql
SELECT cron.schedule(
  'cleanup-expired-cooldowns',
  '0 * * * *',
  $$DELETE FROM artifact_cooldowns
    WHERE status = 'ACTIVE' AND blocked_until < EXTRACT(EPOCH FROM NOW()) * 1000$$
);
```

A partial index (`idx_cooldowns_status_blocked_until`) is created automatically by Pantera at startup to make this DELETE efficient.

### 6. Verify

```sql
-- Confirm jobs are registered
SELECT jobid, jobname, schedule, active FROM cron.job;

-- Check recent run history (pg_cron 1.4+)
SELECT jobid, status, start_time, return_message
FROM cron.job_run_details
ORDER BY start_time DESC LIMIT 10;
```

---

## Post-Installation Verification

After starting Pantera by any method, verify the deployment:

```bash
# Health check (repository port)
curl http://localhost:8080/.health

# Health check (API port)
curl http://localhost:8086/api/v1/health

# Version check
curl http://localhost:8080/.version

# Obtain a token without a database: the env user of the run command above
curl -X POST http://localhost:8086/api/v1/auth/token \
  -H "Content-Type: application/json" \
  -d '{"name":"env-admin","pass":"<PANTERA_USER_PASS>"}'

# With a database: the bootstrap administrator, once its first password
# change is done (see First Login above; until then the API refuses its token)
curl -X POST http://localhost:8086/api/v1/auth/token \
  -H "Content-Type: application/json" \
  -d '{"name":"admin","pass":"<the new admin password>"}'
```

---

## Related Pages

- [Configuration](configuration.md) -- Configure pantera.yml after installation
- [UI Deployment](ui-deployment.md) -- Deploying and configuring the management UI
- [Environment Variables](environment-variables.md) -- All tunable environment variables
- [High Availability](high-availability.md) -- Multi-node production deployment
- [Performance Tuning](performance-tuning.md) -- Resource allocation and JVM tuning
