import { displayLocale } from './intlLocale'
import { decodeGeoJson } from './geojson'
import { baseRouteType, routeTypeColor, type MapTheme } from '../../../web-shared/routeColors'

export * from '../../../web-shared/routeColors'

export type Translate = (key: string, params?: Record<string, unknown>, plural?: number) => string

export function routeTypeLabel(type: number | null | undefined, t: Translate): string {
  if (type == null) return '—'
  const known = baseRouteType(type)
  // i18n-keys: gtfs.routeType.*
  return known != null ? t(`gtfs.routeType.${known}`) : t('gtfs.routeTypeOther', { type })
}

/** How a map paints route lines: the feed-published route_color, or one colour per vehicle type. */
export type RouteColorMode = 'official' | 'type'

/** A legend entry for the by-type colour mode. */
export interface RouteTypeSwatch {
  type: number | null
  label: string
  color: string
}

/** One legend entry per distinct colour among the given route types, in GTFS type order. */
export function routeTypeSwatches(
  types: Iterable<number | null | undefined>,
  t: Translate,
  theme: MapTheme,
): RouteTypeSwatch[] {
  const byBase = new Map<number | null, RouteTypeSwatch>()
  for (const type of types) {
    if (type == null) continue
    const base = baseRouteType(type)
    if (byBase.has(base)) continue
    byBase.set(base, {
      type: base,
      label: base == null ? t('map.otherRouteTypes') : routeTypeLabel(base, t),
      color: routeTypeColor(base, theme),
    })
  }
  return [...byBase.values()].sort((a, b) => (a.type ?? Infinity) - (b.type ?? Infinity))
}

const DAYS = ['monday', 'tuesday', 'wednesday', 'thursday', 'friday', 'saturday', 'sunday'] as const

export function secToHm(sec: number | null): string {
  if (sec == null) return '—'
  const h = Math.floor(sec / 3600)
  const m = Math.floor((sec % 3600) / 60)
  return `${String(h % 24).padStart(2, '0')}:${String(m).padStart(2, '0')}`
}

export interface DayFlags {
  monday?: boolean | null
  tuesday?: boolean | null
  wednesday?: boolean | null
  thursday?: boolean | null
  friday?: boolean | null
  saturday?: boolean | null
  sunday?: boolean | null
}

export function activeDays(cal: DayFlags): boolean[] {
  return DAYS.map((d) => !!cal[d])
}

export function serviceDaysLabel(cal: DayFlags, t: Translate): string {
  const on = DAYS.filter((d) => cal[d])
  if (on.length === 7) return t('explore.serviceDays.everyDay')
  if (on.length === 5 && !cal.saturday && !cal.sunday) return t('explore.serviceDays.weekdays')
  if (on.length === 2 && cal.saturday && cal.sunday) return t('explore.serviceDays.weekends')
  if (on.length === 0) return t('explore.serviceDays.none')
  // i18n-keys: explore.dayShort.*
  return on.map((d) => t(`explore.dayShort.${d}`)).join(', ')
}

/** GTFS date "YYYYMMDD" or ISO → short display */
export function gtfsDate(raw: string | null | undefined, appLocale?: string): string {
  if (!raw) return '—'
  const s = raw.length === 8 ? `${raw.slice(0, 4)}-${raw.slice(4, 6)}-${raw.slice(6, 8)}` : raw
  const d = new Date(s)
  return Number.isNaN(d.getTime()) ? s : d.toLocaleDateString(displayLocale(appLocale), {dateStyle: 'medium'})
}

export type LngLat = [number, number]

interface StopPathLike {
  stopPathIndex: number
  stop?: { stopName?: string | null, stopLat?: number | null, stopLon?: number | null } | null
  stopId?: string
}

/**
 * A pattern's `geometry` (GeoJSON LineString, coordinates [lon,lat], gzip + base64 encoded by the
 * backend) as a plain line; [] if absent or undecodable.
 */
export function geometryLine(encoded: string | null | undefined): LngLat[] {
  if (!encoded) return []
  let coords: unknown
  try {
    coords = decodeGeoJson<{ coordinates?: unknown }>(encoded).coordinates
  } catch {
    return []
  }
  if (!Array.isArray(coords)) return []
  const out: LngLat[] = []
  for (const pt of coords) {
    if (Array.isArray(pt) && typeof pt[0] === 'number' && typeof pt[1] === 'number') {
      const last = out[out.length - 1]
      if (!last || last[0] !== pt[0] || last[1] !== pt[1]) out.push([pt[0], pt[1]])
    }
  }
  return out
}

/** Pattern stops as a GeoJSON FeatureCollection (all marked "upcoming"). */
export function patternStopFeatures(stopPaths: StopPathLike[]) {
  return {
    type: 'FeatureCollection' as const,
    features: [...stopPaths]
      .sort((a, b) => a.stopPathIndex - b.stopPathIndex)
      .filter((p) => p.stop?.stopLat != null && p.stop?.stopLon != null)
      .map((p) => ({
        type: 'Feature' as const,
        geometry: {
          type: 'Point' as const,
          coordinates: [p.stop!.stopLon as number, p.stop!.stopLat as number] as LngLat,
        },
        properties: {name: p.stop!.stopName ?? p.stopId, stopId: p.stopId, state: 'upcoming'},
      })),
  }
}
