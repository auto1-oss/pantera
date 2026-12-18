// Pagination
export interface PaginatedResponse<T> {
  items: T[]
  page: number
  size: number
  total: number
  hasMore: boolean
  type_counts?: Record<string, number>
  repo_counts?: Record<string, number>
}

export interface CursorResponse<T> {
  items: T[]
  marker: string | null
  hasMore: boolean
}

export interface ApiError {
  error: string
  message: string
  status: number
}

// Auth
export interface AuthProvider {
  type: string
  enabled: boolean
  priority?: number
}

export interface AuthProvidersResponse {
  providers: AuthProvider[]
}

export interface TokenResponse {
  token: string
  refresh_token?: string
  expires_in?: number
}

export interface UserInfo {
  name: string
  context: string
  permissions: Record<string, string[]>
  can_delete_artifacts?: boolean
  email?: string
  groups?: string[]
  /**
   * When true, the user is forced to change their password before any
   * other action succeeds. Set on the bootstrap admin user; cleared by
   * the backend once a sufficiently complex password is submitted.
   */
  must_change_password?: boolean
  /**
   * Public-read mirror of the two admin auth-settings fields the token
   * dialog needs (max TTL + permanent toggle). Present for every
   * authenticated user; the admin-only GET /admin/auth-settings is no
   * longer required to build the dropdown.
   */
  auth_settings?: {
    api_token_max_ttl_seconds?: string
    api_token_allow_permanent?: string
  }
}

export type RepoMode = 'hosted' | 'proxy' | 'group'

export interface RepoListItem {
  name: string
  type: string
  /** hosted | proxy | group, derived server-side from the type suffix */
  mode?: RepoMode
  /** `fs`, `s3` or a storage alias name; null for groups */
  storage?: string | null
  anonymous_read?: boolean
  anonymous_write?: boolean
  /** true/false when set on the repository, null = format default */
  immutable?: boolean | null
  updated_at?: string | null
  updated_by?: string | null
}

// Repository
export interface Repository {
  name: string
  type: string
  config: Record<string, unknown>
  enabled?: boolean
  created_at?: string
  updated_at?: string
}

export interface RepoMember {
  name: string
  type: string
  enabled: boolean
}

// Artifact
export interface TreeEntry {
  name: string
  path: string
  type: 'file' | 'directory'
  size?: number
  modified?: string
  artifact_kind?: 'ARTIFACT' | 'CHECKSUM' | 'SIGNATURE' | 'METADATA'
  yanked?: boolean
}

export interface ArtifactDetail {
  path: string
  name: string
  size: number
  modified?: string
  checksums?: Record<string, string>
}

export interface PullInstructions {
  type: string
  instructions: string[]
}

// Search
export interface SearchResult {
  repo_type: string
  repo_name: string
  artifact_path: string
  artifact_name?: string
  version?: string
  size: number
  created_at?: string
  owner?: string
  // Real storage key backing this artifact, when the writer recorded one.
  // Unlike artifact_path, this is always an actual path when present --
  // never a display name or synthetic composite. Absent on rows indexed
  // before this field existed, or for writers that don't populate it yet.
  path_prefix?: string
}

export interface LocateResponse {
  repositories: string[]
  count: number
}

export interface ReindexResponse {
  status: string
  message: string
}

// Dashboard
export interface DashboardStats {
  repo_count: number
  artifact_count: number
  total_storage: number | string
  blocked_count: number
  top_repos?: { name: string; type: string; artifact_count: number; size?: number }[]
}

export interface ReposByType {
  types: Record<string, number>
}

// User
export interface User {
  name: string
  email?: string
  enabled?: boolean
  auth_provider?: string
  roles?: string[]
  created_at?: string
}

/**
 * Failed logins counted for one user name: an item of `GET /locked-users`
 * and the answer of `GET /users/:name/failed-logins`. The name is in lower
 * case and need not belong to a Pantera user. The origin fields describe
 * the last failed login; a name without failures carries only `name`,
 * `failures: 0` and `locked: false`.
 */
export interface FailedLogins {
  name: string
  locked: boolean
  /** In `GET /users/:name/failed-logins` only: locked at every address. */
  fully_locked?: boolean
  failures: number
  locked_at?: string | null
  last_failure_at?: string | null
  client_ip?: string | null
  /**
   * The address the lock is for (in `GET /locked-users` only): a client
   * address, or `*` for a lock at every address.
   */
  address?: string
  /** `all` for a full lock (address `*`), else `address`. */
  scope?: 'address' | 'all'
  user_agent?: string | null
  /** Where the login came in: the sign-in form, the API, a repository client. */
  path?: string | null
  /** What was presented: a password or an API key. */
  credential?: string | null
  /**
   * Whether the name is a Pantera user (in `GET /locked-users` only):
   * `enabled`, `disabled`, `none` or `unknown`.
   */
  account_status?: 'enabled' | 'disabled' | 'none' | 'unknown'
  /** The user's name as it is stored; null for anything but a user. */
  account_name?: string | null
}

// Role
export interface Role {
  name: string
  permissions: Record<string, unknown>
  enabled?: boolean
  created_at?: string
}

// Storage Alias
export interface StorageAlias {
  name: string
  repo_name?: string | null
  config: Record<string, unknown>
  type?: string
}

// Cooldown
export interface CooldownRepo {
  name: string
  type: string
  cooldown: string
  active_blocks?: number
}

export interface BlockedArtifact {
  package_name: string
  version: string
  repo: string
  repo_type: string
  reason: string
  blocked_date: string
  blocked_until: string
  remaining_hours: number
  release_date?: string
}

// Cooldown history — same as BlockedArtifact plus archive metadata.
// Returned by GET /api/v1/cooldown/history (registered by Task 13).
export type ArchiveReason = 'EXPIRED' | 'MANUAL_UNBLOCK' | 'ADMIN_PURGE'

export interface HistoryArtifact extends BlockedArtifact {
  archived_at: string
  archive_reason: ArchiveReason
  archived_by: string
}

// Cooldown SNAPSHOT policy — optional override for Maven/Gradle SNAPSHOT
// timestamped artifacts. Missing fields inherit from the next tier.
export interface CooldownSnapshotPolicy {
  enabled?: boolean
  minimum_allowed_age?: string
}

// Per-repository cooldown override (highest priority, beats type and global).
// Either field may be absent; the {@code snapshots} sub-policy further
// overrides for Maven/Gradle SNAPSHOT timestamped artifacts on that repo.
export interface CooldownRepoOverride {
  enabled?: boolean
  minimum_allowed_age?: string
  snapshots?: CooldownSnapshotPolicy
}

// Cooldown config
export interface CooldownConfig {
  enabled: boolean
  minimum_allowed_age: string
  repo_types?: Record<string, {
    enabled: boolean
    minimum_allowed_age?: string
    snapshots?: CooldownSnapshotPolicy
  }>
  // Optional persistence/cleanup tunables (Task 8). GET /cooldown/config
  // may not yet echo these fields back — treat as optional on read.
  history_retention_days?: number
  cleanup_batch_limit?: number
  // SNAPSHOT classifier — applies a stricter cooldown to Maven/Gradle
  // SNAPSHOT artifacts. Per-repo override wins over global.
  snapshots?: CooldownSnapshotPolicy
  repo_name_snapshots?: Record<string, CooldownSnapshotPolicy>
  // Unified per-repo-name overrides — see CooldownRepoOverride. Replaces
  // the legacy repo_name_snapshots channel; servers may echo both for
  // back-compat with older UI builds.
  repo_names?: Record<string, CooldownRepoOverride>
}

// Settings
export interface Settings {
  port: number
  version: string
  prefixes: string[]
  jwt?: {
    expires: boolean
    expiry_seconds: number
  }
  http_client?: {
    proxy_timeout: number
    connection_timeout: number
    idle_timeout: number
    follow_redirects: boolean
    connection_acquire_timeout: number
    max_connections_per_destination: number
    max_requests_queued_per_destination: number
  }
  http_server?: {
    request_timeout: string
  }
  metrics?: {
    enabled: boolean
    endpoint?: string
    port?: number
    jvm: boolean
    http: boolean
    storage: boolean
  }
  cooldown?: {
    enabled: boolean
    minimum_allowed_age: string
  }
  credentials?: Array<{
    id: number
    type: string
    priority: number
    enabled: boolean
    // Nested arrays (allowed-groups) and objects (group-roles) are
    // serialized as real JSON by the backend — not strings.
    config?: Record<string, unknown>
  }>
  database?: {
    configured: boolean
  }
  caches?: {
    valkey_configured: boolean
  }
  ui?: {
    grafana_url?: string
    registry_url?: string
  }
}

/**
 * GET/PUT /admin/docker-settings. `tag_refresh_seconds` is how long a
 * docker-proxy serves a cached image tag before it asks the upstream with a
 * HEAD whether the tag moved: an integer from 0 (every request) to 31536000
 * (a year), default 3600. A number, not a string like the other settings
 * endpoints. A repository overrides it with its own `tag_refresh_seconds`.
 */
export interface DockerSettings {
  tag_refresh_seconds: number
}

/**
 * GET/PUT /admin/file-proxy-metadata-settings. The globs of the file-proxy
 * paths that are refreshed in the background once their stored copy is older
 * than `file_proxy_metadata_max_age` (ISO-8601, e.g. `PT2H`). A list of
 * strings and a duration string, unlike the string-valued settings endpoints.
 * A repository overrides them with its own `metadata_paths` / `metadata_max_age`.
 */
export interface FileProxyMetadataSettings {
  file_proxy_metadata_paths: string[]
  file_proxy_metadata_max_age: string
}

// Health
export interface HealthResponse {
  status: string
}

// Runtime config (config.json)
export interface RuntimeConfig {
  apiBaseUrl: string
  grafanaUrl: string
  appTitle: string
  defaultPageSize: number
  apmEnabled: boolean
  apmServerUrl: string
  apmServiceName: string
  apmEnvironment: string
  registryUrl: string
}

// ---------------------------------------------------------------------------
// Repository rename / delete / background jobs
// ---------------------------------------------------------------------------

/** Answer of `PUT /repositories/:name/move`. */
export interface RepoMoveResult {
  name: string
  previous_name: string
  repo_key: string
  /** Days the old name keeps serving the repository; 0 = released at once. */
  keep_old_name_days: number
  groups_updated: string[]
  roles_updated: string[]
}

/**
 * Outcome of `DELETE /repositories/:name`.
 * - `job`: the repository is gone and a purge job removes its data after the
 *   restore window (`purgeAfter`); it can be restored until the purge starts.
 * - `deleting`: a server without a database removes the data in the
 *   background and has no job to follow.
 * - `deleted`: a server without a database finished within the request.
 */
export type RepoDeleteResult =
  | {
    kind: 'job'
    jobId: number
    repoKey: string
    /** ISO instant the purge starts at; null when the server sent none. */
    purgeAfter: string | null
    removedFromGroups: string[]
    message: string
  }
  | { kind: 'deleting'; message: string }
  | { kind: 'deleted' }

export type RepoJobType = 'purge' | 'orphan_purge' | 'rename_followup'
export type RepoJobState = 'pending' | 'running' | 'failed' | 'done' | 'cancelled'
export type RepoJobPhase = 'waiting' | 'objects' | 'verify' | 'rows'

export interface RepoJob {
  id: number
  type: RepoJobType
  repo_key: string
  repo_name: string | null
  state: RepoJobState
  phase: RepoJobPhase | null
  objects_done: number
  rows_done: number
  attempts: number
  last_error: string | null
  not_before: string | null
  node: string | null
  created_by: string | null
  created_at: string
  updated_at: string | null
  finished_at: string | null
}

/** A deleted repository whose data is not purged yet. */
export interface DeletedRepo {
  repo_key: string
  name: string
  type: string
  deleted_at: string
  deleted_by: string | null
  purge_after: string | null
}

/**
 * A top-level storage directory that holds objects and belongs to no
 * repository, no deleted repository and no running purge.
 */
export interface RepoOrphan {
  /** Storage id, handed back to the purge call as-is. */
  storage: string
  /** Human-readable storage location, e.g. `s3 bucket=artifacts region=eu-west-1`. */
  location: string
  directory: string
  /** Objects counted, up to 1000. */
  objects: number
  /** True when there are more objects than counted. */
  more: boolean
}

/** Answer of `POST /deleted-repositories/:key/restore`. */
export interface RepoRestoreResult {
  name: string
  repo_key: string
  rejoined_groups: string[]
}

/** One key of the PGP keyring (`GET /admin/pgp-keys`). */
export interface PgpKey {
  /** Lower case: `maven` or `terraform:<registry host>/<namespace>`. */
  scope: string
  key_id_hex: string
  fingerprint: string
  state: 'trusted' | 'pending'
  /** What offered the key on first use. */
  requested_for: string | null
  /** The admin who added the key, or `first-use`. */
  uploaded_by: string
  uploaded_at: string
  description: string | null
}

/** A scope that carries a mark (`GET /admin/pgp-scopes`). */
export interface PgpScopeMark {
  scope: string
  mark: 'unsigned_waiting' | 'unsigned_allowed'
  requested_for: string | null
  marked_by: string | null
  marked_at: string
}

/** One key of the answer of `POST /admin/pgp-keys`. */
export interface PgpKeyAdded {
  scope: string
  key_id_hex: string
  fingerprint: string
}
