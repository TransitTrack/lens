<script setup lang="ts">
import type { StopAdherenceRow } from '~/utils/routeAdherenceReport'

const props = defineProps<{ stops: StopAdherenceRow[]; height?: number }>()

const { t } = useI18n()

const VW = 1000
const VH = 300
// Adherence status tokens from main.css (foundations), so the chart follows the theme.
const COLORS = {
  early: 'var(--app-adherence-early)',
  onTime: 'var(--app-adherence-on-time)',
  late: 'var(--app-adherence-late)',
} as const

const maxTotal = computed(() =>
  Math.max(1, ...props.stops.map((s) => s.early.length + s.onTime.length + s.late.length)),
)
const slot = computed(() => (props.stops.length ? VW / props.stops.length : VW))
const barW = computed(() => slot.value * 0.7)
const ticks = computed(() => {
  const n = maxTotal.value
  const step = Math.max(1, Math.ceil(n / 5))
  const out: number[] = []
  for (let v = 0; v <= n; v += step) out.push(v)
  return out
})

function y(v: number) {
  return VH - (v / maxTotal.value) * VH
}

const segments = computed(() =>
  props.stops.map((s, i) => {
    const x = i * slot.value + (slot.value - barW.value) / 2
    const parts = [
      { key: 'early' as const, n: s.early.length },
      { key: 'onTime' as const, n: s.onTime.length },
      { key: 'late' as const, n: s.late.length },
    ]
    let acc = 0
    return parts.map((p) => {
      const from = acc
      acc += p.n
      return { ...p, x, y: y(acc), h: y(from) - y(acc), stop: s }
    })
  }),
)

const legend = computed(() => [
  { key: 'early', label: t('reports.route.early'), color: COLORS.early },
  { key: 'onTime', label: t('reports.route.onTime'), color: COLORS.onTime },
  { key: 'late', label: t('reports.route.late'), color: COLORS.late },
])
</script>

<template>
  <div class="flex flex-col gap-2">
    <div class="relative pl-7">
      <span
        v-for="tick in ticks"
        :key="`t-${tick}`"
        class="absolute left-0 -translate-y-1/2 text-[10px] tabular-nums text-muted"
        :style="{ top: `${(y(tick) / VH) * 100}%` }"
      >{{ tick }}</span>
    <svg
      :viewBox="`0 0 ${VW} ${VH}`"
      class="w-full text-muted"
      :style="{ height: `${height ?? 260}px` }"
      preserveAspectRatio="none"
      role="img"
    >
      <line
        v-for="tick in ticks"
        :key="tick"
        x1="0"
        :x2="VW"
        :y1="y(tick)"
        :y2="y(tick)"
        stroke="currentColor"
        opacity="0.15"
      />
      <template v-for="(bar, i) in segments" :key="stops[i]!.key">
        <rect
          v-for="seg in bar.filter((s) => s.n > 0)"
          :key="seg.key"
          :x="seg.x"
          :y="seg.y"
          :width="barW"
          :height="seg.h"
          :style="{ fill: COLORS[seg.key] }"
          stroke="currentColor"
          stroke-opacity="0.25"
        >
          <title>{{ seg.stop.stopName }}: {{ seg.n }}</title>
        </rect>
      </template>
    </svg>
    </div>

    <div class="flex pl-7">
      <div
        v-for="s in stops"
        :key="s.key"
        class="min-w-0 flex-1 px-0.5 text-center text-[10px] text-muted"
        :title="s.stopName"
      >
        <span class="inline-block max-h-24 overflow-hidden [writing-mode:vertical-rl] rotate-180">{{ s.stopName }}</span>
      </div>
    </div>

    <ul class="flex flex-wrap justify-center gap-4 text-xs text-muted">
      <li v-for="l in legend" :key="l.key" class="flex items-center gap-1.5">
        <span class="inline-block size-3 rounded-sm border border-black/20" :style="{ background: l.color }" />
        {{ l.label }}
      </li>
    </ul>
  </div>
</template>
