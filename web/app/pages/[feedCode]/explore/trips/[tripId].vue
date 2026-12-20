<script setup lang="ts">
import { useQuery } from '@pinia/colada'
import { validationFindingsQuery, tripQuery, routeQuery, stopTimesQuery, shapeQuery, stopsByIdsQuery, agenciesQuery } from '~/composables/api/queries/gtfs'
import { tripPatternQuery, blockQuery, scheduleTimesQuery } from '~/composables/api/queries/schedule'
import { agenciesExtent } from '~/utils/joins/extent'
import { indexBy } from '~/utils/joins/routes'
import SplitterGrip from '~/components/shell/SplitterGrip.vue'
import type { SplitterItem } from '@nuxt/ui'
import AppPage from '~/components/shell/AppPage.vue'
import ValidationFindingsPanel from '~/components/explore/ValidationFindingsPanel.vue'
import VehicleRouteMap from '~/components/map/VehicleRouteMap.vue'
import { useFeeds } from '~/composables/useFeeds'

import { routeTypeColor, type LngLat } from '~/utils/gtfs'
import { useSplitLayout } from '~/composables/useSplitLayout'

const { t } = useI18n()
// The trip's line colour, shared by the header badge and the map.
const ROUTE_ACCENT = '#ff0000'
const route = useRoute()
const router = useRouter()
const { selectedFeedCode, feedPath } = useFeeds()
const tripId = computed(() => String(route.params.tripId))

const { data: findings, isLoading: findingsLoading } = useQuery(() => ({
  ...validationFindingsQuery({ feedCode: selectedFeedCode.value!, entityType: 'Trip', entityId: tripId.value }),
  enabled: !!selectedFeedCode.value && !!tripId.value,
}))

const enabled = computed(() => !!selectedFeedCode.value)
const { data: agencies } = useQuery(() => ({
  ...agenciesQuery({ feedCode: selectedFeedCode.value! }),
  enabled: enabled.value,
}))
const extent = computed(() => agenciesExtent(agencies.value ?? []))

const { data: tripData, isLoading: tripLoading, error: tripError } = useQuery(() => ({
  ...tripQuery({ feedCode: selectedFeedCode.value!, tripId: tripId.value }),
  enabled: enabled.value,
}))

// Everything below hangs off the trip: a 404 (null) leaves these disabled.
const hasTrip = computed(() => enabled.value && !!tripData.value)
const { data: tripRoute } = useQuery(() => ({
  ...routeQuery({ feedCode: selectedFeedCode.value!, routeId: tripData.value?.routeId ?? '' }),
  enabled: hasTrip.value,
}))
const { data: pattern } = useQuery(() => ({
  ...tripPatternQuery({ feedCode: selectedFeedCode.value!, patternKey: tripData.value?.patternKey ?? '' }),
  enabled: hasTrip.value && !!tripData.value?.patternKey,
}))
const { data: block } = useQuery(() => ({
  ...blockQuery({ feedCode: selectedFeedCode.value!, blockId: tripData.value?.blockId ?? '', serviceId: tripData.value?.serviceId ?? '' }),
  enabled: hasTrip.value && !!tripData.value?.blockId,
}))
const { data: scheduleTimes } = useQuery(() => ({
  ...scheduleTimesQuery({ feedCode: selectedFeedCode.value!, tripId: tripData.value?.tripId ?? '' }),
  enabled: hasTrip.value,
}))
const { data: rawStopTimes, isLoading: stopTimesLoading, error: stopTimesError } = useQuery(() => ({
  ...stopTimesQuery({ feedCode: selectedFeedCode.value!, tripId: tripData.value?.tripId ?? '' }),
  enabled: hasTrip.value,
}))
const { data: shape } = useQuery(() => ({
  ...shapeQuery({ feedCode: selectedFeedCode.value!, shapeId: tripData.value?.shapeId ?? '' }),
  enabled: hasTrip.value && !!tripData.value?.shapeId,
}))
const stopIds = computed(() => (rawStopTimes.value ?? []).map((st) => st.stopId).filter((id): id is string => !!id))
const { data: stopsData } = useQuery(() => ({
  ...stopsByIdsQuery({ feedCode: selectedFeedCode.value!, stopIds: stopIds.value }),
  enabled: hasTrip.value && stopIds.value.length > 0,
}))

const loading = computed(() => tripLoading.value || stopTimesLoading.value)
const error = computed(() => tripError.value ?? stopTimesError.value)

const trip = computed(() => {
  if (!tripData.value) return null
  const stopById = indexBy(stopsData.value ?? [], 'stopId')
  return {
    ...tripData.value,
    route: tripRoute.value ?? null,
    pattern: pattern.value ?? null,
    block: block.value ?? null,
    scheduleTimes: scheduleTimes.value ?? [],
    stopTimes: (rawStopTimes.value ?? []).map((st) => ({ ...st, stop: st.stopId ? stopById.get(st.stopId) ?? null : null })),
    shape: shape.value ?? null,
  }
})

const stopTimes = computed(() =>
  [...(trip.value?.stopTimes ?? [])].sort((a, b) => a.stopSequence - b.stopSequence),
)
const selectedStopId = ref<string | null>(null)

watch(tripId, () => {
  selectedStopId.value = null
})

const line = computed<LngLat[]>(() => {
  const pts = trip.value?.shape?.points ?? []
  const fromShape = pts
    .filter((p) => p.lat != null && p.lon != null)
    .map((p) => [p.lon, p.lat] as LngLat)
  if (fromShape.length >= 2) return fromShape
  return stopTimes.value
    .filter((s) => s.stop?.stopLat != null && s.stop?.stopLon != null)
    .map((s) => [s.stop!.stopLon as number, s.stop!.stopLat as number] as LngLat)
})

/**
 * Derived schedule times keyed by stopPathIndex: the stop's 0-based position on the trip, which is
 * its row index in `stopTimes`. stop_sequence is not used: feeds start it at 0 or 1, or leave gaps.
 */
const schedByIndex = computed(() => {
  const m = new Map<number, NonNullable<typeof trip.value>['scheduleTimes'][number]>()
  for (const s of trip.value?.scheduleTimes ?? []) m.set(s.stopPathIndex, s)
  return m
})

/**
 * One timetable row per stop, in trip order. The derived schedule time leads; the GTFS time is shown
 * only when it disagrees, and the departure only when the vehicle waits (it differs from arrival).
 */
const timetable = computed(() => {
  const last = stopTimes.value.length - 1
  return stopTimes.value.map((st, index) => {
    const schedule = schedByIndex.value.get(index)
    const gtfsArrival = hm(st.arrivalTime)
    const arrival = schedule ? secToHm(schedule.arrivalSec ?? null) : gtfsArrival
    const departure = schedule ? secToHm(schedule.departureSec ?? null) : hm(st.departureTime)
    return {
      key: st.stopSequence,
      position: index + 1,
      first: index === 0,
      last: index === last,
      stopId: st.stop?.stopId ?? null,
      name: st.stop?.stopName ?? st.stop?.stopId ?? st.stopId ?? '—',
      code: st.stop?.stopName ? st.stop.stopCode || st.stop.stopId : null,
      arrival,
      departure: departure !== '—' && departure !== arrival ? departure : null,
      gtfsArrival: schedule && gtfsArrival !== '—' && gtfsArrival !== arrival ? gtfsArrival : null,
      interpolated: !!schedule?.interpolated,
    }
  })
})

const stops = computed(
  () =>
    ({
      type: 'FeatureCollection',
      features: stopTimes.value
        .map((s, index) => ({ s, schedule: schedByIndex.value.get(index) }))
        .filter(({ s }) => s.stop?.stopLat != null && s.stop?.stopLon != null)
        .map(({ s, schedule }) => {
          const arrival = schedule ? secToHm(schedule.arrivalSec ?? null) : hm(s.arrivalTime)
          const departure = schedule ? secToHm(schedule.departureSec ?? null) : hm(s.departureTime)
          const times = [arrival, departure].filter((time) => time !== '—')
          const timeLabel =
            times.length === 2 && times[0] !== times[1] ? `${times[0]}–${times[1]}` : times[0]
          const name = s.stop!.stopName ?? s.stop!.stopId
          return {
            type: 'Feature',
            geometry: { type: 'Point', coordinates: [s.stop!.stopLon, s.stop!.stopLat] },
            properties: {
              name,
              label: timeLabel ? `${name}\n${timeLabel}` : name,
              stopId: s.stop!.stopId,
              state: 'upcoming',
            },
          }
        }),
    }) as GeoJSON.FeatureCollection,
)

function hm(time: string | null | undefined): string {
  return time ? time.slice(0, 5) : '—'
}

const runtimeSec = computed(() => {
  const tr = trip.value
  return tr?.startTimeSec != null && tr?.endTimeSec != null ? tr.endTimeSec - tr.startTimeSec : null
})

const tripStats = computed(() => ({
  stops: stopTimes.value.length,
  runtime:
    runtimeSec.value != null
      ? t('explore.minutesShort', { n: Math.round(runtimeSec.value / 60) })
      : '—',
  length: trip.value?.pattern?.lengthM
    ? `${(trip.value.pattern.lengthM / 1000).toFixed(1)} km`
    : '—',
  start: trip.value?.startTimeSec != null ? secToHm(trip.value.startTimeSec) : '—',
}))

const { isDesktop, splitterOrientation } = useSplitLayout()
const splitterItems = computed<SplitterItem[]>(() =>
  isDesktop.value
    ? [
        {
          id: 'details',
          slot: 'details',
          sizeUnit: 'px',
          defaultSize: 416,
          minSize: 320,
          maxSize: 560,
          class: 'flex min-h-0 flex-col overflow-hidden',
        },
        { id: 'map', slot: 'map', class: 'flex min-h-0 flex-col overflow-hidden' },
      ]
    : [
        {
          id: 'details',
          slot: 'details',
          defaultSize: 52,
          minSize: 30,
          maxSize: 70,
          class: 'flex min-h-0 flex-col overflow-hidden',
        },
        { id: 'map', slot: 'map', class: 'flex min-h-0 flex-col overflow-hidden' },
      ],
)
</script>

<template>
  <AppPage :title="trip?.tripHeadsign ?? tripId" constrain-content>
    <template #leading>
      <UButton
        icon="i-lucide-arrow-left"
        color="neutral"
        variant="ghost"
        :aria-label="t('common.goBack')"
        @click="router.back()"
      />
    </template>
    <template #actions>
      <ValidationFindingsPanel :findings="findings" :loading="findingsLoading" />
      <UBadge v-if="trip?.route?.routeShortName" :style="{ backgroundColor: routeTypeColor(trip.route.routeType, 'light'), color: '#fff' }">
        {{ trip.route.routeShortName }}
      </UBadge>
    </template>

    <UAlert
      v-if="error"
      color="error"
      variant="soft"
      icon="i-lucide-alert-triangle"
      :title="t('explore.trip.unavailable')"
      :description="error.message"
      class="m-4"
    />
    <div v-else-if="loading && !trip" class="flex min-h-0 flex-1">
      <div class="w-96 shrink-0 border-l border-default p-4">
        <USkeleton v-for="i in 12" :key="i" class="mb-2 h-8 w-full" />
      </div>
      <USkeleton class="min-w-0 flex-1 rounded-none" />
    </div>

    <USplitter
      v-else
      id="trip-detail-splitter"
      :orientation="splitterOrientation"
      :items="splitterItems"
      class="h-full min-h-0 w-full"
    >
      <template #details>
        <aside
          class="flex h-full min-h-0 w-full flex-1 flex-col gap-3 overflow-y-auto overscroll-contain p-4"
        >
          <section class="app-frame shrink-0">
            <header class="border-b border-default px-3 py-2.5">
              <div class="text-xs font-semibold uppercase tracking-wide text-dimmed">
                {{ t('explore.trip.profile') }}
              </div>
              <div class="mt-1 text-xs text-muted">
                {{
                  t('explore.trip.meta', {
                    id: trip?.tripId,
                    dir: trip?.directionId ?? '?',
                    service: trip?.serviceId,
                  })
                }}
              </div>
            </header>
            <div class="flex flex-wrap items-center gap-1.5 p-3 text-xs">
              <UBadge
                v-if="trip?.pattern"
                color="neutral"
                variant="subtle"
                icon="i-lucide-git-branch"
              >
                {{
                  trip.pattern.lengthM
                    ? t('explore.trip.stopsLength', {
                        stops: t('feed.overview.stops', { count: trip.pattern.stopCount }, trip.pattern.stopCount),
                        km: (trip.pattern.lengthM / 1000).toFixed(1),
                      })
                    : t('feed.overview.stops', { count: trip.pattern.stopCount }, trip.pattern.stopCount)
                }}
              </UBadge>
              <NuxtLink
                v-if="trip?.block"
                :to="
                  feedPath(
                    `/explore/blocks/${encodeURIComponent(trip.block.blockId)}?service=${encodeURIComponent(trip.block.serviceId)}`,
                  )
                "
              >
                <UBadge color="primary" variant="subtle" icon="i-lucide-layers">
                  {{ t('explore.trip.block', { id: trip.block.blockId }) }}
                </UBadge>
              </NuxtLink>
              <UBadge v-if="trip?.frequencyBased" color="warning" variant="subtle">
                {{ t('explore.trip.frequencyBased') }}
              </UBadge>
              <UBadge v-if="trip?.noSchedule" color="warning" variant="subtle">
                {{ t('explore.trip.noSchedule') }}
              </UBadge>
              <span v-if="runtimeSec != null" class="text-dimmed">
                {{ t('explore.trip.run', { minutes: Math.round(runtimeSec / 60) }) }}
              </span>
            </div>
          </section>

          <section class="app-frame shrink-0 grid grid-cols-2">
            <div class="border-b border-r border-default p-2">
              <div class="text-[10px] font-medium uppercase tracking-wide text-dimmed">
                {{ t('nav.stops') }}
              </div>
              <div class="mt-1 text-lg font-semibold tabular-nums text-highlighted">
                {{ tripStats.stops }}
              </div>
            </div>
            <div class="border-b border-default p-2">
              <div class="text-[10px] font-medium uppercase tracking-wide text-dimmed">
                {{ t('explore.trip.runtime') }}
              </div>
              <div class="mt-1 text-lg font-semibold tabular-nums text-highlighted">
                {{ tripStats.runtime }}
              </div>
            </div>
            <div class="border-r border-default p-2">
              <div class="text-[10px] font-medium uppercase tracking-wide text-dimmed">
                {{ t('explore.trip.length') }}
              </div>
              <div class="mt-1 text-lg font-semibold tabular-nums text-highlighted">
                {{ tripStats.length }}
              </div>
            </div>
            <div class="p-2">
              <div class="text-[10px] font-medium uppercase tracking-wide text-dimmed">
                {{ t('explore.trip.starts') }}
              </div>
              <div class="mt-1 text-lg font-semibold tabular-nums text-highlighted">
                {{ tripStats.start }}
              </div>
            </div>
          </section>

          <section class="app-frame shrink-0">
            <div class="flex items-baseline justify-between border-b border-default px-3 py-2.5">
              <span class="text-sm font-medium text-highlighted">{{
                t('explore.trip.stopTimetable')
              }}</span>
              <span class="text-xs text-dimmed">{{ t('explore.trip.scheduledTimes') }}</span>
            </div>
            <ol class="py-1.5" data-testid="trip-timetable">
              <li v-for="row in timetable" :key="row.key" class="relative">
                <!-- The route line runs through every station; it starts and ends at the terminals. -->
                <span
                  aria-hidden="true"
                  class="absolute left-[1.375rem] w-0.5 -translate-x-1/2 bg-primary"
                  :class="[row.first ? 'top-1/2' : 'top-0', row.last ? 'bottom-1/2' : 'bottom-0']"
                />
                <button
                  type="button"
                  class="relative grid w-full grid-cols-[2.75rem_minmax(0,1fr)_auto] items-center gap-x-2 py-2 pr-3 text-left transition-colors hover:bg-elevated/60 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-primary"
                  :class="{ 'bg-primary/10 hover:bg-primary/15': row.stopId && row.stopId === selectedStopId }"
                  :disabled="!row.stopId"
                  :aria-pressed="!!row.stopId && row.stopId === selectedStopId"
                  @click="selectedStopId = row.stopId"
                >
                  <span
                    class="mx-auto flex size-5 items-center justify-center rounded-full border-[1.5px] border-primary text-[10px] leading-none font-semibold tabular-nums"
                    :class="row.first || row.last ? 'bg-primary text-inverted' : 'bg-default text-muted'"
                    :title="t('explore.trip.stopNumber')"
                  >
                    {{ row.position }}
                  </span>

                  <span class="min-w-0">
                    <span
                      class="block text-[13px] leading-snug"
                      :class="[
                        row.stopId && row.stopId === selectedStopId ? 'text-primary' : 'text-highlighted',
                        { 'font-semibold': row.first || row.last },
                      ]"
                    >
                      {{ row.name }}
                    </span>
                    <span
                      v-if="row.code || row.interpolated"
                      class="mt-0.5 flex flex-wrap items-center gap-x-2 text-xs text-dimmed"
                    >
                      <span
                        v-if="row.code"
                        class="tabular-nums"
                        :title="t('explore.trip.stopCodeTitle', { id: row.stopId })"
                        >{{ row.code }}</span
                      >
                      <span
                        v-if="row.interpolated"
                        class="rounded-sm bg-elevated px-1 text-[10px]"
                        :title="t('explore.trip.interpTitle')"
                        >{{ t('explore.trip.interp') }}</span
                      >
                    </span>
                  </span>

                  <span class="text-right tabular-nums">
                    <span class="block text-sm font-medium text-highlighted">{{ row.arrival }}</span>
                    <span v-if="row.departure" class="block text-xs text-muted">
                      {{ t('explore.trip.depAt', { time: row.departure }) }}
                    </span>
                    <span
                      v-if="row.gtfsArrival"
                      class="block text-[11px] text-dimmed"
                      :title="t('explore.trip.gtfsTimeTitle')"
                    >
                      {{ t('explore.trip.gtfsTime', { time: row.gtfsArrival }) }}
                    </span>
                  </span>
                </button>
              </li>
            </ol>
          </section>
        </aside>
      </template>
      <template #map>
        <div class="relative h-full min-w-0">
          <VehicleRouteMap
            :line="line"
            :stops="stops"
            :vehicle="null"
            :route-color="ROUTE_ACCENT"
            :route-type="trip?.route?.routeType"
            :extent="extent"
            :focus-id="selectedStopId"
          />
        </div>
      </template>

      <template #resize-handle>
        <SplitterGrip :orientation="splitterOrientation" />
      </template>
    </USplitter>
  </AppPage>
</template>
