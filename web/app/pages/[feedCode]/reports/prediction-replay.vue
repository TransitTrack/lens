<script setup lang="ts">
import { useQuery } from '@pinia/colada'
import type { PredictionAlgorithm, TripPredictionAccuracy } from '~/api'
import { tripPredictionAccuracyQuery, tripPredictionReplayQuery } from '~/composables/api/queries/avl'
import { agenciesQuery, routesQuery } from '~/composables/api/queries/gtfs'
import AppPage from '~/components/shell/AppPage.vue'
import NoRealtimeState from '~/components/shell/NoRealtimeState.vue'
import DateInput from '~/components/reports/DateInput.vue'
import { useFeeds } from '~/composables/useFeeds'
import { formatClock } from '~/utils/clock'
import { secToClock } from '~/utils/gtfsTime'
import {
  ALGORITHM_COLORS,
  algorithmLabel,
  bestAtStop,
  defaultHorizon,
  errorTone,
  formatErrorSec,
  replayPrediction,
  runErrors,
} from '~/utils/predictionAccuracy'

function today(): string {
  // Machine format: 'en-CA' yields ISO yyyy-mm-dd for the API and date inputs, so it must not follow the UI locale.
  const parts = new Intl.DateTimeFormat('en-CA').formatToParts(new Date())
  const value = (type: Intl.DateTimeFormatPartTypes) =>
    parts.find((part) => part.type === type)?.value ?? ''
  return `${value('year')}-${value('month')}-${value('day')}`
}

const { t, locale } = useI18n()
const { selectedFeedCode, selectedAvlFeedCode } = useFeeds()
const route = useRoute()
const router = useRouter()

function queryString(key: string): string | null {
  const v = route.query[key]
  return typeof v === 'string' && v ? v : null
}

// The URL holds the selection, so a replay can be shared and the back button steps out of a trip.
const serviceDate = ref(queryString('date') ?? today())
const routeId = ref<string | undefined>(queryString('routeId') ?? undefined)
const tripId = computed(() => queryString('tripId'))

function setQuery(patch: Record<string, string | undefined>) {
  void router.replace({ query: { ...route.query, ...patch } })
}
watch(serviceDate, (date) => setQuery({ date, tripId: undefined }))
watch(routeId, (id) => setQuery({ routeId: id, tripId: undefined }))

function openTrip(trip: TripPredictionAccuracy) {
  void router.push({ query: { ...route.query, date: serviceDate.value, routeId: routeId.value, tripId: trip.tripId } })
}

const { data: routes } = useQuery(() => ({
  ...routesQuery({ feedCode: selectedFeedCode.value! }),
  enabled: !!selectedFeedCode.value,
}))
const routeOptions = computed(() =>
  (routes.value ?? [])
    .map((r) => ({
      label: [r.routeShortName, r.routeLongName].filter(Boolean).join(' · ') || r.routeId,
      value: r.routeId,
    }))
    .sort((a, b) => a.label.localeCompare(b.label, undefined, { numeric: true })),
)

const { data: agencies } = useQuery(() => ({
  ...agenciesQuery({ feedCode: selectedFeedCode.value ?? '' }),
  enabled: !!selectedFeedCode.value,
}))
const agencyTimezone = computed(() => agencies.value?.find((a) => a.agencyTimezone)?.agencyTimezone ?? undefined)

function clock(iso: string | null | undefined): string {
  return iso ? formatClock(iso, { timeZone: agencyTimezone.value, seconds: true, locale: locale.value }) : '—'
}

// --- the route's trips on the day --------------------------------------------------------------
const {
  data: tripList,
  isLoading: tripsLoading,
  error: tripsError,
} = useQuery(() => ({
  ...tripPredictionAccuracyQuery({
    avlFeedCode: selectedAvlFeedCode.value ?? '',
    routeId: routeId.value ?? '',
    serviceDate: serviceDate.value,
  }),
  enabled: !!selectedAvlFeedCode.value && !!routeId.value && !!serviceDate.value && !tripId.value,
}))
const trips = computed(() => tripList.value ?? [])
const listAlgorithms = computed<PredictionAlgorithm[]>(() => {
  const seen: PredictionAlgorithm[] = []
  for (const trip of trips.value) for (const a of trip.byAlgorithm) if (!seen.includes(a.algorithm)) seen.push(a.algorithm)
  return seen
})

function tripMae(trip: TripPredictionAccuracy, algorithm: PredictionAlgorithm) {
  return trip.byAlgorithm.find((a) => a.algorithm === algorithm)?.meanAbsErrorSec ?? null
}

function tripBest(trip: TripPredictionAccuracy): PredictionAlgorithm | null {
  const scored = trip.byAlgorithm.filter((a) => a.meanAbsErrorSec != null)
  if (scored.length < 2) return null
  return scored.reduce((best, a) => (a.meanAbsErrorSec! < best.meanAbsErrorSec! ? a : best)).algorithm
}

// --- one trip's replay ---------------------------------------------------------------------------
const {
  data: replay,
  isLoading: replayLoading,
  error: replayError,
} = useQuery(() => ({
  ...tripPredictionReplayQuery({
    avlFeedCode: selectedAvlFeedCode.value ?? '',
    tripId: tripId.value ?? '',
    serviceDate: serviceDate.value,
  }),
  enabled: !!selectedAvlFeedCode.value && !!tripId.value && !!serviceDate.value,
}))

const horizon = ref<number | undefined>()
const vehicleId = ref<string | undefined>()
watch(replay, (r) => {
  if (!r) return
  if (horizon.value == null || !r.horizonsSec.includes(horizon.value)) horizon.value = defaultHorizon(r.horizonsSec) ?? undefined
  if (!r.runs.some((run) => run.vehicleId === vehicleId.value)) vehicleId.value = r.runs[0]?.vehicleId
}, { immediate: true })

const horizonOptions = computed(() =>
  (replay.value?.horizonsSec ?? []).map((h) => ({ label: t('reports.accuracy.lead', { m: Math.round(h / 60) }), value: h })),
)
const run = computed(() => replay.value?.runs.find((r) => r.vehicleId === vehicleId.value) ?? null)
const summary = computed(() =>
  run.value && horizon.value != null ? runErrors(run.value, replay.value!.algorithms, horizon.value) : [],
)

const TONE_CLASS = {
  success: 'text-success',
  warning: 'text-warning',
  error: 'text-error',
  neutral: 'text-dimmed',
} as const
</script>

<template>
  <AppPage :title="$t('reports.replay.title')" :description="$t('reports.replay.description')">
    <NoRealtimeState v-if="!selectedAvlFeedCode" :what="$t('reports.noRealtime.accuracy')" />

    <div v-else class="flex min-h-0 flex-1 flex-col gap-4 py-4">
      <div class="app-frame flex flex-wrap items-end gap-3 bg-elevated/20 p-4">
        <label class="grid gap-1 text-sm font-medium text-muted">
          {{ $t('reports.replay.serviceDate') }}
          <DateInput v-model="serviceDate" data-testid="replay-date" />
        </label>
        <label class="grid min-w-64 flex-1 gap-1 text-sm font-medium text-muted">
          {{ $t('reports.accuracy.route') }}
          <USelectMenu
            v-model="routeId"
            :items="routeOptions"
            value-key="value"
            :placeholder="$t('reports.replay.chooseRoute')"
            data-testid="replay-route"
          />
        </label>
      </div>

      <!-- One trip -->
      <section v-if="tripId" class="app-frame flex flex-col gap-4 p-4 sm:p-5" data-testid="replay-trip">
        <div class="flex flex-wrap items-center justify-between gap-3">
          <div class="flex items-center gap-3">
            <UButton
              icon="i-lucide-arrow-left"
              color="neutral"
              variant="ghost"
              :aria-label="$t('reports.replay.backToTrips')"
              @click="setQuery({ tripId: undefined })"
            />
            <div>
              <h2 class="font-semibold text-highlighted">
                {{ $t('reports.replay.trip', { trip: tripId }) }}
                <span v-if="replay?.tripHeadsign" class="font-normal text-muted">· {{ replay.tripHeadsign }}</span>
              </h2>
              <p class="text-sm text-muted">{{ serviceDate }}</p>
            </div>
          </div>
          <div v-if="replay" class="flex flex-wrap items-center gap-3">
            <USelect
              v-if="replay.runs.length > 1"
              v-model="vehicleId"
              :items="replay.runs.map((r) => ({ label: $t('reports.replay.vehicle', { vehicle: r.vehicleId }), value: r.vehicleId }))"
              class="w-44"
            />
            <span v-else-if="run" class="text-sm text-muted">{{ $t('reports.replay.vehicle', { vehicle: run.vehicleId }) }}</span>
            <label class="flex items-center gap-2 text-sm text-muted">
              {{ $t('reports.replay.predictedAhead') }}
              <USelect v-model="horizon" :items="horizonOptions" class="w-28" data-testid="replay-horizon" />
            </label>
          </div>
        </div>

        <UAlert
          v-if="replayError"
          color="error"
          variant="soft"
          icon="i-lucide-alert-triangle"
          :title="$t('reports.replay.unavailable')"
          :description="replayError.message"
        />
        <div v-else-if="replayLoading && !replay" class="flex flex-col gap-2">
          <USkeleton v-for="i in 8" :key="i" class="h-9 w-full" />
        </div>
        <template v-else-if="replay && run && horizon != null">
          <p class="text-sm text-muted">{{ $t('reports.replay.howToRead', { lead: horizonOptions.find((o) => o.value === horizon)?.label }) }}</p>
          <div class="flex flex-wrap gap-3" data-testid="replay-summary">
            <div
              v-for="s in summary"
              :key="s.algorithm"
              class="flex items-center gap-2 rounded-lg border border-default bg-elevated/30 px-3 py-2 text-sm"
            >
              <span class="size-2.5 rounded-full" :style="{ backgroundColor: ALGORITHM_COLORS[s.algorithm] }" />
              <span class="font-medium">{{ algorithmLabel(s.algorithm) }}</span>
              <span class="tabular-nums text-muted">{{ $t('reports.replay.tripMae', { value: formatErrorSec(s.mae), n: s.samples }) }}</span>
            </div>
          </div>

          <div class="overflow-x-auto">
            <table class="report-table w-full text-sm" data-testid="replay-stops">
              <thead>
                <tr class="border-b border-default text-left text-muted">
                  <th class="py-2 pr-3">{{ $t('reports.replay.stop') }}</th>
                  <th class="py-2 pr-3 text-right">{{ $t('reports.replay.scheduled') }}</th>
                  <th class="py-2 pr-3 text-right">{{ $t('reports.replay.actual') }}</th>
                  <th v-for="a in replay.algorithms" :key="a" class="py-2 pr-3 text-right">
                    <span class="inline-flex items-center gap-1.5">
                      <span class="size-2 rounded-full" :style="{ backgroundColor: ALGORITHM_COLORS[a] }" />
                      {{ algorithmLabel(a) }}
                    </span>
                  </th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="stop in run.stops"
                  :key="stop.stopPathIndex"
                  class="border-b border-default"
                  :class="stop.actualArrival ? '' : 'text-dimmed'"
                >
                  <td class="py-2 pr-3">
                    <span class="mr-2 tabular-nums text-dimmed">{{ stop.stopPathIndex + 1 }}</span>
                    {{ stop.stopName ?? stop.stopId }}
                  </td>
                  <td class="py-2 pr-3 text-right tabular-nums">{{ clock(stop.scheduledArrival) }}</td>
                  <td class="py-2 pr-3 text-right font-medium tabular-nums">{{ clock(stop.actualArrival) }}</td>
                  <td
                    v-for="a in replay.algorithms"
                    :key="a"
                    class="py-2 pr-3 text-right tabular-nums"
                    :class="bestAtStop(stop, replay.algorithms, horizon) === a ? 'bg-success/10' : ''"
                  >
                    <template v-if="replayPrediction(stop, a, horizon)">
                      <span>{{ clock(replayPrediction(stop, a, horizon)!.predictedArrival) }}</span>
                      <span class="ml-2 font-medium" :class="TONE_CLASS[errorTone(replayPrediction(stop, a, horizon)!.errorSec)]">
                        {{ formatErrorSec(replayPrediction(stop, a, horizon)!.errorSec, true) }}
                      </span>
                    </template>
                    <span v-else class="text-dimmed">—</span>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
          <p class="text-xs text-dimmed">{{ $t('reports.replay.errorLegend') }}</p>
        </template>
      </section>

      <!-- The route's trips -->
      <section v-else-if="routeId" class="app-frame">
        <UAlert
          v-if="tripsError"
          color="error"
          variant="soft"
          icon="i-lucide-alert-triangle"
          :title="$t('reports.replay.unavailable')"
          :description="tripsError.message"
          class="m-4"
        />
        <div v-else-if="tripsLoading && !tripList" class="flex flex-col gap-2 p-4">
          <USkeleton v-for="i in 8" :key="i" class="h-10 w-full" />
        </div>
        <p v-else-if="!trips.length" class="p-4 text-sm text-muted" data-testid="replay-no-trips">
          {{ $t('reports.replay.noTrips') }}
        </p>
        <div v-else class="overflow-x-auto p-4">
          <p class="mb-3 text-sm text-muted">{{ $t('reports.replay.tripsHint') }}</p>
          <table class="report-table w-full text-sm" data-testid="replay-trips">
            <thead>
              <tr class="border-b border-default text-left text-muted">
                <th class="py-2 pr-3">{{ $t('reports.replay.start') }}</th>
                <th class="py-2 pr-3">{{ $t('reports.replay.tripColumn') }}</th>
                <th class="py-2 pr-3">{{ $t('reports.replay.vehicles') }}</th>
                <th class="py-2 pr-3 text-right">{{ $t('reports.replay.stopsScored') }}</th>
                <th v-for="a in listAlgorithms" :key="a" class="py-2 pr-3 text-right">{{ algorithmLabel(a) }}</th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="trip in trips"
                :key="trip.tripId"
                class="cursor-pointer border-b border-default transition-colors hover:bg-elevated/40"
                :data-testid="`replay-trip-${trip.tripId}`"
                @click="openTrip(trip)"
              >
                <td class="py-2 pr-3 tabular-nums">{{ trip.startSec != null ? secToClock(trip.startSec) : '—' }}</td>
                <td class="py-2 pr-3">
                  <span class="font-mono text-primary">{{ trip.tripId }}</span>
                  <span v-if="trip.tripHeadsign" class="ml-2 text-muted">{{ trip.tripHeadsign }}</span>
                </td>
                <td class="py-2 pr-3 text-muted">{{ trip.vehicleIds.join(', ') }}</td>
                <td class="py-2 pr-3 text-right tabular-nums">{{ trip.stopCount }}</td>
                <td
                  v-for="a in listAlgorithms"
                  :key="a"
                  class="py-2 pr-3 text-right tabular-nums"
                  :class="tripBest(trip) === a ? 'font-semibold text-success' : ''"
                >
                  {{ formatErrorSec(tripMae(trip, a)) }}
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>

      <p v-else class="app-frame p-4 text-sm text-muted">{{ $t('reports.replay.pickRoute') }}</p>
    </div>
  </AppPage>
</template>
