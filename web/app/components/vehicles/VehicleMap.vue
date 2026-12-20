<script setup lang="ts">
import MapToolLayers from '~/components/map/MapToolLayers.vue'
import MapToolbox from '~/components/map/MapToolbox.vue'
import type { AvlReport } from '~/api'
import type { VehicleRow } from '~/types/vehicles'
import type { VehicleDetail } from '~/utils/joins/vehicleDetail'
import VehicleDetailCard from '~/components/vehicles/VehicleDetailCard.vue'
import VehicleMapLegend from '~/components/vehicles/VehicleMapLegend.vue'
import FeedNetworkLayer from '~/components/map/FeedNetworkLayer.vue'
import { hideBasemapLabels, useMapStyle } from '~/composables/useMapStyle'
import { useFeedGeometry } from '~/composables/useFeedGeometry'
import { extentToBounds } from '~/utils/mapBounds'
import { isSignalLost } from '~/utils/vehicleSignal'
import { routeTypeSwatches, type RouteColorMode } from '~/utils/gtfs'
import type { LngLatBoundsExtent } from '~/utils/joins/extent'

export interface SelectedRouteOverlay {
  vehicleId: string
  line: LngLat[]
  stops: GeoJSON.FeatureCollection
  routeColor: string
}

const props = withDefaults(
  defineProps<{
    vehicles: VehicleRow[]
    extent?: LngLatBoundsExtent | null
    /** GTFS feed code — draws the route + stop network as a base layer */
    feedCode?: string | null
    /** The selected vehicle's scheduled route and stop sequence. */
    selectedRoute?: SelectedRouteOverlay | null
    /** Vehicle currently being inspected; the map enters focused mode when set. */
    selectedVehicleId?: string | null
    /** Width (px) of a panel floating over the map's right edge; fits and the legend avoid it. */
    insetRight?: number
    /** The feed's network geometry features (the page reads them once `networkArmed` fired). */
    networkFeatures?: GeoJSON.Feature[]
    /** The popup vehicle's detail, for its card (read by the page for `activeVehicleId`). */
    cardDetail?: VehicleDetail | null
    cardDetailLoading?: boolean
    /** The popup vehicle's newest AVL reports, newest first. */
    recentReports?: AvlReport[]
    agencyTimezone?: string | null
  }>(),
  {
    extent: null,
    feedCode: null,
    selectedRoute: null,
    selectedVehicleId: null,
    insetRight: 0,
    networkFeatures: () => [],
    cardDetail: null,
    cardDetailLoading: false,
    recentReports: () => [],
    agencyTimezone: null,
  },
)

/** Fit padding that also keeps clear of a panel floating over the right edge. */
function fitPadding(base: number) {
  return { top: base, bottom: base, left: base, right: base + props.insetRight }
}
const emit = defineEmits<{
  select: [vehicleId: string]
  viewTrip: [tripId: string]
  viewBlock: [block: { blockId: string; serviceId: string }]
  viewRoute: [routeId: string]
  viewVehicle: [vehicleId: string]
  /** The map has loaded and the browser is idle: the page may now read the network geometry. */
  networkArmed: []
}>()

const MAP_ID = 'vehicle-map'
const mapStyle = useMapStyle()
const colorMode = useColorMode()
const networkTypeSwatches = computed(() =>
  routeTypeSwatches(
    networkLines.value.features.map((f) => (f.properties as { routeType: number | null }).routeType),
    t,
    colorMode.value === 'dark' ? 'dark' : 'light',
  ),
)

// Halo/outline behind a marker's colored glyph, for contrast against the
// basemap tiles (which already swap to a dark style with the app's color
// mode). The dark value is a lighter neutral than `--map-popup-bg` (matches
// `--map-popup-border` in main.css) so it still reads against dark basemap
// tiles instead of nearly disappearing into them.
const markerContrastColor = computed(() => (colorMode.value === 'dark' ? '#000000' : '#ffffff'))

// The local MapLibre module auto-imports vue-maplibre-gl's `useMap` as `useMglMap`. It hands
// back the maplibre-gl Map registered under MAP_ID: `map.map` is the raw instance
// and `map.isLoaded` flips true once style + canvas are ready (fitBounds/flyTo
// before that silently no-op).
const map = useMglMap(MAP_ID)
const hideStreetNames = () => hideBasemapLabels(map.map)
watch(
  () => map.isLoaded,
  (loaded) => {
    if (!loaded) return
    hideStreetNames()
    map.map?.on('style.load', hideStreetNames)
  },
  { immediate: true },
)
onBeforeUnmount(() => map.map?.off('style.load', hideStreetNames))
const tools = useMapTools()

// The route/stop network is a large, decorative underlay (a whole agency's
// shapes can be tens of thousands of coordinate points) behind the live
// fleet, which is what actually matters for first paint. Hold the query off
// until the map has loaded and the browser is idle, so fetching + building
// that GeoJSON doesn't compete with map/marker setup for CPU while the page
// is still loading. The page holds its geometry read until `networkArmed`.
const networkFeedCode = ref<string | null>(null)
const visibleLayers = reactive({
  networkRoutes: true,
  // Off by default: the whole network's stops only add clutter over the fleet. Selecting a vehicle shows
  // its route's stops (`selectedTripStops`); the toolbox still turns the network stops on.
  networkStops: false,
  selectedTripLine: true,
  selectedTripStops: true,
  vehicle: true,
})
const routeColorMode = ref<RouteColorMode>('type')
let networkArmed = false
watch(
  () => map.isLoaded,
  (loaded) => {
    if (!loaded || networkArmed) return
    networkArmed = true
    const start = () => {
      networkFeedCode.value = props.feedCode ?? null
      emit('networkArmed')
    }
    if (typeof requestIdleCallback === 'function') {
      requestIdleCallback(start, { timeout: 2000 })
    } else {
      setTimeout(start, 300)
    }
  },
  { immediate: true },
)
// Once armed, keep it synced to actual feed switches.
watch(
  () => props.feedCode,
  (fc) => {
    if (networkArmed) networkFeedCode.value = fc ?? null
  },
)

const { lines: networkLines, stops: networkStops } = useFeedGeometry(
  computed(() => props.networkFeatures),
)
const { t } = useI18n()
// Capture the agency extent once — the page's extent is a fresh object on
// every data refresh and binding it live would snap the view back on each poll.
const initialBounds = shallowRef(extentToBounds(props.extent))
watch(
  () => props.extent,
  (e) => {
    if (!initialBounds.value) initialBounds.value = extentToBounds(e)
  },
)

/** The vehicle whose popup card is open; the page reads the card's detail for it. */
const activeVehicleId = defineModel<string | null>('activeVehicleId', { default: null })
const activeVehicle = computed(
  () => props.vehicles.find((v) => v.vehicleId === activeVehicleId.value) ?? null,
)

function clipped(values: number[], lo = 0.02, hi = 0.98): [number, number] {
  const sorted = [...values].sort((a, b) => a - b)
  const at = (q: number) =>
    sorted[Math.min(sorted.length - 1, Math.max(0, Math.floor(q * (sorted.length - 1))))]!
  return [at(lo), at(hi)]
}

function boundsForFit(): [[number, number], [number, number]] | null {
  // Prefer where the vehicles actually are — the agency's GTFS extent can be far
  // wider than the live fleet. Clip to the 2nd–98th percentile so one bad GPS
  // fix doesn't blow out the view.
  const pts = props.vehicles.filter((v) => v.position)
  if (pts.length >= 3) {
    const [minLon, maxLon] = clipped(pts.map((v) => v.position.lon))
    const [minLat, maxLat] = clipped(pts.map((v) => v.position.lat))
    return [
      [minLon, minLat],
      [maxLon, maxLat],
    ]
  }
  const e = props.extent
  if (e) {
    return [
      [e.minLon, e.minLat],
      [e.maxLon, e.maxLat],
    ]
  }
  if (pts.length > 0) {
    return [
      [Math.min(...pts.map((v) => v.position.lon)), Math.min(...pts.map((v) => v.position.lat))],
      [Math.max(...pts.map((v) => v.position.lon)), Math.max(...pts.map((v) => v.position.lat))],
    ]
  }
  return null
}

// First fit is instant — the map opened on the agency extent via `:bounds`.
let firstFit = true

function fit() {
  if (!map.map || !map.isLoaded) return
  const bounds = boundsForFit()
  if (!bounds) return
  // The panel layout can still be settling when the style first loads, leaving
  // the canvas at a stale size; resize before fitting so the zoom is right.
  map.map.resize()
  map.map.fitBounds(bounds, { padding: fitPadding(40), maxZoom: 15, duration: firstFit ? 0 : 800 })
  firstFit = false
}

// Re-fit only when the *fleet* changes (vehicles added/removed) or the map
// finishes loading — NOT on every poll, which just nudges positions and would
// otherwise ease the view a little each refresh. Manual re-frame: "Fit fleet".
const fleetKey = computed(() =>
  props.vehicles
    .map((v) => v.vehicleId)
    .sort()
    .join(','),
)
watch(
  [fleetKey, () => map.isLoaded],
  () => {
    fit()
    requestAnimationFrame(fit)
  },
  { immediate: true },
)

// A fleet of ~150 `MglMarker`s is 150 real Vue components + DOM nodes, all
// re-rendered by Vue's reactivity on every poll tick — this was the source
// of the multi-second main-thread stall on refresh. A GeoJSON source backing
// a single symbol layer moves that work into maplibre's native `setData`,
// which diffs/repaints on the compositor instead of the Vue tree.
type VehicleState = 'noSignal' | 'stale' | 'stopped' | 'matched' | 'unmatched'

const STOPPED_SPEED_MPS = 0.5
const STOPPED_DISTANCE_M = 10

// Ticks so a vehicle that stops reporting turns to "no signal" even when no poll brings new data.
// VueUse 15 ignores `interval` (it ticks every frame unless given a scheduler).
const now = useNow({ scheduler: (tick) => useIntervalFn(tick, 15_000) })

function stateFor(v: VehicleRow, nowMs: number): VehicleState {
  if (isSignalLost(v.reportTs, nowMs)) return 'noSignal'
  if (v.stale) return 'stale'
  if (
    v.speedMps != null &&
    v.speedMps <= STOPPED_SPEED_MPS &&
    v.distanceAlongTripM != null &&
    v.distanceAlongTripM < STOPPED_DISTANCE_M
  )
    return 'stopped'
  if (v.matched) return 'matched'
  return 'unmatched'
}

const STATE_COLORS: Record<VehicleState, string> = {
  noSignal: '#64748b',
  stale: '#f59e0b',
  stopped: '#f50b0b',
  matched: '#22c55e',
  unmatched: '#9ca3af',
}

const vehiclesGeoJson = computed<GeoJSON.FeatureCollection>(() => ({
  type: 'FeatureCollection',
  features: props.vehicles
    .filter((v) => v.position)
    .map((v) => {
      const state = stateFor(v, now.value.getTime())
      // A silent vehicle's last heading is old news: its icon is drawn upright, without an arrow.
      const hasBearing = state !== 'noSignal' && v.bearing != null && Number.isFinite(v.bearing)
      return {
        type: 'Feature',
        geometry: { type: 'Point', coordinates: [v.position.lon, v.position.lat] },
        properties: {
          vehicleId: v.vehicleId,
          number: v.label || v.vehicleId,
          state,
          selected: v.vehicleId === props.selectedVehicleId,
          hasBearing,
          bearing: hasBearing ? v.bearing : 0,
        },
      } satisfies GeoJSON.Feature
    }),
}))

const selectedRouteLine = computed<GeoJSON.Feature>(() => ({
  type: 'Feature',
  properties: {},
  geometry: { type: 'LineString', coordinates: props.selectedRoute?.line ?? [] },
}))

const selectedRouteKey = computed(() => {
  const route = props.selectedRoute
  return route
    ? `${route.vehicleId}:${route.line.length}:${route.line[0]}:${route.line.at(-1)}`
    : ''
})

function fitSelectedRoute() {
  const line = props.selectedRoute?.line ?? []
  if (line.length < 2 || !map.map || !map.isLoaded) return
  const lngs = line.map(([lng]) => lng)
  const lats = line.map(([, lat]) => lat)
  map.map.fitBounds(
    [
      [Math.min(...lngs), Math.min(...lats)],
      [Math.max(...lngs), Math.max(...lats)],
    ],
    { padding: fitPadding(56), maxZoom: 16, duration: 700 },
  )
}

// Set by onVehicleClick just before it emits 'select' for a vehicle clicked
// directly on the map — that vehicle is already on screen, so the resulting
// selectedRoute update shouldn't also fly the camera to its bounds. A
// list-driven selection (no matching flag) still gets the fit, since the
// vehicle may not be visible yet.
let suppressFitForVehicleId: string | null = null

watch(
  [selectedRouteKey, () => map.isLoaded],
  () => {
    if (props.selectedRoute?.vehicleId === suppressFitForVehicleId) {
      suppressFitForVehicleId = null
      return
    }
    fitSelectedRoute()
  },
  { immediate: true },
)

function placeStopsAboveSelectedRoute() {
  const instance = map.map
  if (!instance || !map.isLoaded) return
  if (!instance.getLayer('selected-vehicle-stops-circles') || !instance.getLayer('vehicles-icons'))
    return
  // Placing stops immediately below the vehicle icons keeps them above both
  // selected-route layers without relying on a not-yet-registered `before` target.
  instance.moveLayer('selected-vehicle-stops-circles', 'vehicles-icons')
  if (instance.getLayer('selected-vehicle-stops-labels'))
    instance.moveLayer('selected-vehicle-stops-labels', 'vehicles-icons')
}

function placeFeedNetworkBelowSelectedRoute() {
  const instance = map.map
  if (!instance || !map.isLoaded) return

  const target = instance.getLayer('selected-vehicle-route-casing')
    ? 'selected-vehicle-route-casing'
    : 'vehicles-icons'

  for (const layerId of [
    'feed-network-routes-casing',
    'feed-network-routes-line',
    'feed-network-routes-hit',
    'feed-network-stop-clusters',
    'feed-network-stop-cluster-counts',
    'feed-network-stops-circles',
  ]) {
    if (instance.getLayer(layerId)) instance.moveLayer(layerId, target)
  }
}

async function expandNetworkStopCluster(cluster: { id: number; center: LngLat }) {
  const instance = map.map
  const source = instance?.getSource('feed-network-stops')
  if (!instance || source?.type !== 'geojson') return

  const zoom = await source.getClusterExpansionZoom(cluster.id)
  instance.easeTo({ center: cluster.center, zoom, duration: 500 })
}

watch(
  [selectedRouteKey, () => map.isLoaded, networkFeedCode],
  () => {
    nextTick(() =>
      requestAnimationFrame(() => {
        placeFeedNetworkBelowSelectedRoute()
        placeStopsAboveSelectedRoute()
      }),
    )
  },
  { flush: 'post' },
)

// Same visual language as VehicleHeadingMarker.vue (`.vhm--halo`, `.vhm__arrow`,
// `.vhm__dot`), pre-rendered to canvas: an arrow variant for moving vehicles,
// a dot variant for those without a bearing, a red pause variant, and a
// weak-signal variant (one of three bars lit) for vehicles that went silent.
type IconGlyph = 'none' | 'paused' | 'signal'

function drawVehicleIcon(
  color: string,
  arrow: boolean,
  glyph: IconGlyph,
  contrastColor: string,
): ImageData {
  const size = 42
  const canvas = document.createElement('canvas')
  canvas.width = size
  canvas.height = size
  const ctx = canvas.getContext('2d')!

  const cx = size / 2
  const cy = size / 2
  const haloR = size * 0.475

  // .vhm--halo
  ctx.beginPath()
  ctx.arc(cx, cy, haloR, 0, Math.PI * 2)
  ctx.fillStyle = contrastColor
  ctx.shadowColor = 'rgba(0,0,0,0.35)'
  ctx.shadowBlur = 4
  ctx.shadowOffsetY = 1
  ctx.fill()
  ctx.shadowColor = 'transparent'

  if (glyph === 'signal') {
    const dotR = haloR * 0.737
    ctx.beginPath()
    ctx.arc(cx, cy, dotR, 0, Math.PI * 2)
    ctx.fillStyle = color
    ctx.fill()
    ctx.lineWidth = 2
    ctx.strokeStyle = contrastColor
    ctx.stroke()

    // Three rising signal bars, only the shortest one lit.
    const barW = 3.5
    const gap = 1.75
    const baseY = cy + 6.5
    const heights = [5, 9, 13]
    const left = cx - (barW * 3 + gap * 2) / 2
    heights.forEach((h, i) => {
      ctx.globalAlpha = i === 0 ? 1 : 0.35
      ctx.fillStyle = contrastColor
      ctx.fillRect(left + i * (barW + gap), baseY - h, barW, h)
    })
    ctx.globalAlpha = 1
  } else if (glyph === 'paused') {
    const dotR = haloR * 0.737
    ctx.beginPath()
    ctx.arc(cx, cy, dotR, 0, Math.PI * 2)
    ctx.fillStyle = color
    ctx.fill()
    ctx.lineWidth = 2
    ctx.strokeStyle = contrastColor
    ctx.stroke()

    ctx.fillStyle = contrastColor
    ctx.fillRect(cx - 5, cy - 7, 3.5, 14)
    ctx.fillRect(cx + 1.5, cy - 7, 3.5, 14)
  } else if (arrow) {
    // .vhm__arrow: SVG path `M12 2 L20 21 L12 16 L4 21 Z`, viewBox 24, ~78%
    // of the halo diameter (matches the 18px arrow inside a 19px halo).
    const scale = ((haloR * 2) / 24) * 0.78
    ctx.save()
    ctx.translate(cx, cy)
    ctx.scale(scale, scale)
    ctx.translate(-12, -11.5)
    ctx.beginPath()
    ctx.moveTo(12, 2)
    ctx.lineTo(20, 21)
    ctx.lineTo(12, 16)
    ctx.lineTo(4, 21)
    ctx.closePath()
    ctx.fillStyle = color
    ctx.fill()
    ctx.lineWidth = 1.5 / scale
    ctx.strokeStyle = contrastColor
    ctx.stroke()
    ctx.restore()
  } else {
    // .vhm__dot: colored circle, 2px contrast border
    const dotR = haloR * 0.737
    const scale = ((haloR * 2) / 24) * 0.78
    ctx.beginPath()
    ctx.arc(cx, cy, dotR, 0, Math.PI * 2)
    ctx.fillStyle = color
    ctx.fill()
    ctx.lineWidth = 1.5 / scale
    ctx.strokeStyle = contrastColor
    ctx.stroke()
  }

  return ctx.getImageData(0, 0, size, size)
}

function iconId(state: VehicleState, arrow: boolean): string {
  return `vehicle-${arrow ? 'arrow' : 'dot'}-${state}`
}

function buildVehicleIcons(contrastColor: string): Record<string, ImageData> {
  const icons: Record<string, ImageData> = {}
  for (const [state, color] of Object.entries(STATE_COLORS) as [VehicleState, string][]) {
    const glyph: IconGlyph = state === 'stopped' ? 'paused' : state === 'noSignal' ? 'signal' : 'none'
    icons[iconId(state, true)] = drawVehicleIcon(color, true, glyph, contrastColor)
    icons[iconId(state, false)] = drawVehicleIcon(color, false, glyph, contrastColor)
  }
  return icons
}

let vehicleIcons = buildVehicleIcons(markerContrastColor.value)

function registerVehicleIcons() {
  const gl = map.map
  if (!gl) return
  for (const [id, image] of Object.entries(vehicleIcons)) {
    if (!gl.hasImage(id)) gl.addImage(id, image, { pixelRatio: 2 })
  }
}

watch(
  () => map.isLoaded,
  (loaded) => {
    if (!loaded) return
    registerVehicleIcons()
    // Re-add after a style swap (e.g. light/dark basemap change) drops the sprite.
    map.map?.on('styleimagemissing', registerVehicleIcons)
  },
  { immediate: true },
)

// The basemap style also swaps on color-mode change and usually drops the
// sprite itself (caught by `styleimagemissing` above), but force-update any
// icons still registered under the old colors too, in case the style swap
// hasn't completed yet or doesn't end up dropping them.
watch(markerContrastColor, (contrastColor) => {
  vehicleIcons = buildVehicleIcons(contrastColor)
  const gl = map.map
  if (!gl) return
  for (const [id, image] of Object.entries(vehicleIcons)) {
    if (gl.hasImage(id)) gl.updateImage(id, image)
    else gl.addImage(id, image, { pixelRatio: 2 })
  }
})

function onVehicleClick(e: { features?: { properties?: Record<string, unknown> }[] }) {
  if (tools.activeTool.value) return
  const id = e.features?.[0]?.properties?.vehicleId
  if (typeof id !== 'string') return
  activeVehicleId.value = id
  // Opening a vehicle's popup is the only "select" gesture now — it
  // highlights the vehicle in the list and draws its route immediately,
  // no separate "Highlight route" step. The vehicle is already visible (you
  // just clicked it), so unlike a list-driven selection this shouldn't also
  // fly the camera to the route's bounds.
  suppressFitForVehicleId = id
  emit('select', id)
}

function onMapClick(e: {
  event?: { lngLat?: { lng: number; lat: number }; originalEvent?: MouseEvent }
}) {
  const lngLat = e.event?.lngLat
  if (!lngLat) return
  if (tools.onMapClick([lngLat.lng, lngLat.lat], e.event?.originalEvent?.detail === 2))
    activeVehicleId.value = null
}

watch(
  () => tools.activeTool.value,
  (active) => {
    const canvas = map.map?.getCanvas()
    if (canvas) canvas.style.cursor = active ? 'crosshair' : ''
  },
)
</script>

<template>
  <!-- MglMap renders a fragment root, so it can't take a `class`; size it here. -->
  <div class="relative h-full w-full">
    <MglMap
      :map-key="MAP_ID"
      :map-style="mapStyle"
      :bounds="initialBounds"
      :attribution-control="false"
      :fit-bounds-options="{ padding: fitPadding(40), animate: true }"
      @map:click="onMapClick"
    >
      <!-- <MglNavigationControl /> -->

      <!-- `before` pins it below the vehicle icon layer explicitly — it's
           mounted lazily (see `networkFeedCode` above), well after the
           vehicle layer, so relying on maplibre's default "later-added
           layers paint on top" insertion order would put it above instead. -->
      <FeedNetworkLayer
        v-if="networkFeedCode"
        :lines="networkLines"
        :stops="networkStops"
        :show-routes="visibleLayers.networkRoutes"
        :show-stops="visibleLayers.networkStops"
        :route-color-mode="routeColorMode"
        before="vehicles-icons"
        @cluster-click="expandNetworkStopCluster"
      />

      <MglGeoJsonSource
        v-if="selectedRoute?.line.length"
        source-id="selected-vehicle-route"
        :data="selectedRouteLine"
      >
        <MglLineLayer
          layer-id="selected-vehicle-route-casing"
          before="vehicles-icons"
          :paint="{ 'line-color': '#0f172a', 'line-width': 8, 'line-opacity': 0.4 }"
          :layout="{
            'line-cap': 'round',
            'line-join': 'round',
            visibility: visibleLayers.selectedTripLine ? 'visible' : 'none',
          }"
        />
        <MglLineLayer
          layer-id="selected-vehicle-route-line"
          before="vehicles-icons"
          :paint="{
            'line-color': '#dc2626',
            'line-width': 4,
            'line-opacity': 0.95,
          }"
          :layout="{
            'line-cap': 'round',
            'line-join': 'round',
            visibility: visibleLayers.selectedTripLine ? 'visible' : 'none',
          }"
        />
      </MglGeoJsonSource>

      <MglGeoJsonSource
        v-if="selectedRoute?.stops.features.length"
        source-id="selected-vehicle-stops"
        :data="selectedRoute.stops"
      >
        <MglCircleLayer
          layer-id="selected-vehicle-stops-circles"
          before="vehicles-icons"
          :layout="{ visibility: visibleLayers.selectedTripStops ? 'visible' : 'none' }"
          :paint="{
            'circle-radius': ['match', ['get', 'state'], 'current', 6, 4],
            'circle-color': [
              'match',
              ['get', 'state'],
              'passed',
              '#94a3b8',
              'current',
              selectedRoute?.routeColor ?? '#2563eb',
              '#475569',
            ],
            'circle-stroke-width': ['match', ['get', 'state'], 'current', 2, 1.5],
            'circle-stroke-color': '#ffffff',
          }"
        />
        <MglSymbolLayer
          layer-id="selected-vehicle-stops-labels"
          before="vehicles-icons"
          :minzoom="12"
          :layout="{
            'text-field': ['coalesce', ['get', 'label'], ['get', 'name']],
            'text-size': 10,
            'text-font': ['noto_sans_regular'],
            'text-anchor': 'left',
            'text-offset': [1, 0],
            'text-max-width': 8,
            'text-allow-overlap': false,
            'text-ignore-placement': false,
            visibility: visibleLayers.selectedTripStops ? 'visible' : 'none',
          }"
          :paint="{
            'text-color': '#1e293b',
            'text-halo-color': '#ffffff',
            'text-halo-width': 1.2,
          }"
        />
      </MglGeoJsonSource>

      <MglGeoJsonSource source-id="vehicles" :data="vehiclesGeoJson">
        <MglSymbolLayer
          layer-id="vehicles-icons"
          :layout="{
            'icon-image': [
              'match',
              ['get', 'state'],
              'noSignal',
              iconId('noSignal', false),
              'stale',
              ['case', ['get', 'hasBearing'], iconId('stale', true), iconId('stale', false)],
              'stopped',
              ['case', ['get', 'hasBearing'], iconId('stopped', true), iconId('stopped', false)],
              'matched',
              ['case', ['get', 'hasBearing'], iconId('matched', true), iconId('matched', false)],
              [
                'case',
                ['get', 'hasBearing'],
                iconId('unmatched', true),
                iconId('unmatched', false),
              ],
            ],
            // Draw the selected vehicle last so it stays on top of the rest of the fleet.
            'symbol-sort-key': ['case', ['get', 'selected'], 1, 0],
            'icon-size': ['case', ['get', 'selected'], 1.45, 1],
            'icon-rotate': ['get', 'bearing'],
            'icon-rotation-alignment': 'map',
            'icon-allow-overlap': true,
            'icon-ignore-placement': true,
            // The vehicle number, above the arrow. It stays upright while the icon turns, and every
            // vehicle keeps its number even where they crowd together.
            'text-field': ['get', 'number'],
            'text-font': ['noto_sans_bold'],
            'text-size': ['case', ['get', 'selected'], 13, 11],
            'text-anchor': 'bottom',
            // In ems; the larger one clears the selected vehicle's halo.
            'text-offset': ['case', ['get', 'selected'], ['literal', [0, -2.1]], ['literal', [0, -1.1]]],
            'text-allow-overlap': true,
            'text-ignore-placement': true,
            visibility: visibleLayers.vehicle ? 'visible' : 'none',
          }"
          :paint="{
            'text-color': colorMode.value === 'dark' ? '#f8fafc' : '#0f172a',
            'text-halo-color': markerContrastColor,
            'text-halo-width': 1.6,
          }"
          @click="onVehicleClick"
        />
        <!-- This must be declared after its `before` target. vue-maplibre-gl
             adds child layers in declaration order once the source is ready. -->
        <!-- A solid white backing disc so the colored ring above reads clearly
             against any basemap color, not just light ones. -->
        <MglCircleLayer
          layer-id="selected-vehicle-halo-backing"
          before="vehicles-icons"
          :filter="['==', ['get', 'selected'], true]"
          :layout="{ visibility: visibleLayers.vehicle ? 'visible' : 'none' }"
          :paint="{
            'circle-radius': 27,
            'circle-color': '#ff0000',
            'circle-opacity': 0.85,
          }"
        />
        <MglCircleLayer
          layer-id="selected-vehicle-halo"
          before="vehicles-icons"
          :filter="['==', ['get', 'selected'], true]"
          :layout="{ visibility: visibleLayers.vehicle ? 'visible' : 'none' }"
          :paint="{
            'circle-radius': 24,
            'circle-color': selectedRoute?.routeColor ?? '#2563eb',
            'circle-opacity': 0.3,
            'circle-stroke-width': 4,
            'circle-stroke-color': selectedRoute?.routeColor ?? '#2563eb',
            'circle-stroke-opacity': 1,
          }"
        />
      </MglGeoJsonSource>

      <MglPopup
        v-if="activeVehicle"
        :key="activeVehicle.vehicleId"
        :coordinates="[activeVehicle.position.lon, activeVehicle.position.lat]"
        :close-on-click="true"
        :close-button="false"
        anchor="bottom"
        :offset="6"
        max-width="22rem"
        class-name="vehicle-operation-popup"
        @close="activeVehicleId = null"
      >
        <VehicleDetailCard
          :vehicle="activeVehicle"
          :vehicle-detail="cardDetail"
          :detail-loading="cardDetailLoading"
          :recent-reports="recentReports"
          :agency-timezone="agencyTimezone"
          @close="activeVehicleId = null"
          @view-trip="emit('viewTrip', $event)"
          @view-block="emit('viewBlock', $event)"
          @view-route="emit('viewRoute', $event)"
          @view-vehicle="emit('viewVehicle', $event)"
        />
      </MglPopup>

      <MapToolLayers :map-id="MAP_ID" :tools="tools" />
    </MglMap>

    <VehicleMapLegend class="absolute bottom-3.5 left-2" />

    <MapToolbox
      :tools="tools"
      route-colors-available
      :route-color-mode="routeColorMode"
      :route-type-swatches="networkTypeSwatches"
      :layers="[
        {
          id: 'networkRoutes',
          label: $t('map.layer.networkRoutes'),
          enabled: visibleLayers.networkRoutes,
        },
        {
          id: 'networkStops',
          label: $t('map.layer.networkStops'),
          enabled: visibleLayers.networkStops,
        },
        {
          id: 'selectedTripLine',
          label: $t('map.layer.selectedTripLine'),
          enabled: visibleLayers.selectedTripLine,
        },
        {
          id: 'selectedTripStops',
          label: $t('map.layer.selectedTripStops'),
          enabled: visibleLayers.selectedTripStops,
        },
        { id: 'vehicle', label: $t('map.layer.vehicleMarker'), enabled: visibleLayers.vehicle },
      ]"
      @update:layer="
        ({ id, enabled }) => {
          if (id === 'networkRoutes') visibleLayers.networkRoutes = enabled
          if (id === 'networkStops') visibleLayers.networkStops = enabled
          if (id === 'selectedTripLine') visibleLayers.selectedTripLine = enabled
          if (id === 'selectedTripStops') visibleLayers.selectedTripStops = enabled
          if (id === 'vehicle') visibleLayers.vehicle = enabled
        }
      "
      @update:route-color-mode="routeColorMode = $event"
    />
  </div>
</template>
