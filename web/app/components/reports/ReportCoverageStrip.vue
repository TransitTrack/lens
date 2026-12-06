<script setup lang="ts">
import type { CoverageDay } from '~/api'
import { type RangeCoverage, dayIntensity, eachDay, latestDayWithData } from '~/utils/reportCoverage'

const props = defineProps<{
  /** Per-day volumes of the window; `undefined` while loading or unavailable. */
  days: CoverageDay[] | undefined
  windowStart: string
  windowEnd: string
  start: string
  end: string
  range: RangeCoverage
  loading?: boolean
  /** Extra blocking reason (e.g. the chosen route has no data); shown as a warning. */
  warning?: string | null
  routeCount?: number
  tripCount?: number
}>()
const emit = defineEmits<{ 'update:start': [string]; 'update:end': [string] }>()

const { t } = useI18n()

const byDate = computed(() => new Map((props.days ?? []).map((d) => [d.date, d])))
const maxMatches = computed(() => Math.max(1, ...(props.days ?? []).map((d) => d.matchCount)))
const cells = computed(() =>
  eachDay(props.windowStart, props.windowEnd).map((date) => {
    const day = byDate.value.get(date)
    return {
      date,
      day,
      share: day ? dayIntensity(day.matchCount, maxMatches.value) : 0,
      selected: date >= props.start && date <= props.end,
      first: date.endsWith('-01'),
    }
  }),
)
const latest = computed(() => latestDayWithData(props.days))

function pick(date: string, extend: boolean) {
  if (extend && props.start) {
    const [a, b] = date < props.start ? [date, props.end || props.start] : [props.start, date]
    emit('update:start', a)
    emit('update:end', b)
  } else {
    emit('update:start', date)
    emit('update:end', date)
  }
}

function cellTitle(c: (typeof cells.value)[number]) {
  return c.day
    ? t('reports.coverage.dayTitle', { date: c.date, n: c.day.matchCount, trips: c.day.tripCount })
    : t('reports.coverage.dayNone', { date: c.date })
}

const message = computed(() => {
  if (props.loading && props.range.status === 'unknown') return { tone: 'text-muted', text: t('reports.coverage.checking') }
  // A fully empty range is the more useful message; the route/trip warning only matters once the range has data.
  if (props.warning && props.range.status !== 'none') return { tone: 'text-warning', text: props.warning }
  switch (props.range.status) {
    case 'none':
      return { tone: 'text-warning', text: t('reports.coverage.rangeNone', { start: props.start, end: props.end }) }
    case 'partial':
      return {
        tone: 'text-muted',
        text: t('reports.coverage.rangePartial', { n: props.range.daysWithData, total: props.range.totalDays }),
      }
    case 'full':
      return { tone: 'text-success', text: t('reports.coverage.rangeFull', { total: props.range.totalDays }, props.range.totalDays) }
    default:
      return null
  }
})

const hasAny = computed(() => (props.days?.length ?? 0) > 0)
</script>

<template>
  <div class="flex flex-col gap-2" data-testid="coverage-strip">
    <div class="flex flex-wrap items-baseline justify-between gap-2">
      <p class="text-xs font-medium text-muted">{{ $t('reports.coverage.title', { n: cells.length }) }}</p>
      <p v-if="days && !hasAny" class="text-xs text-warning">{{ $t('reports.coverage.noneInWindow') }}</p>
      <p v-else-if="latest" class="text-xs text-dimmed">{{ $t('reports.coverage.latest', { date: latest }) }}</p>
    </div>

    <div class="flex gap-0.5 pt-3" role="group" :aria-label="$t('reports.coverage.title', { n: cells.length })">
      <button
        v-for="c in cells"
        :key="c.date"
        type="button"
        :title="cellTitle(c)"
        :data-date="c.date"
        :data-has-data="!!c.day"
        class="group relative flex min-w-0 flex-1 flex-col items-center gap-0.5 rounded-sm px-px pb-0.5 outline-offset-1 transition-colors"
        :class="c.selected ? 'bg-primary/15 outline outline-1 outline-primary' : 'hover:bg-elevated'"
        @click="pick(c.date, $event.shiftKey)"
      >
        <span class="relative block h-9 w-full overflow-hidden rounded-sm bg-elevated/70">
          <span
            v-if="c.day"
            class="absolute inset-x-0 bottom-0 rounded-sm bg-primary/70 group-hover:bg-primary"
            :style="{ height: `${c.share * 100}%` }"
          />
        </span>
        <span class="text-[9px] leading-none tabular-nums" :class="c.day ? 'text-default' : 'text-dimmed'">
          {{ Number(c.date.slice(8)) }}
        </span>
        <span v-if="c.first || c.date === windowStart" class="absolute -top-3 text-[9px] leading-none text-dimmed">
          {{ c.date.slice(5, 7) }}
        </span>
      </button>
    </div>

    <div class="flex flex-wrap items-center justify-between gap-x-4 gap-y-1">
      <p v-if="message" class="text-sm" :class="message.tone" data-testid="coverage-message">{{ message.text }}</p>
      <p v-else class="text-sm text-dimmed">{{ $t('reports.coverage.hint') }}</p>
      <div class="flex flex-wrap items-center gap-3 text-xs text-muted">
        <span v-if="routeCount != null && range.status !== 'none'">
          {{ $t('reports.coverage.summary', { routes: routeCount, trips: tripCount ?? 0 }) }}
        </span>
        <UButton
          v-if="latest && (range.status === 'none' || warning)"
          size="xs"
          variant="soft"
          icon="i-lucide-calendar-check"
          data-testid="coverage-jump"
          @click="pick(latest, false)"
        >
          {{ $t('reports.coverage.jump', { date: latest }) }}
        </UButton>
      </div>
    </div>
  </div>
</template>
