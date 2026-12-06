<script setup lang="ts">
import { signedAdherence } from '~/utils/adherence'

export interface ProfilePoint {
  label: string
  /** seconds, positive = late; `null` = not observed */
  sec: number | null
}

const props = defineProps<{
  points: ProfilePoint[]
  earlySec: number
  lateSec: number
  height?: number
}>()

const VW = 1000
const VH = 140
const MID = VH / 2

const scale = computed(() => {
  const peak = Math.max(300, props.lateSec, props.earlySec, ...props.points.map((p) => Math.abs(p.sec ?? 0)))
  return (MID - 6) / peak
})
const slot = computed(() => (props.points.length ? VW / props.points.length : VW))
const barW = computed(() => Math.max(2, Math.min(slot.value * 0.7, 28)))

const bars = computed(() =>
  props.points.map((p, i) => {
    const x = i * slot.value + (slot.value - barW.value) / 2
    if (p.sec == null) return { x, y: MID - 1.5, h: 3, cls: 'fill-current text-dimmed/40', p }
    const h = Math.max(2, Math.abs(p.sec) * scale.value)
    const cls =
      p.sec > props.lateSec
        ? 'fill-warning'
        : p.sec < -props.earlySec
          ? 'fill-error'
          : 'fill-success'
    return { x, y: p.sec >= 0 ? MID - h : MID, h, cls, p }
  }),
)

const bandTop = computed(() => MID - props.lateSec * scale.value)
const bandHeight = computed(() => (props.lateSec + props.earlySec) * scale.value)
</script>

<template>
  <svg
    :viewBox="`0 0 ${VW} ${VH}`"
    class="w-full text-muted"
    :style="{ height: `${height ?? 120}px` }"
    preserveAspectRatio="none"
    role="img"
  >
    <rect :x="0" :y="bandTop" :width="VW" :height="bandHeight" class="fill-success/10" />
    <line x1="0" :x2="VW" :y1="MID" :y2="MID" stroke="currentColor" opacity="0.4" />
    <rect v-for="(b, i) in bars" :key="i" :x="b.x" :y="b.y" :width="barW" :height="b.h" rx="1.5" :class="b.cls">
      <title>{{ b.p.label }}: {{ b.p.sec == null ? '—' : signedAdherence(b.p.sec) }}</title>
    </rect>
  </svg>
</template>
