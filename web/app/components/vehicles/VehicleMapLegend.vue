<script setup lang="ts">
import { SIGNAL_LOST_AFTER_SEC } from '~/utils/vehicleSignal'
import { NEUTRAL_PILL_COLOR, STATE_BADGE_COLORS, STATE_OPACITY } from '~/utils/vehiclePill'

const { t } = useI18n()
const colorMode = useColorMode()
const neutral = computed(() => NEUTRAL_PILL_COLOR[colorMode.value === 'dark' ? 'dark' : 'light'])

/** Any route: its number and colour stand for the ones drawn on the map. */
const SAMPLE = { label: '7', color: '#c026d3' }
const items = computed(() => [
  { ...SAMPLE, state: 'matched' as const, text: t('vehicles.legend.matched') },
  { ...SAMPLE, state: 'stopped' as const, text: t('vehicles.state.terminus') },
  { ...SAMPLE, state: 'stale' as const, text: t('vehicles.legend.stale') },
  { label: '?', color: neutral.value, state: 'unmatched' as const, text: t('vehicles.legend.unmatched') },
  {
    label: SAMPLE.label,
    color: neutral.value,
    state: 'noSignal' as const,
    text: t('vehicles.legend.noSignal', { minutes: SIGNAL_LOST_AFTER_SEC / 60 }),
  },
])
</script>

<template>
  <div
    class="pointer-events-none flex flex-col gap-1.5 rounded-md bg-default/85 px-2.5 py-2 text-xs shadow ring ring-default backdrop-blur"
  >
    <div v-for="item in items" :key="item.state" class="flex items-center gap-2">
      <span
        aria-hidden="true"
        class="relative flex size-4 shrink-0 items-center justify-center rounded-full text-[9px] font-bold leading-none text-white"
        :style="{ backgroundColor: item.color, opacity: STATE_OPACITY[item.state] }"
      >
        {{ item.label }}
        <span
          v-if="STATE_BADGE_COLORS[item.state]"
          class="absolute -right-0.5 -top-0.5 size-2 rounded-full ring-1 ring-(--ui-bg)"
          :style="{ backgroundColor: STATE_BADGE_COLORS[item.state] }"
        />
      </span>
      <span class="text-muted">{{ item.text }}</span>
    </div>
    <div class="mt-0.5 flex items-center gap-2 border-t border-default pt-1.5">
      <span class="flex w-4 justify-center">
        <UIcon name="i-lucide-triangle" class="size-2.5 text-dimmed" />
      </span>
      <span class="text-muted">{{ $t('vehicles.legend.heading') }}</span>
    </div>
  </div>
</template>
