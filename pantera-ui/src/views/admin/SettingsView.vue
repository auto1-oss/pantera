<script setup lang="ts">
import { computed, h, onMounted, ref } from 'vue'
import {
  getSettings, updatePrefixes, updateSettingsSection,
  getCooldownConfig, updateCooldownConfig,
} from '@/api/settings'
import {
  getAuthSettings, updateAuthSettings,
  getCircuitBreakerSettings, updateCircuitBreakerSettings,
  getUpstreamBreakerSettings, updateUpstreamBreakerSettings,
  getDockerSettings, updateDockerSettings,
  getFileProxyMetadataSettings, updateFileProxyMetadataSettings,
  getClientBaseUrlSettings, updateClientBaseUrlSettings,
  getRequestLimitsSettings, updateRequestLimitsSettings,
  getEgressSettings, updateEgressSettings,
} from '@/api/auth'
import { getFailedLoginsSettings, updateFailedLoginsSettings } from '@/api/failedLogins'
import {
  getSignInReportSettings, updateSignInReportSettings, type SignInReportSettings,
} from '@/api/signInFailures'
import type { RuntimeSettingKey } from '@/api/runtimeSettings'
import { useRuntimeSettings } from '@/composables/useRuntimeSettings'
import { useAuthStore } from '@/stores/auth'
import { useConfigStore } from '@/stores/config'
import { useNotificationStore } from '@/stores/notifications'
import AppLayout from '@/components/layout/AppLayout.vue'
import Card from 'primevue/card'
import Button from 'primevue/button'
import InputText from 'primevue/inputtext'
import InputNumber from 'primevue/inputnumber'
import Textarea from 'primevue/textarea'
import InputSwitch from 'primevue/inputswitch'
import Dropdown from 'primevue/dropdown'
import AutoComplete from 'primevue/autocomplete'
import Tag from 'primevue/tag'
import type { Settings, CooldownConfig } from '@/types'
import { apiErrorMessage } from '@/utils/apiError'

const auth = useAuthStore()
const config = useConfigStore()
const notify = useNotificationStore()
const uiVersion = __APP_VERSION__

const settings = ref<Settings | null>(null)
const loading = ref(true)
const saving = ref<string | null>(null)

/**
 * Section identifier used by the unified save bar to track per-section
 * dirty state and tell admins which parts of the page took effect
 * immediately vs require a restart. The id keys into {@link SECTION_META}.
 */
type SectionId =
  | 'prefixes' | 'jwt' | 'auth' | 'circuit_breaker' | 'upstream_breaker' | 'docker_proxy'
  | 'file_proxy_metadata'
  | 'cooldown' | 'http_client' | 'bulkhead' | 'http_server'
  | 'external_links' | 'client_base_url'
  | 'request_limits' | 'egress' | 'failed_logins' | 'sign_in_report'

interface SectionMeta {
  /** Human-readable name shown in toasts and the dirty list. */
  label: string
  /**
   * True when a server-side listener applies the value to live state
   * (e.g. {@code cooldown} + {@code http_client.bulkhead.*} have explicit
   * {@code addListener} hooks in {@code VertxMain.java}), OR the value
   * is read through a supplier on the request path. False when the
   * value is consumed once at startup and the new value is dormant
   * until the next process boot.
   */
  hotReload: boolean
  /**
   * Short reason shown in the inline restart pill + the post-save
   * summary. Only meaningful when {@code hotReload} is false.
   */
  restartReason?: string
}

/**
 * Source-of-truth for hot-reload vs restart-required behaviour per
 * settings section. Driven by the actual server-side listener wiring
 * in {@code VertxMain.java} ({@code settingsCache.addListener}) and
 * the supplier patterns in {@code RepositorySlices} /
 * {@code CooldownSupport} / {@code JwtTokens}. When you wire a new
 * hot-reload listener on the server, flip {@code hotReload} here
 * and drop the {@code restartReason}.
 */
const SECTION_META: Record<SectionId, SectionMeta> = {
  prefixes: {
    label: 'Global Path Prefixes',
    hotReload: true,
  },
  jwt: {
    label: 'JWT / Session',
    hotReload: true,
  },
  auth: {
    label: 'Authentication Policy',
    hotReload: true,
  },
  circuit_breaker: {
    label: 'Group Member Circuit Breaker',
    hotReload: true,
  },
  upstream_breaker: {
    label: 'Upstream HTTP Circuit Breaker',
    hotReload: true,
  },
  docker_proxy: {
    label: 'Docker Proxy Tags',
    hotReload: true,
  },
  file_proxy_metadata: {
    label: 'File proxy metadata',
    hotReload: true,
  },
  request_limits: {
    label: 'Request & Storage Limits',
    hotReload: true,
  },
  egress: {
    label: 'Outbound Egress Policy',
    hotReload: true,
  },
  failed_logins: {
    label: 'Failed logins',
    hotReload: true,
  },
  sign_in_report: {
    label: 'Sign-in report',
    hotReload: true,
  },
  cooldown: {
    label: 'Cooldown Configuration',
    hotReload: true,
  },
  http_client: {
    label: 'HTTP Client (Proxy)',
    hotReload: true,
  },
  bulkhead: {
    label: 'Bulkhead (Adaptive Concurrency)',
    hotReload: true,
  },
  http_server: {
    label: 'HTTP Server',
    hotReload: false,
    restartReason:
      'request_timeout is read once at startup via VertxMain.listenOn; '
      + 'the server must be restarted for the new value to bind.',
  },
  external_links: {
    label: 'External Links',
    hotReload: true,
  },
  client_base_url: {
    label: 'Client-Facing Base URL (Canonical Override / Forwarded Headers / Host Allowlist)',
    hotReload: true,
  },
}

// Editable state
const prefixes = ref('')
const jwtExpires = ref(false)
const jwtExpirySeconds = ref(86400)
const httpProxyTimeout = ref(60)
const httpConnTimeout = ref(15000)
const httpIdleTimeout = ref(30000)
const httpFollowRedirects = ref(true)
const httpAcquireTimeout = ref(30000)
const httpMaxConns = ref(64)
const httpMaxQueued = ref(256)
const httpServerTimeout = ref('PT2M')

// Auth policy
const authAccessTtl = ref(3600)
const authRefreshTtl = ref(604800)
const authApiMaxTtl = ref(7776000)
const authAllowPermanent = ref(true)

// Group-member circuit breaker (rate-over-sliding-window, 2.2.0)
const cbFailureRatePercent = ref(50)     // stored as 0.0-1.0 on server, shown as % here
const cbMinCalls = ref(20)
const cbWindowSeconds = ref(30)
const cbInitialBlockSeconds = ref(20)
const cbMaxBlockSeconds = ref(300)

// Upstream HTTP circuit breaker (outbound per-endpoint breaker) —
// distinct from the group-member breaker above: this one gates
// outbound HTTP calls per upstream scheme://host:port.
const ubRatePct = ref(50)                // stored as 0.0-1.0 on server, shown as % here
const ubMinCalls = ref(10)
const ubWindowSeconds = ref(30)
const ubSeedBackoffSeconds = ref(2)
const ubMaxBackoffSeconds = ref(3600)

// Docker proxy tags: how long a docker-proxy serves a cached image tag
// before it asks the upstream with a HEAD whether the tag moved. Seconds;
// an emptied number field holds null.
const dockerTagRefreshSeconds = ref<number | null>(3600)

// File proxy metadata: the patterns (one glob per line, relative to the
// repository root) of the file-proxy paths refreshed in the background, and
// the ISO-8601 age of a stored copy that starts a refresh.
const fileProxyMetadataPaths = ref('**/index.json')
const fileProxyMetadataMaxAge = ref('PT2H')

// Security policy settings (2.2.9) — DB-backed, env vars are the fallback
// tier only. Request & storage limits: the body cap is stored in bytes on
// the server and edited here in MiB; fs storage roots is the
// path-separator delimited list of directories an inline `fs` repository
// path may live under.
const MIB = 1024 * 1024
const maxRequestBodyMiB = ref(10240)
const fsStorageRoots = ref('/var/pantera/data')
// Outbound egress policy: refuse private/loopback/link-local destinations,
// with host exemptions; and the hosts a bearer-token realm may live on
// before upstream credentials are released to it.
const egressBlockPrivate = ref(false)
const egressAllowHosts = ref('')
const upstreamCredentialAllowHosts = ref('')
// Failed logins (2.2.15): counted per user name, on every node, for every
// way of signing in. A wrong password counts towards the login delay and
// the account lock; a second factor that was not confirmed (the password
// was right) counts towards a pause of password sign-in and never locks.
const failedLoginsDelayFromFailure = ref(2)
const failedLoginsFirstDelaySeconds = ref(1)
const failedLoginsMaxDelaySeconds = ref(60)
const failedLoginsLockAfter = ref(3)
const failedLoginsUnlockAfterMinutes = ref(0)
const failedLoginsForgetAfterMinutes = ref(0)
const failedLoginsCountRejectedKeys = ref(false)
const failedLoginsLockAllCredentials = ref(true)
const failedLoginsFullLockEnabled = ref(true)
const failedLoginsFullLockAddresses = ref<number | null>(3)
const failedLoginsSecondFactorLimit = ref(5)
const failedLoginsSecondFactorPauseMinutes = ref(15)
// Sign-in report (2.2.15): whether Pantera notes who fails to sign in, and
// for how many days a line is kept. The report itself is the Sign-in
// failures page, which is served to accounts that may read users. The
// names locked now, and their unlock, are on that page too.
const signInReportEnabled = ref(true)
const signInReportRetentionDays = ref(90)
const canOpenSignInFailures = computed(() => auth.hasAction('api_user_permissions', 'read'))

// Client-facing base URL derivation (ClientBaseUrl, pantera-core) — governs
// absolute URLs Pantera emits (e.g. npm dist.tarball) when a repository has
// no explicit url: configured. Three settings: the canonical override
// (clientBaseUrl) takes precedence over the other two entirely when set —
// it enforces the origin for every repository without url: and stops Host /
// X-Forwarded-* from being consulted at all for those repos. Otherwise:
// whether to trust reverse-proxy X-Forwarded-* headers, and which Host
// values may be used at all. clientBaseHostAllowlist is edited as a
// comma-separated string and split/joined the same way `prefixes` is.
const trustForwardedHeaders = ref(false)
const clientBaseHostAllowlist = ref('')
const clientBaseUrl = ref('')
// Placeholders that show a URL are constants, not text in the template:
// vue-tsc 3.3 takes `//` in an attribute of a component for the start of a
// comment and generates broken code for the rest of the template.
const CLIENT_BASE_URL_PLACEHOLDER = 'e.g. https://reg.example.com or https://reg.example.com/artifactory'
const clientBaseScheme = ref('auto')
const CLIENT_BASE_SCHEMES = [
  { label: 'auto — derive from the request', value: 'auto' },
  { label: 'https — always emit https', value: 'https' },
  { label: 'http — always emit http', value: 'http' },
]

// Cooldown config
const cooldownConfig = ref<CooldownConfig | null>(null)
const cooldownEnabled = ref(false)
const cooldownAge = ref('7d')
const cooldownHistoryRetentionDays = ref(90)
const cooldownCleanupBatchLimit = ref(10000)
const newRepoType = ref('')
// SNAPSHOT-only cooldown — applies a stricter window to Maven/Gradle SNAPSHOT
// timestamped artifacts. Empty fields fall through to the global cooldown.
const cooldownSnapshotEnabled = ref<boolean | null>(null)
const cooldownSnapshotAge = ref('')

// Proxy repo types for autocomplete
const allProxyTypes = [
  'maven-proxy', 'docker-proxy', 'npm-proxy', 'pypi-proxy',
  'helm-proxy', 'go-proxy', 'nuget-proxy', 'debian-proxy',
  'rpm-proxy', 'conda-proxy', 'gem-proxy', 'conan-proxy',
  'hexpm-proxy', 'php-proxy', 'file-proxy', 'terraform-proxy',
]
const proxyTypeSuggestions = ref<string[]>([])
function searchProxyTypes(event: { query: string }) {
  const q = (event.query ?? '').toLowerCase()
  const existing = new Set(Object.keys(cooldownConfig.value?.repo_types ?? {}))
  const available = allProxyTypes.filter(t => !existing.has(t))
  if (!q) {
    proxyTypeSuggestions.value = available
  } else {
    proxyTypeSuggestions.value = available.filter(t => t.includes(q))
  }
}

// External links (the placeholders are constants for the reason given at CLIENT_BASE_URL_PLACEHOLDER)
const grafanaUrl = ref('')
const registryUrl = ref('')
const GRAFANA_URL_PLACEHOLDER = 'https://grafana.example.com'
const REGISTRY_URL_PLACEHOLDER = 'https://pantera.example.com'

// Runtime tunables (per-repo bulkhead). Loaded into the same view so
// admins have one place for everything that lives in the settings DB.
const runtime = useRuntimeSettings()

interface IntRange { min: number; max: number }
const RUNTIME_INT_RANGES: Record<RuntimeSettingKey, IntRange | null> = {
  'http_client.bulkhead.adaptive': null,
  'http_client.bulkhead.min_permits': { min: 1, max: 1000 },
  'http_client.bulkhead.max_permits': { min: 1, max: 5000 },
  'http_client.bulkhead.initial_permits': { min: 1, max: 5000 },
  'http_client.bulkhead.target_p99_ms': { min: 1, max: 60_000 },
  'http_client.bulkhead.window_seconds': { min: 1, max: 600 },
  'http_client.bulkhead.ramp_up_step': { min: 1, max: 100 },
  'http_client.bulkhead.ramp_down_factor': null,
}

interface DoubleRange { min: number; max: number; step: number }
const RUNTIME_DOUBLE_RANGES: Partial<Record<RuntimeSettingKey, DoubleRange>> = {
  'http_client.bulkhead.ramp_down_factor': { min: 0.05, max: 0.95, step: 0.05 },
}

const BULKHEAD_RUNTIME_KEYS: RuntimeSettingKey[] = [
  'http_client.bulkhead.adaptive',
  'http_client.bulkhead.min_permits',
  'http_client.bulkhead.max_permits',
  'http_client.bulkhead.initial_permits',
  'http_client.bulkhead.target_p99_ms',
  'http_client.bulkhead.window_seconds',
  'http_client.bulkhead.ramp_up_step',
  'http_client.bulkhead.ramp_down_factor',
]

const RUNTIME_LABELS: Record<RuntimeSettingKey, string> = {
  'http_client.bulkhead.adaptive': 'Adaptive (AIMD)',
  'http_client.bulkhead.min_permits': 'Minimum permits',
  'http_client.bulkhead.max_permits': 'Maximum permits',
  'http_client.bulkhead.initial_permits': 'Initial permits',
  'http_client.bulkhead.target_p99_ms': 'Target p99 latency (ms)',
  'http_client.bulkhead.window_seconds': 'Evaluation window (seconds)',
  'http_client.bulkhead.ramp_up_step': 'Ramp-up step',
  'http_client.bulkhead.ramp_down_factor': 'Ramp-down factor',
}

const RUNTIME_HELP: Partial<Record<RuntimeSettingKey, string>> = {
  'http_client.bulkhead.adaptive':
    'When on, the permits of each proxy repository grow from "Initial permits" to '
    + '"Maximum permits". When off, they stay at "Initial permits". They never fall.',
  'http_client.bulkhead.min_permits':
    'Lower bound of "Initial permits". No other effect since 2.2.12: the permits no longer fall.',
  'http_client.bulkhead.max_permits':
    'Most requests of one proxy repository that run at the same time. '
    + 'Further requests wait for a permit, up to 20 seconds.',
  'http_client.bulkhead.initial_permits':
    'Permits of a repository when its bulkhead is created: at start and after a change '
    + 'of these settings. Must lie between min and max.',
  'http_client.bulkhead.target_p99_ms':
    'No effect since 2.2.12: a slow request no longer lowers the permits.',
  'http_client.bulkhead.window_seconds':
    'How often the permits are raised.',
  'http_client.bulkhead.ramp_up_step':
    'Permits added after a window in which the repository served requests and none failed.',
  'http_client.bulkhead.ramp_down_factor':
    'No effect since 2.2.12: the permits are no longer lowered.',
}

onMounted(async () => {
  try {
    const [s, cd] = await Promise.all([
      getSettings(),
      getCooldownConfig().catch(() => null),
    ])
    settings.value = s
    prefixes.value = (s.prefixes ?? []).join(', ')
    grafanaUrl.value = s.ui?.grafana_url ?? config.grafanaUrl
    // Never pre-fill the UI origin: saving it would mark the registry URL as
    // configured while pointing clients at the UI container.
    registryUrl.value = s.ui?.registry_url ?? config.configuredRegistryUrl
    if (s.jwt) {
      jwtExpires.value = s.jwt.expires
      jwtExpirySeconds.value = s.jwt.expiry_seconds
    }
    if (s.http_client) {
      httpProxyTimeout.value = s.http_client.proxy_timeout
      httpConnTimeout.value = s.http_client.connection_timeout
      httpIdleTimeout.value = s.http_client.idle_timeout
      httpFollowRedirects.value = s.http_client.follow_redirects
      httpAcquireTimeout.value = s.http_client.connection_acquire_timeout
      httpMaxConns.value = s.http_client.max_connections_per_destination
      httpMaxQueued.value = s.http_client.max_requests_queued_per_destination
    }
    if (s.http_server) {
      httpServerTimeout.value = s.http_server.request_timeout
    }
    if (cd) {
      cooldownConfig.value = cd
      cooldownEnabled.value = cd.enabled
      cooldownAge.value = cd.minimum_allowed_age
      cooldownHistoryRetentionDays.value = cd.history_retention_days ?? 90
      cooldownCleanupBatchLimit.value = cd.cleanup_batch_limit ?? 10000
      cooldownSnapshotEnabled.value = cd.snapshots?.enabled ?? null
      cooldownSnapshotAge.value = cd.snapshots?.minimum_allowed_age ?? ''
    }
    // Run the secondary loaders together and AWAIT them before
    // snapshotting the baseline; otherwise the baseline captures
    // un-filled defaults and the dirty bar flashes on every mount.
    await Promise.allSettled([
      getAuthSettings().then(s => {
        authAccessTtl.value = parseInt(s.access_token_ttl_seconds ?? '3600')
        authRefreshTtl.value = parseInt(s.refresh_token_ttl_seconds ?? '604800')
        authApiMaxTtl.value = parseInt(s.api_token_max_ttl_seconds ?? '7776000')
        authAllowPermanent.value = s.api_token_allow_permanent === 'true'
      }),
      getCircuitBreakerSettings().then(s => {
        cbFailureRatePercent.value = Math.round(
          parseFloat(s.circuit_breaker_failure_rate_threshold ?? '0.5') * 100,
        )
        cbMinCalls.value = parseInt(s.circuit_breaker_minimum_number_of_calls ?? '20')
        cbWindowSeconds.value = parseInt(s.circuit_breaker_sliding_window_seconds ?? '30')
        cbInitialBlockSeconds.value = parseInt(s.circuit_breaker_initial_block_seconds ?? '20')
        cbMaxBlockSeconds.value = parseInt(s.circuit_breaker_max_block_seconds ?? '300')
      }),
      getUpstreamBreakerSettings().then(s => {
        ubRatePct.value = Math.round(
          parseFloat(s.upstream_breaker_failure_rate_threshold ?? '0.5') * 100,
        )
        ubMinCalls.value = parseInt(s.upstream_breaker_minimum_calls ?? '10')
        ubWindowSeconds.value = parseInt(s.upstream_breaker_window_seconds ?? '30')
        ubSeedBackoffSeconds.value = parseInt(s.upstream_breaker_seed_backoff_seconds ?? '2')
        ubMaxBackoffSeconds.value = parseInt(s.upstream_breaker_max_backoff_seconds ?? '3600')
      }),
      getDockerSettings().then(s => {
        dockerTagRefreshSeconds.value = s.tag_refresh_seconds ?? 3600
      }),
      getFileProxyMetadataSettings().then(s => {
        fileProxyMetadataPaths.value = (s.file_proxy_metadata_paths ?? ['**/index.json']).join('\n')
        fileProxyMetadataMaxAge.value = s.file_proxy_metadata_max_age ?? 'PT2H'
      }),
      getClientBaseUrlSettings().then(s => {
        trustForwardedHeaders.value = s.trust_forwarded_headers === 'true'
        clientBaseHostAllowlist.value = s.client_base_host_allowlist ?? ''
        clientBaseUrl.value = s.client_base_url ?? ''
        clientBaseScheme.value = s.client_base_scheme ?? 'auto'
      }),
      getRequestLimitsSettings().then(s => {
        maxRequestBodyMiB.value = Math.max(
          1, Math.round(parseInt(s.max_request_body_bytes ?? String(10240 * MIB)) / MIB),
        )
        fsStorageRoots.value = s.fs_storage_roots ?? '/var/pantera/data'
      }),
      getEgressSettings().then(s => {
        egressBlockPrivate.value = s.egress_block_private === 'true'
        egressAllowHosts.value = s.egress_allow_hosts ?? ''
        upstreamCredentialAllowHosts.value = s.upstream_credential_allow_hosts ?? ''
      }),
      getFailedLoginsSettings().then(s => {
        failedLoginsDelayFromFailure.value = parseInt(s.failed_logins_delay_from_failure ?? '2')
        failedLoginsFirstDelaySeconds.value = parseInt(s.failed_logins_first_delay_seconds ?? '1')
        failedLoginsMaxDelaySeconds.value = parseInt(s.failed_logins_max_delay_seconds ?? '60')
        failedLoginsLockAfter.value = parseInt(s.failed_logins_lock_after ?? '3')
        failedLoginsUnlockAfterMinutes.value = parseInt(s.failed_logins_unlock_after_minutes ?? '0')
        failedLoginsForgetAfterMinutes.value = parseInt(s.failed_logins_forget_after_minutes ?? '0')
        failedLoginsCountRejectedKeys.value = s.failed_logins_count_rejected_keys === 'true'
        // On unless the server says off: a missing value must not read as the weaker lock.
        failedLoginsLockAllCredentials.value = s.failed_logins_lock_all_credentials !== 'false'
        // On unless the server says off, like the credential scope above.
        failedLoginsFullLockEnabled.value = s.failed_logins_full_lock_enabled !== 'false'
        failedLoginsFullLockAddresses.value = parseInt(s.failed_logins_full_lock_addresses ?? '3')
        failedLoginsSecondFactorLimit.value = parseInt(s.failed_logins_second_factor_limit ?? '5')
        failedLoginsSecondFactorPauseMinutes.value =
          parseInt(s.failed_logins_second_factor_pause_minutes ?? '15')
      }),
      getSignInReportSettings().then(s => {
        // On unless the server says off, as the server reads a missing value.
        signInReportEnabled.value = s.sign_in_report_enabled !== 'false'
        signInReportRetentionDays.value = parseInt(s.sign_in_report_retention_days ?? '90')
      }),
      runtime.load(),
    ])
  } catch (err) {
    notify.error('Failed to load settings', apiErrorMessage(err, 'Request failed'))
  } finally {
    loading.value = false
    // Once every field has its loaded value, snapshot the baseline so
    // the unified save bar starts with dirtyCount=0.
    baseline.value = snapshot()
  }
})

const jwtExpiryHours = computed(() => {
  const s = jwtExpirySeconds.value
  if (s >= 86400 && s % 86400 === 0) return `${s / 86400}d`
  if (s >= 3600 && s % 3600 === 0) return `${s / 3600}h`
  if (s >= 60 && s % 60 === 0) return `${s / 60}m`
  return `${s}s`
})

const repoTypeOverrides = computed(() => {
  if (!cooldownConfig.value?.repo_types) return []
  return Object.entries(cooldownConfig.value.repo_types).map(([name, cfg]) => ({
    name,
    enabled: cfg.enabled,
    minimum_allowed_age: cfg.minimum_allowed_age ?? cooldownAge.value,
  }))
})

async function savePrefixes(): Promise<boolean> {
  saving.value = 'prefixes'
  try {
    const list = prefixes.value
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean)
    await updatePrefixes(list)
    notify.success('Prefixes updated')
    return true
  } catch (err) {
    notify.error('Failed to update prefixes', apiErrorMessage(err, 'Request failed'))
    return false
  } finally {
    saving.value = null
  }
}

async function saveSection(section: string, data: Record<string, unknown>): Promise<boolean> {
  saving.value = section
  try {
    await updateSettingsSection(section, data)
    notify.success(`${section} settings saved`)
    return true
  } catch (err) {
    notify.error(`Failed to save ${section} settings`, apiErrorMessage(err, 'Request failed'))
    return false
  } finally {
    saving.value = null
  }
}

function saveJwt(): Promise<boolean> {
  return saveSection('jwt', {
    expires: jwtExpires.value,
    expiry_seconds: jwtExpirySeconds.value,
  })
}

async function saveAuthSettings(): Promise<boolean> {
  saving.value = 'auth'
  try {
    await updateAuthSettings({
      access_token_ttl_seconds: String(authAccessTtl.value),
      refresh_token_ttl_seconds: String(authRefreshTtl.value),
      api_token_max_ttl_seconds: String(authApiMaxTtl.value),
      api_token_allow_permanent: String(authAllowPermanent.value),
    })
    notify.success('Authentication settings saved')
    return true
  } catch (err) {
    notify.error('Failed to save authentication settings', apiErrorMessage(err, 'Request failed'))
    return false
  } finally {
    saving.value = null
  }
}

/**
 * Save rate-over-sliding-window circuit breaker settings. Server-side
 * invariants (rate in (0,1], minCalls>=1, initial<=max) are also
 * validated client-side below to give immediate feedback — the server
 * does the same checks again and rejects with 400 if anything slips
 * through, so nothing gets persisted in an invalid state.
 */
async function saveCircuitBreakerSettings(): Promise<boolean> {
  const ratePct = cbFailureRatePercent.value
  if (ratePct <= 0 || ratePct > 100) {
    notify.error('Failure rate must be between 1 and 100%')
    return false
  }
  if (cbMinCalls.value < 1) {
    notify.error('Minimum number of calls must be at least 1')
    return false
  }
  if (cbWindowSeconds.value < 1) {
    notify.error('Sliding window must be at least 1 second')
    return false
  }
  if (cbInitialBlockSeconds.value < 1
      || cbMaxBlockSeconds.value < cbInitialBlockSeconds.value) {
    notify.error('Initial block must be >= 1s and <= max block duration')
    return false
  }
  saving.value = 'circuit-breaker'
  try {
    await updateCircuitBreakerSettings({
      circuit_breaker_failure_rate_threshold: (ratePct / 100).toFixed(3),
      circuit_breaker_minimum_number_of_calls: String(cbMinCalls.value),
      circuit_breaker_sliding_window_seconds: String(cbWindowSeconds.value),
      circuit_breaker_initial_block_seconds: String(cbInitialBlockSeconds.value),
      circuit_breaker_max_block_seconds: String(cbMaxBlockSeconds.value),
    })
    notify.success('Circuit breaker settings saved')
    return true
  } catch (err) {
    notify.error('Failed to save circuit breaker settings', apiErrorMessage(err, 'Request failed'))
    return false
  } finally {
    saving.value = null
  }
}

/**
 * Save upstream HTTP circuit breaker settings (outbound per-endpoint
 * breaker — NOT the group-member breaker above). Same convention:
 * rate is edited as a percent and persisted as a 0-1 fraction string;
 * the server re-validates and rejects with 400 if anything slips
 * through, so nothing gets persisted in an invalid state.
 */
async function saveUpstreamBreakerSettings(): Promise<boolean> {
  const ratePct = ubRatePct.value
  if (ratePct <= 0 || ratePct > 100) {
    notify.error('Failure rate must be between 1 and 100%')
    return false
  }
  if (ubMinCalls.value < 1) {
    notify.error('Minimum calls in window must be at least 1')
    return false
  }
  if (ubWindowSeconds.value < 1) {
    notify.error('Sliding window must be at least 1 second')
    return false
  }
  if (ubSeedBackoffSeconds.value < 1
      || ubMaxBackoffSeconds.value < ubSeedBackoffSeconds.value) {
    notify.error('Initial backoff must be >= 1s and <= max backoff duration')
    return false
  }
  saving.value = 'upstream-breaker'
  try {
    await updateUpstreamBreakerSettings({
      upstream_breaker_failure_rate_threshold: (ratePct / 100).toFixed(3),
      upstream_breaker_minimum_calls: String(ubMinCalls.value),
      upstream_breaker_window_seconds: String(ubWindowSeconds.value),
      upstream_breaker_seed_backoff_seconds: String(ubSeedBackoffSeconds.value),
      upstream_breaker_max_backoff_seconds: String(ubMaxBackoffSeconds.value),
    })
    notify.success('Upstream HTTP breaker settings saved')
    return true
  } catch (err) {
    notify.error('Failed to save upstream HTTP breaker settings', apiErrorMessage(err, 'Request failed'))
    return false
  } finally {
    saving.value = null
  }
}

/** Ages the server accepts for the docker tag refresh (`DockerTagRefreshSettingsLoader`). */
const DOCKER_TAG_REFRESH = { label: 'Re-check a cached tag after (seconds)', min: 0, max: 31_536_000 }

/**
 * What keeps the Docker Proxy Tags card from being saved, or null. Shown in
 * the card while editing and checked again by the save; the server
 * validates the same range and answers 400.
 */
const dockerProxyProblem = computed<string | null>(() => {
  const range = DOCKER_TAG_REFRESH
  const seconds: number | null = dockerTagRefreshSeconds.value
  if (seconds === null || !Number.isInteger(seconds) || seconds < range.min || seconds > range.max) {
    return `${range.label} must be a whole number from ${range.min} to ${range.max}`
  }
  return null
})

/**
 * Save the docker tag refresh age. Applies to the next docker request of the
 * node that serves the save, without a restart.
 */
async function saveDockerSettings(): Promise<boolean> {
  const problem = dockerProxyProblem.value
  if (problem) {
    notify.error(problem)
    return false
  }
  saving.value = 'docker-proxy'
  try {
    await updateDockerSettings({ tag_refresh_seconds: dockerTagRefreshSeconds.value as number })
    notify.success('Docker proxy tag settings saved')
    return true
  } catch (err) {
    notify.error('Failed to save docker proxy tag settings', apiErrorMessage(err, 'Request failed'))
    return false
  } finally {
    saving.value = null
  }
}

/** The patterns of the card as a list: one per line, trimmed, blank lines dropped. */
function metadataPatternList(): string[] {
  return fileProxyMetadataPaths.value.split('\n').map(l => l.trim()).filter(Boolean)
}

/** A positive-looking ISO-8601 duration such as PT2H or P1D; the server decides about zero. */
const ISO_DURATION = /^P(?=\d|T\d)(\d+D)?(T(?=\d)(\d+H)?(\d+M)?(\d+(\.\d+)?S)?)?$/

/**
 * What keeps the File proxy metadata card from being saved, or null. Shown in
 * the card while editing and checked again by the save; the server validates
 * the same and answers 400.
 */
const fileProxyMetadataProblem = computed<string | null>(() => {
  if (!ISO_DURATION.test(fileProxyMetadataMaxAge.value.trim())) {
    return 'Refresh a stored copy older than must be an ISO-8601 duration such as PT2H or P1D'
  }
  for (const glob of metadataPatternList()) {
    const open = (glob.match(/[[{]/g) ?? []).length
    const close = (glob.match(/[\]}]/g) ?? []).length
    if (open !== close) return `Pattern ${glob} has an unclosed [ or {`
  }
  return null
})

/**
 * Save the metadata patterns and period. Applies to the next request of the
 * node that serves the save without a restart; other nodes read the change
 * within 30 seconds.
 */
async function saveFileProxyMetadataSettings(): Promise<boolean> {
  const problem = fileProxyMetadataProblem.value
  if (problem) {
    notify.error(problem)
    return false
  }
  saving.value = 'file-proxy-metadata'
  try {
    await updateFileProxyMetadataSettings({
      file_proxy_metadata_paths: metadataPatternList(),
      file_proxy_metadata_max_age: fileProxyMetadataMaxAge.value.trim(),
    })
    notify.success('File proxy metadata settings saved')
    return true
  } catch (err) {
    notify.error('Failed to save file proxy metadata settings', apiErrorMessage(err, 'Request failed'))
    return false
  } finally {
    saving.value = null
  }
}

async function saveRequestLimitsSettings(): Promise<boolean> {
  if (!Number.isFinite(maxRequestBodyMiB.value) || maxRequestBodyMiB.value < 1) {
    notify.error('Request body cap must be at least 1 MiB')
    return false
  }
  const roots = fsStorageRoots.value.split(':').map(r => r.trim()).filter(Boolean)
  if (roots.length === 0 || roots.some(r => !r.startsWith('/'))) {
    notify.error('Filesystem storage roots must be one or more absolute directories')
    return false
  }
  saving.value = 'request-limits'
  try {
    await updateRequestLimitsSettings({
      max_request_body_bytes: String(Math.round(maxRequestBodyMiB.value) * MIB),
      fs_storage_roots: roots.join(':'),
    })
    notify.success('Request & storage limits saved')
    return true
  } catch (err) {
    notify.error('Failed to save request & storage limits', apiErrorMessage(err, 'Request failed'))
    return false
  } finally {
    saving.value = null
  }
}

function normaliseHosts(raw: string): string {
  return raw.split(',').map(h => h.trim()).filter(Boolean).join(',')
}

async function saveEgressSettings(): Promise<boolean> {
  saving.value = 'egress'
  try {
    await updateEgressSettings({
      egress_block_private: String(egressBlockPrivate.value),
      egress_allow_hosts: normaliseHosts(egressAllowHosts.value),
      upstream_credential_allow_hosts: normaliseHosts(upstreamCredentialAllowHosts.value),
    })
    notify.success('Outbound egress policy saved')
    return true
  } catch (err) {
    notify.error('Failed to save outbound egress policy', apiErrorMessage(err, 'Request failed'))
    return false
  } finally {
    saving.value = null
  }
}

/**
 * Ranges the server accepts for the failed-logins numbers
 * (`FailedLoginsConfig`), with the label of each field for the message.
 * The number fields of the card carry the same labels and bounds.
 */
const FAILED_LOGINS_RANGES = {
  delayFromFailure: { label: 'Delay logins from failed login number', min: 0, max: 100 },
  firstDelaySeconds: { label: 'First delay (seconds)', min: 1, max: 60 },
  maxDelaySeconds: { label: 'Longest delay (seconds)', min: 1, max: 3600 },
  lockAfter: { label: 'Lock after failed logins', min: 0, max: 100 },
  unlockAfterMinutes: { label: 'Unlock automatically after (minutes)', min: 0, max: 1440 },
  forgetAfterMinutes: { label: 'Forget failures after (minutes)', min: 0, max: 43200 },
  fullLockAddresses: { label: 'After failures from this many addresses', min: 2, max: 100 },
  secondFactorLimit: { label: 'Pause after unconfirmed sign-ins', min: 0, max: 100 },
  secondFactorPauseMinutes: { label: 'Pause (minutes)', min: 1, max: 1440 },
}

/**
 * What keeps the failed-logins card from being saved, or null. Shown in
 * the card while editing and checked again by the save; the server
 * validates the same rules and answers 400.
 */
const failedLoginsProblem = computed<string | null>(() => {
  const values: Array<[keyof typeof FAILED_LOGINS_RANGES, number | null]> = [
    ['delayFromFailure', failedLoginsDelayFromFailure.value],
    ['firstDelaySeconds', failedLoginsFirstDelaySeconds.value],
    ['maxDelaySeconds', failedLoginsMaxDelaySeconds.value],
    ['lockAfter', failedLoginsLockAfter.value],
    ['unlockAfterMinutes', failedLoginsUnlockAfterMinutes.value],
    ['forgetAfterMinutes', failedLoginsForgetAfterMinutes.value],
    ['fullLockAddresses', failedLoginsFullLockAddresses.value],
    ['secondFactorLimit', failedLoginsSecondFactorLimit.value],
    ['secondFactorPauseMinutes', failedLoginsSecondFactorPauseMinutes.value],
  ]
  for (const [key, value] of values) {
    const range = FAILED_LOGINS_RANGES[key]
    // An emptied number field holds null.
    if (value === null || !Number.isInteger(value) || value < range.min || value > range.max) {
      return `${range.label} must be a whole number from ${range.min} to ${range.max}`
    }
  }
  if (failedLoginsMaxDelaySeconds.value < failedLoginsFirstDelaySeconds.value) {
    return 'Longest delay must not be below the first delay'
  }
  return null
})

/**
 * Save the failed-logins policy: the login delay and the account lock of
 * a wrong password, and the pause of an unconfirmed second factor.
 * Applies to the next login on every node.
 */
async function saveFailedLoginsSettings(): Promise<boolean> {
  const problem = failedLoginsProblem.value
  if (problem) {
    notify.error(problem)
    return false
  }
  saving.value = 'failed-logins'
  try {
    await updateFailedLoginsSettings({
      failed_logins_delay_from_failure: String(failedLoginsDelayFromFailure.value),
      failed_logins_first_delay_seconds: String(failedLoginsFirstDelaySeconds.value),
      failed_logins_max_delay_seconds: String(failedLoginsMaxDelaySeconds.value),
      failed_logins_lock_after: String(failedLoginsLockAfter.value),
      failed_logins_unlock_after_minutes: String(failedLoginsUnlockAfterMinutes.value),
      failed_logins_forget_after_minutes: String(failedLoginsForgetAfterMinutes.value),
      failed_logins_count_rejected_keys: String(failedLoginsCountRejectedKeys.value),
      failed_logins_lock_all_credentials: String(failedLoginsLockAllCredentials.value),
      failed_logins_full_lock_enabled: String(failedLoginsFullLockEnabled.value),
      failed_logins_full_lock_addresses: String(failedLoginsFullLockAddresses.value),
      failed_logins_second_factor_limit: String(failedLoginsSecondFactorLimit.value),
      failed_logins_second_factor_pause_minutes: String(failedLoginsSecondFactorPauseMinutes.value),
    })
    notify.success('Failed logins settings saved')
    return true
  } catch (err) {
    notify.error('Failed to save failed logins settings', apiErrorMessage(err, 'Request failed'))
    return false
  } finally {
    saving.value = null
  }
}

/** Days the server accepts for the retention of the sign-in report (`SignInReportConfig`). */
const SIGN_IN_REPORT_RETENTION = { label: 'Keep lines for (days)', min: 1, max: 3650 }

/**
 * What keeps the sign-in report card from being saved, or null. Shown in
 * the card while editing and checked again by the save; the server
 * validates the same range and answers 400.
 */
const signInReportProblem = computed<string | null>(() => {
  const range = SIGN_IN_REPORT_RETENTION
  // An emptied number field holds null.
  const days: number | null = signInReportRetentionDays.value
  if (days === null || !Number.isInteger(days) || days < range.min || days > range.max) {
    return `${range.label} must be a whole number from ${range.min} to ${range.max}`
  }
  return null
})

/**
 * Save the sign-in report settings. Applies on every node without a
 * restart. Only the keys that differ from the loaded values are sent: the
 * endpoint takes any subset, and a key that was not touched here keeps
 * what another administrator may have set meanwhile.
 */
async function saveSignInReportSettings(): Promise<boolean> {
  const problem = signInReportProblem.value
  if (problem) {
    notify.error(problem)
    return false
  }
  const saved = baseline.value
  const changed: Partial<SignInReportSettings> = {}
  if (!saved || saved.signInReportEnabled !== signInReportEnabled.value) {
    changed.sign_in_report_enabled = String(signInReportEnabled.value)
  }
  if (!saved || saved.signInReportRetentionDays !== signInReportRetentionDays.value) {
    changed.sign_in_report_retention_days = String(signInReportRetentionDays.value)
  }
  saving.value = 'sign-in-report'
  try {
    await updateSignInReportSettings(changed)
    notify.success('Sign-in report settings saved')
    return true
  } catch (err) {
    notify.error('Failed to save sign-in report settings', apiErrorMessage(err, 'Request failed'))
    return false
  } finally {
    saving.value = null
  }
}

/**
 * Client-side sanity check mirroring (not replacing) the server-side
 * validation in `ClientBaseUrlSettings`'s compact constructor: must parse as
 * an absolute URL with an `http`/`https` scheme and a host. Purely for an
 * inline hint before save — the server is the source of truth and rejects
 * an invalid value with 400 regardless of what this returns.
 */
function isValidHttpUrl(value: string): boolean {
  try {
    const parsed = new URL(value.trim())
    return (parsed.protocol === 'http:' || parsed.protocol === 'https:') && !!parsed.host
  } catch {
    return false
  }
}

/**
 * Save the client-facing base URL derivation settings (canonical override,
 * forwarded-header trust, host allowlist). All apply on the very next
 * request — every `ClientBaseUrl` reads through the DB-backed loader on
 * each construction, no restart required. An invalid `clientBaseUrl` (not
 * an absolute http/https URL) is rejected by the server with 400 before
 * anything is written.
 */
async function saveClientBaseUrlSettings(): Promise<boolean> {
  saving.value = 'client-base-url'
  try {
    const allowlist = clientBaseHostAllowlist.value
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean)
      .join(',')
    const canonical = clientBaseUrl.value.trim()
    await updateClientBaseUrlSettings({
      trust_forwarded_headers: String(trustForwardedHeaders.value),
      client_base_host_allowlist: allowlist,
      client_base_url: canonical,
      client_base_scheme: clientBaseScheme.value,
    })
    clientBaseHostAllowlist.value = allowlist
    clientBaseUrl.value = canonical
    notify.success('Client-facing base URL settings saved')
    return true
  } catch (err) {
    notify.error('Failed to save client-facing base URL settings', apiErrorMessage(err, 'Request failed'))
    return false
  } finally {
    saving.value = null
  }
}

function saveHttpClient(): Promise<boolean> {
  return saveSection('http_client', {
    proxy_timeout: httpProxyTimeout.value,
    connection_timeout: httpConnTimeout.value,
    idle_timeout: httpIdleTimeout.value,
    follow_redirects: httpFollowRedirects.value,
    connection_acquire_timeout: httpAcquireTimeout.value,
    max_connections_per_destination: httpMaxConns.value,
    max_requests_queued_per_destination: httpMaxQueued.value,
  })
}

function saveHttpServer(): Promise<boolean> {
  return saveSection('http_server', {
    request_timeout: httpServerTimeout.value,
  })
}

async function saveCooldown(): Promise<boolean> {
  saving.value = 'cooldown'
  try {
    const payload: CooldownConfig = {
      enabled: cooldownEnabled.value,
      minimum_allowed_age: cooldownAge.value,
      history_retention_days: cooldownHistoryRetentionDays.value,
      cleanup_batch_limit: cooldownCleanupBatchLimit.value,
      repo_types: {},
    }
    if (cooldownConfig.value?.repo_types) {
      payload.repo_types = { ...cooldownConfig.value.repo_types }
    }
    const snapAge = cooldownSnapshotAge.value.trim()
    const snapEnabled = cooldownSnapshotEnabled.value
    if (snapEnabled !== null || snapAge.length > 0) {
      payload.snapshots = {}
      if (snapEnabled !== null) payload.snapshots.enabled = snapEnabled
      if (snapAge.length > 0) payload.snapshots.minimum_allowed_age = snapAge
    } else {
      // Send empty {} so the backend resets any prior override to inherit.
      payload.snapshots = {}
    }
    if (cooldownConfig.value?.repo_name_snapshots) {
      payload.repo_name_snapshots = { ...cooldownConfig.value.repo_name_snapshots }
    }
    await updateCooldownConfig(payload)
    cooldownConfig.value = payload
    notify.success('Cooldown settings saved (hot reloaded)')
    return true
  } catch (err) {
    notify.error('Failed to save cooldown settings', apiErrorMessage(err, 'Request failed'))
    return false
  } finally {
    saving.value = null
  }
}

function ensureCooldownConfig(): CooldownConfig {
  if (!cooldownConfig.value) {
    cooldownConfig.value = {
      enabled: cooldownEnabled.value,
      minimum_allowed_age: cooldownAge.value,
      repo_types: {},
    }
  }
  return cooldownConfig.value
}

function toggleRepoType(name: string) {
  const cfg = ensureCooldownConfig()
  const existing = cfg.repo_types ?? {}
  const current = existing[name]
  if (!current) return
  cooldownConfig.value = {
    ...cfg,
    repo_types: { ...existing, [name]: { ...current, enabled: !current.enabled } },
  }
}

function updateRepoTypeAge(name: string, age: string) {
  const cfg = ensureCooldownConfig()
  const existing = cfg.repo_types ?? {}
  const current = existing[name]
  if (!current) return
  cooldownConfig.value = {
    ...cfg,
    repo_types: { ...existing, [name]: { ...current, minimum_allowed_age: age } },
  }
}

function removeRepoType(name: string) {
  if (!cooldownConfig.value?.repo_types) return
  const copy = { ...cooldownConfig.value.repo_types }
  delete copy[name]
  cooldownConfig.value = { ...cooldownConfig.value, repo_types: copy }
}

function addRepoType() {
  const name = newRepoType.value.trim().toLowerCase()
  if (!name) return
  const cfg = ensureCooldownConfig()
  const existing = cfg.repo_types ?? {}
  cooldownConfig.value = {
    ...cfg,
    repo_types: {
      ...existing,
      [name]: { enabled: true, minimum_allowed_age: cooldownAge.value },
    },
  }
  newRepoType.value = ''
}

async function saveExternalLinks(): Promise<boolean> {
  try {
    await updateSettingsSection('ui', { grafana_url: grafanaUrl.value, registry_url: registryUrl.value })
    config.grafanaUrl = grafanaUrl.value
    config.registryUrl = registryUrl.value
    notify.success('External links updated')
    return true
  } catch (err) {
    notify.error('Failed to save external links', apiErrorMessage(err, 'Request failed'))
    return false
  }
}

// ─────────────────────────────────────────────────────────────────────
// Unified save infrastructure: one Save Changes bar at the bottom
// drives every editable section. Each section snapshots its
// "last-saved" values in {@link baseline} on load + after a successful
// save; the section's dirty bit compares the live ref against that
// baseline. The sticky bar reads {@link dirtySections} so the admin
// sees the changed-section count + restart-required pills before
// committing.
// ─────────────────────────────────────────────────────────────────────

/**
 * Every editable field tracked by the save bar, keyed by its baseline
 * name. snapshot(), discardAll() and the per-section dirty bits all
 * iterate this one map, so a field added here is snapshotted, reverted
 * and dirty-tracked together — a card cannot be left out of Discard.
 */
const TRACKED = {
  prefixes,
  jwtExpires,
  jwtExpirySeconds,
  authAccessTtl,
  authRefreshTtl,
  authApiMaxTtl,
  authAllowPermanent,
  cbFailureRatePercent,
  cbMinCalls,
  cbWindowSeconds,
  cbInitialBlockSeconds,
  cbMaxBlockSeconds,
  ubRatePct,
  ubMinCalls,
  ubWindowSeconds,
  ubSeedBackoffSeconds,
  ubMaxBackoffSeconds,
  dockerTagRefreshSeconds,
  fileProxyMetadataPaths,
  fileProxyMetadataMaxAge,
  trustForwardedHeaders,
  clientBaseHostAllowlist,
  clientBaseUrl,
  clientBaseScheme,
  maxRequestBodyMiB,
  fsStorageRoots,
  egressBlockPrivate,
  egressAllowHosts,
  upstreamCredentialAllowHosts,
  failedLoginsDelayFromFailure,
  failedLoginsFirstDelaySeconds,
  failedLoginsMaxDelaySeconds,
  failedLoginsLockAfter,
  failedLoginsUnlockAfterMinutes,
  failedLoginsForgetAfterMinutes,
  failedLoginsCountRejectedKeys,
  failedLoginsLockAllCredentials,
  failedLoginsFullLockEnabled,
  failedLoginsFullLockAddresses,
  failedLoginsSecondFactorLimit,
  failedLoginsSecondFactorPauseMinutes,
  signInReportEnabled,
  signInReportRetentionDays,
  cooldownEnabled,
  cooldownAge,
  cooldownHistoryRetentionDays,
  cooldownCleanupBatchLimit,
  cooldownSnapshotEnabled,
  cooldownSnapshotAge,
  httpProxyTimeout,
  httpConnTimeout,
  httpIdleTimeout,
  httpFollowRedirects,
  httpAcquireTimeout,
  httpMaxConns,
  httpMaxQueued,
  httpServerTimeout,
  grafanaUrl,
  registryUrl,
}

type TrackedKey = keyof typeof TRACKED

/**
 * The Cooldown repo_types override map is tracked as JSON so any edit
 * to its rows (add/remove/toggle/age) flips the dirty bit without
 * per-field watchers.
 */
const REPO_TYPES_KEY = 'cooldownRepoTypesJson'

type Baseline = { [K in TrackedKey]: (typeof TRACKED)[K]['value'] } & {
  [REPO_TYPES_KEY]: string
}
type BaselineKey = keyof Baseline

/** Baseline fields owned by each section (bulkhead has its own tracking). */
const SECTION_FIELDS: Record<Exclude<SectionId, 'bulkhead'>, BaselineKey[]> = {
  prefixes: ['prefixes'],
  jwt: ['jwtExpires', 'jwtExpirySeconds'],
  auth: ['authAccessTtl', 'authRefreshTtl', 'authApiMaxTtl', 'authAllowPermanent'],
  circuit_breaker: [
    'cbFailureRatePercent', 'cbMinCalls', 'cbWindowSeconds',
    'cbInitialBlockSeconds', 'cbMaxBlockSeconds',
  ],
  upstream_breaker: [
    'ubRatePct', 'ubMinCalls', 'ubWindowSeconds',
    'ubSeedBackoffSeconds', 'ubMaxBackoffSeconds',
  ],
  docker_proxy: ['dockerTagRefreshSeconds'],
  file_proxy_metadata: ['fileProxyMetadataPaths', 'fileProxyMetadataMaxAge'],
  client_base_url: [
    'trustForwardedHeaders', 'clientBaseHostAllowlist', 'clientBaseUrl', 'clientBaseScheme',
  ],
  request_limits: ['maxRequestBodyMiB', 'fsStorageRoots'],
  egress: ['egressBlockPrivate', 'egressAllowHosts', 'upstreamCredentialAllowHosts'],
  failed_logins: [
    'failedLoginsDelayFromFailure', 'failedLoginsFirstDelaySeconds',
    'failedLoginsMaxDelaySeconds', 'failedLoginsLockAfter',
    'failedLoginsUnlockAfterMinutes', 'failedLoginsForgetAfterMinutes',
    'failedLoginsCountRejectedKeys', 'failedLoginsLockAllCredentials',
    'failedLoginsFullLockEnabled', 'failedLoginsFullLockAddresses',
    'failedLoginsSecondFactorLimit', 'failedLoginsSecondFactorPauseMinutes',
  ],
  sign_in_report: ['signInReportEnabled', 'signInReportRetentionDays'],
  cooldown: [
    'cooldownEnabled', 'cooldownAge', 'cooldownHistoryRetentionDays',
    'cooldownCleanupBatchLimit', 'cooldownSnapshotEnabled', 'cooldownSnapshotAge',
    REPO_TYPES_KEY,
  ],
  http_client: [
    'httpProxyTimeout', 'httpConnTimeout', 'httpIdleTimeout', 'httpFollowRedirects',
    'httpAcquireTimeout', 'httpMaxConns', 'httpMaxQueued',
  ],
  http_server: ['httpServerTimeout'],
  external_links: ['grafanaUrl', 'registryUrl'],
}

const baseline = ref<Baseline | null>(null)

function snapshot(): Baseline {
  const out: Record<string, unknown> = {}
  for (const key of Object.keys(TRACKED) as TrackedKey[]) {
    out[key] = TRACKED[key].value
  }
  out[REPO_TYPES_KEY] = JSON.stringify(cooldownConfig.value?.repo_types ?? {})
  return out as Baseline
}

function sectionDirty(id: Exclude<SectionId, 'bulkhead'>) {
  return computed(() => {
    const b = baseline.value
    if (!b) return false
    const live = snapshot()
    return SECTION_FIELDS[id].some(key => b[key] !== live[key])
  })
}

const isDirtyPrefixes = sectionDirty('prefixes')
const isDirtyJwt = sectionDirty('jwt')
const isDirtyAuth = sectionDirty('auth')
const isDirtyCircuitBreaker = sectionDirty('circuit_breaker')
const isDirtyUpstreamBreaker = sectionDirty('upstream_breaker')
const isDirtyDockerProxy = sectionDirty('docker_proxy')
const isDirtyFileProxyMetadata = sectionDirty('file_proxy_metadata')
const isDirtyClientBaseUrl = sectionDirty('client_base_url')
const isDirtyRequestLimits = sectionDirty('request_limits')
const isDirtyEgress = sectionDirty('egress')
const isDirtyFailedLogins = sectionDirty('failed_logins')
const isDirtySignInReport = sectionDirty('sign_in_report')
const isDirtyCooldown = sectionDirty('cooldown')
const isDirtyHttpClient = sectionDirty('http_client')
const isDirtyHttpServer = sectionDirty('http_server')
const isDirtyExternalLinks = sectionDirty('external_links')

/**
 * Bulkhead dirty bit comes from the existing {@code useRuntimeSettings}
 * composable's per-key tracking. We treat the whole bulkhead block as
 * one section in the summary so the dirty list stays readable.
 */
const isDirtyBulkhead = computed(() => Boolean(runtime.anyDirty?.value))

const DIRTY_PER_SECTION: Record<SectionId, { value: boolean }> = {
  prefixes: isDirtyPrefixes,
  jwt: isDirtyJwt,
  auth: isDirtyAuth,
  circuit_breaker: isDirtyCircuitBreaker,
  upstream_breaker: isDirtyUpstreamBreaker,
  docker_proxy: isDirtyDockerProxy,
  file_proxy_metadata: isDirtyFileProxyMetadata,
  client_base_url: isDirtyClientBaseUrl,
  request_limits: isDirtyRequestLimits,
  egress: isDirtyEgress,
  failed_logins: isDirtyFailedLogins,
  sign_in_report: isDirtySignInReport,
  cooldown: isDirtyCooldown,
  http_client: isDirtyHttpClient,
  bulkhead: isDirtyBulkhead,
  http_server: isDirtyHttpServer,
  external_links: isDirtyExternalLinks,
}

const dirtySections = computed<SectionId[]>(() =>
  (Object.keys(DIRTY_PER_SECTION) as SectionId[])
    .filter(id => DIRTY_PER_SECTION[id].value))

const dirtyCount = computed(() => dirtySections.value.length)

/**
 * Per-section save dispatch. Reuses the existing per-section save
 * functions so behaviour matches what the old individual Save buttons
 * did — only the trigger is unified. Resolves to whether the section
 * was actually persisted (false on client validation or server error).
 */
function saveSectionById(id: SectionId): Promise<boolean> {
  switch (id) {
    case 'prefixes': return savePrefixes()
    case 'jwt': return saveJwt()
    case 'auth': return saveAuthSettings()
    case 'circuit_breaker': return saveCircuitBreakerSettings()
    case 'upstream_breaker': return saveUpstreamBreakerSettings()
    case 'docker_proxy': return saveDockerSettings()
    case 'file_proxy_metadata': return saveFileProxyMetadataSettings()
    case 'client_base_url': return saveClientBaseUrlSettings()
    case 'request_limits': return saveRequestLimitsSettings()
    case 'egress': return saveEgressSettings()
    case 'failed_logins': return saveFailedLoginsSettings()
    case 'sign_in_report': return saveSignInReportSettings()
    case 'cooldown': return saveCooldown()
    case 'http_client': return saveHttpClient()
    case 'bulkhead': return runtime.saveAllDirty()
    case 'http_server': return saveHttpServer()
    case 'external_links': return saveExternalLinks()
  }
}

/**
 * Advance the baseline for one saved section only, so a section that
 * failed keeps its edits and stays dirty.
 */
function commitSection(id: SectionId, live: Baseline) {
  if (id === 'bulkhead' || !baseline.value) return
  const next: Record<string, unknown> = { ...baseline.value }
  for (const key of SECTION_FIELDS[id]) {
    next[key] = live[key]
  }
  baseline.value = next as Baseline
}

const savingAll = ref(false)

/**
 * Submit every dirty section in parallel, advance the baseline for the
 * sections that saved, and emit one consolidated toast. A section the
 * server (or client validation) rejected keeps its edits and stays
 * dirty; its own error toast carries the server's message. Hot-reload
 * sections take effect immediately; restart-required ones are flagged
 * with their reason from {@link SECTION_META}.
 */
async function saveAll() {
  const ids = dirtySections.value.slice()
  if (ids.length === 0) return
  savingAll.value = true
  try {
    const results = await Promise.all(
      ids.map(async id => ({ id, ok: await saveSectionById(id).catch(() => false) })),
    )
    const live = snapshot()
    const saved = results.filter(r => r.ok).map(r => r.id)
    const failed = results.filter(r => !r.ok).map(r => r.id)
    for (const id of saved) commitSection(id, live)
    if (failed.length > 0) {
      notify.error(
        `${failed.length} of ${ids.length} section${ids.length === 1 ? '' : 's'} not saved`,
        failed.map(id => SECTION_META[id].label).join(' • '),
      )
    }
    const restartRequired = saved.filter(id => !SECTION_META[id].hotReload)
    if (restartRequired.length > 0) {
      notify.warn(
        'Some changes need a restart',
        restartRequired
          .map(id => `${SECTION_META[id].label}: ${SECTION_META[id].restartReason ?? 'requires restart'}`)
          .join(' • '),
      )
    } else if (failed.length === 0) {
      notify.success(
        `Saved ${ids.length} section${ids.length === 1 ? '' : 's'}`,
        'All changes took effect immediately (hot reload).',
      )
    }
  } finally {
    savingAll.value = false
  }
}

function discardAll() {
  if (!baseline.value) return
  const b = baseline.value
  for (const key of Object.keys(TRACKED) as TrackedKey[]) {
    (TRACKED[key] as { value: unknown }).value = b[key]
  }
  if (cooldownConfig.value) {
    cooldownConfig.value = {
      ...cooldownConfig.value,
      repo_types: JSON.parse(b[REPO_TYPES_KEY]),
    }
  }
  // Bulkhead reset uses its own discard path: revert each per-key
  // edit back to the loaded row value so the composable's anyDirty
  // flag clears.
  for (const key of Object.keys(runtime.rows) as RuntimeSettingKey[]) {
    runtime.edited[key] = runtime.rows[key].value
  }
}

/**
 * Functional component used inside every Card title row. Renders the
 * section's display label plus (when dirty) a pill telling the admin
 * whether the unified save will hot-reload the change or only persist
 * it. Co-located in this script so it can read the SECTION_META map
 * directly without prop-drilling.
 */
const SectionHeader = (props: { id: SectionId; dirty: boolean }) => {
  const meta = SECTION_META[props.id]
  const children: Array<ReturnType<typeof h> | string> = [meta.label]
  if (props.dirty) {
    children.push(
      h(
        'span',
        {
          class: meta.hotReload
            ? 'ml-2 inline-flex items-center gap-1 px-2 py-0.5 rounded-full text-[0.7rem] font-semibold bg-blue-100 text-blue-800 dark:bg-blue-900/40 dark:text-blue-200'
            : 'ml-2 inline-flex items-center gap-1 px-2 py-0.5 rounded-full text-[0.7rem] font-semibold bg-amber-100 text-amber-800 dark:bg-amber-900/40 dark:text-amber-200',
          title: meta.restartReason ?? 'Applies immediately on save',
          'data-testid': `section-pill-${props.id}`,
        },
        [
          h('i', { class: meta.hotReload ? 'pi pi-bolt' : 'pi pi-refresh' }),
          meta.hotReload ? 'Hot reload' : 'Restart required',
        ],
      ),
    )
  }
  return h('span', { class: 'inline-flex items-center' }, children)
}

</script>

<template>
  <AppLayout>
    <div class="max-w-5xl space-y-6">
      <h1 class="text-2xl font-bold text-gray-900 dark:text-white">System Settings</h1>

      <!-- Server Info -->
      <Card v-if="settings" class="shadow-sm">
        <template #title>Server Info</template>
        <template #content>
          <div class="grid grid-cols-2 gap-4 text-sm">
            <div><span class="text-gray-500">Port:</span> {{ settings.port }}</div>
            <div><span class="text-gray-500">Version:</span> {{ settings.version?.includes('${') ? 'unknown' : settings.version }} <span class="text-gray-400">(UI {{ uiVersion }})</span></div>
            <div>
              <span class="text-gray-500">Database:</span>
              <Tag
                :value="settings.database?.configured ? 'Connected' : 'Not configured'"
                :severity="settings.database?.configured ? 'success' : 'warn'"
                class="ml-2"
              />
            </div>
            <div>
              <span class="text-gray-500">Valkey Cache:</span>
              <Tag
                :value="settings.caches?.valkey_configured ? 'Connected' : 'Not configured'"
                :severity="settings.caches?.valkey_configured ? 'success' : 'warn'"
                class="ml-2"
              />
            </div>
          </div>
        </template>
      </Card>

      <!-- Prefixes -->
      <Card class="shadow-sm">
        <template #title>
          <SectionHeader id="prefixes" :dirty="isDirtyPrefixes" />
        </template>
        <template #content>
          <p class="text-sm text-gray-500 mb-3">
            Comma-separated list of path prefixes for repository routing
          </p>
          <InputText v-model="prefixes" class="w-full" placeholder="e.g. maven, docker, npm" />
        </template>
      </Card>

      <!-- JWT -->
      <Card class="shadow-sm">
        <template #title>
          <SectionHeader id="jwt" :dirty="isDirtyJwt" />
        </template>
        <template #content>
          <div class="space-y-4">
            <div class="flex items-center gap-3">
              <InputSwitch v-model="jwtExpires" />
              <span class="text-sm">Tokens expire</span>
            </div>
            <div v-if="jwtExpires" class="flex items-center gap-3">
              <label class="text-sm text-gray-500 w-40">Expiry (seconds)</label>
              <InputNumber v-model="jwtExpirySeconds" :min="60" :max="2592000" class="flex-1" />
              <Tag :value="jwtExpiryHours" severity="info" />
            </div>
          </div>
        </template>
      </Card>

      <!-- Authentication Policy -->
      <Card class="shadow-sm">
        <template #title>
          <SectionHeader id="auth" :dirty="isDirtyAuth" />
        </template>
        <template #content>
          <div class="space-y-4">
            <div class="grid grid-cols-2 gap-4">
              <div>
                <label class="text-sm text-gray-500 block mb-1">Access Token TTL (seconds)</label>
                <InputNumber v-model="authAccessTtl" :min="60" :max="86400" class="w-full" />
                <span class="text-xs text-gray-400">Default: 3600 (1 hour)</span>
              </div>
              <div>
                <label class="text-sm text-gray-500 block mb-1">Refresh Token TTL (seconds)</label>
                <InputNumber v-model="authRefreshTtl" :min="3600" :max="2592000" class="w-full" />
                <span class="text-xs text-gray-400">Default: 604800 (7 days)</span>
              </div>
              <div>
                <label class="text-sm text-gray-500 block mb-1">API Token Max TTL (seconds)</label>
                <InputNumber v-model="authApiMaxTtl" :min="86400" :max="31536000" class="w-full" />
                <span class="text-xs text-gray-400">Default: 7776000 (90 days)</span>
              </div>
            </div>
            <div class="flex items-center gap-3">
              <InputSwitch v-model="authAllowPermanent" />
              <span class="text-sm">Allow permanent API tokens (no expiry)</span>
            </div>
          </div>
        </template>
      </Card>

      <!-- Group Member Circuit Breaker (rate-over-sliding-window) -->
      <Card class="shadow-sm">
        <template #title>
          <SectionHeader id="circuit_breaker" :dirty="isDirtyCircuitBreaker" />
        </template>
        <template #subtitle>
          Rate-over-sliding-window breaker that blocks a member repository
          during group resolution after sustained failures. Opens when
          the failure rate inside the window exceeds the threshold AND the window
          has seen at least the minimum number of calls — the volume gate
          protects against cold-start false positives. Distinct from the
          Upstream HTTP Circuit Breaker below, which gates outbound HTTP
          calls per upstream endpoint (scheme://host:port).
        </template>
        <template #content>
          <div class="space-y-4">
            <div class="grid grid-cols-2 gap-4">
              <div>
                <label class="text-sm text-gray-500 block mb-1">Failure Rate Threshold (%)</label>
                <InputNumber v-model="cbFailureRatePercent" :min="1" :max="100" suffix="%" class="w-full" />
                <span class="text-xs text-gray-400">
                  Default: 50%. Breaker opens when failure rate ≥ this value across the window.
                </span>
              </div>
              <div>
                <label class="text-sm text-gray-500 block mb-1">Minimum Number of Calls</label>
                <InputNumber v-model="cbMinCalls" :min="1" :max="10000" class="w-full" />
                <span class="text-xs text-gray-400">
                  Default: 20. No trip until the window has seen this many outcomes (rate + volume gate).
                </span>
              </div>
              <div>
                <label class="text-sm text-gray-500 block mb-1">Sliding Window (seconds)</label>
                <InputNumber v-model="cbWindowSeconds" :min="1" :max="600" suffix=" s" class="w-full" />
                <span class="text-xs text-gray-400">
                  Default: 30s. Rolling window over which failure rate is computed.
                </span>
              </div>
              <div>
                <label class="text-sm text-gray-500 block mb-1">Initial Block Duration (seconds)</label>
                <InputNumber v-model="cbInitialBlockSeconds" :min="1" :max="3600" suffix=" s" class="w-full" />
                <span class="text-xs text-gray-400">
                  Default: 20s. First block after the breaker opens; Fibonacci-scaled on repeat trips.
                </span>
              </div>
              <div>
                <label class="text-sm text-gray-500 block mb-1">Max Block Duration (seconds)</label>
                <InputNumber v-model="cbMaxBlockSeconds" :min="1" :max="86400" suffix=" s" class="w-full" />
                <span class="text-xs text-gray-400">
                  Default: 300s (5 min). Upper bound on the Fibonacci back-off.
                </span>
              </div>
            </div>
            <div class="text-xs text-amber-400 bg-amber-500/10 border border-amber-500/20 rounded p-2">
              <i class="pi pi-info-circle mr-1" />
              Settings take effect on the next recorded outcome across every proxy
              upstream — no restart needed. A very low rate threshold combined with
              a low minimum-calls value makes the breaker trip-happy under cold-start
              bursts; the defaults are tuned to avoid that.
            </div>
          </div>
        </template>
      </Card>

      <!-- Upstream HTTP Circuit Breaker (outbound per-endpoint) -->
      <Card class="shadow-sm">
        <template #title>
          <SectionHeader id="upstream_breaker" :dirty="isDirtyUpstreamBreaker" />
        </template>
        <template #subtitle>
          Gates outbound HTTP calls per upstream endpoint (scheme://host:port).
          Distinct from the Group Member Circuit Breaker above, which gates
          member repositories during group resolution. Opens after sustained
          5xx/connection failures to an endpoint and recovers via a HEAD probe
          with Fibonacci backoff.
        </template>
        <template #content>
          <div class="space-y-4">
            <div class="grid grid-cols-2 gap-4">
              <div>
                <label class="text-sm text-gray-500 block mb-1">Failure rate threshold (%)</label>
                <InputNumber v-model="ubRatePct" :min="1" :max="100" suffix="%" class="w-full" />
                <span class="text-xs text-gray-400">
                  Default: 50%. Breaker opens when the outbound failure rate to an
                  endpoint reaches this value across the window.
                </span>
              </div>
              <div>
                <label class="text-sm text-gray-500 block mb-1">Minimum calls in window</label>
                <InputNumber v-model="ubMinCalls" :min="1" :max="10000" class="w-full" />
                <span class="text-xs text-gray-400">
                  Default: 10. No trip until the window has seen this many outcomes
                  for the endpoint (rate + volume gate).
                </span>
              </div>
              <div>
                <label class="text-sm text-gray-500 block mb-1">Sliding window (seconds)</label>
                <InputNumber v-model="ubWindowSeconds" :min="1" :max="600" suffix=" s" class="w-full" />
                <span class="text-xs text-gray-400">
                  Default: 30s. Rolling window over which the failure rate is computed.
                </span>
              </div>
              <div>
                <label class="text-sm text-gray-500 block mb-1">Initial backoff (seconds)</label>
                <InputNumber v-model="ubSeedBackoffSeconds" :min="1" :max="3600" suffix=" s" class="w-full" />
                <span class="text-xs text-gray-400">
                  Default: 2s. Seed of the Fibonacci backoff between HEAD recovery probes.
                </span>
              </div>
              <div>
                <label class="text-sm text-gray-500 block mb-1">Max backoff (seconds)</label>
                <InputNumber v-model="ubMaxBackoffSeconds" :min="1" :max="86400" suffix=" s" class="w-full" />
                <span class="text-xs text-gray-400">
                  Default: 3600s (1 hour). Upper bound on the Fibonacci backoff.
                </span>
              </div>
            </div>
            <div class="text-xs text-amber-400 bg-amber-500/10 border border-amber-500/20 rounded p-2">
              <i class="pi pi-info-circle mr-1" />
              Settings take effect on the next recorded outcome for every upstream
              endpoint — no restart needed. While an endpoint is blocked, outbound
              requests to it fail fast until a HEAD probe succeeds.
            </div>
          </div>
        </template>
      </Card>

      <!-- Docker Proxy Tags: how long a cached image tag is served before it is re-checked -->
      <Card class="shadow-sm" data-testid="docker-proxy-card">
        <template #title>
          <SectionHeader id="docker_proxy" :dirty="isDirtyDockerProxy" />
        </template>
        <template #subtitle>
          A docker-proxy repository serves a cached tag (e.g. <code>latest</code>,
          <code>20</code>) for this long, then asks the upstream with a HEAD whether
          the tag moved. Same digest: the cached image is served. New digest: the new
          image is fetched and stored, unless cooldown blocks it; then the cached image
          stays in service. A digest reference is never re-checked.
        </template>
        <template #content>
          <div class="space-y-4">
            <div class="grid grid-cols-2 gap-4">
              <div>
                <label for="dockerTagRefreshSeconds" class="text-sm text-gray-500 block mb-1">
                  Re-check a cached tag after (seconds)
                </label>
                <InputNumber
                  v-model="dockerTagRefreshSeconds"
                  input-id="dockerTagRefreshSeconds"
                  :min="0"
                  :max="31536000"
                  suffix=" s"
                  class="w-full"
                />
                <span class="text-xs text-gray-400">
                  Default: 3600 (1 hour). From 0 to 31536000 (a year). 0 re-checks on
                  every request. A repository can override it with its own
                  "Tag refresh (seconds)".
                </span>
              </div>
            </div>
            <div
              v-if="dockerProxyProblem"
              class="text-xs text-red-400 bg-red-500/10 border border-red-500/20 rounded p-2"
              data-testid="docker-proxy-problem"
            >
              <i class="pi pi-times-circle mr-1" />
              {{ dockerProxyProblem }}.
            </div>
            <div class="text-xs text-amber-400 bg-amber-500/10 border border-amber-500/20 rounded p-2">
              <i class="pi pi-info-circle mr-1" />
              Applies to the next request of the node that saves it, no restart needed;
              other nodes of a cluster read it at their next start. The age of a cached
              tag is counted per node in memory, so after a restart each tag is
              re-checked once on its first request. An unreachable upstream keeps the
              cached image in service.
            </div>
          </div>
        </template>
      </Card>

      <!-- File proxy metadata: which cached files are refreshed in the background -->
      <Card class="shadow-sm" data-testid="file-proxy-metadata-card">
        <template #title>
          <SectionHeader id="file_proxy_metadata" :dirty="isDirtyFileProxyMetadata" />
        </template>
        <template #subtitle>
          A file-proxy repository stores every file it fetches. A file whose path matches a
          metadata pattern (for example <code>index.json</code>, which changes upstream with
          every release) is refreshed in the background once its stored copy is older than
          the period below: the stored copy is served at once and the upstream is asked
          after the answer. A failed refresh keeps the stored copy. Metadata is not held by
          cooldown; the files it lists are still checked when they are downloaded.
        </template>
        <template #content>
          <div class="space-y-4">
            <div class="grid grid-cols-2 gap-4">
              <div>
                <label for="fileProxyMetadataPaths" class="text-sm text-gray-500 block mb-1">
                  Metadata patterns
                </label>
                <Textarea
                  id="fileProxyMetadataPaths"
                  v-model="fileProxyMetadataPaths"
                  rows="4"
                  class="w-full font-mono text-sm"
                  placeholder="**/index.json"
                />
                <span class="text-xs text-gray-400">
                  One glob per line, relative to the repository root. Default:
                  <code>**/index.json</code>. A pattern starting with <code>**/</code> also
                  matches at the root. Empty: no file is refreshed.
                </span>
              </div>
              <div>
                <label for="fileProxyMetadataMaxAge" class="text-sm text-gray-500 block mb-1">
                  Refresh a stored copy older than
                </label>
                <InputText
                  id="fileProxyMetadataMaxAge"
                  v-model="fileProxyMetadataMaxAge"
                  class="w-full"
                  placeholder="PT2H"
                />
                <span class="text-xs text-gray-400">
                  ISO-8601 duration, for example <code>PT30M</code>, <code>PT2H</code> (default)
                  or <code>P1D</code>. A repository can override both with its own
                  "Metadata patterns" and "Refresh period".
                </span>
              </div>
            </div>
            <div
              v-if="fileProxyMetadataProblem"
              class="text-xs text-red-400 bg-red-500/10 border border-red-500/20 rounded p-2"
              data-testid="file-proxy-metadata-problem"
            >
              <i class="pi pi-times-circle mr-1" />
              {{ fileProxyMetadataProblem }}.
            </div>
            <div class="text-xs text-amber-400 bg-amber-500/10 border border-amber-500/20 rounded p-2">
              <i class="pi pi-info-circle mr-1" />
              Applies to the next request of the node that saves it, no restart needed; the
              other nodes of a cluster read it within 30 seconds. The age of a copy is the
              modification time of the stored file.
            </div>
          </div>
        </template>
      </Card>

      <!-- Client-Facing Base URL (forwarded-header trust + Host allowlist) -->
      <Card class="shadow-sm">
        <template #title>
          <SectionHeader id="client_base_url" :dirty="isDirtyClientBaseUrl" />
        </template>
        <template #subtitle>
          Governs how Pantera derives the absolute base URL it embeds in links it
          emits (e.g. npm <code>dist.tarball</code>) for a repository with no
          explicit <code>url:</code> configured. A repository's own
          <code>url:</code> always wins over all settings below. Distinct
          from — and unrelated to — the circuit breaker cards above.
        </template>
        <template #content>
          <div class="space-y-5">
            <div class="flex flex-col gap-2">
              <label class="text-sm text-gray-500">
                Canonical base URL (overrides Host / forwarded-header derivation)
              </label>
              <InputText
                v-model="clientBaseUrl"
                class="w-full"
                :placeholder="CLIENT_BASE_URL_PLACEHOLDER"
              />
              <div
                v-if="clientBaseUrl.trim() && !isValidHttpUrl(clientBaseUrl)"
                class="text-xs text-red-400 bg-red-500/10 border border-red-500/20 rounded p-2"
              >
                <i class="pi pi-times-circle mr-1" />
                Must be an absolute <code>http://</code> or <code>https://</code> URL.
              </div>
              <div
                v-else-if="clientBaseUrl.trim()"
                class="text-xs text-blue-400 bg-blue-500/10 border border-blue-500/20 rounded p-2"
              >
                <i class="pi pi-info-circle mr-1" />
                ENFORCED for every repository on the main port without an
                explicit <code>url:</code>: the client-supplied <code>Host</code>
                and <code>X-Forwarded-*</code> headers are not consulted for
                those repositories — only the repository's own <code>url:</code>
                (if set) still wins. The repository-relative path is still
                derived from the request. A repository on its own port is not
                covered: it links to the origin it is served on, so the scheme,
                trust and allowlist settings below still apply to it.
              </div>
              <span v-else class="text-xs text-gray-400">
                Empty (default) leaves derivation to <code>Host</code> /
                <code>X-Forwarded-*</code> below, exactly as before this setting
                existed.
              </span>
            </div>
            <div class="flex flex-col gap-2">
              <label class="text-sm text-gray-500">
                Client-facing scheme
              </label>
              <Dropdown
                v-model="clientBaseScheme"
                :options="CLIENT_BASE_SCHEMES"
                option-label="label"
                option-value="value"
                class="w-full md:w-80"
              />
              <span v-if="clientBaseScheme === 'auto'" class="text-xs text-gray-400">
                Derives the scheme from the request:
                <code>X-Forwarded-Proto</code> when forwarded headers are
                trusted, otherwise <code>http</code>.
              </span>
              <div
                v-else
                class="text-xs text-blue-400 bg-blue-500/10 border border-blue-500/20 rounded p-2"
              >
                <i class="pi pi-info-circle mr-1" />
                Every emitted URL uses <code>{{ clientBaseScheme }}://</code>
                regardless of the request. The host is still derived per
                request, so several client-facing DNS names each keep their
                own URLs.
              </div>
              <span class="text-xs text-gray-400">
                Set this to <code>https</code> when Pantera sits behind a
                TLS-terminating layer-4 load balancer (an AWS NLB with a TLS
                listener, say): it forwards neither TLS nor
                <code>X-Forwarded-Proto</code>, so <code>auto</code> has no
                signal and emits <code>http</code> links.
              </span>
            </div>
            <div class="flex items-center gap-3">
              <InputSwitch v-model="trustForwardedHeaders" />
              <div>
                <div class="text-sm">Trust reverse-proxy forwarded headers</div>
                <div class="text-xs text-gray-500">
                  Honour <code>X-Forwarded-Proto</code>/<code>-Host</code>/<code>-Prefix</code>.
                  Enable ONLY when a fronting reverse proxy overwrites these on
                  every inbound request — they are otherwise client-suppliable.
                  Default: off. While the canonical base URL above is set,
                  applies only to a repository on its own port.
                </div>
              </div>
            </div>
            <div class="flex flex-col gap-2">
              <label class="text-sm text-gray-500">Host allowlist (comma-separated)</label>
              <InputText
                v-model="clientBaseHostAllowlist"
                class="w-full"
                placeholder="e.g. registry.example.com, registry.example.com:8443"
              />
              <div
                v-if="!clientBaseHostAllowlist.trim()"
                class="text-xs text-amber-400 bg-amber-500/10 border border-amber-500/20 rounded p-2"
              >
                <i class="pi pi-exclamation-triangle mr-1" />
                Empty is PERMISSIVE: the client-supplied <code>Host</code> header is
                trusted as-is for any repository without an explicit <code>url:</code>.
                A client can steer emitted URLs at any host it likes. Add at least
                one entry to restrict which <code>Host</code> values are honoured
                — a non-matching <code>Host</code> falls back exactly like an
                absent one, never emitted verbatim.
              </div>
              <span v-else class="text-xs text-gray-400">
                Exact match, case-insensitive, including port if the client sends one.
              </span>
            </div>
          </div>
        </template>
      </Card>

      <!-- Request & Storage Limits (2.2.9) -->
      <Card class="shadow-sm">
        <template #title>
          <SectionHeader id="request_limits" :dirty="isDirtyRequestLimits" />
        </template>
        <template #subtitle>
          Hard cap on a single request body (uploads, imports) and the
          directories an inline filesystem repository path may live under.
          Stored in the database; the PANTERA_MAX_REQUEST_BODY_BYTES and
          PANTERA_FS_STORAGE_ROOTS environment variables are only consulted
          when no value has been saved here.
        </template>
        <template #content>
          <div class="space-y-4">
            <div class="grid grid-cols-2 gap-4">
              <div>
                <label class="text-sm text-gray-500 block mb-1">Request body cap (MiB)</label>
                <InputNumber v-model="maxRequestBodyMiB" :min="1" :max="1048576" suffix=" MiB" class="w-full" />
                <span class="text-xs text-gray-400">
                  Default: 10240 MiB (10 GiB). A declared size above the cap is refused
                  with 413 before any body byte is read; chunked bodies are metered as
                  they stream. Set it above your largest artifact.
                </span>
              </div>
              <div>
                <label class="text-sm text-gray-500 block mb-1">Filesystem storage roots</label>
                <InputText v-model="fsStorageRoots" class="w-full" placeholder="/var/pantera/data" />
                <span class="text-xs text-gray-400">
                  Default: /var/pantera/data. Absolute directories separated by ":".
                  An inline <code>fs</code> storage path submitted through the API or UI
                  must resolve under one of them (symlinks are followed).
                </span>
              </div>
            </div>
            <div class="text-xs text-amber-400 bg-amber-500/10 border border-amber-500/20 rounded p-2">
              <i class="pi pi-info-circle mr-1" />
              Applies to the next request on every node — no restart needed. Existing
              repositories are not re-validated; only new or edited configurations are.
            </div>
          </div>
        </template>
      </Card>

      <!-- Outbound Egress Policy (2.2.9) -->
      <Card class="shadow-sm">
        <template #title>
          <SectionHeader id="egress" :dirty="isDirtyEgress" />
        </template>
        <template #subtitle>
          Where Pantera may connect to when it fetches from proxy remotes and
          S3 endpoints, and which hosts may receive upstream credentials.
          Cloud-metadata addresses are always refused. Stored in the database;
          the PANTERA_EGRESS_* and PANTERA_UPSTREAM_CREDENTIAL_ALLOW_HOSTS
          environment variables are only the fallback.
        </template>
        <template #content>
          <div class="space-y-4">
            <div class="flex items-center gap-3">
              <InputSwitch v-model="egressBlockPrivate" />
              <div>
                <div class="text-sm">Block private, loopback and link-local destinations</div>
                <div class="text-xs text-gray-400">
                  Default: off. Turn on when every legitimate upstream is public; list
                  internal mirrors below to exempt them.
                </div>
              </div>
            </div>
            <div class="grid grid-cols-2 gap-4">
              <div>
                <label class="text-sm text-gray-500 block mb-1">Allowed private hosts</label>
                <InputText v-model="egressAllowHosts" class="w-full" placeholder="mirror.internal, nexus.corp" />
                <span class="text-xs text-gray-400">
                  Comma-separated host names exempt from the private-destination block.
                </span>
              </div>
              <div>
                <label class="text-sm text-gray-500 block mb-1">Credential-trusted realm hosts</label>
                <InputText v-model="upstreamCredentialAllowHosts" class="w-full" placeholder="auth.docker.io" />
                <span class="text-xs text-gray-400">
                  Comma-separated hosts, besides the upstream host itself, that may
                  receive an upstream's credentials (token realm, mirror). Docker Hub
                  needs auth.docker.io here for authenticated pulls.
                </span>
              </div>
            </div>
            <div class="text-xs text-amber-400 bg-amber-500/10 border border-amber-500/20 rounded p-2">
              <i class="pi pi-info-circle mr-1" />
              Enforced on every outbound connection and credential decision — no
              restart needed. Repository and storage-alias writes are validated
              against the same policy.
            </div>
          </div>
        </template>
      </Card>

      <!-- Failed logins: a wrong password delays and locks, an unconfirmed second factor pauses (2.2.15) -->
      <Card class="shadow-sm" data-testid="failed-logins-card">
        <template #title>
          <SectionHeader id="failed_logins" :dirty="isDirtyFailedLogins" />
        </template>
        <template #subtitle>
          Failed sign-ins are counted per user name, on every node, for every way of
          signing in: the sign-in form, the token API and repository clients. A wrong
          password and an unconfirmed second factor are counted apart. Stored in the
          database; the PANTERA_FAILED_LOGINS_* environment variables are only the fallback.
        </template>
        <template #content>
          <div class="space-y-4">
            <div
              class="text-xs text-blue-400 bg-blue-500/10 border border-blue-500/20 rounded p-2"
              data-testid="failed-logins-counted"
            >
              <div class="font-semibold mb-1">
                <i class="pi pi-info-circle mr-1" />What is counted
              </div>
              <dl class="grid grid-cols-[auto_1fr] gap-x-3 gap-y-1">
                <dt class="font-semibold">Wrong password</dt>
                <dd>Counts toward the delay and the lock.</dd>
                <dt class="font-semibold">Second factor not confirmed</dt>
                <dd>
                  The password was right; the push was denied or not answered, or the code
                  was wrong. Counts toward the pause; never a wrong password, never locks.
                </dd>
                <dt class="font-semibold">Not counted</dt>
                <dd>
                  The identity provider cannot be reached, the account is locked or its
                  password expired at the provider, a repository client was asked for a
                  second factor it cannot give.
                </dd>
              </dl>
            </div>

            <section class="space-y-4" data-testid="failed-logins-wrong-password">
              <h4 class="text-sm font-semibold">Wrong password</h4>
              <div class="grid grid-cols-2 gap-4">
                <div>
                  <label class="text-sm text-gray-500 block mb-1">Delay logins from failed login number</label>
                  <InputNumber
                    v-model="failedLoginsDelayFromFailure"
                    :min="0"
                    :max="100"
                    class="w-full"
                  />
                  <span class="text-xs text-gray-400">
                    Default: 2. From this failed login on, further logins of the user are
                    refused for a time that grows with each failure. 0 = no delay.
                  </span>
                </div>
                <div>
                  <label class="text-sm text-gray-500 block mb-1">Lock after failed logins</label>
                  <InputNumber
                    v-model="failedLoginsLockAfter"
                    :min="0"
                    :max="100"
                    class="w-full"
                  />
                  <span class="text-xs text-gray-400">
                    Default: 3. The failed login that reaches this number locks the user.
                    0 = no lock; saving 0 unlocks every locked user within 15 seconds.
                  </span>
                </div>
                <div>
                  <label class="text-sm text-gray-500 block mb-1">First delay (seconds)</label>
                  <InputNumber
                    v-model="failedLoginsFirstDelaySeconds"
                    :min="1"
                    :max="60"
                    suffix=" s"
                    class="w-full"
                  />
                  <span class="text-xs text-gray-400">
                    Default: 1s. A delay lasts this many seconds times the square of the
                    number of failed logins.
                  </span>
                </div>
                <div>
                  <label class="text-sm text-gray-500 block mb-1">Longest delay (seconds)</label>
                  <InputNumber
                    v-model="failedLoginsMaxDelaySeconds"
                    :min="1"
                    :max="3600"
                    suffix=" s"
                    class="w-full"
                  />
                  <span class="text-xs text-gray-400">
                    Default: 60s. No delay is longer than this. Not below the first delay.
                  </span>
                </div>
                <div>
                  <label class="text-sm text-gray-500 block mb-1">Unlock automatically after (minutes)</label>
                  <InputNumber
                    v-model="failedLoginsUnlockAfterMinutes"
                    :min="0"
                    :max="1440"
                    suffix=" min"
                    class="w-full"
                  />
                  <span class="text-xs text-gray-400">
                    Default: 0. A lock ends by itself after this time.
                    0 = only an administrator unlocks.
                  </span>
                </div>
                <div>
                  <label class="text-sm text-gray-500 block mb-1">Forget failures after (minutes)</label>
                  <InputNumber
                    v-model="failedLoginsForgetAfterMinutes"
                    :min="0"
                    :max="43200"
                    suffix=" min"
                    class="w-full"
                  />
                  <span class="text-xs text-gray-400">
                    Default: 0. A failed login later than this after the previous one
                    starts a new count. 0 = never: the failures of an address count until
                    a successful password login from that address (one answered from the
                    credential cache clears nothing) or an unlock. Towards
                    locking the user everywhere, only failures of the last 24 hours after
                    the user's last successful password login (or an unlock of the lock
                    everywhere) count, and every address whose lock is in force.
                    Ends no lock.
                  </span>
                </div>
              </div>
              <div class="flex items-center gap-3">
                <InputSwitch v-model="failedLoginsCountRejectedKeys" />
                <div>
                  <div class="text-sm">Count rejected API keys</div>
                  <div class="text-xs text-gray-400">
                    Default: off. On = a rejected API key counts as a failed login. Clear
                    the stale keys your users' tools still send first: with the lock at 3,
                    a tool that holds an old key locks its user with three requests.
                  </div>
                </div>
              </div>
            </section>

            <section
              class="space-y-4 border-t border-gray-200 dark:border-gray-700 pt-4"
              data-testid="failed-logins-second-factor"
            >
              <h4 class="text-sm font-semibold">Second factor not confirmed</h4>
              <div class="grid grid-cols-2 gap-4">
                <div>
                  <label class="text-sm text-gray-500 block mb-1">Pause after unconfirmed sign-ins</label>
                  <InputNumber
                    v-model="failedLoginsSecondFactorLimit"
                    :min="0"
                    :max="100"
                    class="w-full"
                  />
                  <span class="text-xs text-gray-400">
                    Default: 5. From this unconfirmed sign-in on, password sign-in of the
                    user is paused and no push is sent. 0 = never pause.
                  </span>
                </div>
                <div>
                  <label class="text-sm text-gray-500 block mb-1">Pause (minutes)</label>
                  <InputNumber
                    v-model="failedLoginsSecondFactorPauseMinutes"
                    :min="1"
                    :max="1440"
                    suffix=" min"
                    class="w-full"
                  />
                  <span class="text-xs text-gray-400">
                    Default: 15. Unconfirmed sign-ins count while each comes within this
                    time of the previous one. A successful sign-in ends the count.
                  </span>
                </div>
              </div>
            </section>

            <div
              v-if="failedLoginsProblem"
              class="text-xs text-red-400 bg-red-500/10 border border-red-500/20 rounded p-2"
              data-testid="failed-logins-problem"
            >
              <i class="pi pi-times-circle mr-1" />
              {{ failedLoginsProblem }}.
            </div>

            <section
              class="space-y-4 border-t border-gray-200 dark:border-gray-700 pt-4"
              data-testid="failed-logins-lock-scope"
            >
              <h4 class="text-sm font-semibold">Lock scope</h4>
              <div class="flex items-center gap-3">
                <InputSwitch v-model="failedLoginsLockAllCredentials" />
                <div>
                  <div class="text-sm">A lock blocks every credential</div>
                  <div class="text-xs text-gray-400">
                    Default: on. On = password, API keys, sessions and the provider
                    button; off = password sign-in only.
                  </div>
                </div>
              </div>
              <div class="flex items-center gap-3">
                <InputSwitch v-model="failedLoginsFullLockEnabled" />
                <div>
                  <div class="text-sm">Lock the user everywhere</div>
                  <div class="text-xs text-gray-400">
                    Default: on. Failed logins are counted per user and client address,
                    and a lock holds for that address. On = a user who fails from enough
                    different addresses is locked at every address; off = only the
                    addresses that failed are locked. Turning it off does not unlock
                    users who are already locked everywhere.
                  </div>
                </div>
              </div>
              <div class="max-w-xs">
                <label class="text-sm text-gray-500 block mb-1">After failures from this many addresses</label>
                <InputNumber
                  v-model="failedLoginsFullLockAddresses"
                  :min="2"
                  :max="100"
                  :disabled="!failedLoginsFullLockEnabled"
                  class="w-full"
                />
                <span class="text-xs text-gray-400">
                  Default: 3, from 2 to 100. Distinct client addresses with failed logins
                  that set the lock everywhere.
                </span>
              </div>
            </section>

            <div class="text-xs text-amber-400 bg-amber-500/10 border border-amber-500/20 rounded p-2">
              <i class="pi pi-info-circle mr-1" />
              Applies to the next login on every node — no restart needed. Anyone who
              knows a user name can lock it with wrong passwords; set an automatic
              unlock time, or limit the lock to password sign-in, where that is not
              acceptable for accounts that builds use.
            </div>
            <div
              class="border-t border-gray-200 dark:border-gray-700 pt-4 text-sm"
              data-testid="failed-logins-locked-users"
            >
              <router-link
                v-if="canOpenSignInFailures"
                to="/admin/sign-in-failures"
                class="text-blue-500 hover:underline"
                data-testid="failed-logins-locked-users-link"
              >
                See and unlock the locked users on the Sign-in failures page
                <i class="pi pi-arrow-right text-xs ml-1" />
              </router-link>
              <span v-else class="text-gray-500">
                Locked users are listed and unlocked on the Sign-in failures page, for accounts
                that may read users.
              </span>
            </div>
          </div>
        </template>
      </Card>

      <!-- Sign-in report: what the Sign-in failures page records, and for how long (2.2.15) -->
      <Card class="shadow-sm" data-testid="sign-in-report-card">
        <template #title>
          <SectionHeader id="sign_in_report" :dirty="isDirtySignInReport" />
        </template>
        <template #subtitle>
          Pantera notes who fails to sign in, with what, and from where: rejected
          API keys, failed password logins, and sign-ins whose second factor was not
          confirmed. Stored in the database; the PANTERA_SIGN_IN_REPORT_* environment
          variables are only the fallback.
        </template>
        <template #content>
          <div class="space-y-4">
            <div class="flex items-center gap-3">
              <InputSwitch v-model="signInReportEnabled" />
              <div>
                <div class="text-sm">Record sign-in failures</div>
                <div class="text-xs text-gray-400">
                  Default: on. Off = nothing is noted or stored. Lines already stored
                  stay until their retention ends.
                </div>
              </div>
            </div>
            <div class="grid grid-cols-2 gap-4">
              <div>
                <label class="text-sm text-gray-500 block mb-1">Keep lines for (days)</label>
                <InputNumber
                  v-model="signInReportRetentionDays"
                  :min="1"
                  :max="3650"
                  class="w-full"
                />
                <span class="text-xs text-gray-400">
                  Default: 90. From 1 to 3650. A line is removed this many days after
                  its last event.
                </span>
              </div>
            </div>
            <div
              v-if="signInReportProblem"
              class="text-xs text-red-400 bg-red-500/10 border border-red-500/20 rounded p-2"
              data-testid="sign-in-report-problem"
            >
              <i class="pi pi-times-circle mr-1" />
              {{ signInReportProblem }}.
            </div>
            <div class="text-xs text-amber-400 bg-amber-500/10 border border-amber-500/20 rounded p-2">
              <i class="pi pi-info-circle mr-1" />
              Applies on every node — no restart needed. A line holds the user name,
              client address and client program of a failed sign-in, and the id of a
              rejected key. No password and no key is stored.
            </div>
            <div class="text-sm">
              <router-link
                v-if="canOpenSignInFailures"
                to="/admin/sign-in-failures"
                class="text-blue-500 hover:underline"
                data-testid="sign-in-report-link"
              >
                Open the Sign-in failures page <i class="pi pi-arrow-right text-xs ml-1" />
              </router-link>
              <span v-else class="text-gray-500">
                The lists are on the Sign-in failures page, for accounts that may read users.
              </span>
            </div>
          </div>
        </template>
      </Card>

      <!-- Cooldown Configuration -->
      <Card class="shadow-sm">
        <template #title>
          <SectionHeader id="cooldown" :dirty="isDirtyCooldown" />
        </template>
        <template #subtitle>
          Controls artifact freshness enforcement for proxy repositories.
        </template>
        <template #content>
          <div class="space-y-5">
            <!-- Global toggle -->
            <div class="flex items-center justify-between p-3 bg-gray-50 dark:bg-gray-800 rounded-lg">
              <div>
                <div class="font-medium text-sm">Global Cooldown</div>
                <div class="text-xs text-gray-500">Enable cooldown enforcement for all proxy repos</div>
              </div>
              <InputSwitch v-model="cooldownEnabled" />
            </div>

            <!-- Global age -->
            <div class="flex items-center gap-3">
              <label class="text-sm text-gray-500 w-44">Default minimum age</label>
              <InputText
                v-model="cooldownAge"
                class="w-32"
                placeholder="7d"
              />
              <span class="text-xs text-gray-400">e.g. 7d, 24h, 30m</span>
            </div>

            <!-- SNAPSHOT cooldown -->
            <div
              class="border-l-4 border-blue-200 dark:border-blue-800 pl-3 space-y-3"
              data-testid="snapshot-cooldown-section"
            >
              <div>
                <div class="font-medium text-sm">SNAPSHOT cooldown</div>
                <div class="text-xs text-gray-500">
                  Stricter cooldown for SNAPSHOT artifacts (Maven/Gradle). Overrides the
                  global minimum_allowed_age for any cache-write whose version matches
                  a SNAPSHOT timestamp pattern. Leave blank to inherit from the global.
                </div>
              </div>
              <div class="flex items-center gap-3">
                <label class="text-sm text-gray-500 w-44">Enabled (override)</label>
                <select
                  v-model="cooldownSnapshotEnabled"
                  class="px-2 py-1 border rounded text-sm dark:bg-gray-800"
                  data-testid="snapshot-enabled-select"
                >
                  <option :value="null">inherit</option>
                  <option :value="true">true</option>
                  <option :value="false">false</option>
                </select>
              </div>
              <div class="flex items-center gap-3">
                <label class="text-sm text-gray-500 w-44">SNAPSHOT minimum age</label>
                <InputText
                  v-model="cooldownSnapshotAge"
                  class="w-32"
                  placeholder="(inherit)"
                  data-testid="snapshot-age-input"
                />
                <span class="text-xs text-gray-400">e.g. 14d, 30d</span>
              </div>
            </div>

            <!-- History retention -->
            <div class="flex flex-col gap-2">
              <label for="cooldown-retention" class="text-sm text-gray-500">
                History retention (days)
              </label>
              <InputNumber
                id="cooldown-retention"
                v-model="cooldownHistoryRetentionDays"
                :min="1"
                :max="3650"
                show-buttons
                class="w-40"
              />
              <small class="text-gray-500">
                Days to retain archived cooldown blocks before auto-purge.
              </small>
            </div>

            <!-- Cleanup batch limit -->
            <div class="flex flex-col gap-2">
              <label for="cooldown-batch" class="text-sm text-gray-500">
                Cleanup batch limit
              </label>
              <InputNumber
                id="cooldown-batch"
                v-model="cooldownCleanupBatchLimit"
                :min="1"
                :max="100000"
                show-buttons
                class="w-40"
              />
              <small class="text-gray-500">
                Max rows archived per cleanup tick.
              </small>
            </div>

            <!-- Per-repo-type overrides -->
            <div>
              <div class="flex items-center justify-between mb-2">
                <h4 class="text-sm font-medium">Per-Repository-Type Overrides</h4>
              </div>
              <div v-if="repoTypeOverrides.length === 0" class="text-gray-400 text-xs mb-3">
                No per-type overrides. Global settings apply to all proxy repo types.
              </div>
              <div v-else class="space-y-2 mb-3">
                <div
                  v-for="rt in repoTypeOverrides"
                  :key="rt.name"
                  class="flex items-center gap-3 p-2 bg-gray-50 dark:bg-gray-800 rounded"
                >
                  <Tag :value="rt.name" class="min-w-[120px]" />
                  <InputSwitch
                    :model-value="rt.enabled"
                    @update:model-value="toggleRepoType(rt.name)"
                  />
                  <span class="text-xs text-gray-500">{{ rt.enabled ? 'Enabled' : 'Disabled' }}</span>
                  <InputText
                    :model-value="rt.minimum_allowed_age"
                    class="w-24 text-sm"
                    placeholder="7d"
                    @update:model-value="(v: string | undefined) => updateRepoTypeAge(rt.name, v ?? '')"
                  />
                  <Button
                    icon="pi pi-trash"
                    text
                    size="small"
                    severity="danger"
                    @click="removeRepoType(rt.name)"
                  />
                </div>
              </div>
              <div class="flex gap-2">
                <AutoComplete
                  v-model="newRepoType"
                  :suggestions="proxyTypeSuggestions"
                  :complete-on-focus="true"
                  class="w-56 text-sm"
                  input-class="w-full"
                  placeholder="Select proxy type..."
                  @complete="searchProxyTypes"
                  @keyup.enter="addRepoType"
                />
                <Button
                  label="Add Override"
                  icon="pi pi-plus"
                  size="small"
                  outlined
                  @click="addRepoType"
                />
              </div>
            </div>
          </div>
        </template>
      </Card>

      <!-- HTTP Client -->
      <Card class="shadow-sm">
        <template #title>
          <SectionHeader id="http_client" :dirty="isDirtyHttpClient" />
        </template>
        <template #content>
          <div class="space-y-3">
            <div class="grid grid-cols-2 gap-4">
              <div>
                <label class="text-sm text-gray-500 block mb-1">Proxy Timeout (s)</label>
                <InputNumber v-model="httpProxyTimeout" :min="1" :max="600" class="w-full" />
              </div>
              <div>
                <label class="text-sm text-gray-500 block mb-1">Connection Timeout (ms)</label>
                <InputNumber v-model="httpConnTimeout" :min="1000" :max="120000" class="w-full" />
              </div>
              <div>
                <label class="text-sm text-gray-500 block mb-1">Idle Timeout (ms)</label>
                <InputNumber v-model="httpIdleTimeout" :min="0" :max="300000" class="w-full" />
              </div>
              <div>
                <label class="text-sm text-gray-500 block mb-1">Acquire Timeout (ms)</label>
                <InputNumber v-model="httpAcquireTimeout" :min="0" :max="300000" class="w-full" />
              </div>
              <div>
                <label class="text-sm text-gray-500 block mb-1">Max Connections / Dest</label>
                <InputNumber v-model="httpMaxConns" :min="1" :max="2048" class="w-full" />
              </div>
              <div>
                <label class="text-sm text-gray-500 block mb-1">Max Queued / Dest</label>
                <InputNumber v-model="httpMaxQueued" :min="1" :max="10000" class="w-full" />
              </div>
            </div>
            <div class="flex items-center gap-3">
              <InputSwitch v-model="httpFollowRedirects" />
              <span class="text-sm">Follow redirects</span>
            </div>
          </div>
        </template>
      </Card>

      <!-- Bulkhead (Adaptive Concurrency) -->
      <Card class="shadow-sm">
        <template #title>
          <SectionHeader id="bulkhead" :dirty="isDirtyBulkhead" />
        </template>
        <template #subtitle>
          Number of requests each proxy repository runs at the same time.
          Requests beyond it wait for a free permit and are served in turn;
          one that waited 20 seconds is answered 503 with Retry-After. With
          adaptive mode on the permits grow from the initial to the maximum
          value and never fall. A change applies at once: requests in flight
          finish, and each repository starts again at the initial permits.
        </template>
        <template #content>
          <div v-if="runtime.loading.value" class="text-sm text-gray-500">Loading…</div>
          <div
            v-else-if="runtime.loadError.value"
            class="text-sm text-red-700 dark:text-red-300"
          >
            Failed to load bulkhead settings: {{ runtime.loadError.value }}
          </div>
          <div v-else class="space-y-5">
            <div
              v-for="key in BULKHEAD_RUNTIME_KEYS"
              :key="key"
              class="flex flex-col gap-1"
              :data-testid="`runtime-row-${key}`"
            >
              <label
                :for="`field-${key}`"
                class="text-sm font-medium text-gray-700 dark:text-gray-200"
              >
                {{ RUNTIME_LABELS[key] }}
              </label>
              <InputSwitch
                v-if="key === 'http_client.bulkhead.adaptive'"
                :id="`field-${key}`"
                v-model="runtime.edited[key] as boolean"
                :data-testid="`runtime-input-${key}`"
              />
              <InputNumber
                v-else-if="RUNTIME_DOUBLE_RANGES[key]"
                :id="`field-${key}`"
                v-model="runtime.edited[key] as number"
                :min="RUNTIME_DOUBLE_RANGES[key]?.min"
                :max="RUNTIME_DOUBLE_RANGES[key]?.max"
                :step="RUNTIME_DOUBLE_RANGES[key]?.step"
                :min-fraction-digits="2"
                :max-fraction-digits="2"
                show-buttons
                class="w-48"
                :input-props="{ 'data-testid': `runtime-input-${key}` }"
              />
              <InputNumber
                v-else
                :id="`field-${key}`"
                v-model="runtime.edited[key] as number"
                :min="RUNTIME_INT_RANGES[key]?.min"
                :max="RUNTIME_INT_RANGES[key]?.max"
                show-buttons
                class="w-48"
                :input-props="{ 'data-testid': `runtime-input-${key}` }"
              />
              <div v-if="RUNTIME_HELP[key]" class="text-xs text-gray-500">
                {{ RUNTIME_HELP[key] }}
                <template v-if="RUNTIME_INT_RANGES[key]">
                  Allowed range:
                  {{ RUNTIME_INT_RANGES[key]?.min }}–{{ RUNTIME_INT_RANGES[key]?.max }}.
                </template>
                <template v-else-if="RUNTIME_DOUBLE_RANGES[key]">
                  Allowed range:
                  {{ RUNTIME_DOUBLE_RANGES[key]?.min }}–{{ RUNTIME_DOUBLE_RANGES[key]?.max }}.
                </template>
                Default: {{ runtime.rows[key]?.default }}.
              </div>
              <div class="flex items-center gap-3 mt-1">
                <!-- Dirty marker so admins can see at-a-glance which
                     per-row changes are part of the unified save. The
                     "Reset to default" button is per-row because the
                     server-side default lives on the row itself and a
                     reset is a distinct action from saving an edit. -->
                <span
                  v-if="runtime.isDirty(key)"
                  class="text-xs text-blue-500 dark:text-blue-400 flex items-center gap-1"
                  :data-testid="`runtime-dirty-${key}`"
                >
                  <span class="inline-block w-1.5 h-1.5 rounded-full bg-blue-500" />
                  Unsaved
                </span>
                <Button
                  v-if="runtime.isOverridden(key)"
                  label="Reset to default"
                  icon="pi pi-undo"
                  size="small"
                  severity="secondary"
                  text
                  :loading="runtime.saving[key]"
                  :data-testid="`runtime-reset-${key}`"
                  @click="runtime.resetOne(key)"
                />
              </div>
            </div>
          </div>
        </template>
      </Card>

      <!-- HTTP Server -->
      <Card class="shadow-sm">
        <template #title>
          <SectionHeader id="http_server" :dirty="isDirtyHttpServer" />
        </template>
        <template #content>
          <div class="space-y-3">
            <div>
              <label class="text-sm text-gray-500 block mb-1">
                Request Timeout (ISO-8601, e.g. PT2M)
              </label>
              <InputText v-model="httpServerTimeout" class="w-full" placeholder="PT2M" />
            </div>
          </div>
        </template>
      </Card>

      <!-- Metrics (read-only) -->
      <Card v-if="settings?.metrics" class="shadow-sm">
        <template #title>Metrics</template>
        <template #content>
          <div class="space-y-2 text-sm">
            <div>
              <span class="text-gray-500">Enabled:</span>
              <Tag
                :value="settings.metrics.enabled ? 'Yes' : 'No'"
                :severity="settings.metrics.enabled ? 'success' : 'warn'"
                class="ml-2"
              />
            </div>
            <div v-if="settings.metrics.enabled">
              <span class="text-gray-500">Endpoint:</span>
              <span class="font-mono ml-2">{{ settings.metrics.endpoint }}</span>
              <span class="text-gray-400 ml-2">port {{ settings.metrics.port }}</span>
            </div>
            <div v-if="settings.metrics.enabled" class="flex gap-2">
              <Tag v-if="settings.metrics.jvm" value="JVM" severity="info" />
              <Tag v-if="settings.metrics.http" value="HTTP" severity="info" />
              <Tag v-if="settings.metrics.storage" value="Storage" severity="info" />
            </div>
          </div>
        </template>
      </Card>

      <!-- External Links -->
      <Card class="shadow-sm">
        <template #title>
          <SectionHeader id="external_links" :dirty="isDirtyExternalLinks" />
        </template>
        <template #content>
          <div class="space-y-3">
            <div>
              <label class="text-sm text-gray-500 block mb-1">Grafana URL</label>
              <InputText v-model="grafanaUrl" class="w-full" :placeholder="GRAFANA_URL_PLACEHOLDER" />
            </div>
            <div>
              <label class="text-sm text-gray-500 block mb-1">Registry URL</label>
              <InputText v-model="registryUrl" class="w-full" :placeholder="REGISTRY_URL_PLACEHOLDER" />
              <p class="text-xs text-gray-400 mt-1">
                Address clients use to reach the registry (not the UI). Set Me Up appends the first global
                path prefix unless this URL already ends with it.
              </p>
            </div>
            <div>
              <span class="text-sm text-gray-500">Health Endpoint:</span>
              <a
                :href="`${config.apiBaseUrl}/health`"
                target="_blank"
                class="text-blue-500 hover:underline ml-2 text-sm"
              >
                {{ config.apiBaseUrl }}/health
              </a>
            </div>
          </div>
        </template>
      </Card>

      <!--
        Bottom padding so the sticky save bar never covers the last
        card's content when scrolled to the end. 4rem matches the bar
        height + breathing room.
      -->
      <div class="h-16" aria-hidden="true" />
    </div>

    <!--
      Sticky unified Save bar. Pinned to the bottom of the viewport so
      admins see the dirty count + Save / Discard wherever they scroll.
      Hidden when nothing is dirty so it never obscures content during
      a read-only review of settings.
    -->
    <Transition
      enter-from-class="translate-y-full opacity-0"
      enter-active-class="transition-all duration-200"
      leave-to-class="translate-y-full opacity-0"
      leave-active-class="transition-all duration-200"
    >
      <div
        v-if="dirtyCount > 0"
        class="fixed bottom-0 left-0 right-0 z-30 border-t border-gray-200 dark:border-gray-700 bg-white/95 dark:bg-gray-900/95 backdrop-blur shadow-lg"
        role="region"
        aria-label="Unsaved settings changes"
        data-testid="settings-save-bar"
      >
        <div class="max-w-5xl mx-auto px-6 py-3 flex items-center gap-4">
          <div class="flex flex-col gap-1 flex-1 min-w-0">
            <div class="flex items-center gap-2 text-sm font-medium">
              <i class="pi pi-pencil text-blue-500" />
              {{ dirtyCount }}
              unsaved
              {{ dirtyCount === 1 ? 'change' : 'changes' }}
            </div>
            <div class="flex flex-wrap items-center gap-2 text-xs text-gray-500">
              <span
                v-for="id in dirtySections"
                :key="id"
                v-tooltip.top="SECTION_META[id].hotReload
                  ? 'Applies immediately on save (hot reload)'
                  : SECTION_META[id].restartReason"
                class="inline-flex items-center gap-1 px-2 py-0.5 rounded"
                :class="SECTION_META[id].hotReload
                  ? 'bg-blue-50 text-blue-700 dark:bg-blue-950 dark:text-blue-300'
                  : 'bg-amber-50 text-amber-700 dark:bg-amber-950 dark:text-amber-300'"
                :data-testid="`save-bar-chip-${id}`"
              >
                <i
                  :class="SECTION_META[id].hotReload
                    ? 'pi pi-bolt text-[0.7rem]'
                    : 'pi pi-refresh text-[0.7rem]'"
                />
                {{ SECTION_META[id].label }}
                <span
                  v-if="!SECTION_META[id].hotReload"
                  class="ml-1 text-[0.65rem] uppercase tracking-wide font-semibold"
                >
                  restart
                </span>
              </span>
            </div>
          </div>
          <Button
            label="Discard"
            severity="secondary"
            text
            :disabled="savingAll"
            data-testid="settings-discard"
            @click="discardAll"
          />
          <Button
            :label="savingAll
              ? 'Saving…'
              : `Save changes${dirtyCount > 1 ? ` (${dirtyCount})` : ''}`"
            icon="pi pi-check"
            severity="primary"
            :loading="savingAll"
            :disabled="savingAll"
            data-testid="settings-save-all"
            @click="saveAll"
          />
        </div>
      </div>
    </Transition>
  </AppLayout>
</template>
