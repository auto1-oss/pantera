<script setup lang="ts">
import DataTable from 'primevue/datatable'
import Column from 'primevue/column'
import Tag from 'primevue/tag'
import { listRejectedApiKeys, type RejectedApiKey } from '@/api/signInFailures'
import { localDateTime } from '@/utils/relativeTime'
import {
  REJECTED_KEY_REASON_OPTIONS, rejectedKeyName, rejectedKeyReason, shortKeyId, type Issued,
} from '@/utils/signInFailures'
import ReportUserName from './ReportUserName.vue'
import SignInFailureList from './SignInFailureList.vue'

// Rejected API keys of every user, for the Sign-in failures page. A key
// that is expired or revoked still proves whose key it was; one that
// this Pantera did not issue proves nothing, and its line says so. The
// list starts with the keys issued here: those have an owner to tell.

/** What the list says when it has no line, for each choice of keys. */
const EMPTY: Record<Issued, string> = {
  issued: 'No API key issued here was rejected',
  elsewhere: 'No token issued elsewhere was rejected',
  all: 'No API key was rejected',
}

/** A stored key without an end has a creation date and no expiry date. */
function expiry(key: RejectedApiKey): string {
  return key.key_created_at && !key.key_expires_at ? 'No expiry' : localDateTime(key.key_expires_at)
}
</script>

<template>
  <SignInFailureList
    :fetch="listRejectedApiKeys"
    empty-text="No API key was rejected"
    :reasons="REJECTED_KEY_REASON_OPTIONS"
    issued-filter
  >
    <template #intro="{ issued }">
      <template v-if="issued === 'elsewhere'">
        This Pantera did not issue these tokens, so they name no owner. The client address and
        program tell where they come from.
      </template>
      <template v-else>
        A tool is still sending each of these keys. Replace the key in that tool.
      </template>
    </template>
    <template #empty="{ issued }">{{ EMPTY[issued as Issued] }}</template>
    <template #default="{ items, loading, sortField, sortOrder, onSort, issued }">
      <DataTable
        :value="items"
        :loading="loading"
        lazy
        :sort-field="sortField"
        :sort-order="sortOrder"
        :default-sort-order="-1"
        size="small"
        striped-rows
        class="text-sm"
        @sort="onSort"
      >
        <Column header="User" sortable sort-field="user">
          <template #body="{ data }">
            <div class="flex flex-wrap items-center gap-2">
              <ReportUserName :name="data.user" :status="data.account_status" :account="data.account_name" />
              <Tag
                v-if="!data.verified"
                value="Not verified"
                severity="warn"
                title="This Pantera did not issue the key. The user name is only what the client sent."
                data-testid="not-verified"
              />
            </div>
          </template>
        </Column>
        <Column v-if="issued !== 'elsewhere'" header="Key">
          <template #body="{ data }">
            <div :title="data.key_id" data-testid="key-name">{{ rejectedKeyName(data) }}</div>
            <div
              v-if="data.key_name && data.key_id"
              class="text-xs text-gray-400 font-mono"
              :title="data.key_id"
              data-testid="key-id"
            >
              {{ shortKeyId(data.key_id) }}
            </div>
          </template>
        </Column>
        <Column v-if="issued !== 'elsewhere'" header="Key created">
          <template #body="{ data }">
            <span :title="data.key_created_at ?? ''">{{ localDateTime(data.key_created_at) }}</span>
          </template>
        </Column>
        <Column v-if="issued !== 'elsewhere'" header="Key expires">
          <template #body="{ data }">
            <span :title="data.key_expires_at ?? ''" data-testid="key-expires">{{ expiry(data) }}</span>
          </template>
        </Column>
        <Column header="Reason">
          <template #body="{ data }">
            <span :title="data.reason" data-testid="key-reason">{{ rejectedKeyReason(data.reason) }}</span>
          </template>
        </Column>
        <Column field="rejected" header="Rejected" sortable sort-field="count" />
        <Column header="First rejected" sortable sort-field="first_seen">
          <template #body="{ data }">
            <span :title="data.first_rejected_at ?? ''">{{ localDateTime(data.first_rejected_at) }}</span>
          </template>
        </Column>
        <Column header="Last rejected" sortable sort-field="last_seen">
          <template #body="{ data }">
            <span :title="data.last_rejected_at ?? ''">{{ localDateTime(data.last_rejected_at) }}</span>
          </template>
        </Column>
        <Column header="Client address" sortable sort-field="client_ip">
          <template #body="{ data }">{{ data.client_ip || '—' }}</template>
        </Column>
        <Column header="Client program">
          <template #body="{ data }">
            <div class="max-w-[14rem] truncate" :title="data.user_agent">{{ data.user_agent || '—' }}</div>
          </template>
        </Column>
        <Column header="Path">
          <template #body="{ data }">{{ data.path || '—' }}</template>
        </Column>
      </DataTable>
    </template>
  </SignInFailureList>
</template>
