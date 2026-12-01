<script setup lang="ts">
import { computed } from 'vue'
import Tag from 'primevue/tag'
import { useAuthStore } from '@/stores/auth'
import { userOrNoName } from '@/utils/signInFailures'
import type { AccountStatus } from '@/api/signInFailures'

// A name of the sign-in failures page as it was sent, with what it is:
// a Pantera user (linked to the user page, marked when disabled), or no
// user at all. The report counts every name, a user's or not, so the
// difference is not visible from the name.
const props = defineProps<{
  /** The name as the report has it, in lower case; empty for none. */
  name: string
  /** Whether the name is a Pantera user; unknown when not given. */
  status?: AccountStatus
  /** The user's name as it is stored. */
  account?: string | null
}>()

const auth = useAuthStore()

/** The users list links to a user's page with this permission. */
const canOpen = computed(() => auth.hasAction('api_user_permissions', 'update'))

const isUser = computed(() => props.status === 'enabled' || props.status === 'disabled')

const link = computed(() => (isUser.value && canOpen.value && props.account) ? props.account : null)

const tag = computed(() => {
  if (props.status === 'disabled') {
    return {
      value: 'Disabled', severity: 'danger',
      title: 'A Pantera user who is disabled: no login of this name can succeed.',
    }
  }
  if (props.status === 'none' && props.name) {
    return {
      value: 'No Pantera user', severity: 'secondary',
      title: 'No Pantera user has this name. It is the name the client sent.',
    }
  }
  return null
})
</script>

<template>
  <div class="flex flex-wrap items-center gap-2">
    <router-link
      v-if="link"
      :to="{ name: 'admin-user-detail', params: { name: link } }"
      class="font-mono break-all text-blue-500 hover:underline"
      data-testid="line-user"
    >
      {{ name }}
    </router-link>
    <span v-else class="font-mono break-all" data-testid="line-user">{{ userOrNoName(name) }}</span>
    <Tag
      v-if="tag"
      :value="tag.value"
      :severity="tag.severity"
      :title="tag.title"
      data-testid="account-tag"
    />
  </div>
</template>
