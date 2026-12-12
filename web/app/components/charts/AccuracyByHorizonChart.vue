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

// Drawn at the container's real width, so labels stay at their CSS size instead of scaling with the card.
const container = useTemplateRef<HTMLElement>('container')
const { width } = useElementSize(container)
const VW = computed(() => Math.max(320, Math.round(width.value) || 640))
const VH = 220
const PAD = { top: 12, right: 32, bottom: 28, left: 48 }
const plotW = computed(() => VW.value - PAD.left - PAD.right)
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
  return PAD.left + (n <= 1 ? plotW.value / 2 : (i / (n - 1)) * plotW.value)
}

/** A gridline's label, short enough for the axis: `0`, `30 s`, `90 s`, `2 min`. */
function tickLabel(sec: number): string {
  if (sec === 0) return '0'
  return sec % 60 === 0 ? `${sec / 60} min` : `${sec} s`
}

/** The first and last lead labels hug the plot's edges so they are never clipped. */
function anchorOf(i: number): 'start' | 'middle' | 'end' {
  if (props.rows.length <= 1) return 'middle'
  return i === 0 ? 'start' : i === props.rows.length - 1 ? 'end' : 'middle'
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
  <div ref="container" class="flex flex-col gap-2">
    <svg :viewBox="`0 0 ${VW} ${VH}`" :width="VW" :height="VH" class="max-w-full text-muted" role="img">
      <g v-for="tick in ticks" :key="tick">
        <line :x1="PAD.left" :x2="VW - PAD.right" :y1="y(tick)" :y2="y(tick)" stroke="currentColor" opacity="0.15" />
        <text :x="PAD.left - 8" :y="y(tick) + 4" text-anchor="end" class="fill-current text-[11px] tabular-nums">
          {{ tickLabel(tick) }}
        </text>
      </g>
      <text
        v-for="(row, i) in rows"
        :key="row.horizonSec"
        :x="anchorOf(i) === 'start' ? x(i) - 4 : anchorOf(i) === 'end' ? x(i) + 4 : x(i)"
        :y="VH - 8"
        :text-anchor="anchorOf(i)"
        class="fill-current text-[11px]"
      >
        {{ leadLabel(row.horizonSec) }}
      </text>
      <g v-for="s in series" :key="s.algorithm">
        <path :d="s.path" fill="none" :stroke="s.color" stroke-width="2" stroke-linejoin="round" />
        <circle
          v-for="p in s.points"
          :key="p.row.horizonSec"
          :cx="x(p.i)"
          :cy="y(p.mae)"
          r="3.5"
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
