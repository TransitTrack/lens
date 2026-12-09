<script setup lang="ts">
import type { MatchStatus, VehicleTrackPoint } from '~/api'
import { useMapStyle } from '~/composables/useMapStyle'
import { useUnits } from '~/composables/useUnits'
import { formatReportTimestamp } from '~/utils/avlReport'
import type { LngLat } from '~/utils/gtfs'
import { boundsOf } from '~/utils/vehicleDetail'

/**
 * Where one vehicle went: its reported positions joined into a trace, each fix coloured by its match status,
 * with the first and last fix marked. Hovering a fix (or focusing one from outside) shows its time and speed.
 */
const props = withDefaults(
  defineProps<{
    points: VehicleTrackPoint[]
    /** IANA zone the fix times are shown in (the agency's). */
    timeZone: string
    /** Index into `points` to centre and ring, e.g. the report row picked in the table. */
    focusIndex?: number | null
  }>(),
  { focusIndex: null },
)
const emit = defineEmits<{ select: [index: number] }>()

const MAP_ID = 'vehicle-track-map'
const mapStyle = useMapStyle()
const map = useMglMap(MAP_ID)
const units = useUnits()
const { t, locale } = useI18n()

/** Fix colours by match status: matched in the accent, rejected in the "late" orange, not yet matched grey. */
const STATUS_COLOR: Record<MatchStatus, string> = {
  MATCHED: '#2563eb',
  UNMATCHED: '#ea580c',
  PENDING: '#a1a1aa',
  SKIPPED: '#a1a1aa',
}

const coords = computed<LngLat[]>(() => props.points.map((p) => [p.lon, p.lat]))

const lineData = computed<GeoJSON.Feature>(() => ({
  type: 'Feature',
  properties: {},
  geometry: { type: 'LineString', coordinates: coords.value },
}))

const pointData = computed<GeoJSON.FeatureCollection>(() => ({
  type: 'FeatureCollection',
  features: props.points.map((p, i) => ({
    type: 'Feature',
    properties: { i, color: STATUS_COLOR[p.matchStatus] ?? STATUS_COLOR.PENDING },
    geometry: { type: 'Point', coordinates: [p.lon, p.lat] },
  })),
}))

const lastIndex = computed(() => props.points.length - 1)

// maplibre doesn't observe its own container; resize with it (e.g. when the filters panel folds).
const mapContainer = useTemplateRef('mapContainer')
let resizeObserver: ResizeObserver | undefined
onMounted(() => {
  resizeObserver = new ResizeObserver(() => map.map?.resize())
  if (mapContainer.value) resizeObserver.observe(mapContainer.value)
})
onBeforeUnmount(() => resizeObserver?.disconnect())

// Opens framed on the trace; a new trace (another vehicle or window) is framed again.
const initialBounds = shallowRef(boundsOf(coords.value) ?? undefined)
const traceKey = computed(() => {
  const p = props.points
  return p.length ? `${p.length}:${p[0]!.ts}:${p[p.length - 1]!.ts}` : ''
})
let firstFit = true
function fit() {
  const b = boundsOf(coords.value)
  if (!b || !map.map || !map.isLoaded) return
  map.map.fitBounds(b, { padding: 48, duration: firstFit ? 0 : 600, maxZoom: 16 })
  firstFit = false
}
watch([traceKey, () => map.isLoaded], fit, { immediate: true })

watch(
  [() => props.focusIndex, () => map.isLoaded],
  () => {
    const p = props.focusIndex != null ? props.points[props.focusIndex] : undefined
    if (!p || !map.map || !map.isLoaded) return
    map.map.easeTo({ center: [p.lon, p.lat], zoom: Math.max(map.map.getZoom(), 15), duration: 500 })
  },
)

const hoverIndex = ref<number | null>(null)
type LayerEvent = { features?: { properties?: Record<string, unknown> }[] }
const indexOf = (e: LayerEvent) => {
  const i = e.features?.[0]?.properties?.i
  return typeof i === 'number' ? i : null
}
function onPointMove(e: LayerEvent) {
  hoverIndex.value = indexOf(e)
  const canvas = map.map?.getCanvas()
  if (canvas) canvas.style.cursor = 'pointer'
}
function onPointLeave() {
  hoverIndex.value = null
  const canvas = map.map?.getCanvas()
  if (canvas) canvas.style.cursor = ''
}
function onPointClick(e: LayerEvent) {
  const i = indexOf(e)
  if (i != null) emit('select', i)
}

/** The fix the info card describes: the hovered one, else the focused one. */
const shownIndex = computed(() => hoverIndex.value ?? props.focusIndex)
const shown = computed(() => (shownIndex.value != null ? props.points[shownIndex.value] : undefined))

// i18n-keys: reports.avl.track.status.*
const statusLabel = (s: MatchStatus) => t(`reports.avl.track.status.${s.toLowerCase()}`)
</script>

<template>
  <div ref="mapContainer" class="relative h-full w-full" data-testid="vehicle-track-map">
    <MglMap
      :map-key="MAP_ID"
      :map-style="mapStyle"
      :bounds="initialBounds"
      :fit-bounds-options="{ padding: 48, animate: false }"
      :attribution-control="false"
      :center="[0, 0]"
      :zoom="2"
    >
      <MglGeoJsonSource source-id="vehicle-track-line" :data="lineData">
        <MglLineLayer
          layer-id="vehicle-track-casing"
          :paint="{ 'line-color': '#0f172a', 'line-width': 6, 'line-opacity': 0.25 }"
          :layout="{ 'line-cap': 'round', 'line-join': 'round' }"
        />
        <MglLineLayer
          layer-id="vehicle-track-line"
          :paint="{ 'line-color': '#2563eb', 'line-width': 3, 'line-opacity': 0.85 }"
          :layout="{ 'line-cap': 'round', 'line-join': 'round' }"
        />
      </MglGeoJsonSource>

      <MglGeoJsonSource source-id="vehicle-track-points" :data="pointData">
        <MglCircleLayer
          layer-id="vehicle-track-points"
          :paint="{
            'circle-radius': ['interpolate', ['linear'], ['zoom'], 10, 2.5, 16, 5],
            'circle-color': ['get', 'color'],
            'circle-stroke-width': 1,
            'circle-stroke-color': '#ffffff',
          }"
          @mousemove="onPointMove"
          @mouseleave="onPointLeave"
          @click="onPointClick"
        />
        <!-- first fix: hollow ring; last fix: solid dark dot -->
        <MglCircleLayer
          layer-id="vehicle-track-start"
          :filter="['==', ['get', 'i'], 0]"
          :paint="{ 'circle-radius': 8, 'circle-color': '#ffffff', 'circle-stroke-width': 3, 'circle-stroke-color': '#16a34a' }"
        />
        <MglCircleLayer
          layer-id="vehicle-track-end"
          :filter="['==', ['get', 'i'], lastIndex]"
          :paint="{ 'circle-radius': 8, 'circle-color': '#18181b', 'circle-stroke-width': 3, 'circle-stroke-color': '#ffffff' }"
        />
        <MglCircleLayer
          v-if="shownIndex != null"
          layer-id="vehicle-track-focus"
          :filter="['==', ['get', 'i'], shownIndex]"
          :paint="{
            'circle-radius': 11,
            'circle-color': 'rgba(37, 99, 235, 0.15)',
            'circle-stroke-width': 2.5,
            'circle-stroke-color': '#2563eb',
          }"
        />
      </MglGeoJsonSource>
    </MglMap>

    <!-- The described fix: time, speed, match status. -->
    <div
      v-if="shown"
      class="pointer-events-none absolute left-3 top-3 z-10 rounded-lg bg-default/95 px-3 py-2 text-xs shadow-sm ring ring-default backdrop-blur"
      data-testid="vehicle-track-fix"
    >
      <div class="font-medium tabular-nums text-highlighted">
        {{ formatReportTimestamp(shown.ts, timeZone, locale) }}
      </div>
      <div class="mt-0.5 flex items-center gap-1.5 text-muted">
        <span class="size-2 rounded-full" :style="{ backgroundColor: STATUS_COLOR[shown.matchStatus] }" />
        {{ statusLabel(shown.matchStatus) }}
        <template v-if="shown.speedMps != null">· {{ units.speed(shown.speedMps) }}</template>
      </div>
    </div>

    <ul
      class="pointer-events-none absolute bottom-3 left-3 z-10 flex flex-col gap-1 rounded-lg bg-default/95 px-3 py-2 text-xs text-muted shadow-sm ring ring-default backdrop-blur"
      :aria-label="$t('reports.avl.track.legend')"
    >
      <li class="flex items-center gap-2">
        <span class="size-3 rounded-full border-[3px] border-[#16a34a] bg-white" />{{ $t('reports.avl.track.start') }}
      </li>
      <li class="flex items-center gap-2">
        <span class="size-3 rounded-full border-2 border-white bg-[#18181b] ring-1 ring-black/10" />{{ $t('reports.avl.track.end') }}
      </li>
      <li v-for="s in (['MATCHED', 'UNMATCHED', 'PENDING'] as const)" :key="s" class="flex items-center gap-2">
        <span class="mx-0.5 size-2 rounded-full" :style="{ backgroundColor: STATUS_COLOR[s] }" />{{ statusLabel(s) }}
      </li>
    </ul>
  </div>
</template>
