# Cooldown System

> **Guide:** Admin Guide | **Section:** Cooldown

The cooldown system provides supply chain security by blocking freshly-published artifacts from upstream registries for a configurable period. This gives security teams time to review new versions before they are consumed by builds.

---

## How It Works

1. When a proxy repository fetches a new artifact version from upstream, Pantera records its publication timestamp.
2. If the artifact was published less than `minimum_allowed_age` ago, the download is blocked and the artifact is recorded in the cooldown database.
3. After the cooldown period expires, the artifact becomes available automatically.
4. Administrators can manually unblock individual artifacts or entire repositories at any time.

Cooldown decisions use artifact metadata (publish date, version) extracted from upstream registry responses. The metadata is cached in the `cooldown-metadata` cache tier for efficient re-evaluation without repeated upstream requests.

### A file asked for before its version list

A client that installs from a lock file (`npm ci`, `uv sync`, `composer install`) asks for a version's file without reading the package's version list first. An `npm-proxy`, `pypi-proxy` or `php-proxy` dates such a file from that list before fetching it, by the date the list filter uses: the packument's `time`, the earliest upload time of the version's files on the project page, the version's `time` in the Composer package list. The stored list is read first; the list is fetched from the registry when none is stored or the stored one does not have the version, and stored as for a list request.

- A version inside the window is refused with `403` and `X-Pantera-Cooldown: blocked`; nothing is fetched or stored.
- A version the registry's list does not have answers `404`, and its file is not asked for.
- A version the list gives no date is allowed.
- When the list cannot be had, the file is refused as under [When Cooldown Cannot Check](#when-cooldown-cannot-check). With cooldown off for a `php-proxy`, a list that cannot be fetched answers `502`.
- A PyPI file whose name gives no version (`.egg`, `.exe` and other legacy forms) is allowed, as before.

Up to 2.2.20 an npm or PyPI file asked for first was fetched without a release date and cached, and was then served from the cache; a Composer archive answered `404`. Files cached that way stay cached: see [Upgrading to 2.2.21](upgrade-procedures.md#upgrading-to-2221) to find them.

### Where the release date of a Maven artifact comes from

A Maven or Gradle proxy dates an artifact when it first fetches it:

- **The upstream is Maven Central** (`repo1.maven.org`, `repo.maven.apache.org`): the `Last-Modified` of the upstream's response is the day the artifact was released.
- **Any other upstream** (v2.2.15+): the date is looked up at Maven Central, once per version, and kept in the publish-date table. When Maven Central does not have the artifact (it answers `404` or `410`), a second source is asked: the JFrog storage API of `groovy.jfrog.io` (repository `plugins-release`), whose date is used when it has the artifact. When neither has it (both answer `404` or `410`), the upstream's own `Last-Modified` is used. When a lookup fails (Maven Central or the second source answers `429`, another `4xx` such as `401` or `403`, or a `5xx`, times out or cannot be reached, or the publish-date table cannot be read), cooldown cannot check the version: see [When Cooldown Cannot Check](#when-cooldown-cannot-check) (up to 2.2.20 a failed or rate-limited lookup read as "not there" and the upstream's date was used). The second source is asked only after Maven Central's "not found", never when Maven Central failed.

> **Operations note.** A Maven artifact that is not on Maven Central, proxied from an upstream that is not Maven Central, can only be dated once `groovy.jfrog.io` has answered `404` for it. If that host stops answering `404` for paths it does not have (it asks for credentials, rate-limits or is unreachable), such versions cannot be checked: a version not cached yet is refused with `403` and `cooldown_unavailable` until the host answers again, and its listing hides it; versions already cached keep being served. The refusals show up as `event.reason: cooldown_unavailable` together with a `publish_date_fetch` failure record naming the package.

The date that is kept with the artifact (in the search index and, for good, in the publish-date table) is the one cooldown decided with. An upstream's own date is kept only for Maven Central, or when Maven Central was asked and does not have the artifact; a date that was only a guess (cooldown is off for the repository, so nobody asked) is not kept.

The second rule exists because an upstream that is itself a caching repository (Artifactory, Nexus) reports the day *it* cached a file. Up to 2.2.14 cooldown took that for the release date and blocked releases that were months old.

A version that was blocked by such a date before the upgrade stays blocked until its block ends or an administrator unblocks it (**Cooldown → Blocked**, or **Unblock all** for the repository). An artifact that only the other upstream has is still dated by that upstream; if it reports cache dates, exempt the artifact or switch cooldown off for that repository.

---

## Adapter Coverage Matrix

Cooldown is enforced only on **proxy** repository types. The table below lists
every proxy adapter and which metadata endpoints are filtered (so blocked
versions are invisible to client resolvers) as of v2.2.0.

| Proxy adapter      | Metadata endpoints filtered |
|--------------------|-----------------------------|
| maven-proxy        | `maven-metadata.xml` -- `<versions>`, `<latest>`, `<release>` rewritten |
| gradle-proxy       | Same as maven-proxy (reuses Maven components) |
| npm-proxy          | `GET /{pkg}` (full and abbreviated packument), `GET /{pkg}/latest`. `dist-tags.latest` is rewritten; dist-tags pointing at blocked versions are dropped. |
| pypi-proxy         | `/simple/{pkg}/` and `/pypi/{pkg}/json`. `info.version` + `urls` rewritten using PEP 440 ordering. |
| docker-proxy       | `/v2/{name}/tags/list` filters the tags array; `/v2/{name}/manifests/{tag}` returns `MANIFEST_UNKNOWN` (404) when the tag is blocked or resolves to a blocked digest. |
| go-proxy           | `/{module}/@v/list` and `/{module}/@latest`. If `@latest` is blocked, the response is rewritten to the highest non-blocked version; 403 if every version is blocked. Of a `@v/list` the newest 50 versions are evaluated; an older version cannot be inside a cooldown window. |
| php-proxy (Composer) | `/packages/{vendor}/{pkg}.json` and `/p2/{vendor}/{pkg}.json`. The root `/packages.json` / `/repo.json` is served by the proxy itself and points Composer at `/p2/`, where versions are filtered. |
| terraform-proxy    | Provider and module versions lists (`/v1/providers/{ns}/{type}/versions`, `/v1/modules/{ns}/{name}/{provider}/versions`): a version inside the window is removed; of the versions inside the window the newest 50 are evaluated and any younger one beyond them is removed without evaluation; a version the registry gives no release date stays (a registry without the v2 API, `404`/`410`, gives no dates, and that answer is cached like any other), one whose date the registry cannot give now (its v2 API fails) is removed unless it is stored (a provider whose `SHA256SUMS` or a module whose archive is in the cache); 403 with `X-Pantera-Cooldown: all-blocked` when every version is removed (`unavailable` when cooldown could not check one of them). A version asked for directly (download answer, package, module archive, or a file under `/releases/`) is refused with 403 `cooldown_active` while it is inside the window, a version without a release date is allowed, and a stored version is judged again by the date the registry gives now. While cooldown cannot check, see [When Cooldown Cannot Check](#when-cooldown-cannot-check). |
| file-proxy         | **No metadata filtering.** See "file-proxy scope" below. |

### file-proxy scope: artifact-fetch layer only

`file-proxy` (generic / raw file proxies) has no version-resolution semantics
-- no tag list, no version list, no packument -- so there is nothing to
filter at the metadata layer. Cooldown for file-proxy applies **only at the
artifact-fetch layer**: on a cache miss Pantera asks the upstream for the
file's `Last-Modified` (a `HEAD` of the same path); if it falls within the
cooldown window, the fetch is blocked with a `403` carrying `Retry-After`
and `X-Pantera-Cooldown: blocked`. An upstream that sends no `Last-Modified`
cannot be dated, so its files are allowed. Files already in the cache are
served without evaluation. Everything else (unblock API, admin UI listing,
retention) works the same as for other adapter types.

### When Cooldown Cannot Check

Cooldown cannot check a version when its circuit breaker is open (after
repeated database failures, 30 seconds at a time), when the evaluation fails,
or when the release date of the version cannot be looked up: the publish-date
table or the source it asks (Maven Central, the Go module proxy, the
upstream's `HEAD` of a file-proxy, a Docker image config) fails, times out or
answers anything but the version's date or "not found" (`404`, `410`): a `429`
or another `4xx` is a failure too. A lookup that answers "no date" is not a
failure. A source that failed is not asked again for 60 seconds (a
60-second in-memory cache on each node remembers the failure), so a failing source is not asked on
every request. A failed read of the publish-date table itself counts against
the circuit breaker like any database failure, wherever the date is looked
up: also when a Maven proxy looks up the date of an artifact it fetches, and
when a version list looks up the dates of its versions (up to 2.2.20 these
two did not count). A date source that fails does
not, so an outage of Maven Central or of the Go module proxy refuses only the
versions it cannot date, never every version not cached yet. Since 2.2.21 every repository type
follows one rule: **versions already in the cache keep being served; versions
not cached yet are refused until cooldown works again** (up to 2.2.20 they
were let through).

- **Downloads** (the files of a version on a cache miss) are refused with
  `403`, `X-Pantera-Cooldown: unavailable`, `Retry-After: 30` and
  `event.reason: cooldown_unavailable`; nothing is fetched or stored. Each
  refusal writes one `artifact_access` audit record with outcome `failure`
  and reason `cooldown_unavailable`. A cache hit is served. A `docker-proxy` refusal carries a Registry v2 error body
  (`DENIED`), so the client prints the reason.
- **Version lists and metadata** are decided by the release date alone: a
  version released before the window stays, one released inside the window is
  hidden, one whose date lookup failed is hidden, one with no date at all
  stays. A list therefore never becomes "all blocked" while it has versions
  older than the window. A list whose every version ends hidden this way
  answers with `X-Pantera-Cooldown: unavailable` and reason
  `cooldown_unavailable` instead of `all-blocked`. A filtered document
  decided this way is cached for 30 seconds only. An npm packument whose
  filtering fails outside the evaluation (database error, timeout) is decided
  the same way, by the release dates it carries (up to 2.2.20 it was served
  unfiltered). So is a `maven-metadata.xml` whose filtering fails (database
  error, timeout, a document the filter cannot read); one that cannot be
  decided by release date either is refused with `403`,
  `X-Pantera-Cooldown: unavailable`, `Retry-After: 30` and reason
  `cooldown_unavailable` (up to 2.2.20 it was served unfiltered).
- A `docker-proxy` reads the release date of an image from its image config,
  and only a config it read without a `created` time means "no date". A
  config it cannot read (the upstream does not hold it or fails, it is not
  JSON, its `created` is not a time, the manifest names no config, or the
  first image of a multi-arch index is not found) means cooldown cannot
  check the image: a manifest the cache does not hold is refused, and a
  `HEAD` does not copy it into the cache (up to 2.2.20 each was read as an
  image without a date and allowed). An index that lists no image, or lists
  an index in place of an image, is not followed and has no date.
- A `docker-proxy` reads the release date of a tag when the tag is fetched
  through it, not when it is listed. A tag of `/v2/{name}/tags/list` that
  nobody pulled through the proxy yet has no date, so the list shows it, but
  remembers that for at most one hour (as long as the proxy remembers a tag
  it has fetched), then decides it again; up to 2.2.20 it was remembered as
  allowed for 24 hours. A pull of the tag reads its date, and refuses its
  manifest while the image is inside the window.
- A version allowed because its date source answered that it has no release
  date is a verdict like any other and is remembered for the full verdict
  cache time. A version whose date lookup failed is never allowed that way:
  a list decides it by its block row alone, as a download does. A block in
  force hides it, a block an administrator released (or one that ended)
  keeps it, and without a row it cannot be checked and is hidden. Nothing is
  remembered for it.
- In a group, a member that cannot check cooldown does not end the walk: the
  next member that has the version serves it. The refusal is the group's
  answer only when no member serves the version, and it is never kept in the
  group's negative cache. A Maven group keeps the `maven-metadata.xml` its
  member served for up to 10 minutes, so a list a member decided by release
  date can be served from the group that long after cooldown works again.
- A block that cooldown decided but could not save in the database still
  blocks the request; the next request decides again. A block that another
  node saved first (the row exists already) is not a database failure.
- A version that has no release date at all is allowed, for every type
  (`terraform-proxy` included).

| Repository type | Refused while cooldown cannot check (not cached yet) | Decided by release date |
|---|---|---|
| maven-proxy, gradle-proxy | primary artifacts (`.jar`, `.pom`, `.module`, …) | `maven-metadata.xml` |
| npm-proxy | tarballs | packument, `/{pkg}/latest` |
| pypi-proxy | distribution files | `/simple/{pkg}/`, `/pypi/{pkg}/json`, `/pypi/{pkg}/{version}/json` |
| go-proxy | `.zip`, `.info`, `.mod` | `@v/list`, `@latest` |
| php-proxy (Composer) | dist archives | `/p2/…`, `/packages/…`, `/packages.json` |
| docker-proxy | manifests by tag or digest that the cache does not hold (one it holds is served); a manifest a `HEAD` read is not copied into the cache | `/v2/{name}/tags/list` |
| file-proxy | files | -- |
| terraform-proxy | download answers, provider packages, module archives and `/releases/` files of a version that is not stored; a provider version whose `SHA256SUMS` is stored, or a module whose archive is stored, was admitted earlier and is served | provider and module versions lists |

When cooldown can check again, a stored `terraform-proxy` version is judged as
before: one the registry now dates inside the window is refused.

### Hosted-only adapters (out of scope)

The following adapters have **no `-proxy` variant** in Pantera, so cooldown
does not apply to them. They serve your own published artifacts, where
delaying visibility is counter-productive.

- `gem`, `helm`, `rpm`, `conan`, `conda`, `hexpm`, `nuget`, `deb`

---

## Configuration

Configure cooldown in `pantera.yml`:

```yaml
meta:
  cooldown:
    enabled: false              # Global default
    minimum_allowed_age: 7d     # Default quarantine duration
    repo_types:
      npm-proxy:
        enabled: true           # Enable only for npm proxy repos
      maven-proxy:
        enabled: true
        minimum_allowed_age: 3d # Override per repo type
      pypi-proxy:
        enabled: true
        minimum_allowed_age: 5d
```

### Configuration Keys

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `enabled` | boolean | `true` | Global enable/disable |
| `minimum_allowed_age` | string | `72h` | Default quarantine duration |
| `repo_types` | map | -- | Per-repository-type overrides |
| `repo_types.<type>.enabled` | boolean | inherits global | Enable for this repo type |
| `repo_types.<type>.minimum_allowed_age` | string | inherits global | Override duration for this type |

### Per-repository window

A proxy repository can carry its own window in its config (set by the
**Cooldown** card when the repository is created in the UI), which takes
precedence over the type and global windows:

```yaml
repo:
  type: npm-proxy
  cooldown:
    duration: P30D   # ISO-8601 duration
```

It applies as soon as the repository is created or edited through the REST
API or the UI, without a restart. On the edit page of a repository whose config
has this key, the **Cooldown** card edits it (on/off and minimum age, written
as `30d`, `12h` or `30m`); for every other proxy the card edits the
repository's override in the global cooldown settings, which also carries a
SNAPSHOT policy. Removing it (or deleting
the repository) falls back to the type and global windows. Cached cooldown
decisions and the repository's filtered metadata are dropped when the
window changes, and the stored blocks are brought in line with it (see
[Blocks Follow a Settings Change](#blocks-follow-a-settings-change)).

---

## Duration Format

Durations are specified with a numeric value followed by a suffix:

| Suffix | Meaning | Example |
|--------|---------|---------|
| `m` | Minutes | `30m` (30 minutes) |
| `h` | Hours | `24h` (1 day) |
| `d` | Days | `7d` (1 week) |

---

## API Management

Cooldown can be configured and managed at runtime via the REST API. Changes take effect immediately without restart.

### View Current Configuration

```bash
curl http://pantera-host:8086/api/v1/cooldown/config \
  -H "Authorization: Bearer $TOKEN"
```

### Update Configuration (Hot Reload)

```bash
curl -X PUT http://pantera-host:8086/api/v1/cooldown/config \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "enabled": true,
    "minimum_allowed_age": "7d",
    "repo_types": {
      "npm-proxy": {"enabled": true, "minimum_allowed_age": "3d"},
      "maven-proxy": {"enabled": true}
    }
  }'
```

### Blocks Follow a Settings Change

A block is stored with the end the settings gave it when it was made. When
the settings are saved, the stored blocks are brought in line with the new
ones before the save is answered, so the Blocked list shows the policy in
force:

- **Cooldown switched off** (globally, for a repository type or for one
  repository): the active blocks cooldown no longer applies to are released
  and recorded in the history as `MANUAL_UNBLOCK` by the administrator who
  saved. A type or repository whose own override keeps cooldown on keeps its
  blocks.
- **Window changed**: every block whose release date is known ends that date
  plus the window now in force. A block whose new end has passed is closed
  and recorded as `EXPIRED`.
- **A manual unblock stays an unblock**: it is kept for the whole of a longer
  window, so the version is not blocked a second time.
- **A block stored without a release date** keeps the end it was stored with.

This holds for the global settings, the repository-type and repository
overrides, the SNAPSHOT policy and a repository's own `cooldown.duration`.
Exemptions release their blocks when they are saved (see
[Exempt Packages from Cooldown](#exempt-packages-from-cooldown)). A block
exists only for a version a client asked for: a version that a stricter
setting now blocks gets its block on the next request for it.

### View Blocked Artifacts

```bash
curl "http://pantera-host:8086/api/v1/cooldown/blocked?page=0&size=50&search=lodash" \
  -H "Authorization: Bearer $TOKEN"
```

The response includes the artifact name, version, repository, block reason, blocked/unblock dates, and remaining hours.

### Unblock a Specific Artifact

```bash
curl -X POST http://pantera-host:8086/api/v1/repositories/npm-proxy/cooldown/unblock \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"artifact":"lodash","version":"4.17.22"}'
```

### Unblock All Artifacts in a Repository

```bash
curl -X POST http://pantera-host:8086/api/v1/repositories/npm-proxy/cooldown/unblock-all \
  -H "Authorization: Bearer $TOKEN"
```

### Unblock Several Artifacts at Once

Up to 500 items, across repositories, in one request. The response lists what
was released and what failed (an unknown repository, or one you lack `write`
on), so a partial result is visible rather than silent. The Cooldown page does
the same when you tick rows and click **Unblock selected**.

```bash
curl -X POST http://pantera-host:8086/api/v1/cooldown/unblock \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"items":[{"repo":"npm-proxy","artifact":"lodash","version":"4.17.22"},
               {"repo":"pypi-proxy","artifact":"requests","version":"2.33.0"}]}'
```

An unblock holds until the version's cooldown window would have ended on its
own: the released entry leaves the blocked list immediately, is recorded in
cooldown history as `MANUAL_UNBLOCK`, and the version is not blocked again by
later requests. Clients see the version on their next metadata request (their
own client-side cache aside, e.g. `npm cache clean --force`).

How the blocked entries are named, per format where it is not obvious:

| Proxy adapter | `artifact` | `version` |
|---------------|------------|-----------|
| maven-proxy, gradle-proxy | dotted `groupId.artifactId` (`software.amazon.awssdk.annotations`); the unblock endpoint also accepts `groupId:artifactId` and normalises it -- one entry covers the version's jar, pom, `.module` and classifier jars | version directory; a timestamped SNAPSHOT upload uses its timestamped version |
| go-proxy | module path | canonical Go version with the leading `v` (`v1.2.3`) -- the same entry covers `@v/list`, `@latest` and the `.info`/`.mod`/`.zip` downloads |
| docker-proxy | image name without the repository prefix; on a Docker Hub upstream a single-segment name is its official image (`nginx` and `library/nginx` are both `library/nginx`) | tag, or manifest digest (`sha256:…`) |
| terraform-proxy | provider `<ns>/<type>`, module `<ns>/<name>/<provider>`, release `<product>`; all lower case | version as in the registry (`5.31.0`) -- one entry covers every platform zip of a provider version |
| file-proxy | request path (`/tools/cli-1.0.tar.gz`) | file name, the last segment of the path (`cli-1.0.tar.gz`); before 2.2.21 the placeholder `latest`, which an unblock still accepts for a file-proxy |

Unblocking a docker **tag** also releases the digests the tag points to at that
moment -- its manifest digest and, for a multi-arch image, the per-platform
child manifests -- so the pull succeeds end to end. Other digests of the same
image are not released.

Unblocking a `file-proxy` **file** also releases it under `latest`, the name
a 2.2.20 node looks it up by, and an unblock of `latest` also releases the
file name (see the [upgrade notes](upgrade-procedures.md)). When the other name
has no block, the unblock writes one already released, so a node of either
version finds the unblock. Every install does this, also one that never ran
2.2.20, so one unblock of a file leaves a released row under `latest` in the
blocks table (`INACTIVE`, `blocked_by` `system`), which the blocked list does
not show and which is removed when the file's cooldown window would have
ended. The row is not archived: the cooldown history holds one
`MANUAL_UNBLOCK` entry for the unblock, the file's own.

### Exempt Packages from Cooldown

A proxy repository can exempt packages (or Docker images) from cooldown: their
versions are never blocked and never filtered out of metadata, while every
other package of the repository keeps the cooldown. Typical uses are your own
organisation's packages mirrored through a proxy, or a vendor you trust to
ship fixes the same day.

Edit them on the repository's edit page, in the **Cooldown** card under
**Exemptions** (saved with the page's **Save** button), or through the API.
A `PUT` replaces the repository's whole list:

```bash
curl -X PUT http://pantera-host:8086/api/v1/repositories/npm-proxy/cooldown/exemptions \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"exemptions":[
        {"pattern":"@myorg/*","reason":"our own packages"},
        {"pattern":"left-pad","expires_at":"2026-12-31T00:00:00Z"}]}'
```

- **Pattern:** an exact package name, or a prefix ending in a single `*`
  (`@myorg/*`, `com.example.*`, `library/nginx*`). `*` is allowed only as the
  last character, and `*` alone is rejected (disable cooldown for the
  repository instead). Write the name as the blocked list shows it -- see the
  naming table above. Matching ignores case; a Maven `groupId:artifactId` is
  stored as `groupId.artifactId` and a PyPI name is normalised (PEP 503).
  On a Docker Hub proxy, an official image is `library/<name>`.
- **Expiry:** optional `expires_at` (ISO-8601, in the future). After it the
  exemption stops applying and cooldown blocks new versions again; the
  expired rule stays listed until removed.
- **Saving** releases the package's current blocks (recorded in history as
  `MANUAL_UNBLOCK`) and drops the repository's cooldown decision and
  filtered-metadata caches. Other nodes reload the list immediately when
  Valkey is configured; every node also re-reads it once a minute, which
  covers renamed and deleted repositories (their rules follow the rename and
  go with the repository).
- Up to 500 rules per repository; only proxy repositories accept them.

Exemptions cost nothing on the request path: each repository's list is held in
memory as a hash set of names plus a short list of prefixes, checked before any
cache or database lookup, so an exempt package skips cooldown work entirely.
Group repositories have no list of their own -- add the exemption on the proxy
members.

### Inspect a Package

When a version is unblocked but clients still cannot see it (or a blocked
version still shows), inspect the package. For every proxy and group
repository of the format it shows, per version, the cooldown state next to
what each repository actually serves (fetched in-process, as a client would
get it), plus the filtered-metadata envelope and negative-cache entries per
repository, and flags each inconsistent version as a `mismatch`:

```bash
curl "http://pantera-host:8086/api/v1/cooldown/inspect?repoType=npm&package=lodash" \
  -H "Authorization: Bearer $TOKEN"
```

### Refresh a Package

Clears every layer that can keep a package stale, cluster-wide: the proxies'
cached upstream metadata is revalidated (npm, pypi, maven; other formats are
reported `unsupported`), the filtered-metadata envelopes and the package's
negative-cache entries are dropped on every node. The response carries the
inspection before and after:

```bash
curl -X POST http://pantera-host:8086/api/v1/cooldown/refresh-package \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"repoType":"npm","package":"lodash"}'
```

Both endpoints are admin only. In the UI they are the Cooldown page's
**Inspect package** tab.

### View Cooldown Overview

Shows per-repository block counts:

```bash
curl http://pantera-host:8086/api/v1/cooldown/overview \
  -H "Authorization: Bearer $TOKEN"
```

For the complete cooldown API specification, see the [REST API Reference](../rest-api-reference.md#10-cooldown-management).

---

## Monitoring

Cooldown state is persisted in the `artifact_cooldowns` PostgreSQL table. Monitor cooldown activity through:

- **REST API** -- `GET /api/v1/cooldown/overview` for per-repo block counts and `GET /api/v1/cooldown/blocked` for individual blocked artifacts.
- **Management UI** -- The Cooldown view in the Pantera UI (port 8090) provides a searchable, paginated list of blocked artifacts with one-click unblock. Administrators also get an **Inspect package** tab — with type-ahead search on any part of the package name across the artifacts index and cooldown records — that shows, per version, the cooldown state next to the versions each repository actually serves, flags mismatches (released but still hidden) and offers **Refresh package** to clear stale cache layers (see [Management UI](../user-guide/ui-guide.md#inspect-package-administrators)).
- **Database queries** -- Direct SQL queries against the `artifact_cooldowns` table for custom reporting.
- **Logging** -- Cooldown block and unblock events are logged at INFO level under the `com.auto1.pantera` logger.

### Cache Configuration

Cooldown uses two cache tiers. Tune these based on your artifact volume:

```yaml
meta:
  caches:
    cooldown:
      ttl: 24h
      maxSize: 1000
      valkey:
        enabled: true
        l1MaxSize: 1000
        l1Ttl: 24h
        l2MaxSize: 5000000
        l2Ttl: 7d
    cooldown-metadata:
      ttl: 30d
      maxSize: 1000
      valkey:
        enabled: true
        l1MaxSize: 0
        l1Ttl: 30d
        l2MaxSize: 500000
        l2Ttl: 30d
```

| Cache | Purpose |
|-------|---------|
| `cooldown` | Stores cooldown evaluation results (blocked/allowed) |
| `cooldown-metadata` | Stores upstream artifact metadata (publish dates) for efficient re-evaluation |

---

## Verifying Filtering End-to-End

Use these commands against a proxy repository to confirm metadata filtering is
active. Replace `pantera-host:8080` and repo names with your own, and pick a
package whose latest version you have manually blocked (or that the system has
auto-blocked) for the clearest result.

```bash
# npm -- packument; look for blocked versions missing from "versions" and
# dist-tags.latest pointing at the highest non-blocked version.
curl -s http://pantera-host:8080/npm-proxy/lodash | jq '.["dist-tags"], (.versions | keys[])'

# npm -- unbounded-latest shortcut.
curl -s http://pantera-host:8080/npm-proxy/lodash/latest | jq '.version'

# PyPI -- simple index (HTML): blocked versions have no <a> tag.
curl -s http://pantera-host:8080/pypi-proxy/simple/requests/ | grep -Eo 'requests-[0-9.]+'

# PyPI -- JSON API: info.version and urls reflect the highest non-blocked version.
curl -s http://pantera-host:8080/pypi-proxy/pypi/requests/json | jq '.info.version, (.releases | keys)'

# Go -- version list.
curl -s http://pantera-host:8080/go-proxy/github.com/gorilla/mux/@v/list

# Go -- @latest (should rewrite to highest non-blocked when latest is blocked).
curl -s http://pantera-host:8080/go-proxy/github.com/gorilla/mux/@latest | jq .

# Docker -- the path is /v2/<repo>/<image>/..., the same as in
# "docker pull pantera-host:8080/docker-proxy/library/nginx:latest".
# Tag list: blocked tags are absent.
curl -s -u user:token http://pantera-host:8080/v2/docker-proxy/library/nginx/tags/list | jq .

# Docker -- manifest by tag (expect 404 MANIFEST_UNKNOWN when tag is blocked).
curl -sv -u user:token \
  -H 'Accept: application/vnd.oci.image.index.v1+json, application/vnd.docker.distribution.manifest.list.v2+json' \
  http://pantera-host:8080/v2/docker-proxy/library/nginx/manifests/latest

# Composer -- per-package.
curl -s http://pantera-host:8080/php-proxy/p2/monolog/monolog.json | jq '.packages."monolog/monolog" | keys'

# Composer -- repository root (metadata-url points at the proxy's /p2/ endpoint).
curl -s http://pantera-host:8080/php-proxy/packages.json | jq .

# Maven -- metadata rewriting.
curl -s http://pantera-host:8080/maven-proxy/com/google/guava/guava/maven-metadata.xml
```

Cross-check with the admin API to confirm which versions are currently
blocked for the same package:

```bash
curl -s "http://pantera-host:8086/api/v1/cooldown/blocked?search=<package>" \
  -H "Authorization: Bearer $TOKEN" | jq .
```

The blocked versions from the second query should be exactly the ones missing
from the first.

---

## Operational Best Practices

1. **Start conservatively.** Begin with cooldown disabled globally and enable per repo type as needed.
2. **Choose appropriate durations.** 7 days is a good default for npm and PyPI; 3 days may suffice for Maven Central where package review is more stringent.
3. **Monitor the blocked list.** Review blocked artifacts regularly via the API or UI. Legitimate artifacts that are blocked can be unblocked manually.
4. **Use the UI for incident response.** During a supply chain incident, the UI provides a quick way to review and manage blocked packages.
5. **Adjust per team workflow.** If CI/CD pipelines frequently need newly published packages, consider shorter durations or selective unblocking.

---

## Related Pages

- [Configuration](configuration.md) -- meta.cooldown section overview
- [Configuration Reference](../configuration-reference.md#19-metacooldown) -- Complete cooldown key reference
- [REST API Reference](../rest-api-reference.md#10-cooldown-management) -- Cooldown API endpoints
- [Monitoring](monitoring.md) -- Observability for cooldown events
