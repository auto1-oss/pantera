<script setup lang="ts">
import { onMounted, ref, computed } from 'vue'
import {
  listPgpKeys, listPgpScopes, uploadPgpKey, approvePgpKey, deletePgpKey, markPgpScope,
} from '@/api/auth'
import { useNotificationStore } from '@/stores/notifications'
import { useConfirmDelete } from '@/composables/useConfirmDelete'
import AppLayout from '@/components/layout/AppLayout.vue'
import InfoTip from '@/components/common/InfoTip.vue'
import DataTable from 'primevue/datatable'
import Column from 'primevue/column'
import Button from 'primevue/button'
import InputText from 'primevue/inputtext'
import SelectButton from 'primevue/selectbutton'
import Textarea from 'primevue/textarea'
import Dialog from 'primevue/dialog'
import type { PgpKey, PgpScopeMark } from '@/types'

const notify = useNotificationStore()
const { visible: delVisible, targetName, confirm: confirmDel, accept: acceptDel, reject: rejectDel } = useConfirmDelete()
const { visible: forceVisible, targetName: forceTarget, confirm: confirmForce, accept: acceptForce, reject: rejectForce } = useConfirmDelete()

const { visible: markVisible, targetName: markTarget, confirm: confirmMark, accept: acceptMark, reject: rejectMark } = useConfirmDelete()

// Help shown in the info tooltips.
const PAGE_HELP = 'Each Terraform provider namespace has its own keys, in the scope'
  + ' terraform:<registry host>/<namespace>; Maven and Gradle repositories that check signatures use'
  + ' the keys in maven. The first key a namespace signs with is trusted automatically, and a new key'
  + ' after that waits here for approval. HashiCorp downloads under /releases/ are checked against the'
  + ' terraform:registry.terraform.io/hashicorp keys.'
const WAITING_HELP = 'Downloads from these scopes are refused until you decide. Approve a new key to'
  + ' trust it, or allow unsigned packages for a namespace that does not sign its releases.'
const ALLOWED_HELP = 'Packages from these scopes are served without a signature. Packages that carry'
  + ' a signature are still verified.'
const KIND_HELP = 'Maven: for Maven and Gradle repositories with signature checks on; only keys added'
  + " here count. Terraform: the key of one provider namespace. HashiCorp's /releases/ downloads use"
  + ' registry.terraform.io/hashicorp.'
const KEY_HELP = 'One ASCII-armored public key, up to 64 KiB, as exported by gpg --armor --export <key id>.'

/** A scope cut after each ':' and '/', where a long scope may wrap. */
function scopeParts(scope: string): string[] {
  return scope.split(/(?<=[:/])/)
}

/** Who added a trusted key: keys trusted on first use carry no user. */
function addedBy(key: PgpKey): string {
  return key.uploaded_by === 'first-use' ? 'Automatic' : key.uploaded_by
}

const keys = ref<PgpKey[]>([])
const scopes = ref<PgpScopeMark[]>([])
const loading = ref(false)
const loadError = ref('')

/** A line of the "Waiting for approval" table: a pending key or a scope that asked for a package without a signature. */
interface WaitingRow {
  id: string
  scope: string
  key: PgpKey | null
  requestedFor: string | null
  since: string
}

const waiting = computed<WaitingRow[]>(() => [
  ...keys.value.filter(k => k.state === 'pending').map(k => ({
    id: `key:${k.scope}:${k.key_id_hex}`, scope: k.scope, key: k,
    requestedFor: k.requested_for, since: k.uploaded_at,
  })),
  ...scopes.value.filter(s => s.mark === 'unsigned_waiting').map(s => ({
    id: `scope:${s.scope}`, scope: s.scope, key: null,
    requestedFor: s.requested_for, since: s.marked_at,
  })),
])
// Row groups need the rows of a scope next to each other; the API sorts, this keeps it so.
const trusted = computed(() => keys.value.filter(k => k.state === 'trusted')
  .sort((a, b) => a.scope.localeCompare(b.scope)))
const allowedUnsigned = computed(() => scopes.value.filter(s => s.mark === 'unsigned_allowed'))

// Add-key dialog state
type ScopeKind = 'maven' | 'terraform'
const SCOPE_KINDS: { label: string, value: ScopeKind }[] = [
  { label: 'Maven', value: 'maven' },
  { label: 'Terraform provider', value: 'terraform' },
]
const formVisible = ref(false)
const formSaving = ref(false)
const formError = ref('')
const scopeKind = ref<ScopeKind>('maven')
const namespace = ref('')
const armoredKey = ref('')
const description = ref('')
// A namespace pasted with its scope prefix is taken as it is.
const namespacePath = computed(() => namespace.value.trim().replace(/^terraform:/i, ''))
const formScope = computed(() => (scopeKind.value === 'maven' ? 'maven' : `terraform:${namespacePath.value}`))
const formValid = computed(() => armoredKey.value.trim().length > 0
  && (scopeKind.value === 'maven' || /^[^\s/]+\/[^\s/]+$/.test(namespacePath.value)))

// Whether the key the confirm dialog asks about is still waiting for approval.
const droppingPending = ref(false)

const UNUSABLE = "This key can't verify signatures: it is revoked, has no valid user ID, or has no key that may sign. It was not approved."
// An add the server refuses as unusable says itself what came of it: a key the scope
// does not hold is not added, the stored copy of a key it holds took the copy's revocations.
const UNUSABLE_ADD = "This key can't verify signatures: it is revoked, has no valid user ID, or has no key that may sign."

function errorCode(err: unknown): string | undefined {
  return (err as { response?: { data?: { error?: string } } }).response?.data?.error
}

function serverMessage(err: unknown): string | undefined {
  return (err as { response?: { data?: { message?: string } } }).response?.data?.message
}

function extractErrorMessage(err: unknown): string {
  if (errorCode(err) === 'pgp_key_unusable') return UNUSABLE
  return serverMessage(err) ?? (err as { message?: string }).message ?? 'Unknown error'
}

function formatTime(iso: string): string {
  const parsed = new Date(iso)
  return Number.isNaN(parsed.getTime()) ? iso : parsed.toLocaleString()
}

async function load() {
  loading.value = true
  loadError.value = ''
  try {
    const [k, s] = await Promise.all([listPgpKeys(), listPgpScopes()])
    keys.value = k
    scopes.value = s
  } catch (err: unknown) {
    loadError.value = extractErrorMessage(err)
  } finally {
    loading.value = false
  }
}

function openAdd() {
  scopeKind.value = 'maven'
  namespace.value = ''
  armoredKey.value = ''
  description.value = ''
  formError.value = ''
  formVisible.value = true
}

async function handleUpload() {
  formSaving.value = true
  formError.value = ''
  try {
    const added = await uploadPgpKey(formScope.value, armoredKey.value, description.value)
    notify.success('Key added', added.map(k => k.key_id_hex).join(', '))
    formVisible.value = false
    await load()
  } catch (err: unknown) {
    if (errorCode(err) === 'pgp_key_unusable') {
      formError.value = serverMessage(err) ?? UNUSABLE_ADD
      // The scope may have held the key: its stored copy changed.
      await load()
    } else {
      formError.value = extractErrorMessage(err)
    }
  } finally {
    formSaving.value = false
  }
}

async function handleApprove(key: PgpKey) {
  try {
    await approvePgpKey(key.scope, key.key_id_hex)
    notify.success('Key approved', `${key.key_id_hex} in ${key.scope}`)
    await load()
  } catch (err: unknown) {
    notify.error('Could not approve the key', extractErrorMessage(err))
  }
}

async function handleDrop(key: PgpKey) {
  droppingPending.value = key.state === 'pending'
  if (!(await confirmDel(key.key_id_hex))) return
  try {
    await deletePgpKey(key.scope, key.key_id_hex, false)
  } catch (err: unknown) {
    if (errorCode(err) !== 'last_trusted_key') {
      notify.error('Could not remove the key', extractErrorMessage(err))
      return
    }
    // The last trusted key of a scope: removing it trusts the next key on first use again.
    if (!(await confirmForce(key.key_id_hex))) return
    try {
      await deletePgpKey(key.scope, key.key_id_hex, true)
    } catch (err2: unknown) {
      notify.error('Could not remove the key', extractErrorMessage(err2))
      return
    }
  }
  notify.success(droppingPending.value ? 'Key rejected' : 'Key removed', `${key.key_id_hex} from ${key.scope}`)
  await load()
}

async function handleMark(scopeName: string, mark: 'unsigned_allowed' | 'none') {
  // Accepting packages without a signature is a security decision: ask first.
  if (mark === 'unsigned_allowed' && !(await confirmMark(scopeName))) return
  try {
    await markPgpScope(scopeName, mark)
    notify.success(
      mark === 'none' ? 'Signature required' : 'Unsigned packages allowed',
      scopeName,
    )
    await load()
  } catch (err: unknown) {
    notify.error('Could not update the scope', extractErrorMessage(err))
  }
}

onMounted(load)
</script>

<template>
  <AppLayout>
    <div class="space-y-6">
      <div class="flex items-center justify-between gap-4">
        <div class="min-w-0">
          <h1 class="flex items-center gap-2 text-2xl font-bold text-gray-900 dark:text-white">
            PGP Keyring
            <InfoTip :text="PAGE_HELP" />
          </h1>
          <p class="text-sm text-gray-500 dark:text-gray-400 mt-1">
            Keys that verify package signatures.
          </p>
        </div>
        <Button label="Add key" icon="pi pi-plus" class="shrink-0 whitespace-nowrap" data-testid="pgp-add" @click="openAdd" />
      </div>

      <div
        v-if="loadError"
        class="bg-red-50 dark:bg-red-900/20 border border-red-200 dark:border-red-800 rounded-lg p-4 text-sm text-red-700 dark:text-red-300"
      >
        Could not load the keyring: {{ loadError }}
      </div>

      <template v-else>
        <section data-testid="pgp-waiting" class="space-y-2">
          <h2 class="flex items-center gap-2 text-lg font-semibold text-gray-900 dark:text-white">
            Waiting for approval
            <InfoTip :text="WAITING_HELP" />
          </h2>
          <DataTable :value="waiting" :loading="loading" data-key="id" striped-rows class="shadow-sm">
            <template #empty>
              <div class="text-center py-6 text-gray-500">Nothing is waiting for approval.</div>
            </template>
            <Column header="Scope">
              <template #body="{ data }">
                <span class="text-sm font-mono"><template v-for="(part, i) in scopeParts(data.scope)" :key="i">{{ part }}<wbr></template></span>
              </template>
            </Column>
            <Column header="Reason">
              <template #body="{ data }">
                <span v-if="data.key" class="text-sm">
                  New key <span class="font-mono" data-testid="pgp-key-id">{{ data.key.key_id_hex }}</span>
                  <span class="block text-xs font-mono text-gray-500 break-all">{{ data.key.fingerprint }}</span>
                </span>
                <span v-else class="text-sm">Unsigned package</span>
              </template>
            </Column>
            <Column header="Package">
              <template #body="{ data }">
                <span class="text-sm text-gray-600 dark:text-gray-400">{{ data.requestedFor || '—' }}</span>
              </template>
            </Column>
            <Column header="Since">
              <template #body="{ data }">
                <span class="text-sm text-gray-500 dark:text-gray-400 whitespace-nowrap">{{ formatTime(data.since) }}</span>
              </template>
            </Column>
            <Column header="Actions">
              <template #body="{ data }">
                <div v-if="data.key" class="flex gap-1">
                  <Button label="Approve" icon="pi pi-check" size="small" class="whitespace-nowrap" data-testid="pgp-approve" @click="handleApprove(data.key)" />
                  <Button label="Reject" icon="pi pi-times" size="small" severity="danger" text class="whitespace-nowrap" data-testid="pgp-drop-pending" @click="handleDrop(data.key)" />
                </div>
                <div v-else class="flex gap-1">
                  <Button label="Allow unsigned" size="small" class="whitespace-nowrap" data-testid="pgp-mark-allowed" @click="handleMark(data.scope, 'unsigned_allowed')" />
                  <Button v-tooltip.top="'Hide until another unsigned package is requested'" label="Dismiss" size="small" severity="secondary" text data-testid="pgp-mark-none" @click="handleMark(data.scope, 'none')" />
                </div>
              </template>
            </Column>
          </DataTable>
        </section>

        <section data-testid="pgp-trusted" class="space-y-2">
          <h2 class="text-lg font-semibold text-gray-900 dark:text-white">Trusted keys</h2>
          <DataTable
            :value="trusted" :loading="loading" data-key="key_id_hex"
            row-group-mode="subheader" group-rows-by="scope" class="shadow-sm"
          >
            <template #empty>
              <div class="text-center py-8 text-gray-500">
                <i class="pi pi-key text-4xl mb-3 block" />
                <p class="text-lg font-medium">No trusted keys yet</p>
              </div>
            </template>
            <template #groupheader="{ data }">
              <span class="font-mono font-semibold" data-testid="pgp-group-header">{{ data.scope }}</span>
            </template>
            <!-- The grouping column: the table hides it and spans the group headers over the others. -->
            <Column field="scope" />
            <Column header="Key ID">
              <template #body="{ data }">
                <span class="text-sm font-mono text-gray-700 dark:text-gray-300" data-testid="pgp-key-id">{{ data.key_id_hex }}</span>
              </template>
            </Column>
            <Column header="Fingerprint">
              <template #body="{ data }">
                <span class="text-xs font-mono text-gray-500 dark:text-gray-400 break-all">{{ data.fingerprint }}</span>
              </template>
            </Column>
            <Column header="Description">
              <template #body="{ data }">
                <span class="text-sm text-gray-600 dark:text-gray-400">{{ data.description || '—' }}</span>
              </template>
            </Column>
            <Column header="Added by">
              <template #body="{ data }">
                <span class="text-sm text-gray-600 dark:text-gray-400">{{ addedBy(data) }}</span>
              </template>
            </Column>
            <Column header="Added">
              <template #body="{ data }">
                <span class="text-sm text-gray-500 dark:text-gray-400 whitespace-nowrap">{{ formatTime(data.uploaded_at) }}</span>
              </template>
            </Column>
            <Column header="Actions" class="w-28">
              <template #body="{ data }">
                <Button label="Remove" icon="pi pi-trash" text size="small" severity="danger" class="whitespace-nowrap" data-testid="pgp-drop" @click="handleDrop(data)" />
              </template>
            </Column>
          </DataTable>
        </section>

        <section v-if="allowedUnsigned.length" data-testid="pgp-unsigned-allowed" class="space-y-2">
          <h2 class="flex items-center gap-2 text-lg font-semibold text-gray-900 dark:text-white">
            Unsigned packages allowed
            <InfoTip :text="ALLOWED_HELP" />
          </h2>
          <DataTable :value="allowedUnsigned" data-key="scope" class="shadow-sm">
            <Column header="Scope">
              <template #body="{ data }"><span class="text-sm font-mono"><template v-for="(part, i) in scopeParts(data.scope)" :key="i">{{ part }}<wbr></template></span></template>
            </Column>
            <Column header="Allowed by">
              <template #body="{ data }"><span class="text-sm">{{ data.marked_by || '—' }}</span></template>
            </Column>
            <Column header="Since">
              <template #body="{ data }"><span class="text-sm whitespace-nowrap">{{ formatTime(data.marked_at) }}</span></template>
            </Column>
            <Column header="Actions" class="w-48">
              <template #body="{ data }">
                <Button label="Require signature" size="small" severity="secondary" text class="whitespace-nowrap" data-testid="pgp-unmark" @click="handleMark(data.scope, 'none')" />
              </template>
            </Column>
          </DataTable>
        </section>
      </template>

      <!-- Remove or reject a key -->
      <Dialog v-model:visible="delVisible" :header="droppingPending ? 'Reject key?' : 'Remove key?'" modal class="w-[440px]">
        <p v-if="droppingPending">
          Reject key <strong class="font-mono">{{ targetName }}</strong>? Packages signed with it stay blocked.
        </p>
        <p v-else>
          Remove key <strong class="font-mono">{{ targetName }}</strong>? Packages signed with it will be refused.
        </p>
        <template #footer>
          <Button label="Cancel" severity="secondary" text data-testid="pgp-drop-cancel" @click="rejectDel" />
          <Button :label="droppingPending ? 'Reject' : 'Remove'" severity="danger" data-testid="pgp-drop-accept" @click="acceptDel" />
        </template>
      </Dialog>

      <!-- Allow packages without a signature -->
      <Dialog v-model:visible="markVisible" header="Allow unsigned packages?" modal class="w-[480px]">
        <p data-testid="pgp-mark-dialog">
          Packages from <strong class="font-mono">{{ markTarget }}</strong> will be served without a signature.
          Packages that carry a signature are still verified.
        </p>
        <template #footer>
          <Button label="Cancel" severity="secondary" text data-testid="pgp-mark-cancel" @click="rejectMark" />
          <Button label="Allow unsigned" severity="danger" data-testid="pgp-mark-accept" @click="acceptMark" />
        </template>
      </Dialog>

      <!-- Last trusted key of a scope -->
      <Dialog v-model:visible="forceVisible" header="Remove the last trusted key?" modal class="w-[480px]">
        <p data-testid="pgp-force-dialog">
          <strong class="font-mono">{{ forceTarget }}</strong> is the only trusted key for this scope.
          Without it, the next key the registry offers is trusted automatically, without your approval.
          Add or approve the replacement key first.
        </p>
        <template #footer>
          <Button label="Cancel" severity="secondary" text data-testid="pgp-force-cancel" @click="rejectForce" />
          <Button label="Remove anyway" severity="danger" data-testid="pgp-force-accept" @click="acceptForce" />
        </template>
      </Dialog>

      <!-- Add key -->
      <Dialog v-model:visible="formVisible" header="Add PGP key" modal class="w-[560px]">
        <div class="space-y-4">
          <div
            v-if="formError"
            data-testid="pgp-form-error"
            class="bg-red-50 dark:bg-red-900/20 border border-red-200 dark:border-red-800 rounded-lg p-3 text-sm text-red-700 dark:text-red-300"
          >
            {{ formError }}
          </div>

          <div>
            <label class="flex items-center gap-2 text-sm font-medium mb-1">
              Used for
              <InfoTip :text="KIND_HELP" />
            </label>
            <SelectButton
              v-model="scopeKind" :options="SCOPE_KINDS" option-label="label" option-value="value"
              :allow-empty="false" data-testid="pgp-scope-kind"
            />
          </div>

          <div v-if="scopeKind === 'terraform'">
            <label class="block text-sm font-medium mb-1">Registry and namespace</label>
            <InputText
              v-model="namespace" class="w-full font-mono" data-testid="pgp-namespace"
              placeholder="registry.terraform.io/hashicorp"
            />
          </div>

          <div>
            <label class="flex items-center gap-2 text-sm font-medium mb-1">
              Public key
              <InfoTip :text="KEY_HELP" />
            </label>
            <Textarea
              v-model="armoredKey" rows="10" class="w-full font-mono text-xs" data-testid="pgp-armor"
              placeholder="-----BEGIN PGP PUBLIC KEY BLOCK-----&#10;...&#10;-----END PGP PUBLIC KEY BLOCK-----"
            />
          </div>

          <div>
            <label class="block text-sm font-medium mb-1">Description (optional)</label>
            <InputText v-model="description" placeholder="e.g. release signing key" class="w-full" />
          </div>
        </div>

        <template #footer>
          <Button label="Cancel" severity="secondary" text @click="formVisible = false" />
          <Button label="Add key" :loading="formSaving" :disabled="!formValid" data-testid="pgp-add-submit" @click="handleUpload" />
        </template>
      </Dialog>
    </div>
  </AppLayout>
</template>
