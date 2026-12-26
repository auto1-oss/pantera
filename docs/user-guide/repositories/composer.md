# Composer (PHP)

> **Guide:** User Guide | **Section:** Repositories / Composer

This page covers how to configure PHP Composer to install dependencies from and publish packages to Pantera.

---

## Prerequisites

- PHP 8.x with Composer 2.x
- A Pantera account with a JWT token (see [Getting Started](../getting-started.md))
- The Pantera hostname and port (default: `pantera-host:8080`)

---

## Configure composer.json

### Using a Group Repository (Recommended)

Add Pantera as a Composer repository in your project's `composer.json`:

```json
{
  "repositories": [
    {
      "type": "composer",
      "url": "http://pantera-host:8080/php-group"
    }
  ],
  "config": {
    "secure-http": false
  }
}
```

Set `secure-http` to `false` only if your Pantera instance does not use HTTPS.

### Using a Proxy Repository Directly

You can also point Composer at a `php-proxy` repository (for example `http://pantera-host:8080/php-proxy`) when you only need upstream packages. The proxy answers `packages.json` itself and sends the per-package lookups back to its own `/p2/` endpoint. The root never depends on the upstream, so packages Pantera has already cached keep installing while the upstream is unavailable. Use a group when you also need packages from a local repository.

A version published upstream is listed by the proxy within about 10 minutes. The proxy keeps each package list (`p2/<vendor>/<package>.json`) for 10 minutes; the first request after that is answered from the kept list and refreshes it in the background, asking the upstream whether it changed (`If-Modified-Since`). An unchanged list costs the upstream a `304` and is kept for another 10 minutes.

Dev-branch dists (`dev-*`, `*-dev`) downloaded through a proxy are tied to the commit named in the metadata. The dist URL ends in `?ref=<commit>`, so after the branch moves, `composer update` downloads the new commit rather than a cached copy of the old one.

### Configure Authentication

Create or edit `~/.composer/auth.json`:

```json
{
  "http-basic": {
    "pantera-host:8080": {
      "username": "your-username",
      "password": "your-jwt-token"
    }
  }
}
```

Or set it via the command line:

```bash
composer config --global http-basic.pantera-host:8080 your-username your-jwt-token
```

---

## Install Dependencies

Once configured, standard Composer commands work as expected:

```bash
composer install
composer update
composer require vendor/package
```

Pantera resolves packages through the group repository, checking your local repository first and then falling through to the proxied upstream (Packagist).

How a group resolves package metadata:

- Local (hosted) members are always asked before proxy members, whatever the member order in the group.
- A package that exists in a local member belongs to that member. The group never asks a proxy member about it, including its `dev-*` branches, so Packagist cannot add versions to a private package and private package names are not sent upstream.
- A `403` from a member is returned as `403`. A group reader also needs read permission on the member repositories.
- When a member cannot answer (for example, the upstream is down) and no other member has the package, the group returns `503` with `Retry-After` instead of `404`. When the upstream circuit breaker is open, the proxy's `502` and the group's `503` both carry `X-Pantera-Circuit-Open: true` and the breaker's `Retry-After`.

### Archive Downloads

The first download of an archive through a proxy streams the bytes to Composer while Pantera writes them to its cache. Before the cached copy is committed, Pantera compares the streamed bytes with the `dist.shasum` (SHA-1) declared in the package metadata: an archive that does not match is never cached, so the next request fetches it again, and Composer's own `dist.shasum` check rejects the corrupted download. Concurrent first requests for the same archive share one upstream download. `HEAD` requests are answered like the matching `GET` on every path (same status and headers, no body).

When an administrator enables `download-mode: redirect` on a hosted repository stored in an object store, an archive download may answer `302 Found` with a time-limited object-store URL instead of streaming the bytes. Composer follows the redirect and its `dist.shasum` check is unchanged; your machine must be able to reach the object store directly (see [Streaming Downloads](../streaming-downloads.md#presigned-direct-download-redirects)). Package metadata and `HEAD` requests are never redirected.

### Package Catalog Endpoints

A hosted repository lists the packages published into it at `GET /packages/list.json` (`{"packageNames": [...]}`, optionally `?q=<term>` to narrow the list) and `GET /p2/available-packages.json` (`{"available-packages": [...]}`):

```bash
curl -sS -u 'your-username:your-api-token' 'http://pantera-host:8080/php-local/packages/list.json?q=my-package'
```

On a proxy repository the same two paths are forwarded live to the upstream and are not cached.

---

## Publish Packages

### Upload a Package Archive

Set `"version"` in the package's `composer.json` (without it the upload becomes `dev-master`) and exclude `vendor/` from the archive:

```json
{
  "version": "1.0.0",
  "archive": {
    "exclude": ["/vendor", "/dist"]
  }
}
```

Build and upload the archive (prints `201` once the package is indexed):

```bash
composer archive --format=zip --dir=dist --file=my-package-1.0.0
curl -sS -w '%{http_code}\n' -u 'your-username:your-api-token' \
  --upload-file dist/my-package-1.0.0.zip \
  http://pantera-host:8080/php-local/my-package-1.0.0.zip
```

The local Composer repository indexes uploaded archives and makes them available for `composer require`.

### Version Resolution

Pantera takes the package version from the first of these that is present:

1. `"version"` in the archive's `composer.json`.
2. A `major.minor.patch` version in the file name, such as `my-package-1.0.0.zip`.
3. `dev-master`. An archive with no version in `composer.json` or in its file name is published as `dev-master`, and the upload does not warn about it.

### Re-uploading a Version

In a repository with the **Immutable artifacts** setting on (the default), published releases cannot be replaced:

| Upload | Result |
|--------|--------|
| A release that is not published yet | `201`, published |
| The same release again with the same content | `201`, nothing changes |
| The same release again with different content | `409 Conflict`, the published archive is kept |
| The same release again, when either archive is corrupt or too large to compare | `409 Conflict`, the published archive is kept |
| A dev branch (`dev-*` or `*-dev`) | `201`, replaces the previous upload of that branch |

Pantera compares the files inside the two archives, not their bytes. It compares at most 256 MiB of unpacked content and 65,536 entries, and it does not read a published archive larger than 256 MiB. When it cannot complete the comparison, it treats the upload as different.

To ship a change, publish a new version. The same rules apply to JSON package registrations (`PUT /` with a package JSON body, or `PUT /?version=1.0.0` for a body without a `version` field).

When the administrator has turned the setting off, a release is replaced like a dev branch: any re-upload by a user with `write` answers `201` and replaces the published archive. See [Overwrite rules](../getting-started.md#overwrite-rules-immutable).

Every uploaded archive is listed with `dist.shasum`, the SHA-1 of the archive as Pantera stores it (Pantera writes the resolved version into its `composer.json`, so it differs from the SHA-1 of the file you uploaded). Composer records it in `composer.lock` and checks every download against it. After a dev branch is re-uploaded, `composer install` from an older lock file fails the checksum check; run `composer update <package>` to lock the new upload. Releases uploaded before Pantera 2.2.9 keep their entry without `dist.shasum`, and Composer skips the check for them.

An archive that cannot be read, has no `composer.json`, or has a `composer.json` that is not valid JSON is rejected with `400 Bad Request`.

### Delete a Package Archive

Composer has no delete command. Delete an archive with an HTTP `DELETE` of its storage path on the repository URL (needs the `delete` permission; answers `204`, or `404` when nothing is stored there):

```bash
curl -u your-username:your-api-token -X DELETE \
  http://pantera-host:8080/php-local/artifacts/vendor/my-package/1.0.0/vendor-my-package-1.0.0.zip
```

Deleting the directory `artifacts/<vendor>/<package>/<version>` removes that version. The Pantera UI and the REST API ([`DELETE /api/v1/repositories/:name/artifacts`](../../rest-api-reference.md#delete-apiv1repositoriesnameartifacts)) do the same:

```bash
curl -X DELETE http://pantera-host:8086/api/v1/repositories/php-local/artifacts \
  -H "Authorization: Bearer your-jwt-token" \
  -H "Content-Type: application/json" \
  -d '{"path": "artifacts/vendor/my-package/1.0.0/vendor-my-package-1.0.0.zip"}'
```

Uploaded archives are stored as `artifacts/<vendor>/<package>/<version>/<vendor>-<package>-<version>.<zip|tar.gz>`. The deleted version is removed from `p2/<vendor>/<package>.json` and from search. Consumers that locked the deleted version fail to install it. To ship a fix, publish a new version.

On a `php-proxy`, the same `DELETE` of a cached path evicts it, and the next request fetches it from the upstream again. See [Delete an artifact](../getting-started.md#delete-an-artifact).

---

## Common Issues

| Symptom | Cause | Fix |
|---------|-------|-----|
| `401 Unauthorized` | Expired token or missing auth | Update `auth.json` with a fresh JWT token |
| `The "http://..." file could not be downloaded (HTTP/1.1 404)` | Package not in local repo and not cached from upstream | Verify the group repository includes a proxy member |
| `curl error 60: SSL certificate problem` | HTTPS verification failure | Set `"secure-http": false` in composer.json (non-HTTPS) or install proper certs |
| Package found on Packagist but not resolving | Proxy not configured for packagist.org | Ask admin to verify the php-proxy remote URL |
| `Your requirements could not be resolved` | Dependency conflict, not a Pantera issue | Run `composer update --with-all-dependencies` to resolve conflicts |
| `409 Conflict` on upload | The repository is immutable and that release is already published with different content, or the two archives could not be compared (corrupt or too large) | Publish a new version, or delete the published one first |
| `400 Bad Request` on upload | The archive is unreadable or its `composer.json` is missing or invalid | Rebuild the archive with `composer archive` |
| `503 Service Unavailable` with `Retry-After` from a group, or `502` from a proxy | The upstream could not be reached or sent invalid metadata | Retry later. The package is not reported as missing during an upstream outage |
| `403 Forbidden` from a group | Your account cannot read one of the group's member repositories | Ask an admin for read access on the member repositories |
| Composer reports a failed checksum verification for a downloaded archive | Through a proxy: the upstream sent an archive that does not match its declared `dist.shasum`, and Pantera did not cache it. From a hosted repository: a dev branch was re-uploaded after your lock file was written | Retry the install; for a re-uploaded dev branch run `composer update <package>` |
| Download fails after a `302` redirect | `download-mode: redirect` is enabled for the repository but your network cannot reach the object store | Ask an admin to set `download-mode: stream` for the repository, or allow access to the object store endpoint |

---

<details>
<summary>Server-Side Repository Configuration (Admin Reference)</summary>

**Local repository:**

```yaml
# php-local.yaml
repo:
  type: php
  storage:
    type: fs
    path: /var/pantera/data
```

`url:` is optional for a local repository: the `dist.url` and `metadata-url`
links it serves are resolved per request, under the host (or the group) the
client addressed. Set `url:` only to pin every client to one host.

**Proxy repository:**

```yaml
# php-proxy.yaml
repo:
  type: php-proxy
  storage:
    type: fs
    path: /var/pantera/data
  remotes:
    - url: https://repo.packagist.org
```

`url:` is optional for a proxy as well: the `metadata-url` and the `dist.url`
of every proxied package point back at the proxy under the host (or the
group) the client addressed.

**Group repository:**

```yaml
# php-group.yaml
repo:
  type: php-group
  members:
    - php-local
    - php-proxy
  url: http://pantera-host:8080/php-group
```

</details>

---

## Related Pages

- [Getting Started](../getting-started.md) -- Obtaining JWT tokens
- [Troubleshooting](../troubleshooting.md) -- Common error resolution
