<script setup lang="ts">
import { useQuery } from '@pinia/colada'
import { tripAdherenceQuery } from '~/composables/api/queries/avl'
import { routesQuery, tripsQuery } from '~/composables/api/queries/gtfs'
import type { StopPassage, Trip } from '~/api'
import AppPage from '~/components/shell/AppPage.vue'
import PollControl from '~/components/shell/PollControl.vue'
import NoRealtimeState from '~/components/shell/NoRealtimeState.vue'
import { useFeeds } from '~/composables/useFeeds'
import { useReportCoverage } from '~/composables/api/useReportCoverage'
import ReportCoverageStrip from '~/components/reports/ReportCoverageStrip.vue'
import DateRangeInput from '~/components/reports/DateRangeInput.vue'
import PassageSourceDetails from '~/components/reports/PassageSourceDetails.vue'
import PassageTiming from '~/components/reports/PassageTiming.vue'
import AdherenceProfile from '~/components/charts/AdherenceProfile.vue'
import { adherenceBadge, formatAdherence, signedAdherence } from '~/utils/adherence'
import { DEFAULT_THRESHOLDS, classifyAdherence, vehicleName } from '~/utils/routeAdherenceReport'
import { isValidAdherenceRange } from '~/utils/adherenceReport'
import { occupancyLabel } from '~/utils/vehicleTelemetry'
import { formatHm } from '~/utils/tripFilters'

interface ReportFilters {
  routeId: string | null
  tripId: string | null
  startDate: string
  endDate: string
}

function today(): string {
  // Machine format: 'en-CA' yields ISO yyyy-mm-dd for the API and date inputs, so it must not follow the UI locale.
  const parts = new Intl.DateTimeFormat('en-CA').formatToParts(new Date())
  const value = (type: Intl.DateTimeFormatPartTypes) =>
    parts.find((part) => part.type === type)?.value ?? ''
  return `${value('year')}-${value('month')}-${value('day')}`
}

const { t } = useI18n()
const { selectedFeedCode, selectedAvlFeedCode } = useFeeds()

// Deep-linked from the route-level adherence report (a "Trip" cell there
// links here with the same route, trip and date range already chosen).
const route = useRoute()
function queryString(key: string): string | null {
  const v = route.query[key]
  return typeof v === 'string' ? v : null
}

const filters = reactive<ReportFilters>({
  routeId: queryString('routeId'),
  tripId: queryString('tripId'),
  startDate: queryString('startDate') ?? today(),
  endDate: queryString('endDate') ?? today(),
})
const submitted = ref<ReportFilters | null>(null)

// What data exists, so the filters can say so before a report is run.
const { stripProps, blocked, selectLatestIfEmpty, annotateRoutes, annotateTrips } = useReportCoverage({ feedCode: selectedAvlFeedCode, startDate: toRef(filters, 'startDate'), endDate: toRef(filters, 'endDate'), routeId: toRef(filters, 'routeId'), tripId: toRef(filters, 'tripId') })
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

// Clear the trip selection when the route changes — but a deep link arrives
// with both already set, so skip the first reset or it'd clobber the tripId
// before this watcher's even had a chance to read it.
let skipNextTripReset = !!filters.routeId && !!filters.tripId
watch(
  () => filters.routeId,
  () => {
    if (skipNextTripReset) {
      skipNextTripReset = false
      return
    }
    filters.tripId = null
  },
)

const { data: trips, isLoading: tripsLoading } = useQuery(() => ({
  ...tripsQuery({ feedCode: selectedFeedCode.value!, routeId: filters.routeId ?? undefined }),
  enabled: !!selectedFeedCode.value && !!filters.routeId,
}))

// Narrows the trip list to one direction; `null` = both. Not part of the submitted report.
const directionFilter = ref<number | null>(null)
const directionItems = computed(() => [
  { label: t('explore.trips.bothDirections'), value: null },
  { label: t('reports.route.direction', { n: 0 }), value: 0 },
  { label: t('reports.route.direction', { n: 1 }), value: 1 },
])

const tripItems = computed(() =>
  [...(trips.value ?? [])]
    .filter((trip: Trip) => directionFilter.value == null || (trip.directionId ?? 0) === directionFilter.value)
    .sort((a: Trip, b: Trip) => (a.startTimeSec ?? Infinity) - (b.startTimeSec ?? Infinity))
    .map((trip: Trip) => ({
      label: `${trip.tripId}${trip.startTimeSec != null ? ` (${formatHm(trip.startTimeSec)})` : ''}`,
      value: trip.tripId,
    })),
)

const canRun = computed(
  () =>
    !!selectedAvlFeedCode.value &&
    !!filters.tripId &&
    isValidAdherenceRange(filters.startDate, filters.endDate)
    && !blocked.value,
)

function runReport() {
  if (!canRun.value || !filters.tripId) return
  submitted.value = { ...filters }
  openFilterAccordion.value = undefined
}

// Auto-run once for a deep link, as soon as the AVL feed resolves and makes
// `canRun` true, so the report is already showing instead of making the
// visitor press "Run report" again for a trip they already chose.
if (filters.tripId) {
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
  ...tripAdherenceQuery({ feedCode: selectedAvlFeedCode.value!, tripId: submitted.value?.tripId ?? '', startDate: submitted.value?.startDate ?? '', endDate: submitted.value?.endDate ?? '' }),
  enabled: !!selectedAvlFeedCode.value && !!submitted.value,
}))

type ReportRow = StopPassage

const tripBlockId = computed(() => (adherence.value ?? []).find((p) => p.blockId)?.blockId ?? null)

const rows = computed<ReportRow[]>(() =>
  [...(adherence.value ?? [])].sort((a, b) => {
    if (a.serviceDate !== b.serviceDate) return a.serviceDate.localeCompare(b.serviceDate)
    return a.stopPathIndex - b.stopPathIndex
  }),
)

const TH = DEFAULT_THRESHOLDS

function adherenceTextClass(sec: number | null): string {
  switch (adherenceBadge(sec, t).color) {
    case 'error':
      return 'text-error'
    case 'warning':
      return 'text-warning'
    case 'success':
      return 'text-success'
    default:
      return 'text-muted'
  }
}

interface DayVehicle {
  id: string
  name: string
}

interface DayGroup {
  date: string
  rows: ReportRow[]
  vehicles: DayVehicle[]
  direction: number | null
  observed: number
  onTimePct: number
  meanSec: number
  maxLateSec: number
  maxEarlySec: number
}

/** One entry per distinct vehicle id (identity), carrying the fleet name for display. */
function uniqueVehicles(list: ReportRow[]): DayVehicle[] {
  const byId = new Map<string, DayVehicle>()
  for (const r of list) if (!byId.has(r.vehicleId)) byId.set(r.vehicleId, { id: r.vehicleId, name: vehicleName(r) })
  return [...byId.values()]
}

function summarize(date: string, list: ReportRow[]): DayGroup {
  const seen = list.filter((r) => r.adherenceSec != null)
  const secs = seen.map((r) => r.adherenceSec as number)
  return {
    date,
    rows: list,
    vehicles: uniqueVehicles(list),
    direction: list[0]?.direction ?? null,
    observed: seen.length,
    onTimePct: secs.length ? (secs.filter((x) => classifyAdherence(x, TH) === 'onTime').length / secs.length) * 100 : 0,
    meanSec: secs.length ? secs.reduce((a, c) => a + c, 0) / secs.length : 0,
    maxLateSec: Math.max(0, ...secs),
    maxEarlySec: Math.max(0, ...secs.map((x) => -x)),
  }
}

const days = computed<DayGroup[]>(() => {
  const by = new Map<string, ReportRow[]>()
  for (const r of rows.value) by.set(r.serviceDate, [...(by.get(r.serviceDate) ?? []), r])
  return [...by.entries()].map(([date, list]) => summarize(date, list))
})
const total = computed(() => summarize('', rows.value))
const hasOccupancy = computed(() => rows.value.some((r) => r.occupancyStatus))

const submittedRoute = computed(() => routes.value?.find((r) => r.routeId === submitted.value?.routeId))
const routeStyle = computed(() =>
  submittedRoute.value?.routeColor
    ? { background: `#${submittedRoute.value.routeColor}`, color: `#${submittedRoute.value.routeTextColor || 'ffffff'}` }
    : undefined,
)
const dateLabel = computed(() =>
  submitted.value
    ? submitted.value.startDate === submitted.value.endDate
      ? submitted.value.startDate
      : `${submitted.value.startDate} – ${submitted.value.endDate}`
    : '',
)
const onTimeTone = computed(() =>
  total.value.onTimePct >= 80 ? 'text-success' : total.value.onTimePct >= 50 ? 'text-warning' : 'text-error',
)
</script>

<template>
  <AppPage
    :title="$t('reports.trip.title')"
    :description="$t('reports.trip.description')"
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

            <div
              v-else
              class="grid gap-3 md:grid-cols-2 md:items-end xl:grid-cols-[minmax(0,1.4fr)_minmax(10rem,0.6fr)_minmax(0,1fr)_auto]"
            >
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
              <label class="grid min-w-0 gap-1 text-sm font-medium text-muted">
                {{ $t('reports.route.csv.direction') }}
                <USelectMenu
                  v-model="directionFilter"
                  class="w-full"
                  data-testid="report-direction"
                  :items="directionItems"
                  value-key="value"
                  :search-input="false"
                  :disabled="!filters.routeId"
                  icon="i-lucide-arrow-left-right"
                  @update:model-value="filters.tripId = null"
                />
              </label>
              <label class="grid min-w-0 gap-1 text-sm font-medium text-muted">
                {{ $t('explore.col.trip') }}
                <USelectMenu
                  v-model="filters.tripId"
                  class="w-full"
                  data-testid="report-trip"
                  :items="annotateTrips(tripItems)"
                  value-key="value"
                  searchable
                  :disabled="!filters.routeId"
                  :loading="tripsLoading"
                  :placeholder="$t('reports.filters.selectTrip')"
                  icon="i-lucide-git-branch"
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
      <section v-if="submitted" class="min-h-0 app-frame">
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
        <p v-else-if="!rows.length" class="p-4 text-sm text-muted">
          {{ $t('reports.trip.empty') }}
        </p>
        <div v-else class="flex flex-col gap-5 p-4 sm:p-5">
          <header class="flex flex-wrap items-center gap-3">
            <UBadge
              v-if="submittedRoute"
              size="lg"
              :color="routeStyle ? undefined : 'primary'"
              :variant="routeStyle ? 'solid' : 'subtle'"
              :style="routeStyle"
              class="font-semibold"
            >{{ submittedRoute.routeShortName ?? submittedRoute.routeId }}</UBadge>
            <h2 class="text-lg font-semibold leading-tight">{{ submitted?.tripId }}</h2>
            <span v-if="submittedRoute?.routeLongName" class="text-sm text-muted">{{ submittedRoute.routeLongName }}</span>
            <UBadge v-if="tripBlockId" color="neutral" variant="subtle" icon="i-lucide-layers" data-testid="trip-block">
              {{ $t('reports.route.block') }} {{ tripBlockId }}
            </UBadge>
            <span class="ml-auto text-sm text-muted">
              {{ dateLabel }} · {{ $t('reports.route.thresholdsNote', { early: TH.earlySec / 60, late: TH.lateSec / 60 }) }}
            </span>
          </header>

          <dl class="grid grid-cols-2 gap-3 md:grid-cols-3 xl:grid-cols-5" data-testid="trip-kpis">
            <div class="rounded-lg border border-default bg-elevated/30 p-3">
              <dt class="text-xs text-muted">{{ $t('reports.col.onTimePct') }}</dt>
              <dd class="text-2xl font-semibold tabular-nums" :class="onTimeTone">{{ total.onTimePct.toFixed(1) }}%</dd>
            </div>
            <div class="rounded-lg border border-default bg-elevated/30 p-3">
              <dt class="text-xs text-muted">{{ $t('reports.col.meanAdherence') }}</dt>
              <dd class="text-2xl font-semibold tabular-nums">{{ formatAdherence(Math.round(total.meanSec), $t) }}</dd>
            </div>
            <div class="rounded-lg border border-default bg-elevated/30 p-3">
              <dt class="text-xs text-muted">{{ $t('reports.trip.observedStops') }}</dt>
              <dd class="text-2xl font-semibold tabular-nums">{{ total.observed }}<span class="text-base text-dimmed"> / {{ rows.length }}</span></dd>
            </div>
            <div class="rounded-lg border border-default bg-elevated/30 p-3">
              <dt class="flex items-center gap-1.5 text-xs text-muted"><span class="size-2 rounded-full bg-warning" />{{ $t('reports.trip.maxLate') }}</dt>
              <dd class="text-2xl font-semibold tabular-nums">{{ total.maxLateSec > 0 ? signedAdherence(total.maxLateSec) : '—' }}</dd>
            </div>
            <div class="rounded-lg border border-default bg-elevated/30 p-3">
              <dt class="flex items-center gap-1.5 text-xs text-muted"><span class="size-2 rounded-full bg-error" />{{ $t('reports.trip.maxEarly') }}</dt>
              <dd class="text-2xl font-semibold tabular-nums">{{ total.maxEarlySec > 0 ? signedAdherence(-total.maxEarlySec) : '—' }}</dd>
            </div>
          </dl>

          <section v-for="day in days" :key="day.date" class="flex flex-col gap-3" :data-testid="`day-${day.date}`">
            <div class="flex flex-wrap items-center gap-x-4 gap-y-1 border-b border-default pb-2">
              <h3 class="text-base font-semibold">{{ day.date }}</h3>
              <span class="flex items-center gap-1.5 text-sm text-muted">
                <UIcon name="i-lucide-bus" class="size-4" />{{ day.vehicles.map((v) => v.name).join(', ') }}
              </span>
              <span v-if="day.direction != null" class="text-sm text-muted">{{ $t('reports.route.direction', { n: day.direction }) }}</span>
              <span class="ml-auto text-sm tabular-nums text-muted">
                {{ day.observed }} / {{ day.rows.length }} {{ $t('reports.route.stopsCount') }} · {{ day.onTimePct.toFixed(0) }}%
              </span>
            </div>

            <div class="print:hidden">
              <p class="mb-1 text-xs text-dimmed">{{ $t('reports.trip.profile') }}</p>
              <AdherenceProfile
                :points="day.rows.map((r) => ({ label: r.stopName ?? r.stopId, sec: r.adherenceSec ?? null }))"
                :early-sec="TH.earlySec"
                :late-sec="TH.lateSec"
              />
            </div>

            <div class="min-w-0 overflow-x-auto">
              <table class="report-table w-full min-w-[42rem] text-sm">
                <thead>
                  <tr class="border-b border-default text-left text-muted">
                    <th class="w-8 py-1.5">#</th>
                    <th class="py-1.5">{{ $t('explore.col.stop') }}</th>
                    <th v-if="day.vehicles.length > 1" class="py-1.5">{{ $t('vehicles.field.vehicle') }}</th>
                    <th class="py-1.5 text-right">{{ $t('reports.col.schedule') }}</th>
                    <th class="py-1.5 text-right">{{ $t('reports.col.arrival') }}</th>
                    <th class="py-1.5 text-right">{{ $t('vehicles.avl.column.deviation') }}</th>
                    <th class="py-1.5 pl-4 whitespace-nowrap">{{ $t('passageSource.title') }}</th>
                    <th v-if="hasOccupancy" class="py-1.5 pl-4">{{ $t('reports.col.occupancyStatus') }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr
                    v-for="(r, i) in day.rows"
                    :key="`${r.serviceDate}-${r.stopPathIndex}-${r.vehicleId}`"
                    class="border-b border-default"
                    :class="r.adherenceSec == null && !r.estimatedArrival ? 'text-dimmed' : ''"
                  >
                    <td class="py-1.5 tabular-nums text-muted">{{ i + 1 }}</td>
                    <td class="py-1.5">
                      {{ r.stopName ?? r.stopId }}<span class="ml-2 text-xs text-dimmed">{{ $t('reports.route.idPrefix') }} {{ r.stopId }}</span>
                    </td>
                    <td v-if="day.vehicles.length > 1" class="py-1.5">{{ vehicleName(r) }}</td>
                    <td class="py-1.5 text-right tabular-nums">{{ formatHm(r.scheduledSec) }}</td>
                    <td class="py-1.5 text-right tabular-nums"><PassageTiming :passage="r" kind="arrival" /></td>
                    <td class="py-1.5 text-right">
                      <PassageTiming v-if="r.adherenceSec == null" :passage="r" kind="adherence" />
                      <span
                        v-else
                        class="rounded px-1.5 py-0.5 text-xs font-semibold tabular-nums bg-current/10"
                        :class="adherenceTextClass(r.adherenceSec)"
                      >{{ signedAdherence(r.adherenceSec) }}</span>
                    </td>
                    <td class="py-1.5 pl-4"><PassageSourceDetails :passage="r" /></td>
                    <td v-if="hasOccupancy" class="py-1.5 pl-4">{{ r.occupancyStatus ? occupancyLabel(r.occupancyStatus, $t) : '—' }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </section>
          <p class="text-xs text-dimmed">{{ $t('passageTiming.explanation') }}</p>
        </div>
      </section>
    </div>
  </AppPage>
</template>
