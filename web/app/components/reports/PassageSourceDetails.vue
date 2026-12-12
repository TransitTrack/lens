<script setup lang="ts">
import type { StopPassage } from '~/api'
import { useFeeds } from '~/composables/useFeeds'

const props = defineProps<{ passage: StopPassage }>()
const { feedPath } = useFeeds()
const sources = computed(() => {
  if (props.passage.source) return [{ label: null, value: props.passage.source }]
  const interval = props.passage.estimatedArrival
  return interval ? [{ label: 'before', value: interval.before }, { label: 'after', value: interval.after }] : []
})
</script>

<template>
  <UPopover v-if="sources.length" :content="{ align: 'end' }">
    <UButton color="primary" variant="link" size="xs" icon="i-lucide-scan-search" class="px-0 whitespace-nowrap" data-testid="passage-source">
      {{ $t('passageSource.show') }}
    </UButton>
    <template #content>
      <div class="max-h-[70vh] w-[24rem] max-w-[calc(100vw-2rem)] overflow-y-auto p-4 text-left text-xs">
        <section v-for="entry in sources" :key="entry.value.reportId" class="mb-3 last:mb-0">
        <p v-if="entry.label" class="mb-2 font-semibold">{{ entry.label === 'before' ? $t('passageTiming.before') : $t('passageTiming.after') }}</p>
        <dl class="grid grid-cols-[auto_minmax(0,1fr)] gap-x-3 gap-y-1.5 break-words">
          <dt>{{ $t('passageSource.timestamp') }}</dt><dd>{{ entry.value.timestamp }}</dd>
          <dt>{{ $t('passageSource.reportId') }}</dt><dd>{{ entry.value.reportId }}</dd>
          <dt>{{ $t('passageSource.matchId') }}</dt><dd>{{ entry.value.matchId }}</dd>
          <dt>{{ $t('passageSource.revision') }}</dt><dd>{{ entry.value.revisionId }}</dd>
          <dt>{{ $t('passageSource.segment') }}</dt><dd>{{ entry.value.stopPathIndex }}</dd>
          <dt>{{ $t('passageSource.distance') }}</dt><dd>{{ `${entry.value.distanceAlongTripM.toFixed(0)} m` }}</dd>
          <dt>{{ $t('passageSource.deviation') }}</dt><dd>{{ `${entry.value.deviationM.toFixed(0)} m` }}</dd>
          <dt>{{ $t('passageSource.position') }}</dt><dd>{{ entry.value.latitude.toFixed(6) }}, {{ entry.value.longitude.toFixed(6) }}</dd>
          <dt>{{ $t('passageSource.snapped') }}</dt><dd>{{ entry.value.snappedLatitude.toFixed(6) }}, {{ entry.value.snappedLongitude.toFixed(6) }}</dd>
        </dl>
        <NuxtLink class="mt-3 inline-block text-primary underline" :to="{ path: feedPath('/reports/avl'), query: { vehicle: passage.vehicleId, date: entry.value.localDate } }">
          {{ $t('passageSource.history') }}
        </NuxtLink>
        </section>
      </div>
    </template>
  </UPopover>
</template>
