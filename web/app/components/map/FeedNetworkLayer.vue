<script setup lang="ts">
/**
 * GTFS route + stop base layer for a MapLibre map. Mount as a child of
 * <MglMap>. Renders route pattern polylines (the published route colours, or
 * one colour per vehicle type) over a wide casing that separates them from the
 * basemap and from each other, and every stop as a small ringed dot.
 */
import type {
  CircleLayerSpecification,
  ExpressionSpecification,
  FilterSpecification,
  LineLayerSpecification,
  SymbolLayerSpecification,
} from 'maplibre-gl'
import type { RouteColorMode } from '~/utils/gtfs'

const props = withDefaults(
  defineProps<{
    lines: GeoJSON.FeatureCollection
    stops: GeoJSON.FeatureCollection
    /** hide the route lines while keeping the network data mounted */
    showRoutes?: boolean
    /** hide the stop dots (they can be noisy on a fleet map) */
    showStops?: boolean
    /** colour lines by the feed-published route colours, or by vehicle type (bus, tram, trolleybus…) */
    routeColorMode?: RouteColorMode
    /** draw only these routes, thicker, and dim the stops they don't serve; empty = the whole network */
    focusedRouteIds?: string[]
    /** the stops of the focused routes */
    focusedStopIds?: string[]
    /** id of an existing layer to insert these below (e.g. a live marker layer
     * that must stay on top regardless of mount order) */
    before?: string
  }>(),
  { showRoutes: true, showStops: true, routeColorMode: 'official', focusedRouteIds: () => [], focusedStopIds: () => [], before: undefined },
)
const emit = defineEmits<{
  /** the pointer moved onto (true) or off a route line */
  routeHover: [hovering: boolean]
}>()

const colorMode = useColorMode()
const isDark = computed(() => colorMode.value === 'dark')
const casingColor = computed(() => (isDark.value ? '#111215' : '#ffffff'))

const colorProperty = computed(() => {
  const theme = isDark.value ? 'Dark' : 'Light'
  return props.routeColorMode === 'official' ? `color${theme}` : `typeColor${theme}`
})

const focused = computed(() => props.focusedRouteIds.length > 0)
const isFocusedRoute = computed<ExpressionSpecification>(() => ['in', ['get', 'routeId'], ['literal', props.focusedRouteIds]])
const lineFilter = computed<FilterSpecification | undefined>(() => (focused.value ? isFocusedRoute.value : undefined))
const labelFilter = computed<FilterSpecification>(() => {
  const named: ExpressionSpecification = ['!=', ['get', 'shortName'], '']
  return focused.value ? ['all', named, isFocusedRoute.value] : named
})

const linePaint = computed<LineLayerSpecification['paint']>(() => ({
  'line-color': ['get', colorProperty.value],
  'line-width': focused.value ? 5 : 2.5,
  'line-opacity': focused.value ? 1 : 0.75,
}))

/** All casings sit in one layer under all lines, so crossing routes don't cut each other. */
const casingPaint = computed<LineLayerSpecification['paint']>(() => ({
  'line-color': casingColor.value,
  'line-width': focused.value ? 9 : 5.5,
  'line-opacity': focused.value ? 0.95 : 0.8,
}))

const isFocusedStop = computed<ExpressionSpecification>(() => ['in', ['get', 'stopId'], ['literal', props.focusedStopIds]])
/** The value for a stop in focus (all of them when nothing is focused), or the dimmed one. */
function stopValue(value: number, dimmed: number): number | ExpressionSpecification {
  return focused.value ? ['case', isFocusedStop.value, value, dimmed] : value
}

// Dots grow with the zoom, so a city overview isn't buried under them.
const stopPaint = computed<CircleLayerSpecification['paint']>(() => ({
  'circle-radius': ['step', ['zoom'], 1.5, 12, 2.5, 13, 3.25, 14, 4.25, 15, 5.25, 16, 6.25],
  'circle-color': isDark.value ? '#26282e' : '#ffffff',
  'circle-opacity': stopValue(1, 0.35),
  'circle-stroke-width': ['step', ['zoom'], 1, 13, 1.5],
  'circle-stroke-color': isDark.value ? '#e5e7eb' : '#1f2430',
  'circle-stroke-opacity': ['step', ['zoom'], stopValue(0.6, 0.25), 13, stopValue(0.85, 0.25)],
}))
const stopLayout = computed<CircleLayerSpecification['layout']>(() => ({
  // The focused route's stops stay on top where stops crowd together.
  'circle-sort-key': stopValue(1, 0),
}))

const lineLayout = computed<LineLayerSpecification['layout']>(() => ({
  'line-cap': 'round',
  'line-join': 'round',
  visibility: props.showRoutes ? 'visible' : 'none',
}))

const routeLabelLayout = computed<SymbolLayerSpecification['layout']>(() => ({
  'symbol-placement': 'line',
  'symbol-spacing': 350,
  'text-field': ['get', 'shortName'],
  'text-size': 11,
  // Matches the glyph fontstack the VersaTiles basemap styles actually serve
  // (confirmed against their style.json) — an unregistered name like "Open
  // Sans SemiBold" 404s per-glyph-range and silently renders no text.
  'text-font': ['noto_sans_bold'],
  'text-rotation-alignment': 'map',
  'text-keep-upright': true,
  // Lifts the label above the line instead of letting the stroke cut
  // through the glyphs — offset is in the line's local (rotated) frame.
  'text-offset': [0, -0.9],
  visibility: props.showRoutes ? 'visible' : 'none',
}))

const routeLabelPaint = computed<SymbolLayerSpecification['paint']>(() => ({
  'text-color': ['get', colorProperty.value],
  'text-halo-color': casingColor.value,
  'text-halo-width': 1.4,
}))
</script>

<template>
  <MglGeoJsonSource source-id="feed-network-routes" :data="lines">
    <MglLineLayer
      layer-id="feed-network-routes-casing"
      :before="before"
      :filter="lineFilter"
      :paint="casingPaint"
      :layout="lineLayout"
    />
    <MglLineLayer
      layer-id="feed-network-routes-line"
      :before="before"
      :filter="lineFilter"
      :paint="linePaint"
      :layout="lineLayout"
      @mouseenter="emit('routeHover', true)"
      @mouseleave="emit('routeHover', false)"
    />
    <MglSymbolLayer
      layer-id="feed-network-routes-labels"
      :before="before"
      :minzoom="12.5"
      :filter="labelFilter"
      :layout="routeLabelLayout"
      :paint="routeLabelPaint"
    />
  </MglGeoJsonSource>

  <MglGeoJsonSource v-if="showStops" source-id="feed-network-stops" :data="stops">
    <MglCircleLayer layer-id="feed-network-stops-circles" :before="before" :paint="stopPaint" :layout="stopLayout" />
  </MglGeoJsonSource>
</template>
