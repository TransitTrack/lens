<script setup lang="ts">
import { useQuery } from '@pinia/colada'
import type { PredictionDayType, PredictionTimeBand } from '~/api'
import { predictionAccuracyQuery } from '~/composables/api/queries/avl'
import { routesQuery } from '~/composables/api/queries/gtfs'
import AppPage from '~/components/shell/AppPage.vue'
import NoRealtimeState from '~/components/shell/NoRealtimeState.vue'
import DateRangeInput from '~/components/reports/DateRangeInput.vue'
import AccuracyByHorizonChart from '~/components/charts/AccuracyByHorizonChart.vue'
import { useFeeds } from '~/composables/useFeeds'
import { addDays } from '~/utils/reportCoverage'
import { isValidAdherenceRange } from '~/utils/adherenceReport'
import {
  ALGORITHM_COLORS,
  algorithmLabel,
  bestAlgorithm,
  formatErrorSec,
  horizonRows,
} from '~/utils/predictionAccuracy'

/** Prediction errors are kept this many days (`transittrack.predict.retention.accuracy-days`). */
const RETENTION_DAYS = 30

const DAY_TYPES: PredictionDayType[] = ['WEEKDAY', 'SATURDAY', 'SUNDAY']
const TIME_BANDS: PredictionTimeBand[] = ['NIGHT', 'MORNING_PEAK', 'MIDDAY', 'AFTERNOON_PEAK', 'EVENING']

interface ReportFilters {
  startDate: string
  endDate: string
  routeId: string | null
  directionId: number | null
  dayType: PredictionDayType | null
  timeBand: PredictionTimeBand | null
}

function today(): string {
  // Machine format: 'en-CA' yields ISO yyyy-mm-dd for the API and date inputs, so it must not follow the UI locale.
  const parts = new Intl.DateTimeFormat('en-CA').formatToParts(new Date())
  const value = (type: Intl.DateTimeFormatPartTypes) =>
    parts.find((part) => part.type === type)?.value ?? ''
  return `${value('year')}-${value('month')}-${value('day')}`
}

const { t, locale } = useI18n()
const { selectedFeedCode, selectedAvlFeedCode, feedPath } = useFeeds()

const route = useRoute()
function queryString(key: string): string | null {
  const v = route.query[key]
  return typeof v === 'string' ? v : null
}

const filters = reactive<ReportFilters>({
  startDate: queryString('startDate') ?? addDays(today(), -6),
  endDate: queryString('endDate') ?? today(),
  routeId: queryString('routeId'),
  directionId: null,
  dayType: null,
  timeBand: null,
})
const submitted = ref<ReportFilters | null>(null)

const FILTERS_ACCORDION_VALUE = 'filters'
const filtersAccordionItems = computed(() => [
  { label: t('reports.filters.title'), value: FILTERS_ACCORDION_VALUE },
])
const openFilterAccordion = ref<string | undefined>(FILTERS_ACCORDION_VALUE)

const { data: routes } = useQuery(() => ({
  ...routesQuery({ feedCode: selectedFeedCode.value! }),
  enabled: !!selectedFeedCode.value,
}))

const ANY = '__any__'
const routeOptions = computed(() => [
  { label: t('reports.accuracy.allRoutes'), value: ANY },
  ...(routes.value ?? [])
    .map((r) => ({
      label: [r.routeShortName, r.routeLongName].filter(Boolean).join(' · ') || r.routeId,
      value: r.routeId,
    }))
    .sort((a, b) => a.label.localeCompare(b.label, undefined, { numeric: true })),
])
const directionOptions = computed(() => [
  { label: t('reports.accuracy.anyDirection'), value: ANY },
  ...[0, 1].map((n) => ({ label: t('reports.accuracy.directionN', { n }), value: String(n) })),
])
// i18n-keys: reports.accuracy.dayType.*
const dayTypeOptions = computed(() => [
  { label: t('reports.accuracy.anyDay'), value: ANY },
  ...DAY_TYPES.map((d) => ({ label: t(`reports.accuracy.dayType.${d}`), value: d })),
])
// i18n-keys: reports.accuracy.timeBand.*
const timeBandOptions = computed(() => [
  { label: t('reports.accuracy.anyTime'), value: ANY },
  ...TIME_BANDS.map((b) => ({ label: t(`reports.accuracy.timeBand.${b}`), value: b })),
])

/** A select bound to a nullable filter: [ANY] stands for "no filter". */
function selectModel<K extends 'routeId' | 'directionId' | 'dayType' | 'timeBand'>(key: K) {
  return computed({
    get: () => (filters[key] == null ? ANY : String(filters[key])),
    set: (v: string) => {
      const value = v === ANY ? null : key === 'directionId' ? Number(v) : v
      ;(filters as Record<K, unknown>)[key] = value
    },
  })
}
const routeModel = selectModel('routeId')
const directionModel = selectModel('directionId')
const dayTypeModel = selectModel('dayType')
const timeBandModel = selectModel('timeBand')

const oldestDate = computed(() => addDays(today(), -(RETENTION_DAYS - 1)))
const beforeRetention = computed(() => !!filters.startDate && filters.startDate < oldestDate.value)

const canRun = computed(
  () => !!selectedAvlFeedCode.value && isValidAdherenceRange(filters.startDate, filters.endDate),
)

function runReport() {
  if (!canRun.value) return
  submitted.value = { ...filters }
  openFilterAccordion.value = undefined
}

if (canRun.value) {
  runReport()
} else {
  const stopAutoRun = watch(canRun, (ok) => {
    if (!ok) return
    runReport()
    stopAutoRun()
  })
}

const {
  data: summaries,
  isLoading,
  error,
} = useQuery(() => ({
  ...predictionAccuracyQuery({
    avlFeedCode: selectedAvlFeedCode.value ?? '',
    startDate: submitted.value?.startDate,
    endDate: submitted.value?.endDate,
    routeId: submitted.value?.routeId ?? undefined,
    directionId: submitted.value?.directionId ?? undefined,
    dayType: submitted.value?.dayType ?? undefined,
    timeBand: submitted.value?.timeBand ?? undefined,
  }),
  enabled: !!selectedAvlFeedCode.value && !!submitted.value,
}))

const results = computed(() => summaries.value ?? [])
const hasSamples = computed(() => results.value.some((s) => s.sampleCount > 0))
const best = computed(() => bestAlgorithm(results.value))
const rows = computed(() => horizonRows(results.value))
const algorithms = computed(() => results.value.map((s) => s.algorithm))

/** The replay of the report's last day, on its route when one is chosen. */
const replayLink = computed(() => ({
  path: feedPath('/reports/prediction-replay'),
  query: { date: submitted.value?.endDate, routeId: submitted.value?.routeId ?? undefined },
}))

function leadLabel(horizonSec: number): string {
  return t('reports.accuracy.lead', { m: Math.round(horizonSec / 60) })
}

function percent(value: number | null | undefined): string {
  if (value == null) return '—'
  return new Intl.NumberFormat(locale.value, { style: 'percent', maximumFractionDigits: 0 }).format(value)
}

function count(value: number): string {
  return new Intl.NumberFormat(locale.value).format(value)
}

/** Mean signed error, as what it means for a rider: later or earlier than the prediction said. */
function biasText(meanErrorSec: number | null | undefined): string {
  if (meanErrorSec == null) return '—'
  if (Math.abs(meanErrorSec) < 1) return t('reports.accuracy.biasNone')
  const value = formatErrorSec(Math.abs(meanErrorSec))
  return meanErrorSec > 0 ? t('reports.accuracy.biasLate', { value }) : t('reports.accuracy.biasEarly', { value })
}
</script>

<template>
  <AppPage :title="$t('reports.accuracy.title')" :description="$t('reports.accuracy.description')">
    <template #actions>
      <UButton :to="replayLink" icon="i-lucide-history" color="neutral" variant="outline" data-testid="accuracy-replay-link">
        {{ $t('reports.accuracy.replayLink') }}
      </UButton>
    </template>
    <NoRealtimeState v-if="!selectedAvlFeedCode" :what="$t('reports.noRealtime.accuracy')" />

    <div v-else class="flex min-h-0 flex-1 flex-col gap-4 py-4">
      <div class="app-frame bg-elevated/20 px-4">
        <UAccordion
          v-model="openFilterAccordion"
          type="single"
          collapsible
          :items="filtersAccordionItems"
        >
          <template #body>
            <div class="grid gap-3 md:grid-cols-[auto_minmax(12rem,1fr)_auto_auto_auto] md:items-end">
              <label class="grid gap-1 text-sm font-medium text-muted">
                {{ $t('reports.filters.dateRange') }}
                <DateRangeInput
                  v-model:start="filters.startDate"
                  v-model:end="filters.endDate"
                  data-testid="accuracy-date-range"
                />
              </label>
              <label class="grid gap-1 text-sm font-medium text-muted">
                {{ $t('reports.accuracy.route') }}
                <USelectMenu
                  v-model="routeModel"
                  :items="routeOptions"
                  value-key="value"
                  data-testid="accuracy-route"
                />
              </label>
              <label class="grid gap-1 text-sm font-medium text-muted">
                {{ $t('reports.accuracy.direction') }}
                <USelect v-model="directionModel" :items="directionOptions" class="w-40" />
              </label>
              <label class="grid gap-1 text-sm font-medium text-muted">
                {{ $t('reports.accuracy.day') }}
                <USelect v-model="dayTypeModel" :items="dayTypeOptions" class="w-36" />
              </label>
              <label class="grid gap-1 text-sm font-medium text-muted">
                {{ $t('reports.accuracy.time') }}
                <USelect v-model="timeBandModel" :items="timeBandOptions" class="w-44" />
              </label>
            </div>

            <div class="mt-4 flex items-center justify-between gap-3">
              <p
                v-if="filters.startDate && filters.endDate && !isValidAdherenceRange(filters.startDate, filters.endDate)"
                class="text-sm text-error"
              >
                {{ $t('reports.filters.endBeforeStart') }}
              </p>
              <p v-else-if="beforeRetention" class="text-sm text-warning">
                {{ $t('reports.accuracy.retention', { days: RETENTION_DAYS }) }}
              </p>
              <div v-else />
              <UButton
                data-testid="accuracy-run"
                icon="i-lucide-play"
                :disabled="!canRun"
                @click="runReport"
              >
                {{ $t('reports.filters.run') }}
              </UButton>
            </div>
          </template>
        </UAccordion>
      </div>

      <section v-if="submitted" class="min-h-0 app-frame">
        <UAlert
          v-if="error"
          color="error"
          variant="soft"
          icon="i-lucide-alert-triangle"
          :title="$t('reports.accuracy.error')"
          :description="error.message"
          class="m-4"
        />
        <div v-else-if="isLoading && !summaries" class="flex flex-col gap-2 p-4">
          <USkeleton v-for="i in 6" :key="i" class="h-10 w-full" />
        </div>
        <p v-else-if="!hasSamples" class="p-4 text-sm text-muted" data-testid="accuracy-empty">
          {{ $t('reports.accuracy.empty') }}
        </p>
        <div v-else class="flex flex-col gap-6 p-4 sm:p-5">
          <div
            class="grid gap-3"
            :class="results.length >= 3 ? 'lg:grid-cols-3' : results.length === 2 ? 'md:grid-cols-2' : ''"
            data-testid="accuracy-cards"
          >
            <article
              v-for="s in results"
              :key="s.algorithm"
              class="flex flex-col gap-3 rounded-lg border bg-elevated/30 p-4"
              :class="s.algorithm === best ? 'border-success' : 'border-default'"
              :data-testid="`accuracy-card-${s.algorithm}`"
            >
              <header class="flex items-center justify-between gap-2">
                <h3 class="flex items-center gap-2 font-semibold text-highlighted">
                  <span class="size-2.5 rounded-full" :style="{ backgroundColor: ALGORITHM_COLORS[s.algorithm] }" />
                  {{ algorithmLabel(s.algorithm) }}
                </h3>
                <UBadge v-if="s.algorithm === best" color="success" variant="subtle" icon="i-lucide-trophy">
                  {{ $t('reports.accuracy.best') }}
                </UBadge>
              </header>
              <div>
                <p class="text-xs text-muted">{{ $t('reports.accuracy.mae') }}</p>
                <p class="text-3xl font-semibold tabular-nums">{{ formatErrorSec(s.meanAbsErrorSec) }}</p>
                <p class="text-xs text-dimmed">{{ $t('reports.accuracy.maeHint') }}</p>
              </div>
              <dl class="grid grid-cols-2 gap-x-4 gap-y-2 text-sm">
                <div class="col-span-2">
                  <dt class="text-xs text-muted">{{ $t('reports.accuracy.bias') }}</dt>
                  <dd class="font-medium">{{ biasText(s.meanErrorSec) }}</dd>
                </div>
                <div>
                  <dt class="text-xs text-muted">{{ $t('reports.accuracy.p90') }}</dt>
                  <dd class="font-medium tabular-nums">{{ formatErrorSec(s.p90AbsErrorSec) }}</dd>
                </div>
                <div>
                  <dt class="text-xs text-muted">{{ $t('reports.accuracy.p95') }}</dt>
                  <dd class="font-medium tabular-nums">{{ formatErrorSec(s.p95AbsErrorSec) }}</dd>
                </div>
                <div>
                  <dt class="text-xs text-muted">{{ $t('reports.accuracy.coverage') }}</dt>
                  <dd class="font-medium tabular-nums">{{ percent(s.predictionCoverage) }}</dd>
                </div>
                <div v-if="s.confidenceCoverage != null">
                  <dt class="text-xs text-muted">{{ $t('reports.accuracy.confidence') }}</dt>
                  <dd class="font-medium tabular-nums">{{ percent(s.confidenceCoverage) }}</dd>
                </div>
              </dl>
              <p class="mt-auto text-xs text-dimmed">
                {{ $t('reports.accuracy.paired', { paired: count(s.pairedSampleCount), eligible: count(s.eligibleCount) }) }}
              </p>
            </article>
          </div>

          <div v-if="rows.length" class="flex flex-col gap-3">
            <div>
              <h3 class="font-semibold text-highlighted">{{ $t('reports.accuracy.byHorizon') }}</h3>
              <p class="text-sm text-muted">{{ $t('reports.accuracy.byHorizonHint') }}</p>
            </div>
            <AccuracyByHorizonChart :rows="rows" :algorithms="algorithms" :lead-label="leadLabel" />
            <table class="report-table w-full text-sm" data-testid="accuracy-horizons">
              <thead>
                <tr class="border-b border-default text-left text-muted">
                  <th class="py-2">{{ $t('reports.accuracy.leadColumn') }}</th>
                  <th v-for="a in algorithms" :key="a" class="py-2 text-right">{{ algorithmLabel(a) }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="row in rows" :key="row.horizonSec" class="border-b border-default">
                  <td class="py-2 text-muted">{{ leadLabel(row.horizonSec) }}</td>
                  <td
                    v-for="a in algorithms"
                    :key="a"
                    class="py-2 text-right tabular-nums"
                    :class="row.best === a ? 'font-semibold text-success' : ''"
                  >
                    {{ formatErrorSec(row.cells[a]?.meanAbsErrorSec) }}
                    <span class="ml-1 text-xs font-normal text-dimmed">
                      {{ $t('reports.accuracy.samples', { n: count(row.cells[a]?.pairedSampleCount ?? 0) }) }}
                    </span>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
      </section>
    </div>
  </AppPage>
</template>
