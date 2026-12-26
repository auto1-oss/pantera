export type RepoStorageFs = { type: 'fs'; path?: string }
export type RepoStorageS3 = { type: 's3'; bucket?: string; region?: string; endpoint?: string }

export interface RepoRemote {
  url: string
  username?: string
  password?: string
}

export interface RepoCooldown {
  duration?: string
}

/**
 * A routing rule of a group (`repo.routing`): the member is asked only for
 * the paths its rules match. Exactly one of `prefix` (the path starts with
 * the text) and `pattern` (a Java regular expression that must match the
 * whole path) is set; the path has no leading slash.
 */
export interface RoutingRule {
  member: string
  prefix?: string
  pattern?: string
}

export interface RepoConfig {
  type: string
  /**
   * Client-facing base URL of this repository — the absolute prefix Pantera
   * embeds in links it emits (npm `dist.tarball`, Composer provider URLs,
   * Helm chart URLs). Distinct from `remotes[].url`, which is the UPSTREAM a
   * proxy fetches from. When set it wins over the `client_base_url` admin
   * setting and over `Host`/`X-Forwarded-*` derivation for this repository.
   */
  url?: string
  storage?: string | RepoStorageFs | RepoStorageS3
  remotes?: RepoRemote[]
  /** Group members — array of repo name strings */
  members?: string[]
  /** Routing rules of a group, in their order; missing ⇒ every member is asked for every path. */
  routing?: RoutingRule[]
  cooldown?: RepoCooldown
  /** Allow unauthenticated reads. Default false for every kind. */
  anonymous_read?: boolean
  /** Allow unauthenticated uploads (never delete). Hosted repositories only: the API refuses it on proxy and group. Default false. */
  anonymous_write?: boolean
  /**
   * Published artifacts cannot be overwritten (re-upload of an existing
   * version is refused). Missing ⇒ true. Hosted, non-docker repos only;
   * delete stays governed by the `delete` permission.
   */
  immutable?: boolean
  /**
   * docker-proxy only: seconds a cached image tag is served before the
   * upstream is asked whether it moved, 0 (every request) to 31536000.
   * Missing ⇒ the global `docker_tag_refresh_seconds` setting applies.
   */
  tag_refresh_seconds?: number
  /**
   * file-proxy only: globs (relative to the repository root) of the paths
   * refreshed in the background once their stored copy is older than
   * `metadata_max_age`. Missing ⇒ the global `file_proxy_metadata_paths` applies.
   */
  metadata_paths?: string[]
  /**
   * file-proxy only: ISO-8601 age (e.g. `PT2H`) of a stored metadata copy that
   * starts a refresh. Missing ⇒ the global `file_proxy_metadata_max_age` applies.
   */
  metadata_max_age?: string
  /**
   * Keys this UI does not model (e.g. `path`, the deb/rpm `settings` block).
   * They are round-tripped verbatim by RepoConfigForm: the server stores the
   * config as one JSONB document and PUT replaces it wholesale, so any key
   * the form dropped would be permanently lost on save.
   */
  [key: string]: unknown
}

/**
 * The document of `GET` / `PUT /repositories/:name`. A type alias, not an
 * interface: the API layer hands the document over as
 * `Record<string, unknown>`, and only an alias is compatible with that.
 */
export type RepoConfigEnvelope = {
  repo: RepoConfig
}
