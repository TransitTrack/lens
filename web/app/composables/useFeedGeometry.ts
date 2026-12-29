import { hexColor, legibleRouteColor, routeTypeColor, routeTypeLabel } from '~/utils/gtfs'
import type { GeoJSON } from 'geojson'

/** Properties the backend puts on each `kind: 'pattern'` feature. */
interface PatternProps {
  routeId: string
  headsign?: string
  tripCount: number
  routeShortName?: string
  routeLongName?: string
  routeType?: number
  routeColor?: string
}

/** Feature properties carried on each route polyline — read by hover handlers. */
export interface RouteLineProps {
  routeId: string
  /** feed-published route colour, made readable on each map theme */
  colorLight: string
  colorDark: string
  /** fixed colour of the route's vehicle type (bus, tram, trolleybus…), per map theme */
  typeColorLight: string
  typeColorDark: string
  routeType: number | null
  shortName: string
  longName: string
  typeLabel: string
  headsign: string
  tripCount: number
}

/**
 * Shapes the GTFS network geometry features (from `feedGeometryQuery`, fetched by the page) into
 * ready-to-render GeoJSON: route pattern polylines (coloured by route_color) and boarding stops.
 * Safe to mount behind a live-polling map as a static base layer.
 */
export function useFeedGeometry(features: Ref<GeoJSON.Feature[]>) {
  const { t } = useI18n()

  const lines = computed<GeoJSON.FeatureCollection>(() => ({
    type: 'FeatureCollection',
    features: features.value
      .filter((f) => f.properties?.kind === 'pattern')
      .map((f) => {
        const p = f.properties as unknown as PatternProps
        const color = hexColor(p.routeColor)
        const props: RouteLineProps = {
          routeId: p.routeId,
          colorLight: legibleRouteColor(color, 'light'),
          colorDark: legibleRouteColor(color, 'dark'),
          typeColorLight: routeTypeColor(p.routeType, 'light'),
          typeColorDark: routeTypeColor(p.routeType, 'dark'),
          routeType: p.routeType ?? null,
          shortName: p.routeShortName ?? '',
          longName: p.routeLongName ?? '',
          typeLabel: routeTypeLabel(p.routeType, t),
          headsign: p.headsign ?? '',
          tripCount: p.tripCount,
        }
        return { ...f, properties: props }
      }),
  }))

  const stops = computed<GeoJSON.FeatureCollection>(() => ({
    type: 'FeatureCollection',
    features: features.value
      .filter((f) => f.properties?.kind === 'stop')
      .map((f) => ({ ...f, properties: { stopId: f.properties?.stopId, name: f.properties?.name } })),
  }))

  return { lines, stops }
}
