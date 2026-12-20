# Generic Files

> **Guide:** User Guide | **Section:** Repositories / Generic Files

This page covers how to upload, download, and browse arbitrary files stored in Pantera's generic file repositories.

---

## Prerequisites

- curl, wget, or any HTTP client
- A Pantera account with a JWT token (see [Getting Started](../getting-started.md))
- The Pantera hostname and port (default: `pantera-host:8080`)

---

## Store Credentials

Keep the token off the command line with `~/.netrc` (`machine` is the host name without the port). curl reads it with `--netrc`; wget reads it automatically:

```bash
cat >> ~/.netrc <<'EOF'
machine pantera-host
login your-username
password your-api-token
EOF
chmod 600 ~/.netrc
```

Without `~/.netrc`, pass `-u 'your-username:your-api-token'` to curl or `--user='your-username' --password='your-api-token'` to wget on each command.

---

## Upload via curl

Upload any file to a generic file repository. `-T` sends an HTTP PUT; the server answers `201 Created`:

```bash
curl -f --netrc -T myfile.tar.gz \
  http://pantera-host:8080/bin/path/to/myfile.tar.gz
```

The path after the repository name (`bin/`) becomes the storage path. You can organize files into directories:

```bash
# Upload with directory structure
curl -f --netrc -T release-1.0.0.zip \
  http://pantera-host:8080/bin/releases/v1.0.0/release-1.0.0.zip
```

With wget 1.15 or later:

```bash
wget -nv -O /dev/null --method=PUT --body-file=myfile.tar.gz \
  http://pantera-host:8080/bin/path/to/myfile.tar.gz
```

### Uploading to an Existing Path

In a repository with the **Immutable artifacts** setting on (the default for new repositories), a stored file is never replaced: uploading different content to its path answers `409 Conflict` with `File /<path> already exists with different content`, and uploading identical content answers `201` without changing anything. When the setting is off, an upload by a user with `write` replaces the file. File repositories that existed before Pantera 2.2.10 in a database-backed installation keep overwriting until the administrator turns the setting on. See [Overwrite rules](../getting-started.md#overwrite-rules-immutable).

---

## Delete via curl

With the `delete` permission, delete a file or a whole directory:

```bash
# One file
curl -f --netrc -X DELETE http://pantera-host:8080/bin/path/to/myfile.tar.gz

# A directory and everything under it
curl -f --netrc -X DELETE http://pantera-host:8080/bin/releases/v1.0.0
```

The answer is `204`, `404` when nothing is stored or indexed at the path, and `400` for the repository root. Search stops returning the deleted files. On a `file-proxy`, the same request evicts the cached copy, and the next request fetches it from the upstream again. See [Delete an artifact](../getting-started.md#delete-an-artifact).

---

## Download via curl

Anonymous reads are denied by default, so downloads authenticate too:

```bash
curl -fL --netrc -O http://pantera-host:8080/bin/path/to/myfile.tar.gz
```

Using wget:

```bash
wget http://pantera-host:8080/bin/path/to/myfile.tar.gz
```

---

## Using Proxy

A file proxy repository caches files from an upstream HTTP server:

```bash
# Fetch through the proxy (cached after first request)
curl -fL --netrc -o tool.tar.gz \
  http://pantera-host:8080/file-proxy/path/to/tool.tar.gz
```

Every file the upstream answers with 2xx is cached, with or without a `Last-Modified` header (the header only feeds the cooldown check).

A path ending with `/` is a listing, and a file proxy listing shows what the cache holds: it never asks the upstream, so a directory that was not fetched yet is not listed. The `Accept` header selects the format, media ranges and q-values read: `application/json` gets the JSON array of the cached paths, `text/html` the HTML directory index (what a browser asks for), anything else, no header and `*/*` included, the plain-text list described under [Directory Browsing](#directory-browsing). A range with `q=0` is not asked for; when both `application/json` and `text/html` are acceptable the higher q-value wins, and on a tie HTML does. A listing of the upstream that an earlier version stored as a file (for example `consul` for `/consul/`) blocked the files below it; it is removed when a file below it is stored.

A file proxy without `storage` caches nothing, so it has no cache to list: a listing is passed to the upstream and its answer is returned as is, stored nowhere, as before 2.2.21.

### Metadata Files Refreshed in the Background

A file that changes upstream under the same path, such as the `index.json` of a release directory, would otherwise stay as it was the first time it was cached. A path that matches one of the repository's **metadata patterns** is therefore refreshed in the background once its cached copy is older than the **refresh period** (stale-while-revalidate):

- the cached copy is served at once, without waiting for the upstream;
- the upstream is asked in the background, without waiting for it: the answer does not wait for the refresh. One request at a time per file and per node (each node refreshes on its own), always with `GET`, and a 2xx answer with a body replaces the cached copy;
- a failed refresh (an error status, an unreachable upstream) keeps the cached copy and is logged as `WARN` with `event.action=file_proxy_metadata_refresh`, and the file is left alone for the shorter of the period and five minutes before the next try;
- a copy younger than the period causes no upstream request, and a path that matches no pattern is fetched once and never refreshed.

The defaults come from the administrator's System Settings (*File proxy metadata*): the pattern `**/index.json` and the period `PT2H` (two hours). A pattern is a glob relative to the repository root, without a leading slash (`**/index.json` matches `index.json` as well as `a/b/index.json`). A repository can set its own with `metadata_paths` and `metadata_max_age`; see the proxy repository example at the end of this page. The repository form cannot express an empty list (an empty field means "use the global setting"); to refresh nothing for one repository set `metadata_paths: []` in the YAML file or through the repository API.

A metadata path is not blocked by cooldown, neither when it is first fetched nor when it is refreshed: its upstream `Last-Modified` moves with every release, so a cooldown window would refuse it most of the time. The files a metadata file lists are still checked by cooldown when they are downloaded.

> **Warning:** patterns should match only small files that really change upstream. A matched file skips cooldown and is fetched again every period. A `HEAD` request never stores a file: on a cache miss it is passed to the upstream and nothing is cached.

---

## Directory Browsing

Pantera supports directory listing for file repositories. Request a directory path ending with `/` to get a plain-text list of the files under it (one repository-relative path per line, including files in subdirectories):

```bash
# List root contents
curl -u your-username:your-jwt-token http://pantera-host:8080/bin/

# List a subdirectory
curl -u your-username:your-jwt-token http://pantera-host:8080/bin/releases/

# Same listing as a JSON array
curl -u your-username:your-jwt-token -H 'Accept: application/json' http://pantera-host:8080/bin/releases/
```

The `Accept` header selects the format: `text/plain` (the default for a path ending with `/`, including `Accept: */*`), `application/json`, or exactly `text/html` (a flat list of links). A browser, whose `Accept` header lists `text/html` among other types, gets the HTML directory index page, one directory level at a time.

You can also browse file repositories through the Management UI by navigating to the repository detail page.

---

## Common Issues

| Symptom | Cause | Fix |
|---------|-------|-----|
| `401 Unauthorized` | Token missing or expired | Regenerate your JWT token |
| `404 Not Found` on download | File does not exist at the specified path | Verify the exact file path (paths are case-sensitive) |
| `405 Method Not Allowed` | Using POST instead of PUT for upload | Use `PUT` method for uploads |
| `409 Conflict` on upload | A file with different content is already stored at that path and the repository is immutable | Upload to a new path, or delete the existing file first |
| Upload succeeds but file cannot be downloaded | Different repository name for upload and download | Ensure both operations target the same repository |
| Large file upload times out | Proxy or server timeout | Ask admin to increase `proxy_timeout` and Nginx `client_max_body_size` |

---

<details>
<summary>Server-Side Repository Configuration (Admin Reference)</summary>

**Local repository:**

```yaml
# bin.yaml
repo:
  type: file
  storage:
    type: fs
    path: /var/pantera/data/bin
```

**Proxy repository:**

```yaml
# file-proxy.yaml
repo:
  type: file-proxy
  storage:
    type: fs
    path: /var/pantera/data
  remotes:
    - url: https://releases.example.com
  # Optional: files refreshed in the background once their cached copy is
  # older than metadata_max_age (ISO-8601). Absent: the global settings
  # (default **/index.json and PT2H) apply.
  metadata_paths:
    - "**/index.json"
    - "**/versions.json"
  metadata_max_age: PT30M
```

**Group repository:**

```yaml
# file-group.yaml
repo:
  type: file-group
  members:
    - bin
    - file-proxy
```

</details>

---

## Related Pages

- [Getting Started](../getting-started.md) -- Obtaining JWT tokens
- [Troubleshooting](../troubleshooting.md) -- Common error resolution
