# Cooldown Metadata Filtering

> **Audience:** Developers and operators. Describes the two-layer cooldown enforcement architecture introduced in v2.2.0.

---

## Overview

Pantera enforces artifact cooldown at two layers:

1. **Soft metadata filter** -- when a client fetches package metadata (version
   lists, index pages, packuments), blocked versions are silently removed from
   the response. The client never sees blocked versions in the first place.
   This layer covers both direct installs and transitive dependency resolution
   (see "Transitive Dependency Behaviour" below).
2. **Hard 403 / 404 response** -- if a client requests a specific blocked
   artifact by direct URL (bypassing metadata), Pantera returns a per-adapter
   error response with structured details. Most adapters return 403 Forbidden
   with a `Retry-After` header; Docker returns `404 MANIFEST_UNKNOWN` per
   registry spec so `docker pull` treats the tag as non-existent. `file-proxy`
   is covered only at this layer (timestamp-based gate), because raw files
   have no version-resolution metadata to filter.

This two-layer design prevents build tools from resolving blocked versions
while providing clear, format-appropriate error signalling when direct access
is attempted.

## Cooldown / negative-cache coherence (2.3.0)

A "no versions available" outcome caused by cooldown (every version of a
package currently blocked) is **never** written to the negative (404) cache.
This matters because PyPI's `/simple/{pkg}/` and `/pypi/{pkg}/json` handlers
answer an all-blocked package with `404` (carrying `X-Pantera-Cooldown:
all-blocked`) so pip's normal "package not found" error path applies — but
that 404 is transient by nature: it should stop the moment the block window
lapses, not persist for the negative-cache TTL.

The guarantee holds structurally, not by a special-cased check:
`NegativeCacheKey.fromPath` parses a metadata-surface path (no per-version
file extension) to an **empty** `artifactVersion`, and
`NegativeCache.cacheNotFound` unconditionally refuses to write any key whose
version is empty (the same guard that already protects npm packuments,
`maven-metadata.xml`, and Go `@latest` from being hard-negative-cached).
A fully-blocked package therefore re-evaluates cooldown fresh on every
request and becomes installable again on the very next request once the
block lifts. This does not reopen the thundering-herd problem the negative
cache exists to solve for genuine absences: a *versioned* artifact fetch
(e.g. a specific `.whl`) still negative-caches normally.

## Supported Adapters

The coverage matrix below is the **final state** for v2.2.0. Every proxy adapter that
has version-resolution semantics now filters both its direct version-listing endpoint
and any unbounded-latest resolution endpoint the client can query.

| Proxy adapter      | Endpoints filtered (direct & unbounded / transitive resolution) |
|--------------------|------------------------------------------------------------------|
| maven-proxy        | `maven-metadata.xml` (rewrites `<versions>`, `<latest>`, `<release>`) |
| gradle-proxy       | Same as maven-proxy (reuses Maven components) |
| npm-proxy          | `GET /{pkg}` (packument -- full and abbreviated), `GET /{pkg}/latest` (dist-tag shortcut). `dist-tags.latest` is rewritten to the highest non-blocked version; other dist-tags pointing to blocked versions are dropped. |
| pypi-proxy         | `/simple/{pkg}/` (PEP 503 HTML index), `/pypi/{pkg}/json` and `/pypi/{pkg}/{ver}/json` (JSON API). `info.version` and `urls` are rewritten to the highest non-blocked version using PEP 440 ordering. |
| docker-proxy       | `/v2/{name}/tags/list` (filters the `tags` array); `/v2/{name}/manifests/{tag}` (returns 404 `MANIFEST_UNKNOWN` when the tag resolves to a blocked digest or the tag itself is blocked). `/manifests/<digest>` continues through the existing digest-level cooldown check. |
| go-proxy           | `/{module}/@v/list` (filters the version list); `/{module}/@latest` (rewrites `Version` to the highest non-blocked version if upstream latest is blocked; preserves `Origin`; returns 403 if every version is blocked). |
| php-proxy (Composer) | `/packages/{vendor}/{pkg}.json`, `/p2/{vendor}/{pkg}.json` (per-package version filtering); `/packages.json`, `/repo.json` (the proxy serves its own root, whose `metadata-url` points at its `/p2/` endpoint, so versions are filtered per package; the upstream root is not fetched). |
| file-proxy         | **No metadata filtering.** File / raw proxies have no version-resolution semantics -- no tags, no version lists, no packument. Cooldown applies only at the artifact-fetch layer, based on the file's cached-at / remote-modified timestamp relative to the cooldown window. See the dedicated section below. |

Packages exempted from cooldown on a proxy repository (2.2.11, see [Cooldown: Exempt Packages](admin-guide/cooldown.md#exempt-packages-from-cooldown)) skip this filtering entirely: `MetadataFilterService` returns before the metadata is produced, parsed or cached, and `JdbcCooldownService.evaluate` allows their downloads before any cache or database lookup.

### Hosted-only adapters (out of scope)

`gem`, `helm`, `rpm`, `conan`, `conda`, `hexpm`, `nuget`, and `deb` have no `-proxy`
variant in Pantera and therefore never apply cooldown. Hosted repositories serve
your own published artifacts where delaying visibility makes no sense.

### file-proxy scope: artifact-fetch-layer only

`file-proxy` is deliberately excluded from metadata filtering because raw file
proxies do not participate in version resolution:

- There is no "latest version" concept -- each file is its own resource.
- There is no version list endpoint to filter.
- Clients fetch by exact URL; the package-manager resolver abstraction does not apply.

Cooldown still protects file-proxy repositories, but only at the artifact-fetch
layer: if the underlying file's cached-at / remote-modified timestamp falls
within the cooldown window, the fetch is blocked with the standard 403 envelope.
The special-case handling lives in `RepositoryEvents.java` (file / file-proxy
branch of the version-inference path) -- file proxies bypass the parser/filter
pipeline entirely and go directly through the timestamp-based gate.

## Per-Adapter Metadata Filtering Behaviour

### Maven / Gradle

Two metadata code paths are supported, with separate SPI implementations.

**Artifact-level `maven-metadata.xml`** (under `{group}/{artifact}/`):

- **Parser:** DOM-parses; `extractVersions` reads `<version>` elements from `<versions>`. `extractReleaseDates` returns an empty map — the format does not carry per-version timestamps.
- **Filter:** Removes blocked `<version>` nodes; updates `<lastUpdated>` to current UTC.
- **`<latest>` / `<release>` rewriting**: when any version is blocked, `<latest>` is rewritten to the most recent non-blocked entry and `<release>` is recomputed from the filtered list as the latest non-SNAPSHOT survivor. Both are rewritten unconditionally on a non-empty block set — covers the case where upstream `<latest>` itself wasn't blocked but `<release>` pointed at a blocked stable.
- **Rewriter:** Serializes DOM back to XML bytes.
- **Detector:** Path ends with `maven-metadata.xml` and the immediate parent is NOT a version directory.
- Cooldown enforcement requires per-version dates, which are sourced from `artifact_publish_dates` (populated at cache-write time from upstream `Last-Modified`). Without this, every version's lookup returns empty and the filter no-ops.

**Snapshot-level `maven-metadata.xml`** (under `{group}/{artifact}/{version}-SNAPSHOT/`):

- **Parser:** DOM-parses; `extractVersions` reads `<snapshotVersion><value>` (the timestamped form, e.g. `1.0-20260519.090000-1`). `extractReleaseDates` reads the sibling `<updated>` element (`yyyyMMddHHmmss`) — SNAPSHOT-level metadata IS self-dated, no out-of-band lookup needed.
- **Filter:** Removes blocked `<snapshotVersion>` entries; rewrites `<snapshot><timestamp>` and `<snapshot><buildNumber>` to match the surviving newest entry; updates `<lastUpdated>`.
- **Rewriter:** Serializes DOM back to XML bytes.
- **Detector:** Path ends with `maven-metadata.xml` and the immediate parent ends with `-SNAPSHOT`.

**Direct artifact admission (`*.jar`, `*.pom`, `*.module`, `*.aar`, …):**

- `CachedProxySlice.preProcess` routes primary artifacts through `verifyAndServePrimary`, which runs `cooldown.evaluate(...)` on the cache-miss path. Versions still within cooldown never enter cache; cache-hit serves are not re-evaluated (admission-gate model). Manual blocks of already-cached versions require cache eviction by an admin — `JdbcCooldownService.invalidateEnvelope` handles the metadata side; the storage side is the admin's tool.
- Every primary file of a version — `.jar`, `.pom`, Gradle `.module`, `.war`, `.aar`, classifier jars including `-sources` / `-javadoc` — is gated under the same `(artifact, version)` key as the main jar (`MavenVersionFile`), so one block covers the whole version and one unblock releases it. Checksum and signature sidecars (`.sha1`, `.md5`, `.sha256`, `.sha512`, `.asc`) are not gated; they follow their primary.
- For SNAPSHOT artifacts, `buildCooldownRequest` derives the timestamped form from the directory's base version and the file name (`my-lib/1.0-SNAPSHOT/my-lib-1.0-20260519.090000-1.jar` → `1.0-20260519.090000-1`), so each timestamped binary gets its own admission decision and hyphenated artifactIds never mis-split.

**ETag / Last-Modified contract.** Responses emit a Pantera-computed weak ETag (`W/"<sha256-base64-of-filtered-body>"`) and a fresh `Last-Modified` (HTTP-date now). Upstream `X-Checksum-*`, `CF-*`, `Age`, `X-Amz-*` are stripped — they would advertise checksums of the unfiltered upstream bytes that Pantera does not serve. Inbound `If-None-Match` matching the computed ETag returns `304` with empty body.

**Filtered-output cache.** The proxy keeps no private filtered-bytes cache: the filtered result is cached only in the shared envelope cache (`FilteredMetadataCache`), which every block, unblock, expiry, upstream refresh and upload invalidates. Both metadata levels are keyed by the dotted artifact package (`com.example.my-lib`) — the same name snapshot downloads record block rows under — and the snapshot-level envelope uses its own variant (`snapshot-1.0-SNAPSHOT`) so it never collides with the artifact-level envelope. When every version is blocked the proxy answers `403` with `X-Pantera-Cooldown: all-blocked`. When the filtering fails (database error, timeout, a document the parser cannot read), the document is decided by the release dates of its versions alone (`CooldownMetadataService.filterByReleaseDates`), as any list cooldown cannot check; one that cannot be decided that way either is refused with `403` and `X-Pantera-Cooldown: unavailable`. It is never served unfiltered (up to 2.2.20 it was).

**Groups.** A Maven/Gradle group relays the winning member's already-filtered `maven-metadata.xml` and caches it per node for 10 minutes. The cache listens for cooldown package-change events (delivered on every node) and drops that package's artifact- and snapshot-level entries, and everything on a policy change; there is no distributed primary tier. A `maven-metadata.xml` that no member has is remembered the same way (per node, 10 minutes, answered `404` with `event.reason` `negative_cache` and no member walk), but only when every member answered a plain `404`: a member that failed (5xx, 429, exception) makes the group answer `502`, a member whose upstream circuit is open or whose bulkhead is full makes it `503` with `Retry-After`, and any other member answer makes it a `404` that is not remembered. The remembered miss is dropped by the same package-change events, which a hosted member also sends when a `maven-metadata.xml` is uploaded to it and a proxy member when new metadata lands in its cache, so a `mvn deploy` is visible through every group, nested groups included, at once. A member answer carrying `X-Pantera-Cooldown` (any status) ends the walk and is relayed verbatim — never cached, never replaced by the stale fallback — and the `.sha1` / `.md5` of such metadata relays the same answer. Gradle uses the same components; Gradle Module Metadata (`.module`) files are admission-gated like any other primary artifact — they carry no version list of their own, so no filter rewriting applies.

### SNAPSHOT classifier knob

A `snapshots:` block under `cooldown:` (global) and under any `cooldown.repo_names:` entry (per-repo) lets operators set a stricter (or laxer) cooldown for SNAPSHOT artifacts specifically. Both sub-knobs are optional:

```yaml
cooldown:
  enabled: true
  minimum_allowed_age: 7d
  snapshots:
    enabled: true
    minimum_allowed_age: 14d        # SNAPSHOTs gated for 14d, releases for 7d
  repo_names:
    my-internal-mvn:
      enabled: true
      minimum_allowed_age: 21d
      snapshots:
        minimum_allowed_age: 30d    # this repo's SNAPSHOTs gated for 30d
```

Precedence (highest first): per-repo-name SNAPSHOT → per-repo-name (non-SNAPSHOT) → global SNAPSHOT → per-type → global default. Applies only when the request's version matches the SNAPSHOT timestamp pattern (e.g. `1.0-20260519.090000-1`). Configurable from the admin UI on both the global Settings page (SNAPSHOT cooldown card) and the per-repo Edit page (Cooldown card with master toggle).

### npm

- **Packument endpoint (`GET /{pkg}`):** blocked version keys are removed from
  `versions`, `time`, and `dist-tags`. `dist-tags.latest` is rewritten to the
  highest non-blocked version; other dist-tags pointing to blocked versions
  are dropped.
- **Streaming (2.2.11):** the packument is never held in memory. Cooldown
  decides on the packument's *skeleton* (`name`, `dist-tags`, `time` and the
  version keys, well under 1 MB even for ten thousand versions), extracted by
  streaming the stored document on an envelope miss; the envelope caches the
  filtered skeleton, not the document. The response is streamed from storage
  through the verdict: only versions and `time` entries present in the
  filtered skeleton are emitted (a version the cached verdict has not seen is
  withheld, never served unevaluated), `dist-tags` is replaced by the
  filtered one, and relative tarball URLs (every `tarball` string, at any
  depth, as on the unfiltered path) are prefixed on the way through.
  Kept `time` entries are served with their stored value, including
  non-string ones such as `time.unpublished`. Only the first JSON value of
  the stored document is read. The filtered body is compact JSON; its `ETag`
  derives from the stored content hash and the filtered skeleton with its
  members sorted by key, so it does not depend on whether a full or an
  abbreviated request filled the verdict cache. When cooldown cannot evaluate a
  stored packument, the request answers `502` instead of serving it
  unfiltered. A cooldown that cannot check a version (its database fails, its
  circuit breaker is open) gives no verdict instead of failing, and the
  versions are kept or hidden by their release date (see
  [When Cooldown Cannot Check](admin-guide/cooldown.md#when-cooldown-cannot-check));
  a backend failure outside the evaluation (database error, timeout) is also a
  check that cannot be made: the stored document is decided by the release
  dates in its `time` (`CooldownMetadataService.filterByReleaseDates`), so an
  outage of the cooldown store neither breaks installs nor lists a version
  inside the window (up to 2.2.20 the document was served unfiltered). Ingest and serve parse with the same Jackson size
  limits, and the skeleton keeps only shallow string values (a non-string
  `time` entry keeps its key with an empty-object stub, a non-string
  dist-tag is dropped), so nothing deep reaches the cooldown parser. A
  single-version manifest (`GET /{pkg}/{version}`) is copied token by token
  out of the stored packument, never built as a tree, so a deeply nested
  version is served like any other; when the version key occurs more than
  once, the last occurrence is served, as a client parsing the packument
  sees it. Verdict envelopes cached by an earlier 2.2.11 build lack the
  `time` stubs and keep dropping `time.unpublished` until their TTL expires
  or the package is refreshed.
- **dist-tag shortcut (`GET /{pkg}/latest`):** served through the same filter
  path so unbounded `npm install foo` resolutions see only allowed versions.
- Supports both the full packument and the abbreviated (`application/vnd.npm.install-v1+json`) variant.
- Supports pre-warming the release-date cache from the `time` field (H1 optimisation).

### PyPI

- **Simple index (`/simple/{pkg}/`):** Always fetches PEP 691 JSON
  (`application/vnd.pypi.simple.v1+json`) from upstream — that's the only
  shape that carries `upload-time` (PEP 700) per file, which the cooldown
  filter needs to evaluate freshness. The handler then honours the
  client's `Accept` header: a uv client sending JSON gets JSON back
  (Jackson-filtered in place, preserving upstream `meta` / `name` /
  `versions`); a pip client gets PEP 503 HTML rebuilt from the same
  parsed index. When upstream omits `upload-time` (some private mirrors,
  or PyPI itself on the HTML route), the cooldown service falls back
  to `PublishDateRegistries` (`CACHE_ONLY`) so the canonical
  `artifact_publish_dates` row populated by the cache-write pipeline
  drives the decision.
- **JSON API (`/pypi/{pkg}/json`):** Filters `releases` by version; rewrites
  `info.version` and the top-level `urls` array to reflect the highest
  non-blocked version using PEP 440 ordering.
- **Per-version JSON API (`/pypi/{pkg}/{ver}/json`):** Proxied from the same
  JSON API upstream; a version under cooldown answers `404` (with
  `X-Pantera-Cooldown: blocked`), exactly like a version that does not exist.
- Both endpoints are covered because package managers and browsers resolve
  unbounded `pip install foo` through different paths.
- **HEAD support:** Hosted PySlice handles `HEAD` on both the file path
  (`.whl` / `.tar.gz` / `.zip` / …) and the index path. `uv lock` probes
  every artifact URL with HEAD before deciding to stream — without the
  HEAD route the request fell through to the 404 fallback and uv
  aborted with "Failed to fetch". The HEAD handler reuses the GET path
  (RFC 9110 §9.3.2) and drains the body before returning.

### Docker

- **Tags list (`/v2/{name}/tags/list`):** Jackson parses the `tags` array; blocked
  tags are removed. A tag the proxy has not fetched yet has no release date
  (`DockerProxyCooldownInspector.undatedFor`): it is allowed, and the verdict
  is remembered for at most `DockerProxyCooldownInspector.SEEN` (one hour),
  then the tag is evaluated again.
- **Release date:** the `created` time of the image config
  (`ImageReleaseDate`; for a multi-arch index, that of its first image). A
  config read without `created` is "no date"; a config that cannot be read
  (not held, upstream failure, not JSON, `created` not a time) fails the date
  lookup, so cooldown cannot check the image.
- **Manifest by tag (`/v2/{name}/manifests/{tag}`):** When the tag resolves to a
  blocked digest, or the tag itself is blocked, returns a registry-spec
  `MANIFEST_UNKNOWN` 404 so `docker pull` behaves as if the tag does not exist.
- **Manifest by digest (`/v2/{name}/manifests/sha256:...`):** Continues through
  the existing digest-level cooldown check (unchanged).

### Go

- **Version list (`/{module}/@v/list`):** Splits plain-text response by newline;
  blocked versions are removed.
- **Latest endpoint (`/{module}/@latest`):** If the upstream `Version` is
  blocked, the response is rewritten to the highest non-blocked version while
  preserving the `Origin` block. If every version is blocked, returns 403 via
  the adapter's `CooldownResponseFactory`.
- Covering `@latest` closes the unbounded-resolution gap for `go get`.

### Composer (PHP)

- **Per-package (`/packages/{vendor}/{pkg}.json`, `/p2/{vendor}/{pkg}.json`):**
  Jackson parses the `packages.{name}` map; blocked version keys are removed.
- **Root aggregation (`/packages.json`, `/repo.json`):** Filters inline packages
  embedded in the root document. Lazy-providers schemes (`providers-url`,
  `metadata-url`) are passed through unchanged so Composer continues to fetch
  per-package documents -- which are filtered as above.

## 403 Response Factories

Each adapter provides a `CooldownResponseFactory` that builds format-appropriate 403 responses:

| Adapter    | Content-Type          | Body Shape                                      |
|------------|-----------------------|-------------------------------------------------|
| Maven      | `text/plain`          | Human-readable blocked message with unblock timestamp |
| npm        | `application/json`    | npm-compatible JSON error envelope               |
| PyPI       | `text/plain`          | Human-readable message                           |
| Docker     | `application/json`    | Docker registry error spec JSON                  |
| Go         | `text/plain`          | Human-readable message with ISO-8601 timestamp   |
| Composer   | `application/json`    | Composer-compatible JSON error                   |
| Gradle     | `text/plain`          | Reuses Maven factory                             |

All responses include:
- `Retry-After` header (seconds until block expires)
- `X-Pantera-Cooldown: blocked` header

---

## Transitive Dependency Behaviour

When a client resolves dependencies end-to-end -- `npm install`,
`mvn dependency:resolve`, `go mod download`, `pip install -r requirements.txt`,
`composer update`, etc. -- the package manager queries the metadata endpoint of
each dependency, **including transitively-required ones**. Pantera's filter
removes blocked versions from every metadata response before the client sees
them. The resolver then picks compatible versions from the filtered set, as if
blocked versions never existed upstream.

The observable behaviour from the client's perspective:

- **Unbounded resolution** (e.g. `npm install foo` with no version constraint):
  the resolver falls back to the highest non-blocked version via the rewritten
  `dist-tags.latest` / `<latest>` / `@latest` / `info.version`.
- **Transitive dependency with a constraint that has at least one non-blocked match**
  (e.g. a dependency requires `^2.0.0` and versions 2.3.1..2.3.4 exist, with only
  2.3.4 blocked): the resolver transparently picks the next-best allowed
  version. The user's build succeeds with no indication that cooldown was
  involved.
- **Transitive dependency whose only matching version is blocked** (e.g. the
  sole version satisfying `^2.0.0` is blocked): the resolver fails with its
  normal "no matching version" error, indistinguishable from upstream genuinely
  not having a match. This is the intended **fail-closed** behaviour.
- **Direct fetch of a blocked version by URL** (e.g. `docker pull foo:1.2.3`
  where `1.2.3` is blocked): the adapter returns its format-appropriate 403 or
  404 (Docker: `MANIFEST_UNKNOWN`) so the client sees a clean negative result
  rather than serving the binary.

The same logic applies at every level of the dependency tree: Pantera filters
metadata per request, so a transitively-required version is blocked exactly the
same way a top-level dependency is.

## Performance Characteristics

### H1: Pre-warmed Release-Date Cache

When metadata is fetched and parsed, release dates embedded in the metadata (e.g., npm's `time` field) are extracted and used to pre-warm the `CooldownCache` L1. Versions older than the cooldown period are guaranteed allowed, so the L1 cache is populated with `false` (allowed) immediately -- avoiding a DB/Valkey round-trip on the hot path for the majority of versions.

### H2: Inline Known-Date Version Evaluation

Version cooldown evaluation is pure-CPU on the calling thread — Caffeine L1 lookup, then on miss a synchronous `checkExistingBlockWithTimestamp` DB read via the existing executor, then `shouldBlockNewArtifact` against the release date already parsed out of the upstream packument. There is no per-version network I/O on the filter path: dates come from the in-memory `releaseDates` map populated by `MetadataParser.extractReleaseDates`. The previous dedicated 4-thread `cooldown-eval` executor was removed in v2.2.0 when the timeout-wall fix landed (see CHANGELOG); the per-request fan-out cost is now dominated by the bounded number of versions inside the cooldown window (`maxVersionsToEvaluate`, default 50), not by thread-pool dispatch.

Per-endpoint handlers that sit outside `MetadataFilterService` apply the same bound directly (2.3.0): `GoListHandler` (`/{module}/@v/list`) caps evaluation at the newest 50 versions (by semver), matching `GoLatestHandler`'s pre-existing cap; `ComposerRootPackagesHandler` (`/packages.json`, `/repo.json`) caps evaluation at the newest 50 versions **per package** (by release date, falling back to semver when a version's date is unknown) — a Satis snapshot inlining hundreds of versions for one package no longer fans out a cooldown-service call per version. In both cases, versions beyond the cap are never evaluated and are therefore served as allowed (never filtered), and the handler logs once per request when the cap actually truncated evaluation (`event.action` `list_filter_eval_cap` / `root_filter_eval_cap`) so the truncation is an observable event, not a silent drop.

### H3: Stale-While-Revalidate (SWR) on FilteredMetadataCache

When a cached metadata entry expires, the stale bytes are returned immediately to the caller while a background task re-evaluates the metadata. This eliminates tail latency spikes at cache expiry boundaries. The SWR grace period is 5 minutes beyond the logical TTL.

**Cache coherence on background refresh:** a background refresh that lands changed upstream metadata invalidates the package's `FilteredMetadataCache` envelope — see [Refresh- and Upload-Driven Invalidation (2.2.7)](#refresh--and-upload-driven-invalidation-227) below. For npm the trigger is the `packumentWriteHook`, fired after a full re-fetch or after a conditional `If-None-Match` refresh whose ETag came back different; a `304` (unchanged) response fires nothing — there is nothing new to reveal.

**PyPI `/simple/` filtered-index cache (2.3.0):** `PypiSimpleHandler` sits outside `MetadataFilterService`, so its parse + per-version cooldown fan-out + filter + rewrite used to run on **every** `/simple/{pkg}/` request, even when the upstream index was unchanged. It now materialises the cooldown-filtered index into the same shared `FilteredMetadataCache` under the standard `metadata:{repoType}:{repoName}:{variant}:{packageName}` key (variant `default`; see *Envelope Key Shape* below), so the cost is paid once per (content, cutoff): a second identical request is served from cache without re-evaluating cooldown. Because the entry lives in the shared cache, every existing invalidation hook drops it — the JDBC block/unblock envelope invalidator, `invalidateAfterUpload`, cross-instance pub/sub, and the policy-change wipe — and the entry TTL is capped by the earliest `blockedUntil` so an aged-out version reappears on the next request after the window passes. Because the shared cache is keyed by package (not content), the handler additionally fingerprints (SHA-256) the upstream index bytes and self-busts the entry the instant the upstream content changes, so a proxy storage-cache refresh cannot leave a stale filtered view behind. The cached bytes are the filtered PEP 691 JSON (the production upstream shape); a PEP 503 HTML client is served the same filtered index re-rendered from cache without re-running cooldown.

### H4: L1 Cache Capacity (50K entries)

The `FilteredMetadataCache` L1 (Caffeine) defaults to 50,000 entries, configurable via the `PANTERA_COOLDOWN_METADATA_L1_SIZE` environment variable. It is also capped at 1 GiB of cached bytes (`PANTERA_COOLDOWN_METADATA_L1_MAX_BYTES`); whichever limit is reached first evicts.

### H5: Inflight-Map Memory Leak Fix

The `CooldownCache` inflight deduplication map now guarantees removal on both success and exceptional completion, preventing memory leaks when DB queries fail. A 30-second `orTimeout` safety net prevents zombie entries from lingering.

## Architecture: Handler-Dispatched Filtering

Each adapter registers a `CooldownAdapterBundle<T>` at startup via `CooldownAdapterRegistry`:

```java
public record CooldownAdapterBundle<T>(
    MetadataParser<T> parser,
    MetadataFilter<T> filter,
    MetadataRewriter<T> rewriter,
    MetadataRequestDetector detector,
    CooldownResponseFactory responseFactory
) {}
```

The bundle provides the parser/filter/rewriter/detector/response-factory building
blocks for a single metadata format.

### Handler dispatch in the adapter's proxy slice

All filtering is **handler-dispatched in the adapter's proxy slice, before the
generic upstream fetch path**. Each filterable endpoint owns its own request
lifecycle in a dedicated handler:

- `GoListHandler` -- `/{module}/@v/list`
- `GoLatestHandler` -- `/{module}/@latest`
- `PypiSimpleHandler` -- `/simple/{pkg}/`
- `PypiJsonHandler` -- `/pypi/{pkg}/json`, `/pypi/{pkg}/{ver}/json`
- `DockerTagsListHandler` -- `/v2/{name}/tags/list`
- `DockerManifestTagHandler` -- `/v2/{name}/manifests/{tag}`
- `ComposerPackageMetadataHandler` -- `/packages/...`, `/p2/...`
- `ComposerRootHandler` -- `/packages.json`, `/repo.json`
- (npm / Maven follow the same pattern for packument / `maven-metadata.xml`.)

A handler consumes the `CooldownAdapterBundle` components it needs (typically
the parser/filter/rewriter pair) and short-circuits the request **before**
control reaches the generic upstream fetch/cache path in `BaseCachedProxySlice`.

### Why handler dispatch, not one central `MetadataFilterService.filterMetadata(...)` call

The earlier design routed every adapter through a single
`MetadataFilterService.filterMetadata(...)` call using the bundle looked up by
`repoType`. That dispatch point remains in the codebase as a **legacy partial
abstraction** and still backs the single-metadata-endpoint cases, but it is
no longer the sole dispatch mechanism.

The SPI supports exactly **one detector+filter pair per repo type**. Adapters
with more than one metadata endpoint cannot be expressed through it:

- Go has `@v/list` + `@latest`
- PyPI has `/simple/` + `/pypi/{pkg}/json`
- Docker has `/tags/list` + `/manifests/{tag}`
- Composer has per-package + root aggregation

These adapters use per-endpoint handlers in the proxy slice's `response(...)`
method. Each handler owns its endpoint's parser, filter, rewriter, and error
path. The common SPI still supplies reusable pieces (response factories, the
block-reason inspector, release-date extraction) but the fan-out is per
handler, not a single central call.

### Adding a new metadata endpoint

1. Implement parser, filter, rewriter, and a matching detector for the new
   endpoint (format-specific).
2. Create a handler in the adapter's `http` package -- use `GoListHandler` as
   the canonical reference implementation.
3. Wire the handler into the proxy slice's `response(...)` method **before**
   the generic upstream fetch path. Use the detector to select the handler.
4. Register a format-appropriate `CooldownResponseFactory` via `CooldownWiring`.
5. Do **not** attempt to extend `MetadataFilterService` to dispatch multiple
   endpoints per repo type -- the SPI's one-detector-per-type limit is
   intentional, and per-endpoint handlers are the supported extension point.

On a direct artifact request for a blocked version the adapter resolves the
block via `CooldownResponseRegistry.getOrThrow(repoType).forbidden(block)` for
the 403/404 response (format-appropriate).

## Admin Operations

### Unblock a Specific Version

```bash
curl -X POST "http://pantera:8086/api/v1/repositories/npm-proxy/cooldown/unblock" \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"artifact":"lodash","version":"4.18.0"}'
```

On unblock:
- The block is archived to history (`MANUAL_UNBLOCK`) and the live row is
  kept with `status = 'INACTIVE'`, `unblocked_at` / `unblocked_by` set and the
  original `blocked_until`. An evaluation that misses the decision cache finds
  the released row and allows the version; before 2.2.9 the row was deleted,
  so the next evaluation re-created the block from the release date. Released
  rows never appear in the blocked list or counts, and are deleted once
  `blocked_until` has passed (see *Cleanup execution modes*).
- `CooldownCache` L1 + L2 are set to "allowed" for the version.
- `FilteredMetadataCache` L1 + L2 are invalidated for the package (every
  variant, e.g. npm `skeleton`).
- All invalidations complete before the `204` response.
- The REST API and the repository slices share one cooldown service and one
  metadata service per process, so the unblock clears the caches clients are
  served from (2.2.9; previously each API verticle built its own copies).
- A filter computation already in flight when the unblock lands does not
  write its pre-unblock result back into the cache, and an L1 envelope with
  blocked versions is revalidated at least every L1 TTL even when its earliest
  block ends days later, so a missed invalidation self-heals within minutes.

### Policy Change (Duration Update)

When the cooldown duration is changed (e.g., 30d to 7d):
- `FilteredMetadataCache.clearAll()` is called to flush all cached filtered metadata
- Subsequent requests re-evaluate all versions against the new policy

### Refresh- and Upload-Driven Invalidation (2.2.7)

The filtered envelope is a materialisation of *(source metadata bytes ×
block state)* — so it must also drop when the **source bytes** change, not
only on block-state changes:

- **Proxy refresh**: when a background stale-while-revalidate refresh lands
  changed content (npm: the packument write hook; maven: the
  `MetadataCache` refreshed-content hook), the adapter calls
  `FilteredMetadataCacheRegistry.invalidateAfterProxyRefresh(type, package)`.
- **Upload/publish**: every adapter's upload path calls
  `invalidateAfterUpload(type, package)` so group/proxy envelopes stop
  hiding a version just published to a member local repository.

Both funnel into `FilteredMetadataCache.invalidateByPackageName`, which
drops matching L1 entries, deletes the package's L2 (Valkey) envelopes
**independently of what L1 holds** (in L2-only mode L1 holds nothing),
and broadcasts every dropped key on the `cooldown-envelope` pub/sub channel
so peer nodes drop their L1 too. Outcomes are logged as
`envelope_invalidate_on_refresh` / `envelope_invalidate_on_upload` (L1) and
`envelope_invalidate_l2` (L2: a failure at WARN, a delete at DEBUG).

### Per-package L2 index (2.2.14)

The L2 delete never walks the keyspace. Every envelope is listed in the
index SET `metadata-idx:{packageName}`; the envelope and its index entry are
written by one Lua script (`SADD` + `EXPIRE` + `SETEX`), and the index's
TTL is only ever raised, so an envelope that is missing from its index
cannot exist. An invalidation is one script on that SET (`SMEMBERS`, then
`DEL` + `SREM` per member): its cost is the number of envelopes of the
package. An index entry whose envelope has expired is harmless.

2.2.7–2.2.13 ran `SCAN MATCH metadata:*:{package}` over every key of the
Valkey on each refresh; the cost grew with all keys of all caches, the
command ran into the Valkey timeout, and the stale envelope then stayed
until its TTL. Only a whole-repository or policy invalidation
(`invalidateAll(type, repo)`, `clear()` — an administrative change) still
walks the keyspace, with a cursor `SCAN`.

**Upgrade from 2.2.13.** Keys carry a generation marker in the variant
segment (`...:{variant}.v2:{package}`). Envelopes written by 2.2.13 have no
marker and no index entry: 2.2.14 never reads them and they expire by TTL.
During a rolling upgrade:

- a 2.2.13 node's sweep patterns still match — and delete — the `.v2`
  envelopes, and a key it publishes drops the `.v2` twin from the L1 of
  2.2.14 nodes;
- a 2.2.14 node, for two L2 TTLs after its first invalidation, also deletes
  and publishes the unmarked keys of the invalidated package for every
  `type:repo:variant` it has served, so a 2.2.13 node cannot keep serving
  the stale envelope. An unmarked envelope of a repository the 2.2.14 node
  has not served yet is not covered and expires by its TTL.

### Envelope Key Shape and L2 Transport (2.2.7)

Envelope keys are `metadata:{repoType}:{repoName}:{variant}.v2:{packageName}`
(`.v2`: key generation, since 2.2.14 — see above).
The **variant** names the body shape being cached. Since 2.2.11 the npm
proxy caches one `skeleton` envelope per package (the cooldown verdict on
the packument's skeleton), shared by full, abbreviated and single-version
requests; 2.2.7–2.2.10 cached whole filtered documents under `full` and
`abbreviated`. Callers with a single shape use `default`. The package name is
always the **last** segment: both by-package invalidation paths match on
that suffix, so any key change must preserve its position. Block-state
invalidation (`invalidate(type, name, pkg)`) drops **every** variant of the
package.

L2 values above 1 KB are stored gzip-compressed (packument JSON shrinks
5–10x), which keeps even tens-of-MB envelopes inside the 500 ms L2 read
timeout; raw pre-2.2.7 values are still readable (the decoder detects the
gzip magic). Three consecutive failed L2 reads (timeout or transport
error) open a 10-second read breaker (`envelope_l2_degraded` WARN) so a
degraded Valkey never adds the read timeout to every metadata serve —
serves fall through to a local recompute, and writes stay enabled.

> Before 2.2.7 the L2 deletion only covered keys still present in L1, so a
> refreshed packument could keep serving its pre-refresh filtered envelope
> out of Valkey for the full L2 TTL — the "npm metadata never refreshes"
> incident.

### Cache Invalidation

Manual full cache invalidation:
```bash
curl -X POST "http://pantera:8086/api/v1/cooldown/invalidate" \
  -H "Authorization: Bearer $TOKEN" \
  -d '{"repo_type":"npm","repo_name":"npm-proxy"}'
```

## Retention & history

Expired and manually unblocked cooldown entries are archived to
`artifact_cooldowns_history` rather than hard-deleted. This preserves an
audit trail of past blocks for compliance and incident review.

- `archive_reason` is one of `EXPIRED` (cron or Vertx-fallback auto-cleanup),
  `MANUAL_UNBLOCK` (admin unblock action), or `ADMIN_PURGE` (reserved for
  future bulk-purge actions).
- `archived_by` is the authenticated user's subject (for manual unblocks)
  or `"system"` (for automatic expirations).
- History is purged daily at ~03:00 UTC for entries older than
  `history_retention_days` (DB setting, default 90, bounds `(0, 3650]`).
  Edit via the admin UI "Cooldown settings" dialog or
  `PUT /api/v1/cooldown/config`.

## Cleanup execution modes

Two mutually-exclusive cleanup paths run on a 10-minute cadence:

1. **pg_cron (preferred)** -- scheduled by migration V121. Uses the
   `_cooldown_batch_limit()` / `_cooldown_retention_days()` Postgres helper
   functions that read live from the `settings` JSON blob, so admin UI
   changes take effect on the next cron tick without restart.
2. **Vertx fallback** -- activates automatically at startup if pg_cron is
   not installed or the cleanup job is not registered. Runs the same SQL
   on the same cadence via `vertx.setPeriodic`, reading the shared
   `CooldownSettings` object on each tick. Blocking JDBC dispatched via
   `HandlerExecutor` -- never the event loop.

At startup `VertxMain` queries `pg_extension` and `cron.job`; the log line
identifies the chosen mode:

- `pg_cron cleanup job is scheduled; skipping Vertx fallback`, or
- `pg_cron cleanup job not scheduled; starting Vertx fallback`

History retention is enforced daily by either mechanism (pg_cron job
`purge-cooldown-history` or the fallback's hourly check-gated purge).

Manually released (`INACTIVE`) rows whose `blocked_until` has passed are
deleted every 10 minutes by the pg_cron job `purge-released-cooldowns`
(migration V144) or, without pg_cron, by the Vertx fallback in the same tick
as the expiry archive. They were archived at release time, so this writes no
second history row.

## Permission model

Two API-level permissions gate cooldown features:

- `api_cooldown_permissions`
  - `read` -- access to `GET /cooldown/blocked`, `GET /cooldown/overview`,
    `GET /cooldown/config`.
  - `write` -- access to unblock actions and `PUT /cooldown/config`.
- `api_cooldown_history_permissions`
  - `read` -- access to `GET /cooldown/history` and the UI history toggle.

Per-repo row filtering is layered on top of both `/blocked` and `/history`
via the existing `AdapterBasicPermission(repoName, "read")`. A user with
the API-level permission still sees only rows for repos they have
repo-level read on.

## Admin UI

The cooldown admin view (`/admin/cooldown`) exposes:

- Free-text search + repo name + repo type dropdown filters (combine with AND).
- Active / History toggle (visible only when `api_cooldown_history_permissions.read` is granted).
- Gear icon opening the cooldown settings dialog (visible only when
  `api_cooldown_permissions.write` is granted). Edits: enabled toggle,
  minimum allowed age, history retention days, cleanup batch limit.

## Configuration

### Global Cooldown Duration

Set in `pantera.yaml`:
```yaml
meta:
  cooldown:
    enabled: true
    minimum_allowed_age: 72h    # default: 72 hours
```

### Per-Repo-Type Override

```yaml
meta:
  cooldown:
    repo_types:
      npm:
        enabled: true
        minimum_allowed_age: 168h   # 7 days for npm
      maven:
        enabled: true
        minimum_allowed_age: 72h
```

### Per-Repo-Name Override (highest priority)

```yaml
meta:
  cooldown:
    repos:
      my-internal-npm:
        enabled: false              # disable for this specific repo
```

### L1 Cache Size

Environment variable:
```bash
export PANTERA_COOLDOWN_METADATA_L1_SIZE=50000          # default, entries
export PANTERA_COOLDOWN_METADATA_L1_MAX_BYTES=1073741824 # default, bytes (1 GiB)
```

### FilteredMetadataCache (YAML)

```yaml
meta:
  caches:
    cooldown-metadata:
      ttl: 24h
      maxSize: 50000
      valkey:
        enabled: true
        l1MaxSize: 500
        l1Ttl: 5m
        l2Ttl: 24h
```

## Package Structure

```
pantera-core/.../cooldown/
  api/         CooldownService, CooldownInspector, CooldownRequest, CooldownResult,
               CooldownBlock, CooldownReason
  cache/       CooldownCache, CooldownCacheConfig, CooldownCacheMetrics
  metadata/    CooldownMetadataService, MetadataParser, MetadataFilter,
               MetadataRewriter, MetadataRequestDetector, MetadataFilterService,
               FilteredMetadataCache, VersionComparators
  response/    CooldownResponseFactory, CooldownResponseRegistry
  config/      CooldownSettings, CooldownAdapterBundle, CooldownAdapterRegistry,
               InspectorRegistry
  metrics/     CooldownMetrics
  impl/        DefaultCooldownService, CachedCooldownInspector, NoopCooldownService

{adapter}/cooldown/
  {Adapter}MetadataParser, {Adapter}MetadataFilter, {Adapter}MetadataRewriter,
  {Adapter}MetadataRequestDetector, {Adapter}CooldownResponseFactory
```

## Testing

- **235+ unit tests** across all 7 adapters (parser, filter, rewriter, detector, response factory)
- **13 integration tests** (MetadataFilterServiceIntegrationTest, CooldownAdapterRegistryTest)
- **2 chaos tests** (CooldownConcurrentFilterStampedeTest: 100-concurrent stampede dedup)
- **Performance tests** (VersionEvaluationParallelTest, CooldownMetadataServicePerformanceTest)
- **SWR tests** (FilteredMetadataCacheSWRTest)

### Canonical test layout for a new metadata endpoint

When adding a new metadata endpoint (per the "Adding a new metadata endpoint"
checklist in Architecture above), aim for the following tests:

1. **Parser test** -- golden-file parse of a real upstream response.
2. **Filter test** -- inputs with known blocked versions; assert filtered output.
3. **Rewriter test** -- round-trip parse/rewrite stability, and verify
   format-specific invariants (e.g., `info.version` matches highest remaining
   version for PyPI JSON).
4. **Handler test** -- happy path + fully-blocked path (expect 403/404) + no-op
   path (nothing blocked).
5. **Integration test** -- full proxy slice against a fake upstream serving
   canned metadata, asserting end-to-end that blocked versions do not appear in
   the response.
