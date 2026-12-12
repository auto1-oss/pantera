<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import DataTable from 'primevue/datatable'
import Column from 'primevue/column'
import Button from 'primevue/button'
import Tag from 'primevue/tag'
import InputText from 'primevue/inputtext'
import { useAuthStore } from '@/stores/auth'
import { rowKey, useLockedUsers } from '@/composables/useLockedUsers'
import type { FailedLogins } from '@/types'
import { localDateTime, relativeTime } from '@/utils/relativeTime'
import ReportUserName from './ReportUserName.vue'
import UnlockAllDialog from './UnlockAllDialog.vue'

// Every locked name with the origin of its last failed login, for the
// Sign-in failures page. Unlike the users list it also shows names that
// have no Pantera user: a login checked with an identity provider is
// counted for the directory account behind it. The server says which
// names are users. The whole list is loaded, so it is filtered and sorted
// here.
const auth = useAuthStore()
const {
  locked, loading, loadError, unlocking, unlockingAll, canUnlock, load, unlock, unlockAll,
} = useLockedUsers()

// Locks stay until somebody unlocks them, and a name need not exist to
// be locked, so the list can grow long: it is paged in the browser.
const PAGE_ROWS = 20

/** The list is served to whoever may read users. */
const canRead = computed(() => auth.hasAction('api_user_permissions', 'read'))
const confirmVisible = ref(false)

/** A part of a name, address or client program; empty for all. */
const filter = ref('')

const shown = computed(() => {
  const part = filter.value.trim().toLowerCase()
  if (!part) return locked.value
  return locked.value.filter(entry => [entry.name, entry.address, entry.client_ip, entry.user_agent]
    .some(value => (value ?? '').toLowerCase().includes(part)))
})

/** The rows, each with the key of its name and address. */
const rows = computed(() => shown.value.map(entry => ({
  ...entry, rowId: rowKey(entry.name, entry.address),
})))

/** A name, or every name, was unlocked: other lists of the page show the lock too. */
const emit = defineEmits<{ unlocked: [] }>()

/**
 * A full lock is unlocked as a user, at every address; any other row at its
 * own address. The requests without a known address are the row with the
 * empty address, which must be sent as it is.
 */
async function unlockOne(entry: FailedLogins) {
  const done = entry.scope === 'all' || entry.address === undefined
    ? await unlock(entry.name)
    : await unlock(entry.name, entry.address)
  if (done) {
    emit('unlocked')
  }
}

async function reload() {
  if (canRead.value) {
    await load()
  }
}

async function confirmUnlockAll() {
  // On a failure the dialog stays open under the error toast.
  if (await unlockAll()) {
    confirmVisible.value = false
    emit('unlocked')
  }
}

onMounted(reload)

defineExpose({ reload })
</script>

<template>
  <div class="space-y-3" data-testid="locked-users">
    <div class="flex items-start justify-between gap-3">
      <div>
        <div class="font-medium text-sm">
          Locked users
          <span v-if="locked.length > 0" class="text-gray-400 font-normal" data-testid="locked-users-count">({{ locked.length }})</span>
        </div>
        <div class="text-xs text-gray-500">
          Names locked after failed logins, oldest lock first, one row per name
          and client address, with where the last failed login came from. A name
          failing at several addresses is locked at every address.
          A name need not belong to a Pantera user.
        </div>
      </div>
      <div v-if="canRead" class="flex gap-2 shrink-0">
        <Button
          label="Refresh"
          icon="pi pi-refresh"
          size="small"
          severity="secondary"
          text
          :loading="loading"
          data-testid="locked-users-refresh"
          @click="reload"
        />
        <Button
          v-if="canUnlock && locked.length > 0"
          label="Unlock all"
          icon="pi pi-lock-open"
          size="small"
          severity="warn"
          outlined
          data-testid="locked-users-unlock-all"
          @click="confirmVisible = true"
        />
      </div>
    </div>

    <div v-if="!canRead" class="text-sm text-gray-500" data-testid="locked-users-no-permission">
      The locked users are shown to accounts that may read users.
    </div>
    <div
      v-else-if="loadError"
      class="text-sm text-red-700 dark:text-red-300"
      data-testid="locked-users-error"
    >
      Failed to load the locked users: {{ loadError }}
    </div>
    <div v-else-if="locked.length === 0 && loading" class="text-sm text-gray-500">Loading…</div>
    <div
      v-else-if="locked.length === 0"
      class="text-sm text-gray-500 border border-dashed border-gray-300 dark:border-gray-700 rounded p-4 text-center"
      data-testid="locked-users-empty"
    >
      No user is locked
    </div>
    <div v-else class="space-y-2">
      <InputText
        v-model="filter"
        placeholder="Part of a name, address or program"
        aria-label="Filter the locked users"
        class="w-80"
        autocomplete="off"
        data-testid="locked-users-filter"
      />
      <div class="overflow-x-auto">
        <DataTable
          :value="rows"
          data-key="rowId"
          size="small"
          striped-rows
          class="text-sm"
          :paginator="shown.length > PAGE_ROWS"
          :rows="PAGE_ROWS"
          :default-sort-order="-1"
          removable-sort
        >
          <template #empty>No locked name matches the filter</template>
          <Column field="name" header="Name" sortable>
            <template #body="{ data }">
              <ReportUserName
                :name="data.name"
                :status="data.account_status"
                :account="data.account_name"
                data-testid="locked-user-name"
              />
            </template>
          </Column>
          <Column field="locked_at" header="Locked since" sortable>
            <template #body="{ data }">
              <div :title="data.locked_at ?? ''">{{ localDateTime(data.locked_at) }}</div>
              <div v-if="data.locked_at" class="text-xs text-gray-400">{{ relativeTime(data.locked_at) }}</div>
            </template>
          </Column>
          <Column field="failures" header="Failed logins" sortable />
          <Column field="address" header="Client address" sortable>
            <template #body="{ data }">
              <Tag
                v-if="data.scope === 'all'"
                value="All addresses"
                severity="danger"
                data-testid="locked-user-all-addresses"
              />
              <span v-else-if="data.address === ''">Unknown address</span>
              <span v-else>{{ data.address ?? data.client_ip ?? '—' }}</span>
            </template>
          </Column>
          <Column field="user_agent" header="Client program" sortable>
            <template #body="{ data }">
              <div class="max-w-[14rem] truncate" :title="data.user_agent ?? ''">{{ data.user_agent || '—' }}</div>
            </template>
          </Column>
          <Column header="Sign-in path">
            <template #body="{ data }">{{ data.path || '—' }}</template>
          </Column>
          <Column header="Credential">
            <template #body="{ data }">{{ data.credential || '—' }}</template>
          </Column>
          <Column v-if="canUnlock" header="Actions">
            <template #body="{ data }">
              <Button
                :label="data.scope === 'all' ? 'Unlock user' : 'Unlock'"
                icon="pi pi-lock-open"
                size="small"
                text
                severity="warn"
                :loading="unlocking === rowKey(data.name, data.scope === 'all' ? '*' : data.address)"
                :disabled="unlockingAll"
                data-testid="locked-user-unlock"
                @click="unlockOne(data)"
              />
            </template>
          </Column>
        </DataTable>
      </div>
    </div>

    <UnlockAllDialog
      v-model:visible="confirmVisible"
      :count="locked.length"
      :running="unlockingAll"
      @confirm="confirmUnlockAll"
    />
  </div>
</template>
