<script setup lang="ts">
import MapToolLayers from '~/components/map/MapToolLayers.vue'
import MapToolbox from '~/components/map/MapToolbox.vue'
import type { ExpressionSpecification } from 'maplibre-gl'
import type { AvlReport } from '~/api'
import type { VehicleRow } from '~/types/vehicles'
import type { VehicleDetail } from '~/utils/joins/vehicleDetail'
import VehicleDetailCard from '~/components/vehicles/VehicleDetailCard.vue'
import VehicleMapLegend from '~/components/vehicles/VehicleMapLegend.vue'
import FeedNetworkLayer from '~/components/map/FeedNetworkLayer.vue'
import { hideBasemapLabels, useMapStyle } from '~/composables/useMapStyle'
import { useFeedGeometry, type RouteLineProps } from '~/composables/useFeedGeometry'
import { extentToBounds } from '~/utils/mapBounds'
import { isSignalLost } from '~/utils/vehicleSignal'
import { hexColor, legibleRouteColor, routeTypeSwatches, type RouteColorMode } from '~/utils/gtfs'
import {
  drawHeading,
  drawPill,
  headingDistance,
  measurePillLabel,
  PILL_PIXEL_RATIO,
  pillFont,
  pillWidth,
  STATE_OPACITY,
  vehiclePill,
  type MapVehicleState,
} from '~/utils/vehiclePill'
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
/** The lowest of the vehicle layers: whatever belongs under the fleet is inserted below it. */
const FLEET_BOTTOM_LAYER = 'selected-vehicle-halo-backing'
const mapStyle = useMapStyle()
const colorMode = useColorMode()
const mapTheme = computed(() => (colorMode.value === 'dark' ? 'dark' : 'light'))
const networkTypeSwatches = computed(() =>
  routeTypeSwatches(
    networkLines.value.features.map((f) => (f.properties as { routeType: number | null }).routeType),
    t,
    mapTheme.value,
  ),
)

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
  networkStops: true,
  selectedTripLine: true,
  selectedTripStops: true,
  vehicle: true,
})
const routeColorMode = ref<RouteColorMode>('official')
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
const STOPPED_SPEED_MPS = 0.5
const STOPPED_DISTANCE_M = 10

// Ticks so a vehicle that stops reporting turns to "no signal" even when no poll brings new data.
// VueUse 15 ignores `interval` (it ticks every frame unless given a scheduler).
const now = useNow({ scheduler: (tick) => useIntervalFn(tick, 15_000) })

function stateFor(v: VehicleRow, nowMs: number): MapVehicleState {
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

/** Line colour of each route under the by-type mode; the vehicle rows don't carry the route type. */
const routeTypeColors = computed(() => {
  const key = mapTheme.value === 'dark' ? 'typeColorDark' : 'typeColorLight'
  return new Map(
    networkLines.value.features.map((f) => {
      const line = f.properties as RouteLineProps
      return [line.routeId, line[key]]
    }),
  )
})

/** The colour the vehicle's route is drawn in on this map, so a pill always matches its line. */
function routeColorOf(v: VehicleRow): string {
  const byType =
    routeColorMode.value === 'type' && v.trip ? routeTypeColors.value.get(v.trip.routeId) : undefined
  return byType ?? legibleRouteColor(hexColor(v.trip?.route?.routeColor), mapTheme.value)
}

// Pills are drawn to canvas, which falls back to another font until the page's own is loaded: they are
// redrawn (under new image ids) once it is.
const font = pillFont(getComputedStyle(document.body).fontFamily || 'sans-serif')
const fontLoaded = ref(false)
document.fonts?.load(font).then(() => (fontLoaded.value = true), () => {})

const fleet = computed(() => {
  const images = new Map<string, () => ImageData>()
  const features = props.vehicles
    .filter((v) => v.position)
    .map((v) => {
      const state = stateFor(v, now.value.getTime())
      const pill = vehiclePill({ state, route: v.trip?.route, color: routeColorOf(v), theme: mapTheme.value })
      const width = pillWidth(measurePillLabel(pill.label, font))
      const pillId = ['vehicle-pill', pill.label, pill.background, pill.text, pill.ring, pill.badge, fontLoaded.value].join('|')
      const headingId = ['vehicle-heading', pill.background, pill.ring].join('|')
      images.set(pillId, () => drawPill(pill, width, font))
      images.set(headingId, () => drawHeading(pill.background, pill.ring))
      // A silent vehicle's last heading is old news: its pill has no arrow.
      const hasBearing = state !== 'noSignal' && v.bearing != null && Number.isFinite(v.bearing)
      return {
        type: 'Feature',
        geometry: { type: 'Point', coordinates: [v.position.lon, v.position.lat] },
        properties: {
          vehicleId: v.vehicleId,
          number: v.label || v.vehicleId,
          state,
          selected: v.vehicleId === props.selectedVehicleId,
          lat: v.position.lat,
          pill: pillId,
          heading: headingId,
          hasBearing,
          bearing: hasBearing ? v.bearing : 0,
          headingDistance: hasBearing ? headingDistance(width, v.bearing!) : 0,
        },
      } satisfies GeoJSON.Feature
    })
  return { images, features }
})

const vehiclesGeoJson = computed<GeoJSON.FeatureCollection>(() => ({
  type: 'FeatureCollection',
  features: fleet.value.features,
}))

const vehicleOpacity: ExpressionSpecification = [
  'match',
  ['get', 'state'],
  'noSignal',
  STATE_OPACITY.noSignal,
  'stale',
  STATE_OPACITY.stale,
  1,
]
// The selected vehicle is drawn last, above the fleet; among the rest, the southern ones overlap the northern.
const vehicleSortKey: ExpressionSpecification = ['case', ['get', 'selected'], 1000, ['-', 0, ['get', 'lat']]]
const vehicleIconSize: ExpressionSpecification = ['case', ['get', 'selected'], 1.22, 1]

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
  if (!instance.getLayer('selected-vehicle-stops-circles') || !instance.getLayer(FLEET_BOTTOM_LAYER))
    return
  // Placing stops immediately below the vehicle layers keeps them above both
  // selected-route layers without relying on a not-yet-registered `before` target.
  instance.moveLayer('selected-vehicle-stops-circles', FLEET_BOTTOM_LAYER)
  if (instance.getLayer('selected-vehicle-stops-labels'))
    instance.moveLayer('selected-vehicle-stops-labels', FLEET_BOTTOM_LAYER)
}

function placeFeedNetworkBelowSelectedRoute() {
  const instance = map.map
  if (!instance || !map.isLoaded) return

  const target = instance.getLayer('selected-vehicle-route-casing')
    ? 'selected-vehicle-route-casing'
    : FLEET_BOTTOM_LAYER

  for (const layerId of [
    'feed-network-routes-casing',
    'feed-network-routes-line',
    'feed-network-stops-circles',
    'feed-network-routes-labels',
  ]) {
    if (instance.getLayer(layerId)) instance.moveLayer(layerId, target)
  }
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

/** Adds the images the fleet uses and the map doesn't have yet. */
function registerVehicleImages() {
  const gl = map.map
  if (!gl) return
  for (const [id, draw] of fleet.value.images) {
    if (!gl.hasImage(id)) gl.addImage(id, draw(), { pixelRatio: PILL_PIXEL_RATIO })
  }
}

watch(
  () => map.isLoaded,
  (loaded) => {
    // Re-add after a style swap (e.g. light/dark basemap change) drops the images.
    if (loaded) map.map?.on('styleimagemissing', registerVehicleImages)
  },
  { immediate: true },
)
// Runs before the render that hands the new features to the map, so their images are already there.
watch([fleet, () => map.isLoaded], ([, loaded]) => loaded && registerVehicleImages(), { immediate: true })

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

      <!-- `before` pins it below the vehicle layers explicitly — it's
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
        :before="FLEET_BOTTOM_LAYER"
      />

      <MglGeoJsonSource
        v-if="selectedRoute?.line.length"
        source-id="selected-vehicle-route"
        :data="selectedRouteLine"
      >
        <MglLineLayer
          layer-id="selected-vehicle-route-casing"
          :before="FLEET_BOTTOM_LAYER"
          :paint="{ 'line-color': '#0f172a', 'line-width': 8, 'line-opacity': 0.4 }"
          :layout="{
            'line-cap': 'round',
            'line-join': 'round',
            visibility: visibleLayers.selectedTripLine ? 'visible' : 'none',
          }"
        />
        <MglLineLayer
          layer-id="selected-vehicle-route-line"
          :before="FLEET_BOTTOM_LAYER"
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
          :before="FLEET_BOTTOM_LAYER"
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
          :before="FLEET_BOTTOM_LAYER"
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
        <!-- vue-maplibre-gl adds child layers in declaration order, bottom first. -->
        <!-- A solid white backing disc so the colored ring above reads clearly
             against any basemap color, not just light ones. -->
        <MglCircleLayer
          layer-id="selected-vehicle-halo-backing"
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
        <MglSymbolLayer
          layer-id="vehicles-headings"
          :filter="['==', ['get', 'hasBearing'], true]"
          :layout="{
            'icon-image': ['get', 'heading'],
            'icon-size': vehicleIconSize,
            'icon-rotate': ['get', 'bearing'],
            'icon-rotation-alignment': 'map',
            // Moves the arrow out to the pill's edge, in the direction it points.
            'icon-offset': [
              'interpolate',
              ['linear'],
              ['get', 'headingDistance'],
              0,
              ['literal', [0, 0]],
              100,
              ['literal', [0, -100]],
            ],
            'symbol-sort-key': vehicleSortKey,
            'icon-allow-overlap': true,
            'icon-ignore-placement': true,
            visibility: visibleLayers.vehicle ? 'visible' : 'none',
          }"
          :paint="{ 'icon-opacity': vehicleOpacity }"
        />
        <MglSymbolLayer
          layer-id="vehicles-icons"
          :layout="{
            'icon-image': ['get', 'pill'],
            'icon-size': vehicleIconSize,
            'icon-rotation-alignment': 'viewport',
            'symbol-sort-key': vehicleSortKey,
            'icon-allow-overlap': true,
            'icon-ignore-placement': true,
            // The vehicle's own number: over the city it would only bury the pills, so just the selected
            // vehicle has it until the map is zoomed in.
            'text-field': [
              'step',
              ['zoom'],
              ['case', ['get', 'selected'], ['get', 'number'], ''],
              14,
              ['get', 'number'],
            ],
            'text-font': ['noto_sans_bold'],
            'text-size': ['case', ['get', 'selected'], 13, 11],
            'text-anchor': 'bottom',
            // In ems; clears an arrow pointing up, and the selected vehicle's halo.
            'text-offset': ['case', ['get', 'selected'], ['literal', [0, -2.1]], ['literal', [0, -1.9]]],
            'text-allow-overlap': true,
            'text-ignore-placement': true,
            visibility: visibleLayers.vehicle ? 'visible' : 'none',
          }"
          :paint="{
            'icon-opacity': vehicleOpacity,
            'text-color': mapTheme === 'dark' ? '#f8fafc' : '#0f172a',
            'text-halo-color': mapTheme === 'dark' ? '#000000' : '#ffffff',
            'text-halo-width': 1.6,
          }"
          @click="onVehicleClick"
        />
      </MglGeoJsonSource>

      <MglPopup
        v-if="activeVehicle"
        :key="activeVehicle.vehicleId"
        :coordinates="[activeVehicle.position.lon, activeVehicle.position.lat]"
        :close-on-click="true"
        :close-button="false"
        anchor="bottom"
        :offset="18"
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
