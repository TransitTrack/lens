<script setup lang="ts">
import { useQuery } from '@pinia/colada'
import { routeAdherenceQuery } from '~/composables/api/queries/avl'
import { routesQuery } from '~/composables/api/queries/gtfs'
import AppPage from '~/components/shell/AppPage.vue'
import PollControl from '~/components/shell/PollControl.vue'
import NoRealtimeState from '~/components/shell/NoRealtimeState.vue'
import { useFeeds } from '~/composables/useFeeds'
import { useReportCoverage } from '~/composables/api/useReportCoverage'
import ReportCoverageStrip from '~/components/reports/ReportCoverageStrip.vue'
import DateRangeInput from '~/components/reports/DateRangeInput.vue'
import AdherenceStackedChart from '~/components/charts/AdherenceStackedChart.vue'
import { isValidAdherenceRange } from '~/utils/adherenceReport'
import { formatHm, parseHm } from '~/utils/tripFilters'
import { formatAdherence, signedAdherence } from '~/utils/adherence'
import {
  DEFAULT_THRESHOLDS,
  NO_BLOCK,
  adherenceToCsv,
  buildRouteAdherence,
  filterPassages,
  overallAdherence,
  summarizePassages,
  type AdherenceSummaryRow,
  type StopPassageRef,
  vehicleName,
} from '~/utils/routeAdherenceReport'

interface ReportFilters {
  routeId: string | null
  startDate: string
  endDate: string
  fromTime: string
  toTime: string
  earlyMin: number
  lateMin: number
}

function today(): string {
  // Machine format: 'en-CA' yields ISO yyyy-mm-dd for the API and date inputs, so it must not follow the UI locale.
  const parts = new Intl.DateTimeFormat('en-CA').formatToParts(new Date())
  const value = (type: Intl.DateTimeFormatPartTypes) =>
    parts.find((part) => part.type === type)?.value ?? ''
  return `${value('year')}-${value('month')}-${value('day')}`
}

const { t } = useI18n()
const { selectedFeedCode, selectedAvlFeedCode, feedPath } = useFeeds()

// Deep-linked from the route summary (route and date range already chosen).
const route = useRoute()
function queryString(key: string): string | null {
  const v = route.query[key]
  return typeof v === 'string' ? v : null
}

const filters = reactive<ReportFilters>({
  routeId: queryString('routeId'),
  startDate: queryString('startDate') ?? today(),
  endDate: queryString('endDate') ?? today(),
  fromTime: '00:00',
  toTime: '23:59',
  earlyMin: DEFAULT_THRESHOLDS.earlySec / 60,
  lateMin: DEFAULT_THRESHOLDS.lateSec / 60,
})
const view = ref<'table' | 'chart'>('table')
type ReportTab = 'stops' | 'trips' | 'blocks'
const tab = ref<ReportTab>('stops')
// One direction is shown at a time (long routes made the stacked layout a long scroll); all of
// them are still rendered for print. `null` = the first direction that has data.
const selectedDirection = ref<number | null>(null)
const onlyDeviations = ref(false)
// Stop rows whose early/late trips are unfolded; keyed by the row's `key` (direction:stopId#occurrence).
const expandedStops = ref<Record<string, boolean>>({})
function toggleStop(key: string) {
  expandedStops.value = { ...expandedStops.value, [key]: !expandedStops.value[key] }
}
// Block the report is narrowed to (drill-down), `null` = whole route.
const selectedBlock = ref<string | null>(null)
const submitted = ref<ReportFilters | null>(null)

// What data exists, so the filters can say so before a report is run.
const { stripProps, blocked, selectLatestIfEmpty, annotateRoutes } = useReportCoverage({ feedCode: selectedAvlFeedCode, startDate: toRef(filters, 'startDate'), endDate: toRef(filters, 'endDate'), routeId: toRef(filters, 'routeId') })
selectLatestIfEmpty((date) => {
  filters.startDate = date
  filters.endDate = date
})

// The filters panel starts open and collapses once a report has run, so the
// results get the room back; re-opening is still one click away via the
// accordion header.
const FILTERS_ACCORDION_VALUE = 'filters'
const filtersAccordionItems = computed(() => [
  { label: t('reports.filters.title'), value: FILTERS_ACCORDION_VALUE },
])
const openFilterAccordion = ref<string | undefined>(FILTERS_ACCORDION_VALUE)

const {
  data: routes,
  isLoading: routesLoading,
  error: routesError,
} = useQuery(() => ({
  ...routesQuery({ feedCode: selectedFeedCode.value! }),
  enabled: !!selectedFeedCode.value,
}))

const routeItems = computed(() =>
  [...(routes.value ?? [])]
    .sort((a, b) =>
      (a.routeShortName ?? a.routeId).localeCompare(b.routeShortName ?? b.routeId, undefined, {
        numeric: true,
      }),
    )
    .map((r) => ({
      label: `${r.routeShortName ?? r.routeId} — ${r.routeLongName ?? ''}`,
      value: r.routeId,
    })),
)

const canRun = computed(
  () =>
    !!selectedAvlFeedCode.value &&
    !!filters.routeId &&
    isValidAdherenceRange(filters.startDate, filters.endDate)
    && !blocked.value,
)

function runReport() {
  if (!canRun.value || !filters.routeId) return
  submitted.value = { ...filters }
  selectedBlock.value = null
  expandedStops.value = {}
  selectedDirection.value = null
  openFilterAccordion.value = undefined
}

// Auto-run once for a deep link as soon as the AVL feed resolves.
if (filters.routeId) {
  if (canRun.value) {
    runReport()
  } else {
    const stopAutoRun = watch(canRun, (ok) => {
      if (!ok) return
      runReport()
      stopAutoRun()
    })
  }
}

const {
  data: adherence,
  isLoading: adherenceLoading,
  error: adherenceError,
} = useQuery(() => ({
  ...routeAdherenceQuery({ feedCode: selectedAvlFeedCode.value!, routeId: submitted.value?.routeId ?? '', startDate: submitted.value?.startDate ?? '', endDate: submitted.value?.endDate ?? '' }),
  enabled: !!selectedAvlFeedCode.value && !!submitted.value,
}))

const thresholds = computed(() => ({
  earlySec: (submitted.value?.earlyMin ?? DEFAULT_THRESHOLDS.earlySec / 60) * 60,
  lateSec: (submitted.value?.lateMin ?? DEFAULT_THRESHOLDS.lateSec / 60) * 60,
}))
const timeScope = computed(() => ({
  fromSec: parseHm(submitted.value?.fromTime) ?? 0,
  toSec: parseHm(submitted.value?.toTime) ?? Number.POSITIVE_INFINITY,
}))

const directions = computed(() =>
  submitted.value
    ? buildRouteAdherence(
        filterPassages(adherence.value ?? [], { blockId: selectedBlock.value }),
        thresholds.value,
        timeScope.value.fromSec,
        timeScope.value.toSec,
      )
    : [],
)

const activeDirection = computed(() => {
  const ds = directions.value
  return ds.some((d) => d.direction === selectedDirection.value) ? selectedDirection.value : (ds[0]?.direction ?? 0)
})

interface DirectionTab {
  direction: number
  from: string
  to: string
  stops: number
  onTimePct: number
}
const directionTabs = computed<DirectionTab[]>(() =>
  directions.value.map((d) => {
    const total = d.stops.reduce((n, x) => n + x.early.length + x.onTime.length + x.late.length, 0)
    const ok = d.stops.reduce((n, x) => n + x.onTime.length, 0)
    return {
      direction: d.direction,
      from: d.stops[0]?.stopName ?? '',
      to: d.stops[d.stops.length - 1]?.stopName ?? '',
      stops: d.stops.length,
      onTimePct: total ? (ok / total) * 100 : 0,
    }
  }),
)

function visibleStops<T extends { early: unknown[]; late: unknown[] }>(stops: T[]): T[] {
  return onlyDeviations.value ? stops.filter((x) => x.early.length + x.late.length > 0) : stops
}

const overall = computed(() =>
  overallAdherence(adherence.value ?? [], thresholds.value, {
    ...timeScope.value,
    blockId: selectedBlock.value,
  }),
)

const tabItems = computed(() => [
  { label: t('reports.route.stops'), value: 'stops', icon: 'i-lucide-map-pin' },
  { label: t('reports.route.trips'), value: 'trips', icon: 'i-lucide-git-branch' },
  ...(blockRows.value.some((r) => r.key !== NO_BLOCK)
    ? [{ label: t('reports.route.blocks'), value: 'blocks', icon: 'i-lucide-layers' }]
    : []),
])

function pct(n: number, total: number) {
  return total > 0 ? (n / total) * 100 : 0
}

const blockRows = computed(() =>
  summarizePassages(adherence.value ?? [], thresholds.value, 'block', timeScope.value),
)
const tripRows = computed(() =>
  summarizePassages(adherence.value ?? [], thresholds.value, 'trip', {
    ...timeScope.value,
    blockId: selectedBlock.value,
  }),
)

function blockLabel(r: AdherenceSummaryRow) {
  return r.key === NO_BLOCK ? t('reports.route.noBlock') : r.key
}

function toggleBlock(r: AdherenceSummaryRow) {
  selectedBlock.value = selectedBlock.value === r.key ? null : r.key
}

// A block's own report, for the same dates: it follows the vehicle across every route the block runs.
function blockLink(blockId: string) {
  return {
    path: feedPath('/reports/adherence-block'),
    query: {
      blockId,
      startDate: submitted.value?.startDate,
      endDate: submitted.value?.endDate,
    },
  }
}

function tripRowLink(r: AdherenceSummaryRow) {
  return {
    path: feedPath('/reports/adherence-trip'),
    query: {
      routeId: submitted.value?.routeId,
      tripId: r.tripId,
      startDate: submitted.value?.startDate,
      endDate: submitted.value?.endDate,
    },
  }
}

const submittedRoute = computed(() => routes.value?.find((x) => x.routeId === submitted.value?.routeId))
const routeShort = computed(() => submittedRoute.value?.routeShortName ?? submitted.value?.routeId ?? '')
const routeLong = computed(() => submittedRoute.value?.routeLongName ?? '')

const dateLabel = computed(() =>
  submitted.value
    ? submitted.value.startDate === submitted.value.endDate
      ? submitted.value.startDate
      : `${submitted.value.startDate} – ${submitted.value.endDate}`
    : '',
)

function tripLink(ref: StopPassageRef) {
  return {
    path: feedPath('/reports/adherence-trip'),
    query: {
      routeId: submitted.value?.routeId,
      tripId: ref.tripId,
      startDate: submitted.value?.startDate,
      endDate: submitted.value?.endDate,
    },
  }
}

function pillLabel(ref: StopPassageRef) {
  return `${ref.tripId} (${formatHm(ref.scheduledSec)}) ${signedAdherence(ref.adherenceSec)} · ${vehicleName(ref)}`
}

function downloadCsv() {
  const header = [
    t('reports.route.csv.direction'),
    t('reports.route.csv.seq'),
    t('reports.route.csv.stopId'),
    t('reports.route.csv.stopName'),
    t('reports.route.early'),
    t('reports.route.onTime'),
    t('reports.route.late'),
  ]
  const blob = new Blob([adherenceToCsv(directions.value, header)], { type: 'text/csv;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = `route-adherence-${submitted.value?.routeId}-${submitted.value?.startDate}_${submitted.value?.endDate}.csv`
  a.click()
  URL.revokeObjectURL(url)
}

// PDF = the browser's "Save as PDF" on a print stylesheet that shows only the report.
async function printPdf() {
  tab.value = 'stops'
  await nextTick()
  window.print()
}
</script>

<template>
  <AppPage
    :title="$t('reports.route.title')"
    :description="$t('reports.route.description')"
  >
    <template #actions>
      <PollControl />
    </template>

    <NoRealtimeState v-if="!selectedAvlFeedCode" :what="$t('reports.noRealtime.adherence')" />

    <div v-else class="flex min-h-0 flex-1 flex-col gap-4 py-4">
      <div class="app-frame bg-elevated/20 px-4">
        <UAccordion
          v-model="openFilterAccordion"
          type="single"
          collapsible
          :items="filtersAccordionItems"
        >
          <template #trailing>
            <span v-if="routesLoading" class="text-sm text-dimmed">{{ $t('reports.filters.loadingRoutes') }}</span>
            <UIcon
              name="i-lucide-chevron-down"
              class="shrink-0 size-5 ms-auto group-data-[state=open]:rotate-180 transition-transform duration-200 ease-out motion-reduce:transition-none"
            />
          </template>
          <template #body>
            <UAlert
              v-if="routesError"
              color="error"
              variant="soft"
              icon="i-lucide-alert-triangle"
              :title="$t('reports.error.routes')"
              :description="routesError.message"
            />

            <div v-else class="grid gap-3 md:grid-cols-[minmax(16rem,1fr)_auto] md:items-end">
              <label class="grid min-w-0 gap-1 text-sm font-medium text-muted">
                {{ $t('explore.col.route') }}
                <USelectMenu
                  v-model="filters.routeId"
                  class="w-full"
                  data-testid="report-route"
                  :items="annotateRoutes(routeItems)"
                  value-key="value"
                  searchable
                  :placeholder="$t('reports.filters.selectRoute')"
                  icon="i-lucide-route"
                />
              </label>
              <label class="grid gap-1 text-sm font-medium text-muted">
                {{ $t('reports.filters.dateRange') }}
                <DateRangeInput
                  v-model:start="filters.startDate"
                  v-model:end="filters.endDate"
                  data-testid="report-date-range"
                />
              </label>
            </div>

            <div class="mt-3 grid gap-3 sm:grid-cols-2 md:grid-cols-4">
              <label class="grid gap-1 text-sm font-medium text-muted">
                {{ $t('reports.route.fromTime') }}
                <UInput v-model="filters.fromTime" type="time" data-testid="report-from-time" />
              </label>
              <label class="grid gap-1 text-sm font-medium text-muted">
                {{ $t('reports.route.toTime') }}
                <UInput v-model="filters.toTime" type="time" data-testid="report-to-time" />
              </label>
              <label class="grid gap-1 text-sm font-medium text-muted">
                {{ $t('reports.route.allowedEarly') }}
                <UInput v-model.number="filters.earlyMin" type="number" min="0" max="10" step="0.5" data-testid="report-early-min" />
              </label>
              <label class="grid gap-1 text-sm font-medium text-muted">
                {{ $t('reports.route.allowedLate') }}
                <UInput v-model.number="filters.lateMin" type="number" min="0" max="10" step="0.5" data-testid="report-late-min" />
              </label>
            </div>

            <ReportCoverageStrip
              v-bind="stripProps"
              v-model:start="filters.startDate"
              v-model:end="filters.endDate"
              class="mt-4"
            />

            <div class="mt-4 flex items-center justify-between gap-3">
              <p
                v-if="
                  filters.startDate &&
                  filters.endDate &&
                  !isValidAdherenceRange(filters.startDate, filters.endDate)
                "
                class="text-sm text-error"
              >
                {{ $t('reports.filters.endBeforeStart') }}
              </p>
              <div v-else />
              <UButton
                data-testid="report-run"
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

      <section v-if="submitted" class="min-h-0 app-frame adherence-print">
        <UAlert
          v-if="adherenceError"
          color="error"
          variant="soft"
          icon="i-lucide-alert-triangle"
          :title="$t('reports.error.adherence')"
          :description="adherenceError.message"
          class="m-4"
        />
        <div v-else-if="adherenceLoading && !adherence" class="flex flex-col gap-2 p-4">
          <USkeleton v-for="i in 8" :key="i" class="h-10 w-full" />
        </div>
        <p v-else-if="!directions.length" class="p-4 text-sm text-muted">
          {{ $t('reports.route.empty') }}
        </p>
        <div v-else class="flex flex-col gap-5 p-4 sm:p-5">
          <nav class="flex flex-wrap items-center gap-2 text-sm print:hidden" data-testid="drill-breadcrumb">
            <NuxtLink
              :to="{ path: feedPath('/reports/adherence-routes'), query: { startDate: submitted.startDate, endDate: submitted.endDate } }"
              class="inline-flex items-center gap-1 text-primary hover:underline"
            ><UIcon name="i-lucide-arrow-left" class="size-4" />{{ $t('reports.route.allRoutes') }}</NuxtLink>
            <template v-if="selectedBlock">
              <span class="text-dimmed">/</span>
              <button type="button" class="text-primary hover:underline" @click="selectedBlock = null">{{ routeShort }}</button>
              <span class="text-dimmed">/</span>
              <span class="font-semibold">{{ $t('reports.route.block') }} {{ selectedBlock === NO_BLOCK ? $t('reports.route.noBlock') : selectedBlock }}</span>
            </template>
          </nav>

          <header class="flex flex-wrap items-start justify-between gap-3">
            <div class="min-w-0">
              <div class="flex flex-wrap items-center gap-2">
                <UBadge size="lg" color="primary" variant="solid" class="font-semibold">{{ routeShort }}</UBadge>
                <h2 class="text-lg font-semibold leading-tight">{{ routeLong }}</h2>
              </div>
              <p class="mt-1 text-sm text-muted">
                {{ dateLabel }} · {{ $t('reports.route.thresholdsNote', { early: submitted.earlyMin, late: submitted.lateMin }) }}
              </p>
            </div>
            <div class="flex flex-wrap gap-2 print:hidden">
              <UButton size="sm" variant="outline" icon="i-lucide-download" data-testid="export-csv" @click="downloadCsv">
                {{ $t('reports.route.csv.button') }}
              </UButton>
              <UButton size="sm" variant="outline" icon="i-lucide-file-text" data-testid="export-pdf" @click="printPdf">
                {{ $t('reports.route.pdf') }}
              </UButton>
            </div>
          </header>

          <dl class="grid grid-cols-2 gap-3 md:grid-cols-3 xl:grid-cols-6" data-testid="kpis">
            <div class="rounded-lg border border-default bg-elevated/30 p-3">
              <dt class="text-xs text-muted">{{ $t('reports.col.onTimePct') }}</dt>
              <dd
                class="text-2xl font-semibold tabular-nums"
                :class="overall.onTimePct >= 80 ? 'text-success' : overall.onTimePct >= 50 ? 'text-warning' : 'text-error'"
              >{{ overall.onTimePct.toFixed(1) }}%</dd>
            </div>
            <div class="rounded-lg border border-default bg-elevated/30 p-3">
              <dt class="text-xs text-muted">{{ $t('reports.col.meanAdherence') }}</dt>
              <dd class="text-2xl font-semibold tabular-nums">{{ formatAdherence(Math.round(overall.meanAdherenceSec), $t) }}</dd>
            </div>
            <div class="rounded-lg border border-default bg-elevated/30 p-3">
              <dt class="text-xs text-muted">{{ $t('reports.route.passages') }}</dt>
              <dd class="text-2xl font-semibold tabular-nums">{{ overall.sampleCount }}</dd>
            </div>
            <div class="rounded-lg border border-default bg-elevated/30 p-3">
              <dt class="text-xs text-muted">{{ $t('reports.route.trips') }}</dt>
              <dd class="text-2xl font-semibold tabular-nums">{{ overall.tripCount }}</dd>
            </div>
            <div class="rounded-lg border border-default bg-elevated/30 p-3">
              <dt class="flex items-center gap-1.5 text-xs text-muted"><span class="size-2 rounded-full bg-error" />{{ $t('reports.route.early') }}</dt>
              <dd class="text-2xl font-semibold tabular-nums">{{ overall.early }}</dd>
            </div>
            <div class="rounded-lg border border-default bg-elevated/30 p-3">
              <dt class="flex items-center gap-1.5 text-xs text-muted"><span class="size-2 rounded-full bg-warning" />{{ $t('reports.route.late') }}</dt>
              <dd class="text-2xl font-semibold tabular-nums">{{ overall.late }}</dd>
            </div>
          </dl>

          <div class="flex flex-wrap items-center justify-between gap-3 print:hidden">
            <UTabs v-model="tab" :items="tabItems" :content="false" size="sm" data-testid="report-tabs" />
            <div v-if="tab === 'stops'" class="inline-flex gap-1" role="group">
              <UButton
                size="sm"
                :variant="view === 'table' ? 'solid' : 'outline'"
                icon="i-lucide-table"
                data-testid="view-table"
                @click="view = 'table'"
              >{{ $t('reports.route.viewTable') }}</UButton>
              <UButton
                size="sm"
                :variant="view === 'chart' ? 'solid' : 'outline'"
                icon="i-lucide-chart-column-stacked"
                data-testid="view-chart"
                @click="view = 'chart'"
              >{{ $t('reports.route.viewChart') }}</UButton>
            </div>
          </div>

          <section v-if="tab === 'blocks'" class="print:hidden" data-testid="blocks-summary">
            <table class="report-table w-full text-sm">
              <thead>
                <tr class="border-b border-default text-left text-muted">
                  <th class="py-2">{{ $t('reports.route.block') }}</th>
                  <th class="py-2 text-right">{{ $t('reports.route.trips') }}</th>
                  <th class="py-2 text-right">{{ $t('reports.route.passages') }}</th>
                  <th class="py-2 text-right">{{ $t('reports.col.meanAdherence') }}</th>
                  <th class="py-2 text-right">{{ $t('reports.col.onTimePct') }}</th>
                </tr>
              </thead>
              <tbody>
                <!-- A block opens its own report; trips without a block have none, so that row narrows this report instead. -->
                <tr
                  v-for="b in blockRows"
                  :key="b.key"
                  class="border-b border-default"
                  :class="b.key === NO_BLOCK ? 'cursor-pointer hover:bg-elevated/40' : ''"
                  @click="b.key === NO_BLOCK && (toggleBlock(b), tab = 'stops')"
                >
                  <td class="py-2 font-medium">
                    <span v-if="b.key === NO_BLOCK" class="text-primary">{{ blockLabel(b) }}</span>
                    <NuxtLink v-else :to="blockLink(b.key)" class="text-primary hover:underline">{{ blockLabel(b) }}</NuxtLink>
                  </td>
                  <td class="py-2 text-right tabular-nums">{{ b.tripCount }}</td>
                  <td class="py-2 text-right tabular-nums">{{ b.sampleCount }}</td>
                  <td class="py-2 text-right tabular-nums">{{ formatAdherence(Math.round(b.meanAdherenceSec), $t) }}</td>
                  <td class="py-2 text-right tabular-nums">{{ b.onTimePct.toFixed(1) }}%</td>
                </tr>
              </tbody>
            </table>
          </section>

          <section v-else-if="tab === 'trips'" class="print:hidden" data-testid="trips-summary">
            <table class="report-table w-full text-sm">
              <thead>
                <tr class="border-b border-default text-left text-muted">
                  <th class="py-2">{{ $t('explore.col.trip') }}</th>
                  <th class="py-2">{{ $t('reports.col.serviceDate') }}</th>
                  <th class="py-2">{{ $t('reports.route.block') }}</th>
                  <th class="py-2 text-right">{{ $t('reports.col.meanAdherence') }}</th>
                  <th class="py-2 text-right">{{ $t('reports.col.onTimePct') }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="r in tripRows" :key="r.key" class="border-b border-default">
                  <td class="py-2">
                    <NuxtLink :to="tripRowLink(r)" class="text-primary hover:underline">{{ r.tripId }}</NuxtLink>
                  </td>
                  <td class="py-2">{{ r.serviceDate }}</td>
                  <td class="py-2">
                    <NuxtLink v-if="r.blockId" :to="blockLink(r.blockId)" class="text-primary hover:underline">{{ r.blockId }}</NuxtLink>
                    <span v-else class="text-dimmed">—</span>
                  </td>
                  <td class="py-2 text-right tabular-nums">{{ formatAdherence(Math.round(r.meanAdherenceSec), $t) }}</td>
                  <td class="py-2 text-right tabular-nums">{{ r.onTimePct.toFixed(1) }}%</td>
                </tr>
              </tbody>
            </table>
          </section>

          <template v-else>
            <div class="flex flex-wrap items-stretch gap-2 print:hidden" role="tablist" data-testid="direction-tabs">
              <button
                v-for="dt in directionTabs"
                :key="dt.direction"
                type="button"
                role="tab"
                :aria-selected="dt.direction === activeDirection"
                class="min-w-0 flex-1 rounded-lg border px-3 py-1.5 text-left transition-colors sm:max-w-md"
                :class="dt.direction === activeDirection ? 'border-primary bg-primary/10' : 'border-default hover:bg-elevated/40'"
                @click="selectedDirection = dt.direction"
              >
                <div class="flex items-baseline justify-between gap-3">
                  <span class="text-sm font-semibold">{{ $t('reports.route.direction', { n: dt.direction }) }}</span>
                  <span class="text-xs tabular-nums text-muted">{{ dt.stops }} {{ $t('reports.route.stopsCount') }} · {{ dt.onTimePct.toFixed(0) }}%</span>
                </div>
                <div class="truncate text-xs text-muted">{{ dt.from }} → {{ dt.to }}</div>
              </button>
              <label class="ml-auto flex items-center gap-2 self-center text-sm text-muted">
                <USwitch v-model="onlyDeviations" size="sm" data-testid="only-deviations" />
                {{ $t('reports.route.onlyDeviations') }}
              </label>
            </div>

            <section
              v-for="d in directions"
              :key="d.direction"
              class="break-inside-avoid-page"
              :class="d.direction === activeDirection ? '' : 'hidden print:block'"
            >
              <h3 class="mb-2 hidden text-base font-semibold print:block">{{ $t('reports.route.direction', { n: d.direction }) }}</h3>
              <AdherenceStackedChart v-if="view === 'chart'" :stops="visibleStops(d.stops)" />
              <div v-else>
              <table class="report-table w-full text-sm">
                <thead>
                  <tr class="border-b border-default text-left text-muted">
                    <th class="w-8 py-1.5">#</th>
                    <th class="py-1.5">{{ $t('explore.col.stop') }}</th>
                    <th class="hidden w-1/4 py-1.5 md:table-cell">{{ $t('reports.route.distribution') }}</th>
                    <th class="py-1.5 text-right">{{ $t('reports.route.early') }}</th>
                    <th class="py-1.5 text-right">{{ $t('reports.route.onTime') }}</th>
                    <th class="py-1.5 text-right">{{ $t('reports.route.late') }}</th>
                    <th class="py-1.5 text-right">{{ $t('reports.col.onTimePct') }}</th>
                    <th class="w-8 print:hidden" />
                  </tr>
                </thead>
                <tbody>
                  <template v-for="(s, i) in visibleStops(d.stops)" :key="s.key">
                    <tr
                      class="border-b border-default"
                      :class="s.early.length + s.late.length ? 'cursor-pointer hover:bg-elevated/40' : ''"
                      @click="s.early.length + s.late.length && toggleStop(s.key)"
                    >
                      <td class="py-1.5 text-muted tabular-nums">{{ i + 1 }}</td>
                      <td class="py-1.5">
                        {{ s.stopName }}<span class="ml-2 text-xs text-dimmed">{{ $t('reports.route.idPrefix') }} {{ s.stopId }}</span>
                      </td>
                      <td class="hidden py-1.5 md:table-cell">
                        <div class="flex h-2 w-full overflow-hidden rounded-full bg-elevated">
                          <div class="adh-bar-error" :style="{ width: `${pct(s.early.length, s.early.length + s.onTime.length + s.late.length)}%` }" />
                          <div class="adh-bar-success" :style="{ width: `${pct(s.onTime.length, s.early.length + s.onTime.length + s.late.length)}%` }" />
                          <div class="adh-bar-warning" :style="{ width: `${pct(s.late.length, s.early.length + s.onTime.length + s.late.length)}%` }" />
                        </div>
                      </td>
                      <td class="py-1.5 text-right tabular-nums" :class="s.early.length ? 'font-semibold text-error' : 'text-dimmed'">{{ s.early.length }}</td>
                      <td class="py-1.5 text-right tabular-nums" :class="s.onTime.length ? 'font-semibold text-success' : 'text-dimmed'">{{ s.onTime.length }}</td>
                      <td class="py-1.5 text-right tabular-nums" :class="s.late.length ? 'font-semibold text-warning' : 'text-dimmed'">{{ s.late.length }}</td>
                      <td class="py-1.5 text-right tabular-nums">{{ pct(s.onTime.length, s.early.length + s.onTime.length + s.late.length).toFixed(0) }}%</td>
                      <td class="py-1.5 text-right print:hidden">
                        <UIcon
                          v-if="s.early.length + s.late.length"
                          name="i-lucide-chevron-down"
                          class="size-4 text-muted transition-transform"
                          :class="{ 'rotate-180': expandedStops[s.key] }"
                        />
                      </td>
                    </tr>
                    <tr v-if="s.early.length + s.late.length" :class="expandedStops[s.key] ? '' : 'hidden print:table-row'" class="border-b border-default bg-elevated/20">
                      <td />
                      <td colspan="7" class="py-1.5">
                        <div class="flex flex-wrap gap-1.5">
                          <NuxtLink
                            v-for="p in s.early"
                            :key="`e-${p.tripId}-${p.serviceDate}-${p.vehicleId}`"
                            :to="tripLink(p)"
                          ><UBadge color="error" variant="subtle" size="sm">{{ pillLabel(p) }}</UBadge></NuxtLink>
                          <NuxtLink
                            v-for="p in s.late"
                            :key="`l-${p.tripId}-${p.serviceDate}-${p.vehicleId}`"
                            :to="tripLink(p)"
                          ><UBadge color="warning" variant="subtle" size="sm">{{ pillLabel(p) }}</UBadge></NuxtLink>
                        </div>
                      </td>
                    </tr>
                  </template>
                </tbody>
              </table>
              </div>
            </section>
          </template>
        </div>
      </section>
    </div>
  </AppPage>
</template>

<style>
@media print {
  body * { visibility: hidden; }
  .adherence-print, .adherence-print * { visibility: visible; }
  .adherence-print { position: absolute; inset: 0 auto auto 0; width: 100%; }
}
</style>
