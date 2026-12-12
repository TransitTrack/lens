<script setup lang="ts">
import type { StopPassage } from '~/api'
import { signedAdherence } from '~/utils/adherence'

const props = defineProps<{ passage: StopPassage, kind: 'arrival' | 'adherence' }>()
const interval = computed(() => props.passage.estimatedArrival)
function clock(sec: number): string {
  const h = Math.floor(sec / 3600)
  const m = Math.floor((sec % 3600) / 60)
  const s = sec % 60
  return [h, m, s].map((v) => String(v).padStart(2, '0')).join(':')
}
</script>

<template>
  <div v-if="kind === 'arrival' && passage.observedSec != null" class="tabular-nums" data-testid="passage-confirmed">
    {{ clock(passage.observedSec) }}
    <span class="block text-xs text-dimmed">{{ $t('passageTiming.confirmed') }}</span>
  </div>
  <div v-else-if="kind === 'adherence' && passage.adherenceSec != null" class="tabular-nums" data-testid="passage-confirmed-deviation">
    {{ signedAdherence(passage.adherenceSec) }}
  </div>
  <div v-else-if="interval && (kind === 'arrival' || (interval.adherenceStartSec != null && interval.adherenceEndSec != null))" class="tabular-nums" data-testid="passage-estimate">
    <template v-if="kind === 'arrival'">{{ clock(interval.startSec) }} – {{ clock(interval.endSec) }}</template>
    <template v-else>{{ signedAdherence(interval.adherenceStartSec!) }} – {{ signedAdherence(interval.adherenceEndSec!) }}</template>
    <span class="block text-xs text-dimmed">{{ $t('passageTiming.estimated') }}</span>
  </div>
  <span v-else class="text-xs text-dimmed">{{ kind === 'adherence' && (interval || passage.observedSec != null) ? $t('passageTiming.noSchedule') : $t('reports.adherence.notObserved') }}</span>
</template>
