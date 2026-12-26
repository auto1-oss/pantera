# Pantera User Guide

> **Guide:** User Guide | **Section:** Index

Welcome to the Pantera Artifact Registry User Guide. This guide covers everything you need to know as a consumer or publisher of packages through Pantera.

---

## Table of Contents

### Getting Started

- [Getting Started](getting-started.md) -- What Pantera is, supported formats, repository modes, overwrite rules and deleting artifacts, obtaining access, generating API tokens.

### Repository Guides

Step-by-step instructions for configuring your client and working with each package format:

- [Maven](repositories/maven.md) -- Pull dependencies, deploy artifacts, configure `settings.xml`.
- [Gradle](repositories/gradle.md) -- Resolve dependencies and publish artifacts; aliases to the Maven family.
- [npm](repositories/npm.md) -- Install packages, publish packages, configure `.npmrc`.
- [Docker](repositories/docker.md) -- Pull images, push images, configure Docker daemon.
- [PyPI](repositories/pypi.md) -- Install packages with pip, upload with twine, configure `pip.conf`.
- [Composer (PHP)](repositories/composer.md) -- Install dependencies, publish packages, configure `composer.json`.
- [Go Modules](repositories/go.md) -- Fetch modules, configure `GOPROXY`.
- [Helm](repositories/helm.md) -- Add repositories, search charts, install and push charts.
- [Terraform and OpenTofu](repositories/terraform.md) -- Proxy the public registries with cooldown and signature checks, configure the CLI `host` block.
- [Generic Files](repositories/generic-files.md) -- Upload and download arbitrary files via curl.
- [Other Formats](repositories/other-formats.md) -- RubyGems, NuGet, Debian, RPM, Conda, Conan, Hex.

### Features

- [Search and Browse](search-and-browse.md) -- Full-text search, artifact locate, browsing via UI and HTTP.
- [Cooldown](cooldown.md) -- What gets blocked and why, checking status, requesting unblock.
- [Import and Migration](import-and-migration.md) -- Bulk import API, backfill CLI, migrating from other registries.
- [JFrog Artifactory Migration](jfrog-migration.md) -- Step-by-step guide to replace JFrog plugins with standard publishing to Pantera.

### Interfaces

- [Management UI](ui-guide.md) -- Login, dashboard, repository browser, search, cooldown panel, profile management.

### Support

- [Troubleshooting](troubleshooting.md) -- Common client-side issues and how to resolve them.

---

## Quick Reference: Ports and URLs

| Service | Default Port | URL Pattern |
|---------|-------------|-------------|
| Repository traffic | 8080 | `http://pantera-host:8080/<repo-name>/<path>` |
| REST API | 8086 | `http://pantera-host:8086/api/v1/...` |
| Management UI | 8090 | `http://pantera-host:8090/` |
| Prometheus metrics | 8087 | `http://pantera-host:8087/metrics/vertx` |

## Quick Reference: Authentication

All package manager clients authenticate using **HTTP Basic Auth** where the password is a JWT token. The workflow is:

1. Obtain an access token: `POST /api/v1/auth/token` (returns `token` + `refresh_token`)
2. For persistent client configurations (Maven, npm, pip, Docker), use a **long-lived API token**: `POST /api/v1/auth/token/generate`
3. Use your username and the token as credentials in your client configuration.

> **v2.1 change:** All tokens are now RS256-signed. Access tokens expire after 1 hour (previously 24 hours). Use API tokens for CI/CD pipelines and tool configurations.

See [Getting Started](getting-started.md) for detailed instructions.

---

## Related Pages

- [REST API Reference](../rest-api-reference.md) -- Complete endpoint documentation.
- [Configuration Reference](../configuration-reference.md) -- Server-side configuration options.
- [Developer Guide](../developer-guide.md) -- Architecture and contributor information.
