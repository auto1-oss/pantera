<script setup lang="ts">
import { ref, computed, watch, onMounted } from 'vue'
import { listStorages, putStorage } from '@/api/settings'
import { getFileProxyMetadataSettings } from '@/api/auth'
import { useNotificationStore } from '@/stores/notifications'
import { REPO_TYPE_CREATE_OPTIONS } from '@/utils/repoTypes'
import { isoToShortDuration, shortToIsoDuration } from '@/utils/duration'
import { ruleMember, rulesOf } from '@/utils/routingRules'
import type { RepoConfigEnvelope, RoutingRule } from '@/types/repo'
import type { StorageAlias } from '@/types'
import InputText from 'primevue/inputtext'
import Textarea from 'primevue/textarea'
import InputNumber from 'primevue/inputnumber'
import Select from 'primevue/select'
import Button from 'primevue/button'
import Card from 'primevue/card'
import Checkbox from 'primevue/checkbox'
import AutoComplete from 'primevue/autocomplete'
import Tag from 'primevue/tag'
import Dialog from 'primevue/dialog'
import { listRepos } from '@/api/repos'
import type { RepoListItem } from '@/types'
import RepoRoutingRules from './RepoRoutingRules.vue'

const props = defineProps<{
  /** Current config value (v-model:config) */
  config: RepoConfigEnvelope | null
  /** Config loaded from the server — used to populate the form fields */
  initialConfig: RepoConfigEnvelope | null
  /** When true the Type dropdown is disabled (edit mode: type is immutable) */
  readOnlyType?: boolean
  /** When true the Cooldown card is not rendered: the parent edits the window
   *  through v-model:cooldown-enabled / v-model:cooldown-window instead. */
  hideCooldown?: boolean
  /** Name of the repository, for the routing test of a group. Empty while a
   *  new repository has no usable name yet. */
  repoName?: string
  /** The server's message of the last refused save. The Routing rules card
   *  shows the rule problems in it on their rows. */
  saveError?: string
}>()

const emit = defineEmits<{
  'update:config': [value: RepoConfigEnvelope]
  'valid-change': [value: boolean]
}>()

const notify = useNotificationStore()

// Placeholders that show a URL are constants, not text in the template:
// vue-tsc 3.3 takes `//` in an attribute of a component for the start of a
// comment and generates broken code for the rest of the template.
const BASE_URL_PLACEHOLDER = 'e.g. https://packages.example.com/api/npm/npm-local'
const S3_ENDPOINT_PLACEHOLDER = 'https://s3.amazonaws.com'
const REMOTE_URL_PLACEHOLDER = 'https://repo1.maven.org/maven2'

// ---------------------------------------------------------------------------
// Form fields
// ---------------------------------------------------------------------------
const repoType = ref('file')
const storageType = ref('fs')
const storagePath = ref('/var/pantera/data')

// Client-facing base URL of the repository itself (`repo.url`) — the absolute
// prefix Pantera embeds in the links it emits (npm dist.tarball, Composer
// provider URLs, Helm chart URLs). NOT an upstream: that is remotes[].url
// below. Empty means unset, which lets the server derive the base per request
// (client_base_url admin setting, else Host/X-Forwarded-*).
const clientBaseUrl = ref('')

// A non-empty base URL must be absolute http(s) — the server rejects anything
// else, and a relative value would silently produce broken tarball links.
const baseUrlInvalid = computed(() => {
  const value = clientBaseUrl.value.trim()
  if (!value) return false
  try {
    const parsed = new URL(value)
    return parsed.protocol !== 'http:' && parsed.protocol !== 'https:'
  } catch {
    return true
  }
})

// Keys of `repo` this form does not model (e.g. `path`, the deb/rpm
// `settings` block, anything a future server version adds). The server keeps
// each repo config as ONE JSONB document and PUT replaces it wholesale, so a
// key this form failed to re-emit would be permanently deleted on save —
// which is exactly how repo-level `url:` used to be lost. They are captured
// on load and spread back in buildConfig().
const preservedKeys = ref<Record<string, unknown>>({})

// Whether the loaded config carried a `storage` block. Group repos legitimately
// have none, and inventing one on save is a silent config change.
const hadStorage = ref(true)

// Keys buildConfig() owns outright — everything else is preserved verbatim.
// `immutable` is deliberately NOT listed: buildConfig() owns it only for the
// types it applies to (see supportsImmutable); on proxy/group/docker configs
// any stray value is round-tripped untouched like any other unmodelled key.
// `tag_refresh_seconds` is not listed for the same reason: owned for
// docker-proxy only (see isDockerProxy); `metadata_paths` / `metadata_max_age`
// likewise for file-proxy only (see isFileProxy).
const OWNED_KEYS = [
  'type', 'url', 'storage', 'remotes', 'members', 'cooldown',
  'anonymous_read', 'anonymous_write',
]

// S3 alias selection
const allStorages = ref<StorageAlias[]>([])
const s3Storages = computed(() =>
  allStorages.value.filter(s => s.config?.type === 's3' || s.type === 's3'),
)
const selectedS3Alias = ref('')
const creatingNewS3 = ref(false)
const s3Bucket = ref('')
const s3Region = ref('')
const s3Endpoint = ref('')
const s3AliasName = ref('')

// Proxy fields — list of remotes (proxies may have multiple fallback upstreams)
interface RemoteEntry { url: string; username: string; password: string }
const remotes = ref<RemoteEntry[]>([{ url: '', username: '', password: '' }])

function addRemote() {
  remotes.value.push({ url: '', username: '', password: '' })
}

function removeRemote(idx: number) {
  if (remotes.value.length > 1) remotes.value.splice(idx, 1)
  else remotes.value[0] = { url: '', username: '', password: '' }
}

// Group fields — array of member repo names (edited as a reorderable list)
const groupMembers = ref<string[]>([])

function addMember() {
  groupMembers.value.push('')
}

// Routing rules of a group (`repo.routing`), in their order. `routing` is
// not an owned key: until the admin changes the rules, buildConfig() sends
// the stored value back verbatim through preservedKeys, like every key this
// form does not model. Only a changed list replaces it.
const routingRules = ref<RoutingRule[]>([])
const loadedRouting = ref('[]')
const routingChanged = computed(() => JSON.stringify(routingRules.value) !== loadedRouting.value)

// What the save sends as `members`: the routing test gets the same list.
const memberNames = computed(() =>
  groupMembers.value.map(m => (typeof m === 'string' ? m.trim() : '')).filter(Boolean),
)

// A member that is removed while rules name it: the server refuses a rule
// without its member, so the rules go with it, after a confirmation.
const memberRemoval = ref({ idx: -1, name: '', rules: 0 })
const memberRemovalVisible = ref(false)

function removeMember(idx: number) {
  const entry: unknown = groupMembers.value[idx]
  const name = typeof entry === 'string' ? entry.trim() : ''
  const rules = routingRules.value.filter(rule => ruleMember(rule) === name).length
  // Listed a second time, the member stays in the group and keeps its rules.
  const listedOnce = memberNames.value.filter(m => m === name).length === 1
  if (name && rules > 0 && listedOnce) {
    memberRemoval.value = { idx, name, rules }
    memberRemovalVisible.value = true
    return
  }
  groupMembers.value.splice(idx, 1)
}

function confirmMemberRemoval() {
  const { idx, name } = memberRemoval.value
  memberRemovalVisible.value = false
  groupMembers.value.splice(idx, 1)
  routingRules.value = routingRules.value.filter(rule => ruleMember(rule) !== name)
}

function moveMemberUp(idx: number) {
  if (idx <= 0) return
  const arr = groupMembers.value
  ;[arr[idx - 1], arr[idx]] = [arr[idx], arr[idx - 1]]
}

function moveMemberDown(idx: number) {
  const arr = groupMembers.value
  if (idx >= arr.length - 1) return
  ;[arr[idx], arr[idx + 1]] = [arr[idx + 1], arr[idx]]
}

// State for compatible repos dropdown (group member selection)
const compatibleRepos = ref<RepoListItem[]>([])
const filteredRepos = ref<RepoListItem[]>([])

/**
 * Given a group type like "maven-group", return the compatible member types.
 * Rule: strip "-group" -> base; compatible = [base, base + "-proxy"]
 */
function compatibleTypes(groupType: string): string[] {
  const base = groupType.replace(/-group$/, '')
  return [base, `${base}-proxy`]
}

/**
 * Fetch repos compatible with the current group type from the API.
 */
async function fetchCompatibleRepos() {
  if (!repoType.value?.endsWith('-group')) return
  const types = compatibleTypes(repoType.value)
  try {
    const resp = await listRepos({ size: 500 })
    const all: RepoListItem[] = resp.items ?? []
    compatibleRepos.value = all.filter(r => types.includes(r.type))
  } catch (e) {
    console.error('[RepoConfigForm]', 'Failed to fetch compatible repos', e)
    compatibleRepos.value = []
  }
}

/**
 * PrimeVue AutoComplete completeMethod — filters the pre-fetched list client-side.
 */
function searchRepos(event: { query: string }) {
  const q = event.query.toLowerCase()
  filteredRepos.value = compatibleRepos.value.filter(
    r => !groupMembers.value.includes(r.name) && r.name.toLowerCase().includes(q)
  )
}

// Create-member modal state
const showCreateMemberDialog = ref(false)
const newMemberType = ref('')
const newMemberName = ref('')
const newMemberCreating = ref(false)
const newMemberStorageType = ref<'fs' | 's3'>('fs')
const newMemberStoragePath = ref('/var/pantera/data')
const newMemberS3Alias = ref('')
const newMemberRemoteUrl = ref('')
const newMemberRemoteUsername = ref('')
const newMemberRemotePassword = ref('')

const newMemberIsProxy = computed(() => newMemberType.value.endsWith('-proxy'))

const canCreateMember = computed<boolean>(() => {
  if (!newMemberName.value || !newMemberType.value) return false
  if (newMemberStorageType.value === 'fs' && !newMemberStoragePath.value.trim()) return false
  if (newMemberStorageType.value === 's3' && !newMemberS3Alias.value) return false
  if (newMemberIsProxy.value && !newMemberRemoteUrl.value.trim()) return false
  return true
})

function resetNewMemberFields() {
  newMemberType.value = ''
  newMemberName.value = ''
  newMemberStorageType.value = 'fs'
  newMemberStoragePath.value = '/var/pantera/data'
  newMemberS3Alias.value = ''
  newMemberRemoteUrl.value = ''
  newMemberRemoteUsername.value = ''
  newMemberRemotePassword.value = ''
}

async function createMemberRepo() {
  if (!canCreateMember.value) return
  newMemberCreating.value = true
  try {
    const { putRepo } = await import('@/api/repos')
    const storage: RepoConfigEnvelope['repo']['storage'] =
      newMemberStorageType.value === 's3'
        ? newMemberS3Alias.value
        : { type: 'fs', path: newMemberStoragePath.value.trim() }
    const memberRepo: RepoConfigEnvelope['repo'] = {
      type: newMemberType.value,
      storage,
    }
    if (newMemberIsProxy.value) {
      const remote: { url: string; username?: string; password?: string } = {
        url: newMemberRemoteUrl.value.trim(),
      }
      if (newMemberRemoteUsername.value.trim()) {
        remote.username = newMemberRemoteUsername.value.trim()
        remote.password = newMemberRemotePassword.value
      }
      memberRepo.remotes = [remote]
    }
    await putRepo(newMemberName.value, { repo: memberRepo })
    groupMembers.value.push(newMemberName.value)
    await fetchCompatibleRepos()
    showCreateMemberDialog.value = false
    resetNewMemberFields()
  } catch (e: unknown) {
    console.error('[RepoConfigForm]', 'Failed to create member repo', e)
  } finally {
    newMemberCreating.value = false
  }
}

function cancelCreateMember() {
  showCreateMemberDialog.value = false
  resetNewMemberFields()
}

// Cooldown window stored in the repository config (`cooldown.duration`,
// ISO-8601), edited in the short form (`30d`). A parent may own both values.
const cooldownEnabled = defineModel<boolean>('cooldownEnabled', { default: false })
const cooldownWindow = defineModel<string>('cooldownWindow', { default: '30d' })
const cooldownDuration = computed(() => shortToIsoDuration(cooldownWindow.value) ?? '')

// Anonymous access (per-repo flags — exposed as an "Access" card below).
// Defaults are filled in from the repo type during decomposeConfig() when the
// server-side payload doesn't carry explicit values.
const anonymousRead = ref(false)
const anonymousWrite = ref(false)

// Immutable artifacts (per-repo `immutable` flag). A missing key means true on
// the server, so new repos start checked; only an explicit false loads off.
const immutableArtifacts = ref(true)

// Tag refresh age of a docker-proxy (`repo.tag_refresh_seconds`): seconds a
// cached image tag is served before the upstream is asked whether it moved.
// null (an empty field) means the global setting applies, and the key is
// left out of the config.
const tagRefreshSeconds = ref<number | null>(null)
/** Largest age the server accepts: a year. */
const TAG_REFRESH_MAX = 31_536_000

// Metadata refresh of a file-proxy (`repo.metadata_paths`, `repo.metadata_max_age`):
// the patterns are edited as text, one glob per line; empty fields leave the
// keys out of the config, and the global settings apply. The global values
// are shown as placeholders.
const metadataPaths = ref('')
const metadataMaxAge = ref('')
const globalMetadataPaths = ref('**/index.json')
const globalMetadataMaxAge = ref('PT2H')
/** A positive-looking ISO-8601 duration such as PT2H or P1D; the server decides about zero. */
const ISO_DURATION = /^P(?=\d|T\d)(\d+D)?(T(?=\d)(\d+H)?(\d+M)?(\d+(\.\d+)?S)?)?$/

/** The patterns as a list: one per line, trimmed, blank lines dropped. */
function metadataPatternList(): string[] {
  return metadataPaths.value.split('\n').map(l => l.trim()).filter(Boolean)
}

// Computed type flags
const isProxy = computed(() => repoType.value.endsWith('-proxy'))
const isGroup = computed(() => repoType.value.endsWith('-group'))
// `anonymous_write` is allowed on hosted repositories only; the server answers
// 400 for a proxy or a group.
const isHosted = computed(() => !isProxy.value && !isGroup.value)

// Terraform and OpenTofu fetch provider packages from the download URLs the
// registry names, without credentials, so the server refuses a terraform-proxy
// saved without anonymous reads. The box is forced on and cannot be cleared.
const isTerraform = computed(() => repoType.value === 'terraform-proxy')
watch(isTerraform, forced => {
  if (forced) anonymousRead.value = true
})

// Anonymous read on a group decides for everything read through it, whatever
// the members' own flags say. Turning it on asks first, listing the members.
const anonReadGroupVisible = ref(false)

function onAnonymousReadChange(value: boolean) {
  if (value && isGroup.value) {
    anonReadGroupVisible.value = true
    return
  }
  anonymousRead.value = value
}

function confirmAnonymousReadGroup() {
  anonReadGroupVisible.value = false
  anonymousRead.value = true
}

function cancelAnonymousReadGroup() {
  anonReadGroupVisible.value = false
  anonymousRead.value = false
}

// `immutable` governs published artifacts of hosted repositories only. Proxies
// and groups never accept uploads, and docker tag moves are governed by the
// `overwrite` permission action instead.
const supportsImmutable = computed(() =>
  !isProxy.value && !isGroup.value && repoType.value !== 'docker',
)

// The tag refresh age applies to docker proxies only.
const isDockerProxy = computed(() => repoType.value === 'docker-proxy')

// A set age must be a whole number from 0 to a year; the server refuses
// anything else with 400.
const tagRefreshInvalid = computed(() => {
  const seconds = tagRefreshSeconds.value
  return isDockerProxy.value && seconds !== null
    && (!Number.isInteger(seconds) || seconds < 0 || seconds > TAG_REFRESH_MAX)
})

// The metadata refresh applies to file proxies only.
const isFileProxy = computed(() => repoType.value === 'file-proxy')

// A set period must be an ISO-8601 duration and a pattern needs closed
// brackets; the server refuses anything else with 400.
const metadataInvalid = computed(() => {
  if (!isFileProxy.value) return false
  const age = metadataMaxAge.value.trim()
  if (age !== '' && !ISO_DURATION.test(age)) return true
  return metadataPatternList().some(glob =>
    (glob.match(/[[{]/g) ?? []).length !== (glob.match(/[\]}]/g) ?? []).length)
})

const repoTypes = REPO_TYPE_CREATE_OPTIONS

// ---------------------------------------------------------------------------
// Validation
// ---------------------------------------------------------------------------
const isValid = computed<boolean>(() => {
  if (!repoType.value) return false
  if (isProxy.value && !remotes.value.some(r => r.url.trim())) return false
  if (isGroup.value && groupMembers.value.length === 0) return false
  if (cooldownEnabled.value && !cooldownDuration.value) return false
  if (baseUrlInvalid.value) return false
  if (tagRefreshInvalid.value) return false
  if (metadataInvalid.value) return false
  return true
})

watch(isValid, v => emit('valid-change', v), { immediate: true })

// The global settings are only shown as placeholders; a failure (an admin-only
// endpoint) leaves the built-in defaults in place.
watch(isFileProxy, async (yes) => {
  if (!yes) return
  try {
    const global = await getFileProxyMetadataSettings()
    if (global.file_proxy_metadata_paths) {
      globalMetadataPaths.value = global.file_proxy_metadata_paths.join('\n')
    }
    if (global.file_proxy_metadata_max_age) {
      globalMetadataMaxAge.value = global.file_proxy_metadata_max_age
    }
  } catch {
    // keep the built-in defaults
  }
}, { immediate: true })

// ---------------------------------------------------------------------------
// Storage aliases
// ---------------------------------------------------------------------------
async function loadStorages() {
  try {
    allStorages.value = await listStorages()
  } catch { /* ignore */ }
}

async function handleCreateS3Alias() {
  if (!s3AliasName.value || !s3Bucket.value || !s3Region.value) return
  try {
    await putStorage(s3AliasName.value, {
      type: 's3',
      bucket: s3Bucket.value,
      region: s3Region.value,
      endpoint: s3Endpoint.value || undefined,
    })
    notify.success('S3 storage created', s3AliasName.value)
    selectedS3Alias.value = s3AliasName.value
    creatingNewS3.value = false
    await loadStorages()
  } catch {
    notify.error('Failed to create S3 storage')
  }
}

onMounted(() => {
  loadStorages()
  if (repoType.value?.endsWith('-group')) fetchCompatibleRepos()
})

// Reset derivative proxy/group fields when type changes (only in create mode)
watch(repoType, () => {
  if (!props.readOnlyType) {
    remotes.value = [{ url: '', username: '', password: '' }]
    groupMembers.value = []
    routingRules.value = []
  }
  fetchCompatibleRepos()
})

// Reset S3 sub-fields when storage type switches
watch(storageType, (val) => {
  if (val === 's3') {
    selectedS3Alias.value = ''
    creatingNewS3.value = false
  }
})

// ---------------------------------------------------------------------------
// Decompose: initial-config → individual refs
// ---------------------------------------------------------------------------
function decomposeConfig(raw: RepoConfigEnvelope) {
  const repo = raw.repo

  repoType.value = repo.type ?? 'file'

  // Repo-level client-facing base URL, and every key this form does not model.
  clientBaseUrl.value = typeof repo.url === 'string' ? repo.url : ''
  hadStorage.value = repo.storage !== undefined && repo.storage !== null
  const preserved: Record<string, unknown> = {}
  for (const [key, value] of Object.entries(repo)) {
    if (!OWNED_KEYS.includes(key)) preserved[key] = value
  }
  preservedKeys.value = preserved

  // Anonymous access is deny-by-default for every repo type. An admin
  // must explicitly enable anonymous reads (typical for curlable
  // public-mirror proxies) or anonymous writes (rare; usually wrong).
  // Matches the backend RepositorySlices.anonymousPolicy contract.
  anonymousRead.value  = isTerraform.value || (repo.anonymous_read ?? false)
  anonymousWrite.value = repo.anonymous_write ?? false

  // Missing ⇒ immutable (server default). Tolerate a string "false" from
  // hand-edited YAML/JSON configs. Without an `immutable` key the deprecated
  // maven alias `releaseImmutable` is honoured, exactly as the server does.
  const rawImmutable: unknown = 'immutable' in repo
    ? repo.immutable
    : repo.releaseImmutable
  immutableArtifacts.value = !(rawImmutable === false
    || (typeof rawImmutable === 'string' && rawImmutable.trim().toLowerCase() === 'false'))

  // A number from the server; tolerate digits in a string from a YAML file.
  const rawTagRefresh: unknown = repo.tag_refresh_seconds
  if (typeof rawTagRefresh === 'number') {
    tagRefreshSeconds.value = rawTagRefresh
  } else if (typeof rawTagRefresh === 'string' && /^\s*\d+\s*$/.test(rawTagRefresh)) {
    tagRefreshSeconds.value = Number(rawTagRefresh.trim())
  } else {
    tagRefreshSeconds.value = null
  }

  // A list of globs and an ISO-8601 string from the server.
  const rawPaths: unknown = repo.metadata_paths
  metadataPaths.value = Array.isArray(rawPaths)
    ? rawPaths.filter((g): g is string => typeof g === 'string').join('\n')
    : ''
  metadataMaxAge.value = typeof repo.metadata_max_age === 'string' ? repo.metadata_max_age : ''

  // Storage
  if (typeof repo.storage === 'string') {
    storageType.value = 's3'
    selectedS3Alias.value = repo.storage
  } else if (repo.storage?.type === 'fs') {
    storageType.value = 'fs'
    storagePath.value = repo.storage.path ?? ''
  } else if (repo.storage?.type === 's3') {
    storageType.value = 's3'
    // Inline S3 — treat as "new" so the user can review the fields.
    // We store the values but don't try to create an alias automatically.
    s3Bucket.value = repo.storage.bucket ?? ''
    s3Region.value = repo.storage.region ?? ''
    s3Endpoint.value = repo.storage.endpoint ?? ''
  }

  // Remotes (proxy repos store [{url, username?, password?}, ...] — can be multiple)
  if (Array.isArray(repo.remotes)
      && repo.remotes.length > 0
      && typeof repo.remotes[0] === 'object' && 'url' in (repo.remotes[0] as object)) {
    remotes.value = (repo.remotes as Array<{ url?: string; username?: string; password?: string }>)
      .map(r => ({
        url: r.url ?? '',
        username: r.username ?? '',
        password: r.password ?? '',
      }))
    if (remotes.value.length === 0) {
      remotes.value = [{ url: '', username: '', password: '' }]
    }
  } else {
    remotes.value = [{ url: '', username: '', password: '' }]
  }

  // Members (group repos — stored as array of name strings in the members field,
  // or — on older server versions — as an array of strings in the remotes field)
  const members: string[] = []
  if (Array.isArray(repo.members)) {
    for (const m of repo.members) {
      if (typeof m === 'string') members.push(m)
    }
  } else if (Array.isArray(repo.remotes)) {
    for (const m of repo.remotes) {
      if (typeof m === 'string') members.push(m)
    }
  }
  groupMembers.value = members

  // Routing rules: shown from the stored list; the stored value itself stays
  // in preservedKeys.
  routingRules.value = [...rulesOf(repo.routing)]
  loadedRouting.value = JSON.stringify(routingRules.value)

  // Cooldown
  cooldownEnabled.value = !!repo.cooldown
  cooldownWindow.value = isoToShortDuration(repo.cooldown?.duration ?? 'P30D')
}

// Watch initialConfig and decompose whenever it arrives (handles async load).
// After decomposing, emit the built config so the parent sees a valid envelope
// without requiring the user to touch a field first — otherwise an untouched
// form leaves the parent's config at null and the create button sends a body
// with no storage.
watch(() => props.initialConfig, (val) => {
  if (val) {
    decomposeConfig(val)
    emitConfig()
  }
}, { immediate: true })

// ---------------------------------------------------------------------------
// Build: individual refs → RepoConfigEnvelope
// ---------------------------------------------------------------------------
function buildConfig(): RepoConfigEnvelope {
  let storage: RepoConfigEnvelope['repo']['storage']

  if (storageType.value === 's3' && selectedS3Alias.value) {
    storage = selectedS3Alias.value
  } else if (storageType.value === 's3' && (s3Bucket.value || creatingNewS3.value)) {
    storage = {
      type: 's3',
      bucket: s3Bucket.value || undefined,
      region: s3Region.value || undefined,
      endpoint: s3Endpoint.value || undefined,
    }
  } else {
    // fs or fallback
    storage = { type: 'fs', path: storagePath.value }
  }

  // Spread the preserved keys FIRST so the owned keys below always win.
  const repo: RepoConfigEnvelope['repo'] = {
    ...preservedKeys.value,
    type: repoType.value,
  }

  // A group repo has no storage of its own; only emit one if the loaded
  // config actually had it, so saving never invents a storage block.
  if (!isGroup.value || hadStorage.value) {
    repo.storage = storage
  }

  // Repo-level base URL: emitted only when non-empty, so clearing the field
  // removes the key (and hands base-URL derivation back to the server).
  const base = clientBaseUrl.value.trim()
  if (base) {
    repo.url = base
  } else {
    delete repo.url
  }

  if (isProxy.value) {
    // Emit every non-empty remote entry, preserving order. Multi-remote proxies
    // (fallback upstreams) are fully round-tripped.
    const built = remotes.value
      .filter(r => r.url.trim())
      .map(r => {
        const out: { url: string; username?: string; password?: string } = { url: r.url.trim() }
        if (r.username.trim()) {
          out.username = r.username.trim()
          out.password = r.password
        }
        return out
      })
    if (built.length > 0) repo.remotes = built
  }

  if (isGroup.value && groupMembers.value.length > 0) {
    const members = groupMembers.value
      .map(m => m.trim())
      .filter(Boolean)
    repo.members = members
  }

  // Changed rules replace the stored ones; an empty list removes the key.
  if (isGroup.value && routingChanged.value) {
    if (routingRules.value.length > 0) {
      repo.routing = [...routingRules.value]
    } else {
      delete repo.routing
    }
  }

  if (cooldownEnabled.value && cooldownDuration.value) {
    repo.cooldown = { duration: cooldownDuration.value }
  }

  // Always emit both anonymous-access fields explicitly. If we omitted them
  // and only sent the type, a later type change on the server side would flip
  // the effective default policy (e.g. switching from -proxy to hosted would
  // silently close down anonymous reads). Emitting the current resolved
  // values makes the operator's intent persistent.
  repo.anonymous_read  = anonymousRead.value || isTerraform.value
  repo.anonymous_write = isHosted.value && anonymousWrite.value

  // Emitted explicitly for every type it governs, so the operator's choice is
  // persisted rather than left to the server default. For proxy/group/docker
  // nothing is added (a pre-existing value stays via preservedKeys).
  if (supportsImmutable.value) {
    repo.immutable = immutableArtifacts.value
    // `immutable` supersedes the deprecated maven alias; drop it so the
    // stored config carries a single source of truth.
    delete repo.releaseImmutable
  }

  // Docker proxies: the age when one is set; an empty field removes the key,
  // so the global setting applies. Other types keep a stray value untouched.
  if (isDockerProxy.value) {
    if (tagRefreshSeconds.value !== null) {
      repo.tag_refresh_seconds = tagRefreshSeconds.value
    } else {
      delete repo.tag_refresh_seconds
    }
  }

  // File proxies: the patterns and the period when set; an empty field
  // removes its key, so the global setting applies. Other types keep a stray
  // value untouched.
  if (isFileProxy.value) {
    const globs = metadataPatternList()
    if (globs.length > 0) {
      repo.metadata_paths = globs
    } else {
      delete repo.metadata_paths
    }
    if (metadataMaxAge.value.trim() !== '') {
      repo.metadata_max_age = metadataMaxAge.value.trim()
    } else {
      delete repo.metadata_max_age
    }
  }

  return { repo }
}

// Emit updated config on any field change
function emitConfig() {
  emit('update:config', buildConfig())
}

// Watch all individual form fields and re-emit the built config.
// Arrays/objects are watched deep to catch edits within remote entries.
watch(
  [
    repoType, storageType, storagePath, selectedS3Alias,
    s3Bucket, s3Region, s3Endpoint,
    cooldownEnabled, cooldownDuration,
    anonymousRead, anonymousWrite,
    immutableArtifacts,
    tagRefreshSeconds,
    metadataPaths, metadataMaxAge,
    clientBaseUrl,
  ],
  () => { emitConfig() },
)
watch(remotes, () => { emitConfig() }, { deep: true })
watch(groupMembers, () => { emitConfig() }, { deep: true })
watch(routingRules, () => { emitConfig() })

// Exposed so tests and parent views can read the resolved per-repo policy
// flags without round-tripping through emitted config payloads.
defineExpose({
  cooldownEnabled,
  cooldownDuration,
  anonymousRead,
  anonymousWrite,
  immutableArtifacts,
  supportsImmutable,
  tagRefreshSeconds,
  isDockerProxy,
  metadataPaths,
  metadataMaxAge,
  isFileProxy,
})
</script>

<template>
  <!-- Storage -->
  <Card class="shadow-sm">
    <template #title>Storage</template>
    <template #content>
      <div class="space-y-3">
        <div v-if="!readOnlyType">
          <label class="block text-sm font-medium mb-1">Type</label>
          <Select
            v-model="repoType"
            :options="repoTypes"
            option-label="label"
            option-value="value"
            placeholder="Select type"
            class="w-full"
          />
        </div>

        <div>
          <label class="block text-xs text-gray-500 mb-1">Storage Type</label>
          <Select v-model="storageType" :options="['fs', 's3']" class="w-full" />
        </div>

        <div v-if="storageType === 'fs'">
          <label class="block text-xs text-gray-500 mb-1">Path</label>
          <InputText v-model="storagePath" placeholder="/var/pantera/data" class="w-full" />
        </div>

        <!-- S3: select existing alias or create new -->
        <template v-if="storageType === 's3'">
          <div v-if="s3Storages.length > 0 && !creatingNewS3">
            <label class="block text-xs text-gray-500 mb-1">S3 Storage</label>
            <Select
              v-model="selectedS3Alias"
              :options="s3Storages.map(s => s.name)"
              placeholder="Select S3 storage"
              class="w-full"
            />
            <p class="text-xs text-gray-400 mt-1">
              Or
              <button type="button" class="text-blue-500 hover:underline" @click="creatingNewS3 = true">
                create a new S3 storage
              </button>
            </p>
          </div>
          <div v-else>
            <p v-if="s3Storages.length === 0 && !creatingNewS3" class="text-sm text-gray-500 mb-2">
              No S3 storages configured yet. Create one below:
            </p>
            <div class="space-y-2">
              <div>
                <label class="block text-xs text-gray-500 mb-1">Alias Name</label>
                <InputText v-model="s3AliasName" placeholder="my-s3-storage" class="w-full" />
              </div>
              <div>
                <label class="block text-xs text-gray-500 mb-1">Bucket</label>
                <InputText v-model="s3Bucket" placeholder="my-bucket" class="w-full" />
              </div>
              <div>
                <label class="block text-xs text-gray-500 mb-1">Region</label>
                <InputText v-model="s3Region" placeholder="eu-west-1" class="w-full" />
              </div>
              <div>
                <label class="block text-xs text-gray-500 mb-1">Endpoint (optional)</label>
                <InputText v-model="s3Endpoint" :placeholder="S3_ENDPOINT_PLACEHOLDER" class="w-full" />
              </div>
              <div class="flex gap-2">
                <Button
                  label="Create S3 Storage"
                  size="small"
                  :disabled="!s3AliasName || !s3Bucket || !s3Region"
                  @click="handleCreateS3Alias"
                />
                <Button
                  v-if="s3Storages.length > 0"
                  label="Cancel"
                  severity="secondary"
                  text
                  size="small"
                  @click="creatingNewS3 = false"
                />
              </div>
            </div>
          </div>
        </template>
      </div>
    </template>
  </Card>

  <!-- Client-facing base URL of this repository (repo.url) -->
  <Card class="shadow-sm">
    <template #title>Client-Facing Base URL</template>
    <template #content>
      <div class="space-y-2">
        <label class="block text-xs text-gray-500 mb-1">
          Base URL (optional — this is NOT an upstream)
        </label>
        <InputText
          v-model="clientBaseUrl"
          class="w-full"
          :placeholder="BASE_URL_PLACEHOLDER"
        />
        <p v-if="baseUrlInvalid" class="text-xs text-red-400">
          Must be an absolute <code>http://</code> or <code>https://</code> URL.
        </p>
        <p class="text-xs text-gray-400">
          The absolute prefix Pantera embeds in the links this repository emits
          (npm <code>dist.tarball</code>, Composer provider URLs, Helm chart
          URLs). When set it pins those links to this host for every client,
          overriding the <code>client_base_url</code> admin setting and
          <code>Host</code>/<code>X-Forwarded-*</code> derivation — leave it
          empty if you serve the same repository over more than one domain.
          Required for local <code>helm</code>, <code>nuget</code> and
          <code>conda</code> repositories, whose adapters build absolute URLs
          directly.
        </p>
      </div>
    </template>
  </Card>

  <!-- Proxy: Remote upstreams (list of fallback URLs) -->
  <Card v-if="isProxy" class="shadow-sm">
    <template #title>
      <div class="flex items-center justify-between">
        <span>Remote Upstreams</span>
        <span class="text-xs font-normal text-gray-500">
          {{ remotes.length }} {{ remotes.length === 1 ? 'remote' : 'remotes' }}
        </span>
      </div>
    </template>
    <template #content>
      <p class="text-xs text-gray-500 mb-3">
        Multiple remotes act as fallbacks: if the first returns 4xx/5xx, the next is tried in order.
      </p>
      <div class="space-y-3">
        <div
          v-for="(remote, idx) in remotes"
          :key="idx"
          class="border border-gray-200 dark:border-gray-700 rounded-md p-3 space-y-2 bg-gray-50 dark:bg-gray-800/50"
        >
          <div class="flex items-center justify-between">
            <span class="text-xs font-semibold text-gray-600 dark:text-gray-400">
              Remote #{{ idx + 1 }}
            </span>
            <Button
              icon="pi pi-times"
              severity="danger"
              text
              rounded
              size="small"
              :disabled="remotes.length === 1 && !remote.url && !remote.username"
              :aria-label="`Remove remote ${idx + 1}`"
              @click="removeRemote(idx)"
            />
          </div>
          <div>
            <label class="block text-xs text-gray-500 mb-1">URL</label>
            <InputText
              v-model="remote.url"
              :placeholder="REMOTE_URL_PLACEHOLDER"
              class="w-full"
            />
          </div>
          <div class="grid grid-cols-2 gap-2">
            <div>
              <label class="block text-xs text-gray-500 mb-1">Username (optional)</label>
              <InputText
                v-model="remote.username"
                placeholder="Anonymous"
                class="w-full"
                autocomplete="off"
              />
            </div>
            <div v-if="remote.username">
              <label class="block text-xs text-gray-500 mb-1">Password</label>
              <InputText
                v-model="remote.password"
                type="password"
                class="w-full"
                autocomplete="new-password"
              />
            </div>
          </div>
        </div>
        <Button
          icon="pi pi-plus"
          label="Add remote"
          severity="secondary"
          outlined
          size="small"
          @click="addRemote"
        />
      </div>
    </template>
  </Card>

  <!-- Group: Members (chips / list editor) -->
  <Card v-if="isGroup" class="shadow-sm">
    <template #title>
      <div class="flex items-center justify-between">
        <span>Group Members</span>
        <span class="text-xs font-normal text-gray-500">
          {{ groupMembers.length }} {{ groupMembers.length === 1 ? 'member' : 'members' }}
        </span>
      </div>
    </template>
    <template #content>
      <p class="text-xs text-gray-500 mb-3">
        Resolution order matters: the first matching member wins. Drag or remove to reorder.
      </p>
      <ul
        v-if="groupMembers.length > 0"
        class="divide-y divide-gray-200 dark:divide-gray-700 border border-gray-200 dark:border-gray-700 rounded-md mb-3"
      >
        <li
          v-for="(member, idx) in groupMembers"
          :key="idx"
          class="flex items-center gap-2 px-3 py-2 bg-white dark:bg-gray-900"
        >
          <span class="text-xs text-gray-400 w-6 tabular-nums">{{ idx + 1 }}.</span>
          <AutoComplete
            v-model="groupMembers[idx]"
            :suggestions="filteredRepos"
            option-label="name"
            field="name"
            placeholder="Search repos..."
            class="flex-1"
            :dropdown="true"
            force-selection
            @complete="searchRepos"
            @item-select="(e: any) => { groupMembers[idx] = e.value.name }"
          >
            <template #option="{ option }">
              <div class="flex items-center gap-2">
                <span>{{ option.name }}</span>
                <Tag :value="option.type" severity="info" class="text-xs" />
              </div>
            </template>
          </AutoComplete>
          <Button
            icon="pi pi-arrow-up"
            text
            rounded
            size="small"
            :disabled="idx === 0"
            :aria-label="`Move ${member || 'member'} up`"
            @click="moveMemberUp(idx)"
          />
          <Button
            icon="pi pi-arrow-down"
            text
            rounded
            size="small"
            :disabled="idx === groupMembers.length - 1"
            :aria-label="`Move ${member || 'member'} down`"
            @click="moveMemberDown(idx)"
          />
          <Button
            icon="pi pi-times"
            severity="danger"
            text
            rounded
            size="small"
            :aria-label="`Remove ${member || 'member'}`"
            @click="removeMember(idx)"
          />
        </li>
      </ul>
      <div v-else class="text-sm text-gray-400 italic mb-3">
        No members yet — add at least one to enable saving.
      </div>
      <div class="flex items-center">
        <Button
          icon="pi pi-plus"
          label="Add member"
          severity="secondary"
          outlined
          size="small"
          @click="addMember"
        />
        <Button
          icon="pi pi-plus-circle"
          label="Create new"
          severity="info"
          outlined
          size="small"
          class="ml-2"
          @click="showCreateMemberDialog = true"
        />
      </div>

      <Dialog
        v-model:visible="showCreateMemberDialog"
        header="Create New Member Repository"
        :modal="true"
        :style="{ width: '500px' }"
        @hide="resetNewMemberFields"
      >
        <div class="flex flex-col gap-4">
          <div>
            <label class="block text-sm font-medium mb-1">Type</label>
            <Select
              v-model="newMemberType"
              :options="compatibleTypes(repoType).map(t => ({ label: t, value: t }))"
              option-label="label"
              option-value="value"
              placeholder="Select type"
              class="w-full"
            />
          </div>
          <div>
            <label class="block text-sm font-medium mb-1">Name</label>
            <InputText v-model="newMemberName" placeholder="e.g. maven-central" class="w-full" />
          </div>
          <div>
            <label class="block text-sm font-medium mb-1">Storage Type</label>
            <Select v-model="newMemberStorageType" :options="['fs', 's3']" class="w-full" />
          </div>
          <div v-if="newMemberStorageType === 'fs'">
            <label class="block text-sm font-medium mb-1">Path</label>
            <InputText
              v-model="newMemberStoragePath"
              placeholder="/var/pantera/data"
              class="w-full"
            />
          </div>
          <div v-else-if="newMemberStorageType === 's3'">
            <label class="block text-sm font-medium mb-1">S3 Storage</label>
            <Select
              v-if="s3Storages.length > 0"
              v-model="newMemberS3Alias"
              :options="s3Storages.map(s => s.name)"
              placeholder="Select S3 storage"
              class="w-full"
            />
            <p v-else class="text-xs text-gray-500">
              No S3 storages configured. Create one on the main Create Repository page first,
              or use fs storage here.
            </p>
          </div>

          <template v-if="newMemberIsProxy">
            <div class="border-t border-gray-200 dark:border-gray-700 pt-3">
              <label class="block text-sm font-medium mb-1">Remote URL</label>
              <InputText
                v-model="newMemberRemoteUrl"
                :placeholder="REMOTE_URL_PLACEHOLDER"
                class="w-full"
              />
            </div>
            <div class="grid grid-cols-2 gap-2">
              <div>
                <label class="block text-xs text-gray-500 mb-1">Username (optional)</label>
                <InputText
                  v-model="newMemberRemoteUsername"
                  placeholder="Anonymous"
                  class="w-full"
                  autocomplete="off"
                />
              </div>
              <div v-if="newMemberRemoteUsername">
                <label class="block text-xs text-gray-500 mb-1">Password</label>
                <InputText
                  v-model="newMemberRemotePassword"
                  type="password"
                  class="w-full"
                  autocomplete="new-password"
                />
              </div>
            </div>
          </template>
        </div>
        <template #footer>
          <Button label="Cancel" severity="secondary" @click="cancelCreateMember" />
          <Button
            label="Create & Add"
            icon="pi pi-check"
            :loading="newMemberCreating"
            :disabled="!canCreateMember"
            @click="createMemberRepo"
          />
        </template>
      </Dialog>

      <Dialog
        v-model:visible="memberRemovalVisible"
        header="Remove member"
        modal
        :style="{ width: '30rem' }"
      >
        <div class="space-y-2 text-sm" data-testid="member-remove-dialog">
          <p>
            Remove <strong class="font-mono">{{ memberRemoval.name }}</strong> from the group?
          </p>
          <p class="text-gray-500">
            {{ memberRemoval.rules }} routing {{ memberRemoval.rules === 1 ? 'rule names' : 'rules name' }}
            this member. {{ memberRemoval.rules === 1 ? 'It is' : 'They are' }} removed with it:
            a rule cannot name a repository that is not a member.
          </p>
        </div>
        <template #footer>
          <Button
            label="Cancel"
            severity="secondary"
            text
            data-testid="member-remove-cancel"
            @click="memberRemovalVisible = false"
          />
          <Button
            :label="memberRemoval.rules === 1 ? 'Remove member and 1 rule' : `Remove member and ${memberRemoval.rules} rules`"
            severity="danger"
            data-testid="member-remove-confirm"
            @click="confirmMemberRemoval"
          />
        </template>
      </Dialog>
    </template>
  </Card>

  <!-- Group: Routing rules -->
  <RepoRoutingRules
    v-if="isGroup"
    v-model:rules="routingRules"
    :repo-name="repoName ?? ''"
    :members="memberNames"
    :save-error="saveError ?? ''"
  />

  <!-- Cooldown (proxy only) -->
  <Card v-if="isProxy && !hideCooldown" class="shadow-sm">
    <template #title>Cooldown</template>
    <template #content>
      <div class="space-y-3">
        <div class="flex items-center gap-2">
          <Checkbox v-model="cooldownEnabled" :binary="true" input-id="cdEnabled" />
          <label for="cdEnabled" class="text-sm cursor-pointer">Enable cooldown period</label>
        </div>
        <div v-if="cooldownEnabled">
          <label for="cdWindow" class="block text-xs text-gray-500 mb-1">Minimum allowed age</label>
          <InputText id="cdWindow" v-model="cooldownWindow" placeholder="30d" class="w-48" :invalid="!cooldownDuration" />
          <p class="text-xs text-gray-400 mt-1">e.g. 7d, 24h, 30m</p>
        </div>
      </div>
    </template>
  </Card>

  <!-- Tag refresh (docker-proxy only) -->
  <Card v-if="isDockerProxy" class="shadow-sm" data-testid="tag-refresh-card">
    <template #title>Tag refresh</template>
    <template #content>
      <div class="space-y-2">
        <label for="tagRefreshSeconds" class="block text-xs text-gray-500 mb-1">
          Tag refresh (seconds)
        </label>
        <InputNumber
          v-model="tagRefreshSeconds"
          input-id="tagRefreshSeconds"
          :min="0"
          :max="TAG_REFRESH_MAX"
          :use-grouping="false"
          placeholder="Global setting"
          class="w-48"
          :invalid="tagRefreshInvalid"
        />
        <p class="text-xs text-gray-400">
          How long a cached image tag (e.g. <code>latest</code>) is served before Pantera
          asks the upstream with a HEAD whether the tag moved. From 0 (every request) to
          31536000 (a year). Empty uses the global setting (System Settings, Docker Proxy
          Tags; default 3600).
        </p>
      </div>
    </template>
  </Card>

  <!-- Metadata refresh (file-proxy only) -->
  <Card v-if="isFileProxy" class="shadow-sm" data-testid="metadata-card">
    <template #title>Metadata refresh</template>
    <template #content>
      <div class="space-y-3">
        <div>
          <label for="metadataPaths" class="block text-xs text-gray-500 mb-1">
            Metadata patterns
          </label>
          <Textarea
            id="metadataPaths"
            v-model="metadataPaths"
            rows="3"
            :placeholder="globalMetadataPaths"
            class="w-full font-mono text-sm"
          />
          <p class="text-xs text-gray-400">
            One glob per line, relative to the repository root (a pattern starting with
            <code>**/</code> also matches at the root). A file matching one is refreshed in
            the background once its stored copy is older than the refresh period; the stored
            copy is served meanwhile. Metadata is not held by cooldown. Empty uses the global
            setting (System Settings, File proxy metadata).
          </p>
        </div>
        <div>
          <label for="metadataMaxAge" class="block text-xs text-gray-500 mb-1">
            Refresh period
          </label>
          <InputText
            id="metadataMaxAge"
            v-model="metadataMaxAge"
            :placeholder="globalMetadataMaxAge"
            class="w-48"
            :invalid="metadataInvalid"
          />
          <p class="text-xs text-gray-400">
            ISO-8601 duration, for example <code>PT30M</code>, <code>PT2H</code> or
            <code>P1D</code>. Empty uses the global setting.
          </p>
        </div>
      </div>
    </template>
  </Card>

  <!-- Publishing (immutable artifacts — hosted, non-docker repos only) -->
  <Card v-if="supportsImmutable" class="shadow-sm">
    <template #title>Publishing</template>
    <template #content>
      <div class="space-y-3">
        <div class="flex items-center gap-2">
          <Checkbox v-model="immutableArtifacts" :binary="true" input-id="immutableArtifacts" />
          <label for="immutableArtifacts" class="text-sm cursor-pointer">
            Immutable artifacts
          </label>
        </div>
        <p class="text-xs text-gray-400">
          When on, a published artifact can't be overwritten — re-uploading an
          existing version is refused (typically <code>409 Conflict</code>). Users with
          delete permission can still delete it. When off, users with write
          permission can overwrite.
        </p>
      </div>
    </template>
  </Card>

  <!-- Access (anonymous reads / writes — applies to every repo type) -->
  <Card class="shadow-sm">
    <template #title>Access</template>
    <template #content>
      <div class="space-y-3">
        <div class="flex items-center gap-2">
          <Checkbox
            :model-value="anonymousRead"
            :binary="true"
            input-id="anonRead"
            :disabled="isTerraform"
            @update:model-value="onAnonymousReadChange"
          />
          <label for="anonRead" class="text-sm cursor-pointer">
            Allow anonymous reads (no Authorization header)
          </label>
        </div>
        <div v-if="isHosted" class="flex items-center gap-2">
          <Checkbox v-model="anonymousWrite" :binary="true" input-id="anonWrite" />
          <label for="anonWrite" class="text-sm cursor-pointer">
            Allow anonymous uploads (never deletes)
          </label>
        </div>
        <p v-else class="text-xs text-gray-400">
          Anonymous uploads are allowed on hosted repositories only.
        </p>
        <p v-if="isTerraform" class="text-xs text-gray-400">
          Terraform and OpenTofu fetch provider packages without credentials, so anonymous reads
          are always on for this type. Access is still limited by network policy and by the
          cooldown and signature checks.
        </p>
        <p v-if="isGroup" class="text-xs text-gray-400">
          On a group this setting decides for everything read through it; the
          members' own settings do not matter for reads through the group.
        </p>
        <p class="text-xs text-gray-400">
          When disabled, unauthenticated requests get
          <code>401 Unauthorized</code> with
          <code>WWW-Authenticate: Basic realm=&quot;pantera&quot;</code>
          so package managers (mvn, npm, pip, docker) prompt for credentials.
        </p>
      </div>
    </template>
  </Card>

  <Dialog
    v-model:visible="anonReadGroupVisible"
    header="Allow anonymous reads on this group"
    modal
    :style="{ width: '30rem' }"
  >
    <div class="space-y-2 text-sm" data-testid="anon-read-group-dialog">
      <p>
        Anyone without credentials will be able to read everything served
        through this group, including the content of these members, whatever
        their own anonymous read settings are:
      </p>
      <ul class="list-disc pl-5 font-mono">
        <li v-for="m in memberNames" :key="m">{{ m }}</li>
      </ul>
    </div>
    <template #footer>
      <Button
        label="Cancel"
        severity="secondary"
        text
        data-testid="anon-read-group-cancel"
        @click="cancelAnonymousReadGroup"
      />
      <Button
        label="Allow anonymous reads"
        severity="danger"
        data-testid="anon-read-group-confirm"
        @click="confirmAnonymousReadGroup"
      />
    </template>
  </Dialog>
</template>
