<script setup lang="ts">
import { useFeeds } from '~/composables/useFeeds'
import { useDashboard } from '~/composables/useDashboard'

/** Trigger + dropdown for switching the selected GTFS feed, pinned to the sidebar header. */
defineProps<{
  /** Icon-only trigger for a collapsed sidebar; full name + status row otherwise. */
  collapsed?: boolean
}>()

const { t } = useI18n()
const { feeds, selectedFeed } = useFeeds()
const { isFeedSwitcherOpen } = useDashboard()

function dotClass(f: { hasRealtime: boolean; realtimeHealthy: boolean }) {
  if (!f.hasRealtime) return 'bg-dimmed'
  return f.realtimeHealthy ? 'bg-success' : 'bg-warning'
}

function statusLabel(f: { hasRealtime: boolean; realtimeHealthy: boolean }) {
  if (!f.hasRealtime) return t('feedSwitcher.staticOnly')
  return f.realtimeHealthy ? t('feedSwitcher.realtimeHealthy') : t('feedSwitcher.realtimeDegraded')
}
</script>

<template>
  <UPopover
    v-model:open="isFeedSwitcherOpen"
    :content="{ side: collapsed ? 'right' : 'bottom', align: 'start', collisionPadding: 12 }"
    :ui="{ content: 'w-72' }"
  >
    <!-- Collapsed rail: the accent mark itself opens the switcher; the chip shows realtime health. -->
    <UButton
      v-if="collapsed"
      color="primary"
      variant="solid"
      square
      :aria-label="$t('feedSwitcher.switchFeed')"
      class="relative size-9 justify-center rounded-[10px]"
    >
      <UIcon name="i-lucide-route" class="size-[18px] shrink-0" />
      <!-- On the button's corner, ringed in the sidebar's surface, so it never covers the glyph. -->
      <span
        v-if="selectedFeed"
        class="absolute -top-0.5 -right-0.5 size-2.5 rounded-full ring-2 ring-(--app-surface)"
        :class="dotClass(selectedFeed)"
        aria-hidden="true"
      />
    </UButton>

    <UButton
      v-else
      color="neutral"
      variant="ghost"
      block
      class="h-auto justify-start gap-2.5 rounded-[10px] px-2 py-1.5 font-normal data-[state=open]:bg-elevated"
    >
      <span
        class="flex size-[34px] shrink-0 items-center justify-center rounded-[10px] bg-primary text-inverted"
      >
        <UIcon name="i-lucide-route" class="size-[18px]" />
      </span>
      <span class="min-w-0 flex-1 text-left">
        <span class="block truncate text-sm font-semibold text-highlighted">
          {{ selectedFeed?.name ?? $t('feedSwitcher.selectFeed') }}
        </span>
        <span v-if="selectedFeed" class="flex min-w-0 items-center gap-1.5 text-xs text-muted">
          <span class="size-1.5 shrink-0 rounded-full" :class="dotClass(selectedFeed)" />
          <span class="truncate">{{ selectedFeed.code }} · {{ statusLabel(selectedFeed) }}</span>
        </span>
      </span>
      <UIcon name="i-lucide-chevrons-up-down" class="size-4 shrink-0 text-dimmed" />
    </UButton>

    <template #content="{ close }">
      <div class="max-h-96 overflow-y-auto p-1">
        <NuxtLink
          v-for="f in feeds"
          :key="f.code"
          :to="`/${f.code}`"
          class="flex items-center gap-3 rounded-md px-2.5 py-2 hover:bg-elevated/50"
          :class="{ 'bg-elevated/60': f.code === selectedFeed?.code }"
          @click="close()"
        >
          <span class="mt-1 size-2.5 shrink-0 rounded-full" :class="dotClass(f)" />
          <div class="min-w-0 flex-1">
            <div class="flex items-center gap-2">
              <span class="truncate text-sm font-medium text-highlighted">{{ f.name }}</span>
              <UIcon
                v-if="f.code === selectedFeed?.code"
                name="i-lucide-check"
                class="size-4 shrink-0 text-primary"
              />
            </div>
            <div class="text-xs text-dimmed">{{ f.code }} · {{ statusLabel(f) }}</div>
          </div>
        </NuxtLink>

        <p v-if="!feeds.length" class="p-3 text-sm text-muted">{{ $t('common.noFeedsConfigured') }}</p>
      </div>
    </template>
  </UPopover>
</template>
