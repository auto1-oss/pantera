# Pantera Artifact Registry -- Developer Guide

**Version:** 2.0.0
**Maintained by:** Auto1 Group DevOps Team
**Repository:** [auto1-oss/pantera](https://github.com/auto1-oss/pantera)

---

## Table of Contents

1. [Introduction](#1-introduction)
2. [Architecture Overview](#2-architecture-overview)
3. [Module Map](#3-module-map)
4. [Core Concepts](#4-core-concepts)
5. [Database Layer](#5-database-layer)
6. [JWT Security Architecture](#6-jwt-security-architecture)
7. [Cache Architecture](#7-cache-architecture)
8. [Cluster Architecture](#8-cluster-architecture)
9. [Thread Model](#9-thread-model)
10. [Shutdown Sequence](#10-shutdown-sequence)
11. [Health Check Architecture](#11-health-check-architecture)
12. [Development Setup](#12-development-setup)
13. [Build System](#13-build-system)
14. [Adding Features](#14-adding-features)
    - [14.4 Adding a New Search Field](#144-adding-a-new-search-field)
    - [14.5 PagedResult and Server-Side Pagination](#145-pagedresult-and-server-side-pagination)
    - [14.6 GroupResolver: Index-Miss Fanout](#146-groupresolver-index-miss-fanout)
15. [Testing](#15-testing)
16. [Debugging](#16-debugging)

---

## 1. Introduction

Pantera is a universal binary artifact registry supporting 15+ package formats. It serves as a local registry, a caching proxy, or a group that merges multiple upstream sources into a single endpoint.

### Tech Stack

| Component         | Technology              | Version   |
|-------------------|-------------------------|-----------|
| Language          | Java (Temurin JDK)      | 21+       |
| Build Tool        | Apache Maven            | 3.4+      |
| HTTP Server       | Eclipse Vert.x          | 4.5.36    |
| HTTP Client       | Eclipse Jetty           | 12.1.16   |
| JSON Processing   | Jackson                 | 2.23.0    |
| Database          | PostgreSQL + HikariCP   | 16+ / 7.x |
| Distributed Cache | Valkey (via Lettuce)     | 8.x       |
| JWT Library       | Auth0 java-jwt          | 4.x       |
| Scheduling        | Quartz Scheduler        | 2.5.2     |
| Metrics           | Micrometer              | 1.17.2    |
| Logging           | Log4j 2                 | 2.26.1    |
| Testing           | JUnit 6                 | 6.1.3     |
| Test Containers   | TestContainers          | 2.0.5     |

### Supported Repository Types

Maven, Gradle (Maven-layout), Docker, NPM, PyPI, Composer (PHP), Helm, Go, Gem (Ruby), NuGet, Debian, RPM, Conda, Conan, Hex (Erlang/Elixir), and generic files.

> **Frontend development:** For the Vue.js Management UI (`pantera-ui/`), see the [Frontend Developer Guide](frontend-developer-guide.md).

---

## 2. Architecture Overview

### Layered Architecture

```
+-----------------------------------------------------------+
|                    HTTP Layer (Vert.x)                     |
|  VertxSliceServer  |  AsyncApiVerticle  |  MetricsVerticle |
+-----------------------------------------------------------+
                            |
+-----------------------------------------------------------+
|                  Routing & Auth Layer                      |
|  MainSlice -> DockerRoutingSlice -> AuthzSlice -> Filters  |
+-----------------------------------------------------------+
                            |
+-----------------------------------------------------------+
|                  Repository Adapters                       |
|  MavenSlice | DockerSlice | NpmSlice | PySlice | ...       |
|  (local)    | (proxy)     | (group)  |                    |
+-----------------------------------------------------------+
                            |
+-----------------------------------------------------------+
|                     Cache Layer                            |
|  BaseCachedProxySlice | NegativeCache | RequestDeduplicator|
|  DiskCacheStorage     | Caffeine L1   | Valkey L2          |
+-----------------------------------------------------------+
                            |
+-----------------------------------------------------------+
|                    Storage Layer                           |
|  DispatchedStorage -> FileStorage | S3Storage              |
|  StorageExecutors (READ / WRITE / LIST pools)              |
+-----------------------------------------------------------+
                            |
+-----------------------------------------------------------+
|                    Database Layer                          |
|  HikariCP -> PostgreSQL                                   |
|  DbConsumer (RxJava batch)  |  DbArtifactIndex (FTS)      |
|  Flyway migrations          |  Quartz JDBC tables          |
+-----------------------------------------------------------+
                            |
+-----------------------------------------------------------+
|                    Cluster Layer                           |
|  CacheInvalidationPubSub | QuartzService (JDBC clustering) |
+-----------------------------------------------------------+
```

### Request Flow

1. **Vert.x event loop** receives the TCP connection and parses HTTP.
2. `VertxSliceServer` wraps the request into `RequestLine`, `Headers`, and `Content` (a reactive `Publisher<ByteBuffer>`).
3. `MainSlice` routes by path prefix to the correct repository `Slice`.
4. `RepositorySlices` lazily creates and caches per-repository slices. Each slice is wrapped with authentication, authorization, content-length limits, timeouts, and logging.
5. The adapter slice processes the request (e.g., `MavenSlice` for `PUT /com/example/...`).
6. Storage operations are dispatched to `StorageExecutors` thread pools via `DispatchedStorage`.
7. The `Response` flows back through the same chain; Vert.x writes the HTTP response.

---

## 3. Module Map

### Core Modules

| Module | Purpose |
|--------|---------|
| `pantera-main` | Application entry point (`VertxMain`), REST API (`AsyncApiVerticle`), database layer (`ArtifactDbFactory`, `DbConsumer`, `DbManager`), Quartz scheduling, repository wiring (`RepositorySlices`), Flyway migrations, health checks, metrics verticle. |
| `pantera-core` | Core types: `Slice` interface, `Storage` interface, `Key`, `Content`, `Headers`, `Response`, cache infrastructure (`BaseCachedProxySlice`, `NegativeCache`, `RequestDeduplicator`), `StorageExecutors`, `DispatchedStorage`, security/auth framework. |
| `pantera-storage` | Parent module for storage implementations. Contains three sub-modules. |
| `pantera-storage-core` | `Storage` interface definition, `Key`, `Content`, `Meta`, `InMemoryStorage`, `BlockingStorage`, storage test verification harness, backend-agnostic `BlobStore`/`Presigner` (2.3.0). |
| `pantera-storage-vertx-file` | Filesystem storage using Vert.x NIO. |
| `pantera-storage-s3` | `S3Storage` -- AWS S3 and S3-API-compatible storage (also the reference `BlobStore`/`Presigner` implementation, 2.3.0), with `DiskCacheStorage` (LRU/LFU on-disk read-through cache with watermark eviction). |
| `vertx-server` | `VertxSliceServer` -- adapts a `Slice` into a Vert.x HTTP server handler. |
| `http-client` | Jetty-based HTTP client (`JettyClientSlices`) used by proxy adapters to fetch from upstream registries. |
| `pantera-backfill` | Per-format storage scanners (`ScannerFactory`, `*Scanner`, `ArtifactRecord`) and the standalone CLI (`BackfillCli`) for bulk re-indexing the `artifacts` table from storage. The thin jar is a `pantera-main` dependency (the scanners behind `POST /api/v1/search/reindex`, package `com.auto1.pantera.index.reindex`); the runnable CLI is the shaded `pantera-backfill-<version>-cli.jar`. The CLI's `log4j2.xml` lives in `src/cli/resources` and goes only into the CLI jar, so it never shadows the server's logging config. |
| `pantera-import-cli` | Migration tool for importing artifacts from external registries into Pantera. |

### Repository Adapters

| Module | Format | Supports |
|--------|--------|----------|
| `maven-adapter` | Maven / Gradle | local, proxy, group |
| `docker-adapter` | Docker (OCI) | local, proxy, group |
| `npm-adapter` | NPM | local, proxy |
| `pypi-adapter` | PyPI | local, proxy |
| `composer-adapter` | Composer (PHP) | local, proxy, group |
| `helm-adapter` | Helm Charts | local |
| `go-adapter` | Go Modules | local, proxy |
| `gem-adapter` | RubyGems | local |
| `nuget-adapter` | NuGet (.NET) | local |
| `debian-adapter` | Debian (APT) | local |
| `rpm-adapter` | RPM (YUM/DNF) | local |
| `conda-adapter` | Conda | local |
| `conan-adapter` | Conan (C/C++) | local |
| `hexpm-adapter` | Hex (Elixir) | local |
| `files-adapter` | Generic Files | local, proxy |

### Support Modules

| Module | Purpose |
|--------|---------|
| `build-tools` | Shared Checkstyle configuration and build rules. |
| `benchmark` | JMH performance benchmarks for critical paths. |

---

## 4. Core Concepts

### 4.1 The Slice Pattern

Every repository adapter, middleware, and HTTP handler implements the `Slice` interface:

```java
// pantera-core: com.auto1.pantera.http.Slice
public interface Slice {
    CompletableFuture<Response> response(
        RequestLine line, Headers headers, Content body
    );
}
```

- **`RequestLine`** -- HTTP method, URI, and version.
- **`Headers`** -- Iterable of key-value header pairs.
- **`Content`** -- A reactive `Publisher<ByteBuffer>` representing the request body (zero-copy streaming).
- **`Response`** -- Status code, response headers, and body `Content`.

Slices compose via the decorator pattern. `Slice.Wrap` is a convenience base class:

```java
public abstract class Wrap implements Slice {
    private final Slice slice;
    protected Wrap(final Slice slice) { this.slice = slice; }

    @Override
    public final CompletableFuture<Response> response(
        RequestLine line, Headers headers, Content body
    ) {
        return this.slice.response(line, headers, body);
    }
}
```

Common decorators: `LoggingSlice`, `TimeoutSlice`, `ContentLengthRestriction`, `FilterSlice`, `CombinedAuthzSliceWrap`, `PathPrefixStripSlice`.

### 4.2 Storage Interface

```java
// pantera-storage-core: com.auto1.pantera.asto.Storage
public interface Storage {
    CompletableFuture<Boolean> exists(Key key);
    CompletableFuture<Collection<Key>> list(Key prefix);
    CompletableFuture<ListResult> list(Key prefix, String delimiter); // hierarchical
    CompletableFuture<Void> save(Key key, Content content);
    CompletableFuture<Void> move(Key source, Key destination);
    CompletableFuture<Content> value(Key key);
    CompletableFuture<Void> delete(Key key);
    CompletableFuture<Void> deleteAll(Key prefix);
    CompletableFuture<? extends Meta> metadata(Key key);
    <T> CompletionStage<T> exclusively(Key key, Function<Storage, CompletionStage<T>> op);
}
```

Key implementations:
- `FileStorage` -- Vert.x NIO-backed filesystem.
- `S3Storage` -- AWS SDK v2 async S3 client.
- `InMemoryStorage` -- ConcurrentHashMap-backed, used in tests.
- `SubStorage` -- Scopes a storage to a key prefix.

**Size-unknown upload streaming (2.3.0, WS3.1).** `S3Storage.save()` needs a
known content length to decide single-`PutObject` vs multipart before it can
start uploading. `EstimatedContentCompliment`
(`pantera-storage-s3/.../asto/s3/EstimatedContentCompliment.java`) makes that
decision without ever spooling the whole body: when multipart is enabled it
buffers only up to the multipart threshold (`UnknownSizeProbe`) and, if
crossed, streams the untouched remainder straight through to the multipart
uploader with no disk I/O at all; when multipart is disabled (`putObject` is
the only option, so an exact size is mandatory) it buffers up to a small
in-memory cap and spills only the excess to a temp file (`KnownSizeProbe`),
never the whole artifact. Both paths replace the previous unconditional
whole-body-to-temp-file spool.

#### 4.2.1 BlobStore / Presigner (2.3.0, WS1.0)

`pantera-storage-core`'s `com.auto1.pantera.asto.blob` package adds a
backend-agnostic pair of interfaces alongside `Storage`, purely additive --
`S3Storage` implements both without changing its `Storage` behavior:

```java
public interface BlobStore {
    CompletableFuture<Boolean> exists(Key key);
    CompletableFuture<? extends Meta> head(Key key);
    CompletableFuture<Content> get(Key key);
    CompletableFuture<Void> put(Key key, Content content);
    CompletableFuture<Void> delete(Key key);
    CompletableFuture<Collection<Key>> list(Key prefix);
    CompletableFuture<ListResult> list(Key prefix, String delimiter); // default, delegates to list(Key)
}

public interface Presigner {
    URI presignGet(Key key, long ttlSeconds); // local signing only, never a network round trip
}
```

`BlobStore` is deliberately narrower than `Storage` -- no `move`, no `exclusively`
locking, both Pantera-level concerns rather than object-store primitives. The
point is that the local metadata index, disk cache, write-back queue, eviction,
and presigned-redirect machinery planned for WS1.1+ can be built against
`BlobStore`/`Presigner` alone and stay backend-agnostic; native GCS/Azure
implementations (WS1.8) implement the same two interfaces without touching any
consumer.

`pantera-storage-s3`'s `S3StorageFactory` builds an AWS SDK `S3Presigner`
alongside the `S3AsyncClient`, sharing the same resolved credentials/region so
both agree; `S3StorageFactory` is also the base class for
`S3ExpressStorageFactory`, which overrides only two hooks --
`defaultPathStyle()` (`false`, S3 Express requires virtual-hosted-style) and
`defaultStorageClass()` (`EXPRESS_ONEZONE`) -- both still overridable per-repo
via the ordinary `path-style` / `storage-class` config keys.

### 4.3 DispatchedStorage

Wraps any `Storage` and dispatches completion continuations to dedicated thread pools:

```java
public final class DispatchedStorage implements Storage {
    // exists(), value(), metadata() -> StorageExecutors.READ
    // save(), move(), delete()      -> StorageExecutors.WRITE
    // list()                        -> StorageExecutors.LIST
    // exclusively()                 -> delegates directly (no dispatch)
}
```

This prevents slow write operations from starving fast reads.

### 4.4 Repository Types

Each repository in Pantera is one of three types:

- **local** -- Pantera is the authoritative source. Artifacts are uploaded directly and stored in the configured storage backend.
- **proxy** -- Pantera acts as a caching reverse proxy. Requests are served from cache when possible; cache misses are fetched from the upstream registry and cached.
- **group** -- Pantera merges multiple local and/or proxy repositories into a single logical endpoint. Requests are resolved by trying member repositories in order.

**Deletes and immutability (2.2.10).** `RepositorySlices` wraps the adapter of every hosted type except `docker`, `pypi`, `rpm` and `deb` in `DeleteRoutingSlice` (`hostedDelete(cfg, adapter[, predicate])`). It sends `DELETE` requests whose repository-relative path the predicate accepts to `RepoDeleteSlice`, behind a `CombinedAuthzSliceWrap` that requires `AdapterBasicPermission(repo, DELETE)`; everything else, including the native deletes the predicate excludes (npm unpublish / `-rev` / dist-tags, the Helm chart API `/charts/...`, conda `.../authentications`, NuGet `/package/<id>/<version>`, the Hex release revert `[/api][/repos/<org>]/packages/<name>/releases/<version>`), reaches the adapter unchanged. `pypi`, `rpm` and `deb` keep their adapters' `DELETE` handling and are wrapped in `NativeDeleteCascadeSlice` (`nativeDelete(cfg, adapter)`), which on a `2xx` answer removes the path's search index rows and tree-view cache entries (`ArtifactDeletion.afterNativeDelete`). `RepoDeleteSlice` validates the path and audits `artifact_delete`; the work is done by `ArtifactDeletion` (`pantera-main/.../api/v1`), the one delete shared with `DELETE /api/v1/repositories/:name/artifacts|packages`: `RepoPathRemoval` deletes a file or a path subtree (filtered, so `lib` never matches `lib-extra`), then the cascade drops the tree-view `StorageMetaCache` entries (the instance is shared with `AsyncApiVerticle` through `RepositorySlices.storageMetaCache()`), removes search index rows (`ArtifactIndex.removeByPath`) and runs `FormatDeleteHooks` for the format's metadata. Cascade steps are best-effort and log `delete_cascade_failed`.

Proxy types (`file`, `maven`/`gradle`, `npm`, `pypi`, `go`, `php`) are wrapped with `proxyEvict(...)`: the same routing sends `DELETE` to `ProxyEvictSlice`, which removes the cached file and its sidecars (or a subtree) through `ArtifactDeletion`, removes version-level index rows, and calls `ProxyPathCaches` to drop the repository's negative-cache key(s), the maven metadata cache (via `ProxyMetadataRevalidators`) and the filtered-metadata envelope. It never contacts the upstream. `docker-proxy` and groups are not wrapped.

`RepoConfig.immutable()` reads the flat `repo.immutable` key (only an explicit `false` disables it) and is passed as the last constructor argument of each hosted adapter slice, which enforces it at its upload path (for example maven `UploadSlice`, composer `ReleaseGuard`, files `ImmutableUploadSlice`, npm `ImmutableVersionGuard`). For most adapters the check and the write are atomic only within one node: two nodes accepting the same upload at the same moment can both pass the check. Docker ignores the flag; tag moves are gated by the `overwrite` action.

### 4.5 Async/Reactive Model

All I/O in Pantera is non-blocking. The codebase uses `CompletableFuture<T>` as the primary async primitive. Reactive streams (`Publisher<ByteBuffer>`) are used for streaming request and response bodies without buffering entire artifacts on the heap.

Adapter-internal code may use RxJava (`Flowable`) for stream transformation, but the public API boundary is always `CompletableFuture` and `Publisher`.

### 4.6 Configuration System

**Entry point:** `pantera.yml` (typically at `/etc/pantera/pantera.yml`).

```yaml
meta:
  storage:
    type: fs
    path: /var/pantera/data
  policy:
    type: artipie
    storage:
      type: fs
      path: /var/pantera/security
  artifacts_database:
    postgres_host: ${POSTGRES_HOST}
    postgres_port: 5432
    postgres_database: pantera
    postgres_user: ${POSTGRES_USER}
    postgres_password: ${POSTGRES_PASSWORD}
```

Key interfaces:

- **`Settings`** (`com.auto1.pantera.settings.Settings`) -- Top-level application settings. Provides config storage, authentication, caches, metrics context, JWT settings, HTTP client settings, and more. Implements `AutoCloseable`.
- **`RepoConfig`** (`com.auto1.pantera.settings.repo.RepoConfig`) -- Per-repository configuration parsed from YAML. Exposes repository type, port, upstream URL, storage settings, and adapter-specific options.
- **`SettingsFromPath`** -- Loads `Settings` from a YAML file path.

**Hot reload:** `ConfigWatchService` uses the Java NIO `WatchService` to detect changes to the configuration directory. When YAML files change, repository configurations are refreshed without restarting the server.

**Environment variable substitution:** Configuration values support `${VAR_NAME}` placeholders that are resolved from environment variables at load time.

---

## 5. Database Layer

### 5.1 ArtifactDbFactory

Location: `pantera-main/src/main/java/com/auto1/pantera/db/ArtifactDbFactory.java`

Creates and initializes the PostgreSQL artifacts database:

1. Reads connection parameters from the `artifacts_database` YAML section (with `${ENV_VAR}` substitution).
2. Creates a HikariCP connection pool with configurable sizing:
   - `pool_max_size` (default: 50, env: `PANTERA_DB_POOL_MAX`)
   - `pool_min_idle` (default: 10, env: `PANTERA_DB_POOL_MIN`)
   - Connection timeout: 5s (env: `PANTERA_DB_CONNECTION_TIMEOUT_MS`)
   - Leak detection: 300s (env: `PANTERA_DB_LEAK_DETECTION_MS`)
3. Creates database tables and indexes via DDL statements.
4. Integrates HikariCP metrics with Micrometer/Prometheus.

### 5.2 DbConsumer

Location: `pantera-main/src/main/java/com/auto1/pantera/db/DbConsumer.java`

Asynchronous batch event processor for artifact metadata:

- Uses RxJava `PublishSubject` with `.buffer(timeSeconds, TimeUnit.SECONDS, maxSize)` to batch events.
- Default: 2-second windows, 200 events per batch (env: `PANTERA_DB_BUFFER_SECONDS`, `PANTERA_DB_BATCH_SIZE`).
- Events are sorted by `(repo_name, name, version)` before processing to ensure consistent lock ordering and prevent deadlocks.
- Uses atomic `INSERT ... ON CONFLICT DO UPDATE` (UPSERT) for idempotent writes.
- **Dead-letter queue:** After 3 consecutive batch failures, events are written to `.dead-letter` files under `/var/pantera/.dead-letter/` with exponential backoff (1s, 2s, 4s, max 8s). An event that fails on its own while its batch commits is re-queued at most 3 times; a data exception (SQLSTATE class `22`, e.g. a NUL byte in a name) is dead-lettered at once (`event.action=event_dead_letter`).
- **Proxy package processors:** a `*ProxyPackageProcessor` (maven, pypi, go) that does not find the cached artifact in storage puts the event back through `ProxyEventRetry`: at most 8 times, waiting 1 s doubling up to 60 s, DEBUG while retrying and one WARN (`event.action=proxy_package_retry`, `event.reason=retry_exhausted`) when it gives up. The attempt count travels with the `ProxyArtifactEvent`, because Quartz builds a new job instance for every run. A proxy slice should queue the event only after the cache write is committed (the Go proxy does so for `.zip`).
- **Delete fence:** `IndexWriteFence` keeps a repository or path delete from being undone by uploads still queued. `DbArtifactIndex.removeRepo`/`removeByPath` register a fence (waiting for batches in flight) before purging rows; the consumer drops insert events created before the fence (`ArtifactEvent.sequence()`). Fences are in-process and expire after 15 minutes.

### 5.3 DbArtifactIndex

Location: `pantera-main/src/main/java/com/auto1/pantera/index/DbArtifactIndex.java`

PostgreSQL-backed full-text search for artifacts:

- Primary search uses `tsvector` column with `plainto_tsquery('simple', ?)` and GIN index.
- Prefix matching uses `to_tsquery('simple', ?)` with `:*` suffix.
- **LIKE fallback:** If tsvector returns zero results, falls back to `ILIKE '%term%'` for substring matching.
- Search tokens are auto-populated by the `trg_artifacts_search` trigger, which uses `translate()` to split dots, slashes, dashes, and underscores into separate searchable tokens.

### 5.4 Flyway Migrations

Location: `pantera-main/src/main/resources/db/migration/`

| Migration | Description |
|-----------|-------------|
| `V100__create_settings_tables.sql` | Creates `repositories`, `users`, `roles`, `user_roles`, `storage_aliases`, `auth_providers` tables. |
| `V101__create_user_tokens_table.sql` | Creates `user_tokens` table for API token management. |
| `V102__rename_artipie_auth_provider_to_local.sql` | Renames legacy auth provider values. |
| `V103__rename_artipie_nodes_to_pantera_nodes.sql` | Renames node registry table. |
| `V104__performance_indexes.sql` | Adds performance indexes identified by audit. |

Migrations are applied automatically by `DbManager.migrate(dataSource)` at startup.

### 5.5 Tables

| Table | Purpose |
|-------|---------|
| `artifacts` | Artifact metadata (repo_type, repo_name, name, version, size, dates, owner, search_tokens tsvector). |
| `artifact_cooldowns` | Cooldown/quarantine records for blocked artifacts. |
| `import_sessions` | Tracks bulk import progress with idempotency keys. |
| `repositories` | Repository configurations (JSONB). |
| `users` | User accounts with auth provider references. |
| `roles` | RBAC role definitions (JSONB permissions). |
| `user_roles` | User-to-role mappings. |
| `user_tokens` | API tokens per user. |
| `storage_aliases` | Named storage configuration aliases. |
| `auth_providers` | Authentication provider configurations. |
| `QRTZ_*` | Quartz scheduler tables (12 tables for JDBC clustering). |

### 5.6 Key Indexes

| Index | Columns | Purpose |
|-------|---------|---------|
| `idx_artifacts_repo_lookup` | `(repo_name, name, version)` | Fast exact-match lookups. |
| `idx_artifacts_locate` | `(name, repo_name) INCLUDE (repo_type)` | Covering index for `locate()` (index-only scan). |
| `idx_artifacts_browse` | `(repo_name, name, version) INCLUDE (size, created_date, owner)` | Covering index for browse pagination. |
| `idx_artifacts_search` | `GIN(search_tokens)` | Full-text search via tsvector. |
| `idx_artifacts_name_trgm` | `GIN(name gin_trgm_ops)` | Trigram fuzzy search (requires `pg_trgm`). |
| `idx_artifacts_path_prefix` | `(path_prefix, repo_name) WHERE path_prefix IS NOT NULL` | Group repository resolution. |

---

## 6. JWT Security Architecture

### 6.1 Signing Algorithm

Pantera uses RS256 (RSA + SHA-256) asymmetric signing via the Auth0 `java-jwt` library. The private key signs tokens at issuance; the public key verifies them on every request. The public key can be freely distributed (e.g., to sidecars or separate verification services) without enabling token forgery.

Key loading is performed at startup by `JwtSettings.fromYaml()`. If either PEM file is missing, unreadable, or the keys do not form a valid RSA pair, startup fails with a descriptive error.

**Key files:**
- `pantera-main/src/main/java/com/auto1/pantera/settings/JwtSettings.java` -- key loading, validation, token issuance helpers
- `pantera-main/src/main/java/com/auto1/pantera/VertxMain.java` -- `JWTAuth` setup

### 6.2 Token Types

Three token types share the same RSA key pair but have different lifecycles and validation paths:

| Token `type` claim | Stored in DB | Validation path |
|--------------------|-------------|-----------------|
| `access` | No | Signature + expiry only (no DB hit) |
| `refresh` | Yes (`user_tokens`) | Signature + DB row (not revoked) |
| `api` | Yes (`user_tokens`) | Signature + DB row (not revoked, owns the JTI) |

The `type` claim is mandatory. Tokens missing the `type` claim are rejected regardless of signature validity.

### 6.3 Revocation Architecture

**API and refresh tokens** are revoked by setting `revoked = TRUE` in `user_tokens`. The `jti` check additionally verifies that the `sub` claim matches the token owner, preventing JTI-theft attacks.

**Access tokens** (not DB-stored) are invalidated via a `RevocationBlocklist` — DB-durable, Valkey-accelerated (`ValkeyRevocationBlocklist`), or DB-polling-only (`DbRevocationBlocklist`, single-node / Valkey-less deployments):

1. `POST /api/v1/admin/revoke-user/:username` (and every password change or reset) records a user-wide revocation: the local cache, a Valkey key `pantera:revoked:user:{username}` (value: revocation instant in epoch ms, TTL = revocation lifetime), a `revocation_blocklist` row when a database is configured, and a message on the `revocation` pub/sub channel carrying the revocation instant and expiry (`userat:<revokedMs>:<expiresMs>:<username>`), so peers hold the entry exactly as long as the sender.
2. At boot, `ValkeyRevocationBlocklist.restore()` reloads every live entry from Valkey (cursor `SCAN`) and the `revocation_blocklist` table, so a restart does not forget revocations.
3. On each access token validation, the cache is consulted. Tokens issued before the revocation instant are rejected, compared at millisecond precision via the `iat_ms` claim every Pantera-issued token carries (tokens with only the one-second `iat` are compared at their truncated second).
4. Without Valkey, nodes poll the `revocation_blocklist` table every 5 seconds.

Each entry lapses at the expiry it was issued with (7 days for a credential change). After that period no access token from before the revocation can still be valid.

### 6.4 Adding a New Protected Endpoint

All management API routes are registered in `AsyncApiVerticle`. To protect a new endpoint with JWT auth:

```java
// In AsyncApiVerticle.start():
router.post("/api/v1/my-feature")
    .handler(jwtAuthHandler)            // shared handler, validates RS256 + type + blocklist
    .handler(requirePermission("api_role_permissions", "update"))
    .handler(new MyFeatureHandler()::handle);
```

Use the shared `jwtAuthHandler` instance -- do not create a new `JWTAuthHandler` with a different key. The shared handler enforces:
- RS256 signature verification
- Token expiry
- `type` claim presence (rejects tokens without a type)
- Access token blocklist check (for revoked users)
- JTI ownership check (for API/refresh tokens)

### 6.5 Testing Auth

**Unit tests:** Generate test tokens with the Auth0 `java-jwt` library using a test key pair generated in `@BeforeAll`:

```java
private static KeyPair keyPair;

@BeforeAll
static void generateKeys() throws Exception {
    keyPair = KeyPairGenerator.getInstance("RSA")
        .generateKeyPair();  // or use a fixed test PEM
}

private String makeAccessToken(String username) {
    return JWT.create()
        .withSubject(username)
        .withClaim("type", "access")
        .withJWTId(UUID.randomUUID().toString())
        .withExpiresAt(Instant.now().plusSeconds(3600))
        .sign(Algorithm.RSA256(null, (RSAPrivateKey) keyPair.getPrivate()));
}
```

**Integration tests:** The `pantera-main` test suite includes `JwtAuthIT` which starts a full Pantera instance with a generated key pair and verifies all token flows end-to-end using TestContainers PostgreSQL.

---

## 7. Cache Architecture

### 7.1 BaseCachedProxySlice

Location: `pantera-core/src/main/java/com/auto1/pantera/http/cache/BaseCachedProxySlice.java`

Abstract base class implementing the shared proxy caching pipeline via template method pattern. All proxy adapters extend this class.

**9-step pipeline:**

1. **Negative cache check** -- Fast-fail on known 404s (L1 Caffeine lookup, sub-microsecond).
2. **Pre-process hook** -- Adapter-specific short-circuit (e.g., Maven metadata cache; Maven primary artifacts route to `verifyAndServePrimary` in `maven-adapter/CachedProxySlice`).
3. **Cacheability check** -- `isCacheable(path)` determines if the path should be cached.
4. **Cache-first lookup** -- Check local storage cache for a fresh hit (offline-safe).
5. **Cooldown evaluation on cache miss** -- Block downloads of quarantined artifacts. (Cache hits are pure-local since Track 5 Phase 1A, 2026-05-12.)
6. **Single-flight gate around the upstream fetch + cache write** -- N concurrent callers for the same uncached path collapse to exactly 1 upstream call. The leader fires `client.response(...)` and writes the cache; followers park on a `CompletableFuture` gate. On gate completion, followers re-enter `cacheFirstFlow` and hit the now-warm cache (or, on leader failure, retry from a cold cache — same upstream cost as no-dedup, no per-caller amplification). Implemented since Finding #2 (2026-05-13, `analysis/03-findings.md`).
7. **On 200**: stream body to a temp file, compute digests (SHA-256, MD5, ...), generate sidecar checksum files, enqueue artifact event, save to cache, fire `onCacheWrite` callback (currently used by `PrefetchDispatcher` when `RepoConfig.prefetchEnabled` is true; off-by-default since Finding #1).
8. **On 404**: update negative cache.
9. **Record metrics** -- per-repo phase histograms, outcome counters.

Adapters override hooks: `isCacheable()`, `buildCooldownRequest()`, `digestAlgorithms()`, `buildArtifactEvent()`, `postProcess()`, `generateSidecars()`.

**Streaming cache-write commit (2.3.0, WS3.1).** `ProxyCacheWriter` (`pantera-core/.../http/cache/ProxyCacheWriter.java`) downloads the upstream body to a local temp file while digesting it in one pass (unchanged). The *commit* step -- handing the already-downloaded, already-verified bytes to `Storage#save` -- streams the temp file back out in bounded 64KB chunks via a lazily-opened `FileChannel` (`ProxyCacheWriter.streamingFileContent`, shared by `commitStreamed` -- the Track 4 stream-through path every adapter's `streamThroughAndCommit` call reaches -- the buffered Track 3 `commit()` path, and the `writeAndVerify`/`VerifiedArtifact.commitAsync()` path via `commitVerified`). No commit method ever calls `Files.readAllBytes` on the artifact; heap use during a save is bounded by the chunk size, not the artifact size.

The `writeAndVerify`/`VerifiedArtifact` API (Track 3's predecessor) is the one commit whose temp file is shared by two independent readers at once -- the immediate-serve `Content` (`contentFromTempFile()`) and the streaming `commitVerified` -- so it guards that file with a reference count (`ProxyCacheWriter.RefCountedTempFile`). Each reader retains before it starts and releases on its stream's terminal callback; the file is physically deleted exactly once, on the last release, so neither reader can pull it out from under the other and there is no use-after-delete race and no whole-artifact heap buffer. The wrapper starts with a base reference so the file survives the gap between two sequential readers (a commit that finishes before the client body is subscribed); the serve path drops that base as it takes ownership of the lifecycle, while the commit path never touches it (a commit-only caller therefore leaves the temp file for a later serve, matching the pre-2.3.0 behaviour). This API is the ready-to-wire streaming commit path; it still has no production caller today (only exercised by `ProxyCacheWriterTest`/`ProxyCacheWriterHookTest`/`ProxyCacheWriterRefCountCommitTest`) -- the live adapters reach the equivalent streaming commit through `streamThroughAndCommit`.

### 7.2 RequestDeduplicator

Location: `pantera-core/src/main/java/com/auto1/pantera/http/cache/RequestDeduplicator.java`

Prevents thundering-herd problems when multiple clients request the same artifact simultaneously.

- Uses `ConcurrentHashMap<Key, InFlightEntry>` with `putIfAbsent` for lock-free coalescing.
- First request executes the upstream fetch; subsequent requests receive the same `CompletableFuture`.
- **Zombie protection:** A daemon thread (`dedup-cleanup`) runs every 60 seconds and evicts entries older than 5 minutes (env: `PANTERA_DEDUP_MAX_AGE_MS`). Evicted entries complete with `FetchSignal.ERROR`.
- Supports three strategies: `SIGNAL` (default, coalesce at future level), `STORAGE` (coalesce at storage level), `NONE` (no deduplication).
- `FetchSignal` enum: `SUCCESS`, `NOT_FOUND`, `ERROR`.

### 7.3 NegativeCache

Location: `pantera-core/src/main/java/com/auto1/pantera/http/cache/NegativeCache.java`

Two-tier cache for 404 (Not Found) responses:

**L1 -- Caffeine (in-process):**
- Default max size: 50,000 entries (~7.5 MB).
- Default TTL: 24 hours (configurable).
- Window TinyLFU eviction policy.
- `isNotFound()` checks only L1 for non-blocking fast path.

**L2 -- Valkey (shared across instances):**
- Enabled when a Valkey connection is configured.
- Keys: `negative2:{scope}:{repoType}:{artifactName}:{artifactVersion}`
  (`negative:` until 2.2.13; those keys are not read any more).
- Each key is listed in the index SET `negative2-idx:{artifactName}`, written
  atomically with the key (`ValkeyKeyIndex`: one Lua script, `SADD` +
  `EXPIRE` + `SETEX`).
- L2 lookups are async with 100ms timeout.
- On L2 hit, entry is promoted to L1.
- Invalidation after an upload reads the index SETs of the artifact name
  and its parent paths — never a keyspace walk. For 24 hours after the
  first 2.2.14 node of a cluster started (rolling upgrade), it also sweeps
  the old `negative:` keys with the cursor `SCAN` 2.2.13 used.
- Administrative listing and bulk invalidation use cursor `SCAN` + `DEL`
  (never the blocking `KEYS`).

### 7.4 DiskCacheStorage

Location: `pantera-storage/pantera-storage-s3/src/main/java/com/auto1/pantera/asto/s3/DiskCacheStorage.java`

Read-through on-disk cache for S3 storage:

- **Streams data to caller while persisting to disk** -- avoids full buffering.
- **ETag/size validation** -- configurable cache entry validation against remote metadata.
- **Eviction policies:** LRU (least recently used) or LFU (least frequently used).
- **Watermark-based cleanup:** High watermark (default 90%) triggers eviction down to low watermark (default 70%).
- **Striped locks** (256 stripes) for concurrent metadata updates without `String.intern()`.
- **Shared cleanup executor** -- bounded `ScheduledExecutorService` prevents thread proliferation across multiple cache instances.

---

## 8. Cluster Architecture

### 8.3 CacheInvalidationPubSub

Location: `pantera-core/src/main/java/com/auto1/pantera/cache/CacheInvalidationPubSub.java`

Cross-instance Caffeine cache invalidation:

- Channel: `pantera:cache:invalidate`.
- Message format: `{instanceId}|{cacheType}|{key}` (or `*` for invalidateAll).
- When instance A modifies data, it publishes an invalidation message. All other instances invalidate their local Caffeine caches for that key.
- Registered caches implement `Cleanable<String>` interface.
- Self-published messages are filtered by instanceId comparison.

### 8.4 QuartzService

Location: `pantera-main/src/main/java/com/auto1/pantera/scheduling/QuartzService.java`

**Two modes:**

| Mode | Constructor | Job Store | Use Case |
|------|------------|-----------|----------|
| **RAM** | `QuartzService()` | `RAMJobStore` (in-memory) | Single-instance deployments. |
| **JDBC** | `QuartzService(DataSource)` | `JobStoreTX` (PostgreSQL) | Multi-instance HA deployments. |

JDBC mode:
- Creates `QRTZ_*` schema tables if they do not exist.
- Registers a `PanteraQuartzConnectionProvider` wrapping the HikariCP `DataSource`.
- Uses PostgreSQL delegate with clustering enabled.
- Scheduler name: `PanteraScheduler` (shared across all clustered nodes).
- Stale jobs from previous runs are cleared on startup (job data is in-memory only).

---

## 9. Thread Model

### Named Thread Pools

| Pool | Thread Name Pattern | Size | Purpose |
|------|-------------------|------|---------|
| **StorageExecutors.READ** | `pantera-io-read-%d` | CPU x 4 (env: `PANTERA_IO_READ_THREADS`) | Storage reads: `exists()`, `value()`, `metadata()`. |
| **StorageExecutors.WRITE** | `pantera-io-write-%d` | CPU x 2 (env: `PANTERA_IO_WRITE_THREADS`) | Storage writes: `save()`, `move()`, `delete()`. |
| **StorageExecutors.LIST** | `pantera-io-list-%d` | CPU x 1 (env: `PANTERA_IO_LIST_THREADS`) | Storage listings: `list()`. |
| **Vert.x event loop** | `vert.x-eventloop-thread-*` | CPU x 2 | HTTP request parsing, routing, response writing. Non-blocking only. |
| **Vert.x worker pool** | `vert.x-worker-thread-*` | max(20, CPU x 4) | Blocking operations via `executeBlocking()`. |
| **Quartz** | `PanteraScheduler_Worker-*` | 10 (Quartz default) | Scheduled job execution (cleanup, backfill, cron scripts). |
| **Dedup cleanup** | `dedup-cleanup` | 1 (daemon) | Periodic eviction of zombie dedup entries (every 60s). |
| **DiskCache cleaner** | `pantera.asto.s3.cache.cleaner` | max(2, CPU / 4) (daemon) | Watermark-based disk cache eviction. |
| **Metrics scraper** | `metrics-scraper` | 2 (Vert.x worker) | Prometheus metrics scraping (off event loop). |
| **DB artifact index** | Internal to `DbArtifactIndex` | Dedicated `ExecutorService` | Async database queries for artifact search. |

### Event Loop Safety

The Vert.x event loop must never be blocked. Operations that perform I/O (storage, database, upstream HTTP) are dispatched to dedicated pools. The event loop handles only:
- HTTP request/response framing
- Routing decisions
- Future composition (`.thenCompose()`, `.thenApply()`)

Blocked thread detection: `BlockedThreadDiagnostics` is initialized at startup. Vert.x warns if the event loop is blocked for more than 5 seconds or a worker thread for more than 120 seconds.

---

## 10. Shutdown Sequence

`VertxMain.stop()` performs an ordered shutdown to prevent resource leaks and ensure in-flight requests complete:

| Phase | Action | Why |
|-------|--------|-----|
| 1 | Stop HTTP/1.1+2 servers (Vert.x) | Drain in-flight HTTP requests. |
| 2 | Stop QuartzService | Halt scheduled jobs; prevent new job execution. |
| 3 | Close ConfigWatchService | Stop filesystem watchers. |
| 4 | Shutdown BlockedThreadDiagnostics | Clean up diagnostic monitoring threads. |
| 5 | Close Settings | Releases storage resources (S3AsyncClient connections, file handles). |
| 6 | Shutdown StorageExecutors | Graceful shutdown of READ/WRITE/LIST pools with 5s timeout; `shutdownNow()` on timeout. |
| 7 | Close Vert.x instance (**last**) | Closes event loops and worker threads. Must be last because other components may still use event bus. |

A JVM shutdown hook (`pantera-shutdown-hook` thread) triggers `stop()` on `SIGTERM`/`SIGINT`.

---

## 11. Health Check Architecture

### HealthSlice

Location: `pantera-main/src/main/java/com/auto1/pantera/http/HealthSlice.java`

Lightweight health check endpoint for NLB/load-balancer probes:

```
GET /.health  ->  200 OK  {"status":"ok"}
```

Key design decisions:
- **No I/O, no probes, no blocking** -- returns immediately from the event loop.
- Returns `200 OK` as long as the JVM is running and the Vert.x event loop is responsive.
- This ensures load balancers can quickly detect unresponsive instances without adding latency.

### REST API Health (AsyncApiVerticle)

The REST API verticle at `/api/v1/` provides deeper health checks including:

1. **Storage connectivity** -- Can the configured storage be reached?
2. **Database connectivity** -- Is the PostgreSQL connection pool healthy?
3. **Valkey connectivity** -- Is the Valkey/Redis connection alive?
4. **Upstream reachability** -- Can proxy repositories reach their upstreams?
5. **Scheduler status** -- Is the Quartz scheduler running?

### HTTP Status Codes

| Status | Meaning |
|--------|---------|
| `200 OK` | All probed components are healthy. |
| `503 Service Unavailable` | One or more critical components are down (database, storage). |
| `500 Internal Server Error` | Health check itself failed (unexpected exception). |

### Severity Logic

- **Critical** (returns 503): Database down, primary storage unreachable.
- **Degraded** (returns 200 with warning): Valkey unavailable (caches work without it), upstream timeout (proxy serves from cache).
- **Healthy** (returns 200): All components operational.

---

## 12. Development Setup

### Prerequisites

- **JDK 21+** (Eclipse Temurin recommended)
- **Apache Maven 3.4+**
- **Docker** and **Docker Compose** (for integration tests and local runtime)
- **Git**

### Clone and Build

```bash
git clone https://github.com/auto1-oss/pantera.git
cd pantera

# Full build (skip tests for speed)
mvn clean install -DskipTests

# Build with unit tests
mvn clean install

# Build with integration tests
mvn clean install -Pitcase
```

### IDE Setup

**IntelliJ IDEA:**
1. Open the root `pom.xml` as a Maven project.
2. Set Project SDK to JDK 21.
3. Enable annotation processing (Settings -> Build -> Compiler -> Annotation Processors).
4. Import code style from `build-tools/` (Checkstyle configuration).
5. Mark `src/main/java` and `src/test/java` as source/test roots in each module.

**VS Code:**
1. Install the "Extension Pack for Java" extension.
2. Open the root directory.
3. VS Code will auto-detect the Maven project via `pom.xml`.
4. Configure `java.configuration.runtimes` in settings to point to JDK 21.

### Running Locally

> **No build required:** if you only need a running Pantera instance (e.g. to test a client or compare against a released version), pull the official images `ghcr.io/auto1-oss/pantera` and `ghcr.io/auto1-oss/pantera-ui` instead of building — see the [Admin Guide — Installation](admin-guide/installation.md#published-docker-images-recommended).

**Via Docker Compose (recommended):**

```bash
# Build the Docker image. Its base images come from Docker Hardened Images:
# log in once with a Docker account.
docker login dhi.io
mvn clean package -DskipTests
docker build -t pantera:<version> --build-arg JAR_FILE=pantera-main-<version>.jar \
  -f pantera-main/Dockerfile pantera-main

# Start all services (Pantera, PostgreSQL, Valkey, Keycloak)
cd pantera-main/docker-compose
cp .env.example .env   # Edit .env with your settings
docker compose up -d

# Pantera available at:
#   Repository endpoint: http://localhost:8088
#   REST API: http://localhost:8086
#   Metrics: http://localhost:8087
```

**Direct execution:**

```bash
# Build the fat JAR
cd pantera-main
mvn clean package -DskipTests

# Run with minimal config
java -cp target/pantera-main-2.0.0.jar:target/dependency/* \
  com.auto1.pantera.VertxMain \
  --config-file=/path/to/pantera.yml \
  --port=8080 \
  --api-port=8086
```

---

## 13. Build System

### Maven Profiles

| Profile | Activation | Purpose |
|---------|------------|---------|
| `itcase` | `-Pitcase` | Runs integration tests (`*IT.java`, `*ITCase.java`). Uses Maven Failsafe plugin. |
| `network` | `-Dit.network=true` (or `-Pnetwork`) | Also runs the integration tests tagged `network`, which reach public internet hosts. Without it Failsafe skips them. |
| `sonatype` | `-Psonatype` | Configures Sonatype OSSRH deployment (Nexus staging). |
| `gpg-sign` | Automatic when `gpg.keyname` property is set | Signs artifacts with GPG for Maven Central publishing. |

### Common Build Commands

```bash
# Clean build, skip tests
mvn clean install -DskipTests

# Unit tests only
mvn clean test

# Unit + integration tests
mvn clean verify -Pitcase

# Build a single module
mvn clean install -pl pantera-core -DskipTests

# Build a module and its dependencies
mvn clean install -pl pantera-main -am -DskipTests

# Run Checkstyle
mvn checkstyle:check

# Generate site/reports
mvn site -DskipTests
```

### Version Bumping

**`bump-version.sh`** -- Updates all 33+ Maven modules, Docker Compose, `.env`, and Dockerfile:

```bash
./bump-version.sh 1.23.0
```

This script:
1. Runs `mvn versions:set -DnewVersion=<version>`.
2. Updates the standalone `build-tools` module (no Maven parent).
3. Updates Docker Compose image tags.
4. Updates `.env` and `.env.example` `PANTERA_VERSION`.
5. Updates Dockerfile `ENV PANTERA_VERSION`.

**`build-and-deploy.sh`** -- Builds, packages, creates Docker image (after `docker login dhi.io`), and deploys to Docker Compose:

```bash
# Fast build (skip tests)
./build-and-deploy.sh

# Full build with tests
./build-and-deploy.sh --with-tests
```

---

## 14. Adding Features

### 14.1 Adding a New Repository Adapter

1. **Create the Maven module:**

```bash
mkdir -p myformat-adapter/src/main/java/com/auto1/pantera/myformat/http
```

Add to the root `pom.xml` `<modules>` section:

```xml
<module>myformat-adapter</module>
```

Create `myformat-adapter/pom.xml` with parent `com.auto1.pantera:pantera:2.0.0` and dependencies on `pantera-core` and `pantera-storage-core`.

2. **Implement the Slice:**

```java
package com.auto1.pantera.myformat.http;

import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Storage;
import java.util.concurrent.CompletableFuture;

public final class MyFormatSlice implements Slice {
    private final Storage storage;

    public MyFormatSlice(final Storage storage) {
        this.storage = storage;
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line,
        final Headers headers,
        final Content body
    ) {
        // Route by HTTP method and path
        // Handle PUT (upload), GET (download), DELETE, etc.
    }
}
```

For proxy support, extend `BaseCachedProxySlice`:

```java
public final class MyFormatCachedProxy extends BaseCachedProxySlice {
    @Override
    protected boolean isCacheable(final String path) {
        return path.endsWith(".pkg");
    }
}
```

3. **Register in RepositorySlices:**

Edit `pantera-main/src/main/java/com/auto1/pantera/RepositorySlices.java`. Add a case to the repository type switch:

```java
case "myformat":
    slice = new MyFormatSlice(storage);
    break;
```

A hosted adapter should take `cfg.immutable()` and refuse to overwrite a stored artifact when it is `true`, and be wrapped in `hostedDelete(cfg, ...)` so `DELETE /<repo>/<path>` works (pass a predicate to keep native delete endpoints with the adapter). Add a `FormatDeleteHooks` entry if the format keeps metadata that must stop listing deleted files. A proxy adapter is wrapped in `proxyEvict(cfg, ...)`.

4. **Add tests** following the patterns in existing adapters (unit tests with `InMemoryStorage`, integration tests with `*IT.java` suffix).

### 14.2 Adding a New API Endpoint

1. **Create a handler class** in `pantera-main/src/main/java/com/auto1/pantera/api/v1/`:

```java
package com.auto1.pantera.api.v1;

import io.vertx.ext.web.RoutingContext;

public final class MyFeatureHandler {
    public void handle(final RoutingContext ctx) {
        ctx.response()
            .putHeader("Content-Type", "application/json")
            .end("{\"result\": \"ok\"}");
    }
}
```

2. **Register the route** in `AsyncApiVerticle`:

In the `start()` method of `AsyncApiVerticle`, add the route to the Vert.x `Router`:

```java
router.get("/api/v1/my-feature")
    .handler(JWTAuthHandler.create(jwt))
    .handler(new MyFeatureHandler()::handle);
```

### 14.3 Adding a New Storage Backend

1. Create a new sub-module under `pantera-storage/` (e.g., `pantera-storage-gcs`).
2. Implement the `Storage` interface.
3. Implement `StorageFactory` to create instances from YAML configuration.
4. Register the factory in the storage factory chain.
5. Run the `StorageWhiteboxVerification` test harness against your implementation to ensure compliance with the `Storage` contract.

### 14.4 Adding a New Search Field

The search query parser is in `pantera-main/src/main/java/com/auto1/pantera/index/SearchQueryParser.java`. It translates a structured query string into a `SearchQuery` record containing FTS terms and typed `FieldFilter` instances.

**To add a new filterable field (e.g., `owner:alice`):**

1. Register the field in `SearchQueryParser.FIELD_MATCH_TYPES`:

```java
private static final Map<String, MatchType> FIELD_MATCH_TYPES = Map.of(
    "name",    MatchType.ILIKE,
    "version", MatchType.ILIKE,
    "repo",    MatchType.EXACT,
    "type",    MatchType.PREFIX,
    "owner",   MatchType.ILIKE   // new
);
```

2. Handle the new field in `DbArtifactIndex` when building the SQL `WHERE` clause. The `FieldFilter` record exposes `field()`, `values()`, and `matchType()`.

3. Add unit tests to `SearchQueryParserTest` for the new field. Test plain FTS, single filter, OR grouping, and mixed queries.

**`SearchQuery` record:**

```java
record SearchQuery(String ftsQuery, List<FieldFilter> filters) { }
record FieldFilter(String field, List<String> values, MatchType matchType) { }
```

`ftsQuery` is passed to the existing PostgreSQL `tsvector` path. `filters` generate additional `WHERE` clauses appended with `AND`.

### 14.5 PagedResult and Server-Side Pagination

Endpoints that return paginated lists of users or roles use the shared `PagedResult<T>` record:

```java
// pantera-main/src/main/java/com/auto1/pantera/db/dao/PagedResult.java
public record PagedResult<T>(List<T> items, int total) {}
```

DAO methods follow this signature pattern:

```java
public PagedResult<JsonObject> listPaged(
    String query,       // case-insensitive substring filter (null = no filter)
    String sortField,   // validated against an allowlist before use in SQL
    String sortDir,     // "asc" or "desc"
    int page,
    int size
) { ... }
```

The SQL uses `COUNT(*) OVER()` window functions so both the total count and the page rows are retrieved in a single query. Sort fields are validated against an explicit allowlist before being interpolated into SQL to prevent injection.

**Relevant files:**
- `pantera-main/src/main/java/com/auto1/pantera/db/dao/UserDao.java`
- `pantera-main/src/main/java/com/auto1/pantera/db/dao/RoleDao.java`
- `pantera-main/src/main/java/com/auto1/pantera/api/v1/UserHandler.java`
- `pantera-main/src/main/java/com/auto1/pantera/api/v1/RoleHandler.java`

### 14.6 GroupResolver: Index-Miss Fanout

`GroupResolver` (pantera-main `group/`) resolves a parsed artifact name through the artifact index. On an index hit it walks only the members the index names, in declared order. On an index miss, or when every targeted member answers 404 (index/storage drift), it runs the index-miss fanout in `indexMissFanout`: the **hosted members not already tried** in declared order, then the **proxy members** in declared order.

Hosted members are part of the index-miss fanout because the index is written asynchronously by `DbConsumer` (2 s / 200-event batches). A freshly uploaded artifact is served by its hosted member before its index row exists. Skipping hosted members on a miss made the group answer 404, and negative-cache it, for that window. Hosted reads are local storage lookups, so the probe is cheap.

Related invariants in the same class:

- The negative-cache key carries the file: `NegativeCacheKey(group, type, name, "<version>/<file>")`. Version-less (metadata) keys keep an empty version and are never cached.
- The sibling pin (`memberPin`) is keyed by `name@version`, never set for version-less requests, and never renewed by a pin-routed hit. A pinned member with an open group breaker is not used (the pin is dropped before any request). Any other answer from the pinned member (404, a genuine failure, or the marked 503 of an open upstream circuit) drops the pin, and the normal resolution (index lookup, targeted read, index-miss fanout) continues with the pinned member excluded. The member is asked once per request, so one request records at most one breaker failure, and a marker 503 records none. The pinned outcome is folded into the terminal the same way the walk folds it: if no other member serves, a genuine failure answers the `AllProxiesFailed` (proxy) or `StorageUnavailable` (hosted) fault, and a circuit-open skip answers 503 + `Retry-After`. Only an authoritative 404 from the pinned member lets a final 404 be negative-cached.
- A member `3xx` is skipped without `recordFailure()` and marks the walk unverified (no negative-cache write).
- `pypi-group` rewrites `/simple/<name>/` to the PEP 503 normalised name before the walk.
- `go-group` wraps the resolver in `GoGroupSlice`, which merges `<module>/@v/list` over the resolver's own `MemberSlice` list (shared `AutoBlockRegistry` per member). An open-circuit member gets only an `X-Pantera-Cache-Only` probe. A marked 502 is a skip without conviction. Genuine outcomes record success or failure. With no list, a failure answers `AllProxiesFailed`, all-skipped answers 503 + `Retry-After`, and only an all-404 result falls back to the walk.
- `docker-group` wraps the resolver in `DockerGroupSlice`. It answers `/_catalog` itself: every member's catalog is fetched from the group cursor on (renamed to `<member>/<image>`), and the union is renamed to `<group>/<image>` and paged, with a `Link: rel="next"` header on a full page. Member handling follows `GoGroupSlice`: an open-circuit member or a marked 502 is a skip without conviction, and a genuine 5xx records a failure. Failed members leave a partial catalog. When no member contributes and one was unavailable, the answer is 503 + `Retry-After`. Every other request goes through the walk, and a `Link` header on the walk's answer (a full tags page) is rewritten from `/v2/<member>/...` to `/v2/<group>/...`.

`proxyMembers` is a `Set<String>` injected at construction time by `RepositorySlices`, which classifies each member by its configured type. To ensure a new adapter type is treated as a proxy in the fanout, register it as a proxy type in `RepositorySlices` when building the `GroupResolver`.

---

## 15. Testing

### Test Categories

| Category | Pattern | Runs With | Description |
|----------|---------|-----------|-------------|
| Unit tests | `*Test.java` | `mvn test` | Fast, no external dependencies. Use `InMemoryStorage`, mocks. |
| Integration tests | `*IT.java`, `*ITCase.java` | `mvn verify -Pitcase` | Require Docker (TestContainers). Test full adapter flows. |
| Network integration tests | `@Tag("network")` on an `*IT.java` / `*ITCase.java` | `mvn verify -Pitcase -Dit.network=true` | Reach a public internet host at test time (Maven Central, PyPI, packagist.org, Docker registries). Failsafe excludes the tag by default, so `-Pitcase` alone stays offline. The tag marks tests whose behaviour goes through Pantera to a live public upstream; a test that only runs a local container, or whose Docker daemon pulls a pinned fixture image (as every Testcontainers test does), is not tagged. |
| Database tests | Extend TestContainers PostgreSQL | `mvn verify -Pitcase` | Use `@Container` annotation with PostgreSQL TestContainer. |
| Valkey tests | Gated by `VALKEY_HOST` env var | Manual | Require a running Valkey instance. Skipped when env var is absent. |

### Test Patterns

**InMemoryStorage for unit tests:**

```java
final Storage storage = new InMemoryStorage();
storage.save(new Key.From("my/key"), new Content.From("data".getBytes()))
    .join();
```

**Hamcrest matchers:**

The codebase uses Hamcrest extensively for readable assertions:

```java
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

assertThat(response.status(), equalTo(RsStatus.OK));
assertThat(keys, hasSize(3));
assertThat(body, containsString("artifact"));
```

**TestContainers for PostgreSQL:**

```java
@Container
static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16")
    .withDatabaseName("pantera_test");

@BeforeEach
void setUp() {
    final DataSource ds = /* create HikariCP from PG.getJdbcUrl() */;
    ArtifactDbFactory.createStructure(ds);
}
```

### Running Tests

```bash
# Unit tests only
mvn test

# Unit tests for a specific module
mvn test -pl maven-adapter

# Integration tests (requires Docker)
mvn verify -Pitcase

# A specific test class
mvn test -pl pantera-core -Dtest=NegativeCacheTest

# Valkey-dependent tests

# Skip tests entirely
mvn install -DskipTests
```

### Client Test Suite

Each format with a common client has a `test.sh` under `pantera-main/docker-compose/pantera/artifacts/<format>/`: npm (with yarn, pnpm and corepack), PyPI with pip and twine, PyPI with uv, Maven, Gradle, Go, Composer, Docker, Helm, RubyGems, generic files, and Terraform with OpenTofu. A script drives the real client, not a mock, against the running local stack, and checks what the Maven tests do not reach: uploads and installs end to end, the client's auth files, and cooldown as a client sees it. The scripts run by hand and are not part of any CI job.

```bash
cd pantera-main/docker-compose/pantera/artifacts
./run-all.sh                  # every format, one result line each
./run-all.sh maven php        # only these formats
./maven/test.sh --cooldown    # one section of one format
```

- **Repositories.** A script creates the sample repositories it uses (`pantera-main/docker-compose/pantera/repo/<name>.yaml`) through the management API when the server does not have them. It never changes or deletes a repository that exists.
- **Login.** The scripts sign in as the `pantera` user of `pantera-main/docker-compose/pantera/security/users/pantera.yaml`, the local stack's fixture. Set `PANTERA_CREDS=user:password` to use another user, and `PANTERA_URL`, `PANTERA_BACKEND` and `PANTERA_API` to test another server.
- **Cooldown.** Every sample proxy has its own 7-day `cooldown` block. A script asks the upstream registry for a version published inside the window, from a short list of packages that publish nearly every day. It checks that Pantera leaves that version out of the version list and refuses its files with `403` and `X-Pantera-Cooldown: blocked`, that the client cannot install it, and that an older version installs. When no candidate has a version young enough, the check is reported as skipped, never as passed.
- **A file asked for first.** The npm, PyPI (pip and uv) and Composer cooldown checks also ask for the file of a fresh version before its version list, as an install from a lock file does, on a temporary proxy repository that the script creates from the sample and deletes, with its data, at the end of the run.
- **Results.** A script exits `1` when a check failed. Skipped checks, such as a client that is not installed, do not fail it.
- **No prompts.** A script never reads the terminal: a client that asks for input (a sign-in, a confirmation) gets end of file and fails at once, and its check reports the failure.
- **Your machine.** Client settings and caches go to a temporary directory; `~/.m2`, `~/.npmrc`, `~/.docker`, `~/.terraformrc` and the like are neither read nor changed.

NuGet, Conan, Conda, Debian, RPM and Hex have no client script; their clients are covered by the integration tests (`mvn verify -Pitcase`, see `test_images/README.md`).

---

## 16. Debugging

### Common Issues

**1. Event loop thread blocking**

**Symptom:** Vert.x logs "Thread blocked" warnings. All HTTP requests stall.

**Root cause:** A blocking operation (JDBC, `BlockingStorage`, synchronous file I/O) is running on the Vert.x event loop instead of a worker pool.

**Fix:** Wrap blocking calls with `DispatchedStorage` or move to `StorageExecutors.READ/WRITE`. Never call `.join()` or `.get()` on a `CompletableFuture` from the event loop.

**2. Memory leaks (ByteBuffer accumulation)**

**Symptom:** Heap grows steadily; GC cannot reclaim buffers.

**Root cause:** Response `Content` (a `Publisher<ByteBuffer>`) is not consumed. When a proxy response body is ignored (e.g., on 404 handling), the publisher holds references to byte buffers.

**Fix:** Always consume the response body, even on error paths: `resp.body().asBytesFuture().thenAccept(bytes -> { /* discard */ })`.

**3. Connection pool exhaustion**

**Symptom:** `SQLTransientConnectionException: HikariPool - Connection is not available, request timed out after 5000ms`.

**Root cause:** Too many concurrent database operations. Connection leak or pool too small.

**Fix:**
- Increase pool size: set env `PANTERA_DB_POOL_MAX=100`.
- Check for connection leaks: lower `PANTERA_DB_LEAK_DETECTION_MS=30000` to surface leaks faster.
- Monitor `hikaricp_connections_active` and `hikaricp_connections_pending` Prometheus metrics.

**4. RequestDeduplicator zombies**

**Symptom:** Certain artifacts return 503 even though upstream is healthy. `dedup-cleanup` thread logs evictions.

**Root cause:** An upstream fetch future was never completed (e.g., exception swallowed, Jetty client timeout not propagated).

**Fix:**
- Lower zombie threshold: set env `PANTERA_DEDUP_MAX_AGE_MS=60000` (1 minute).
- Monitor `deduplicator.inFlightCount()` via JMX or custom metric.
- Check Jetty client timeout settings match Vert.x request timeout.

**5. Negative cache staleness**

**Symptom:** A newly published artifact returns 404 from a proxy repository.

**Root cause:** The artifact was previously cached as "not found" in the negative cache.

**Fix:**
- Call the negative cache invalidation API endpoint.
- Invalidate programmatically: `NegativeCache.invalidate(key)` or `NegativeCache.clear()`.
- Reduce TTL: configure `PANTERA_NEGATIVE_CACHE_TTL_HOURS=1`.
- Cross-instance invalidation happens automatically if Valkey is configured.

### Debug Logging

Enable verbose logging for specific packages via `log4j2.xml`:

```xml
<Logger name="com.auto1.pantera.http.cache" level="DEBUG" />
<Logger name="com.auto1.pantera.db" level="DEBUG" />
<Logger name="com.auto1.pantera.asto.s3" level="DEBUG" />
```

Or at runtime via environment variable:

```bash
-Dlog4j2.configurationFile=/etc/pantera/log4j2.xml
```

### JVM Debug Flags

```bash
# Remote debugging
-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:5005

# Flight Recorder (continuous profiling)
-XX:StartFlightRecording=dumponexit=true,filename=/var/pantera/logs/pantera.jfr,maxsize=500m

# Heap dump on OOM (enabled by default in Dockerfile)
-XX:+HeapDumpOnOutOfMemoryError
-XX:HeapDumpPath=/var/pantera/logs/dumps/heapdump.hprof

# GC logging (enabled by default in Dockerfile)
-Xlog:gc*:file=/var/pantera/logs/gc.log:time,uptime:filecount=5,filesize=100m
```

### Diagnostic Tools

The image has no shell and no JDK tools: run `jattach` (installed in the image, for `jstack`, `jmap` and `jcmd`) with `docker exec`, against Java, which is process 1. For anything else, start a debug container that shares the network of the Pantera container (`docker run --rm -it --network container:pantera nicolaka/netshoot`) or, on Kubernetes, `kubectl debug -it <pod> --image=<image> --target=<container>`.

**Thread dump:**

```bash
docker exec pantera jattach 1 threaddump > threaddump.txt
```

**Heap dump:**

```bash
docker exec pantera jattach 1 dumpheap /var/pantera/logs/dumps/heap.hprof
```

**Java Flight Recorder:**

```bash
# Start recording
docker exec pantera jattach 1 jcmd "JFR.start name=pantera duration=60s filename=/var/pantera/logs/pantera.jfr"

# Dump recording
docker exec pantera jattach 1 jcmd "JFR.dump name=pantera filename=/var/pantera/logs/pantera.jfr"
```

**Key metrics to watch:**

| Metric | Alert Threshold | Description |
|--------|----------------|-------------|
| `pantera.pool.read.queue` | > 100 | READ pool is saturated. |
| `pantera.pool.write.queue` | > 50 | WRITE pool is saturated. |
| `hikaricp_connections_pending` | > 10 | DB pool exhaustion imminent. |
| `pantera.events.queue.size` | > 1000 | Event processing falling behind. |
| `vertx_http_server_active_connections` | -- | Current connection count. |
| `pantera_repo_requests_total` | -- | Requests clients sent to each repository (a group's calls to its members are not counted). |

---

## 17. Performance benchmarking


Quick start:
```bash
cd performance
make setup    # generate mock-upstream bodies
make smoke    # one cell end-to-end (~15-20 min)
make matrix   # full 6-cell matrix (~2 h)
```

---

*This document covers Pantera version 2.0.0. For questions, contact the Auto1 DevOps Team.*
