<script setup lang="ts">
import type { PredictionAlgorithm } from '~/api'
import { ALGORITHM_COLORS, algorithmLabel, formatErrorSec, type HorizonRow } from '~/utils/predictionAccuracy'

/**
 * Mean absolute error per lead-time horizon, one line per algorithm: how much worse each method
 * gets the further ahead it predicts. Lower is better.
 */
const props = defineProps<{
  rows: HorizonRow[]
  algorithms: PredictionAlgorithm[]
  /** Axis label for a horizon (e.g. `≤ 5 min`). */
  leadLabel: (horizonSec: number) => string
}>()

const VW = 640
const VH = 220
const PAD = { top: 12, right: 16, bottom: 28, left: 56 }
const plotW = VW - PAD.left - PAD.right
const plotH = VH - PAD.top - PAD.bottom

const maxValue = computed(() => {
  const values = props.rows.flatMap((r) => Object.values(r.cells).map((c) => c?.meanAbsErrorSec ?? 0))
  return Math.max(60, ...values) * 1.1
})

/** Gridlines at whole minutes, or half minutes when the range is short. */
const ticks = computed(() => {
  const step = maxValue.value > 300 ? 120 : maxValue.value > 120 ? 60 : 30
  const out: number[] = []
  for (let v = 0; v <= maxValue.value; v += step) out.push(v)
  return out
})

function x(i: number): number {
  const n = props.rows.length
  return PAD.left + (n <= 1 ? plotW / 2 : (i / (n - 1)) * plotW)
}

function y(value: number): number {
  return PAD.top + plotH - (value / maxValue.value) * plotH
}

const series = computed(() =>
  props.algorithms.map((algorithm) => {
    const points = props.rows
      .map((row, i) => ({ row, i, mae: row.cells[algorithm]?.meanAbsErrorSec ?? null }))
      .filter((p): p is typeof p & { mae: number } => p.mae != null)
    return {
      algorithm,
      color: ALGORITHM_COLORS[algorithm],
      points,
      path: points.map((p, k) => `${k ? 'L' : 'M'}${x(p.i).toFixed(1)},${y(p.mae).toFixed(1)}`).join(' '),
    }
  }),
)
</script>

<template>
  <div class="flex flex-col gap-2">
    <svg :viewBox="`0 0 ${VW} ${VH}`" class="w-full text-muted" role="img">
      <g v-for="tick in ticks" :key="tick">
        <line :x1="PAD.left" :x2="VW - PAD.right" :y1="y(tick)" :y2="y(tick)" stroke="currentColor" opacity="0.15" />
        <text :x="PAD.left - 8" :y="y(tick) + 4" text-anchor="end" class="fill-current text-[11px]">
          {{ formatErrorSec(tick) }}
        </text>
      </g>
      <text
        v-for="(row, i) in rows"
        :key="row.horizonSec"
        :x="x(i)"
        :y="VH - 8"
        text-anchor="middle"
        class="fill-current text-[11px]"
      >
        {{ leadLabel(row.horizonSec) }}
      </text>
      <g v-for="s in series" :key="s.algorithm">
        <path :d="s.path" fill="none" :stroke="s.color" stroke-width="2.5" stroke-linejoin="round" />
        <circle
          v-for="p in s.points"
          :key="p.row.horizonSec"
          :cx="x(p.i)"
          :cy="y(p.mae)"
          r="4"
          :fill="s.color"
          stroke="white"
          stroke-width="1.5"
        >
          <title>{{ algorithmLabel(s.algorithm) }} · {{ leadLabel(p.row.horizonSec) }}: {{ formatErrorSec(p.mae) }}</title>
        </circle>
      </g>
    </svg>
    <div class="flex flex-wrap items-center justify-center gap-4 text-xs text-muted">
      <span v-for="s in series" :key="s.algorithm" class="flex items-center gap-1.5">
        <span class="h-0.5 w-4 rounded" :style="{ backgroundColor: s.color }" />
        {{ algorithmLabel(s.algorithm) }}
      </span>
    </div>
  </div>
</template>
