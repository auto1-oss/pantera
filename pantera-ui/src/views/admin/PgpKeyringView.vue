<script setup lang="ts">
import { onMounted, ref, computed } from 'vue'
import {
  listPgpKeys, listPgpScopes, uploadPgpKey, approvePgpKey, deletePgpKey, markPgpScope,
} from '@/api/auth'
import { useNotificationStore } from '@/stores/notifications'
import { useConfirmDelete } from '@/composables/useConfirmDelete'
import AppLayout from '@/components/layout/AppLayout.vue'
import DataTable from 'primevue/datatable'
import Column from 'primevue/column'
import Button from 'primevue/button'
import InputText from 'primevue/inputtext'
import Textarea from 'primevue/textarea'
import Dialog from 'primevue/dialog'
import type { PgpKey, PgpScopeMark } from '@/types'

const notify = useNotificationStore()
const { visible: delVisible, targetName, confirm: confirmDel, accept: acceptDel, reject: rejectDel } = useConfirmDelete()
const { visible: forceVisible, targetName: forceTarget, confirm: confirmForce, accept: acceptForce, reject: rejectForce } = useConfirmDelete()

const { visible: markVisible, targetName: markTarget, confirm: confirmMark, accept: acceptMark, reject: rejectMark } = useConfirmDelete()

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
const formVisible = ref(false)
const formSaving = ref(false)
const formError = ref('')
const scope = ref('maven')
const armoredKey = ref('')
const description = ref('')
const formValid = computed(() => armoredKey.value.trim().length > 0 && scope.value.trim().length > 0)

const UNUSABLE = 'The key cannot sign anything: its primary key is revoked or has no valid user id, or neither it nor any subkey may sign data. It was not trusted.'
// An add the server refuses as unusable says itself what came of it: a key the scope
// does not hold is not added, the stored copy of a key it holds took the copy's revocations.
const UNUSABLE_ADD = 'The key cannot sign anything: its primary key is revoked or has no valid user id, or neither it nor any subkey may sign data.'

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
  scope.value = 'maven'
  armoredKey.value = ''
  description.value = ''
  formError.value = ''
  formVisible.value = true
}

async function handleUpload() {
  formSaving.value = true
  formError.value = ''
  try {
    const added = await uploadPgpKey(scope.value.trim(), armoredKey.value, description.value)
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
    notify.success('Key trusted', `${key.key_id_hex} in ${key.scope}`)
    await load()
  } catch (err: unknown) {
    notify.error('Failed to approve the key', extractErrorMessage(err))
  }
}

async function handleDrop(key: PgpKey) {
  if (!(await confirmDel(`${key.key_id_hex} (${key.scope})`))) return
  try {
    await deletePgpKey(key.scope, key.key_id_hex, false)
  } catch (err: unknown) {
    if (errorCode(err) !== 'last_trusted_key') {
      notify.error('Failed to drop the key', extractErrorMessage(err))
      return
    }
    // The last trusted key of a scope: dropping it re-opens pinning on first use.
    if (!(await confirmForce(`${key.key_id_hex} (${key.scope})`))) return
    try {
      await deletePgpKey(key.scope, key.key_id_hex, true)
    } catch (err2: unknown) {
      notify.error('Failed to drop the key', extractErrorMessage(err2))
      return
    }
  }
  notify.success('Key dropped', `${key.key_id_hex} from ${key.scope}`)
  await load()
}

async function handleMark(scopeName: string, mark: 'unsigned_allowed' | 'none') {
  // Accepting packages without a signature is a security decision: ask first.
  if (mark === 'unsigned_allowed' && !(await confirmMark(scopeName))) return
  try {
    await markPgpScope(scopeName, mark)
    notify.success(
      mark === 'none' ? 'A signature is expected again' : 'No signature expected',
      scopeName,
    )
    await load()
  } catch (err: unknown) {
    notify.error('Failed to change the scope', extractErrorMessage(err))
  }
}

onMounted(load)
</script>

<template>
  <AppLayout>
    <div class="space-y-5">
      <div class="flex items-center justify-between">
        <div>
          <h1 class="text-2xl font-bold text-gray-900 dark:text-white">PGP Keyring</h1>
          <p class="text-sm text-gray-500 dark:text-gray-400 mt-1">
            Public keys that verify package signatures, kept per scope: <code>maven</code> or
            <code>terraform:&lt;registry host&gt;/&lt;namespace&gt;</code>. Maven and Gradle
            repositories with signature verification (<code>verifyPgp</code>) check
            <code>.asc</code> files against the trusted keys of <code>maven</code>, which only an
            admin adds. The first key a Terraform provider namespace offers is trusted on first use;
            a different key later waits here for approval. HashiCorp's releases under
            <code>/releases/</code> are checked against the scope
            <code>terraform:registry.terraform.io/hashicorp</code>, and never pin a key themselves:
            pre-seed it here or let a <code>hashicorp/*</code> provider pin it.
          </p>
        </div>
        <Button label="Add key" icon="pi pi-plus" data-testid="pgp-add" @click="openAdd" />
      </div>

      <div
        v-if="loadError"
        class="bg-red-50 dark:bg-red-900/20 border border-red-200 dark:border-red-800 rounded-lg p-4 text-sm text-red-700 dark:text-red-300"
      >
        Failed to load the keyring: {{ loadError }}
      </div>

      <template v-else>
        <section data-testid="pgp-waiting" class="space-y-2">
          <h2 class="text-lg font-semibold text-gray-900 dark:text-white">Waiting for approval</h2>
          <DataTable :value="waiting" :loading="loading" data-key="id" striped-rows class="shadow-sm">
            <template #empty>
              <div class="text-center py-6 text-gray-500">Nothing is waiting for a decision.</div>
            </template>
            <Column header="Scope">
              <template #body="{ data }">
                <span class="text-sm font-mono">{{ data.scope }}</span>
              </template>
            </Column>
            <Column header="Waiting for">
              <template #body="{ data }">
                <span v-if="data.key" class="text-sm">
                  Key <span class="font-mono" data-testid="pgp-key-id">{{ data.key.key_id_hex }}</span>
                  <span class="block text-xs font-mono text-gray-500 break-all">{{ data.key.fingerprint }}</span>
                </span>
                <span v-else class="text-sm">A package without a signature</span>
              </template>
            </Column>
            <Column header="Requested for">
              <template #body="{ data }">
                <span class="text-sm text-gray-600 dark:text-gray-400">{{ data.requestedFor || '—' }}</span>
              </template>
            </Column>
            <Column header="Since">
              <template #body="{ data }">
                <span class="text-sm text-gray-500 dark:text-gray-400">{{ formatTime(data.since) }}</span>
              </template>
            </Column>
            <Column header="Actions">
              <template #body="{ data }">
                <div v-if="data.key" class="flex gap-1">
                  <Button label="Approve" icon="pi pi-check" size="small" data-testid="pgp-approve" @click="handleApprove(data.key)" />
                  <Button label="Drop" icon="pi pi-trash" size="small" severity="danger" text data-testid="pgp-drop-pending" @click="handleDrop(data.key)" />
                </div>
                <div v-else class="flex gap-1">
                  <Button label="Mark: no signature expected" size="small" data-testid="pgp-mark-allowed" @click="handleMark(data.scope, 'unsigned_allowed')" />
                  <Button v-tooltip.top="'Clears the mark. The scope is listed here again on the next request for a package without a signature.'" label="Dismiss" size="small" severity="secondary" text data-testid="pgp-mark-none" @click="handleMark(data.scope, 'none')" />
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
                <p class="text-lg font-medium">No trusted keys</p>
                <p class="text-sm mt-1">
                  Add a public key to enable Maven signature verification, or let a Terraform namespace
                  pin its first key.
                </p>
              </div>
            </template>
            <template #groupheader="{ data }">
              <span class="font-mono font-semibold" data-testid="pgp-group-header">{{ data.scope }}</span>
            </template>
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
                <span class="text-sm text-gray-600 dark:text-gray-400">{{ data.uploaded_by }}</span>
              </template>
            </Column>
            <Column header="Added at">
              <template #body="{ data }">
                <span class="text-sm text-gray-500 dark:text-gray-400">{{ formatTime(data.uploaded_at) }}</span>
              </template>
            </Column>
            <Column header="Actions" class="w-24">
              <template #body="{ data }">
                <Button label="Drop" icon="pi pi-trash" text size="small" severity="danger" data-testid="pgp-drop" @click="handleDrop(data)" />
              </template>
            </Column>
          </DataTable>
        </section>

        <section v-if="allowedUnsigned.length" data-testid="pgp-unsigned-allowed" class="space-y-2">
          <h2 class="text-lg font-semibold text-gray-900 dark:text-white">No signature expected</h2>
          <DataTable :value="allowedUnsigned" data-key="scope" class="shadow-sm">
            <Column header="Scope">
              <template #body="{ data }"><span class="text-sm font-mono">{{ data.scope }}</span></template>
            </Column>
            <Column header="Marked by">
              <template #body="{ data }"><span class="text-sm">{{ data.marked_by || '—' }}</span></template>
            </Column>
            <Column header="Marked at">
              <template #body="{ data }"><span class="text-sm">{{ formatTime(data.marked_at) }}</span></template>
            </Column>
            <Column header="Actions" class="w-48">
              <template #body="{ data }">
                <Button label="Expect a signature" size="small" severity="secondary" text data-testid="pgp-unmark" @click="handleMark(data.scope, 'none')" />
              </template>
            </Column>
          </DataTable>
        </section>
      </template>

      <!-- Drop confirmation -->
      <Dialog v-model:visible="delVisible" header="Confirm drop" modal class="w-96">
        <p>
          Drop PGP key <strong class="font-mono">{{ targetName }}</strong>?
          Packages signed by this key fail verification from then on.
        </p>
        <template #footer>
          <Button label="Cancel" severity="secondary" text data-testid="pgp-drop-cancel" @click="rejectDel" />
          <Button label="Drop" severity="danger" data-testid="pgp-drop-accept" @click="acceptDel" />
        </template>
      </Dialog>

      <!-- Accept packages without a signature -->
      <Dialog v-model:visible="markVisible" header="No signature expected?" modal class="w-[480px]">
        <p data-testid="pgp-mark-dialog">
          Packages of <strong class="font-mono">{{ markTarget }}</strong> without a signature will be accepted.
          Packages that carry a signature are still verified.
        </p>
        <template #footer>
          <Button label="Cancel" severity="secondary" text data-testid="pgp-mark-cancel" @click="rejectMark" />
          <Button label="Accept unsigned packages" severity="danger" data-testid="pgp-mark-accept" @click="acceptMark" />
        </template>
      </Dialog>

      <!-- Last trusted key of a scope -->
      <Dialog v-model:visible="forceVisible" header="Drop the last trusted key?" modal class="w-[480px]">
        <div data-testid="pgp-force-dialog">
          <p>
            <strong class="font-mono">{{ forceTarget }}</strong> is the last trusted key of its scope.
            Without it the scope is pinned on first use again: the next key the registry advertises for
            this namespace would be trusted automatically, whoever published it.
          </p>
          <p class="mt-2">Add or approve its replacement first unless the namespace is meant to be re-pinned.</p>
        </div>
        <template #footer>
          <Button label="Cancel" severity="secondary" text data-testid="pgp-force-cancel" @click="rejectForce" />
          <Button label="Drop anyway" severity="danger" data-testid="pgp-force-accept" @click="acceptForce" />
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
            <label class="block text-sm font-medium mb-1">Scope</label>
            <InputText v-model="scope" class="w-full font-mono" data-testid="pgp-scope" placeholder="maven" />
            <small class="text-gray-500">
              <code>maven</code> or <code>terraform:&lt;registry host&gt;/&lt;namespace&gt;</code>, e.g.
              <code>terraform:registry.example.com/example</code>. Case does not matter.
            </small>
          </div>

          <div>
            <label class="block text-sm font-medium mb-1">Public key (ASCII-armored)</label>
            <Textarea
              v-model="armoredKey" rows="10" class="w-full font-mono text-xs" data-testid="pgp-armor"
              placeholder="-----BEGIN PGP PUBLIC KEY BLOCK-----&#10;...&#10;-----END PGP PUBLIC KEY BLOCK-----"
            />
            <small class="text-gray-500">Exactly one key, at most 64 KiB.</small>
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
