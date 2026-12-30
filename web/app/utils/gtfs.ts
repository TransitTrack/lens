import { displayLocale } from './intlLocale'
import { decodeGeoJson } from './geojson'

const KNOWN_ROUTE_TYPES = new Set([0, 1, 2, 3, 4, 5, 6, 7, 11, 12])

export type Translate = (key: string, params?: Record<string, unknown>, plural?: number) => string

/**
 * The basic GTFS route type (0–12) a route type maps to, or null when it has none. Extended
 * (Hierarchical Vehicle Type) codes collapse by their family: 1xx/3xx rail, 2xx coach and 7xx bus,
 * 4xx urban rail (405 monorail), 8xx trolleybus, 9xx tram, 10xx/12xx water, 13xx aerial lift,
 * 14xx funicular. Air, taxi and miscellaneous services have no basic type.
 */
export function baseRouteType(type: number | null | undefined): number | null {
  if (type == null) return null
  if (KNOWN_ROUTE_TYPES.has(type)) return type
  if (type === 405) return 12
  switch (Math.floor(type / 100)) {
    case 1:
    case 3:
      return 2
    case 2:
    case 7:
      return 3
    case 4:
      return 1
    case 8:
      return 11
    case 9:
      return 0
    case 10:
    case 12:
      return 4
    case 13:
      return 6
    case 14:
      return 7
    default:
      return null
  }
}

export function routeTypeLabel(type: number | null | undefined, t: Translate): string {
  if (type == null) return '—'
  const known = baseRouteType(type)
  // i18n-keys: gtfs.routeType.*
  return known != null ? t(`gtfs.routeType.${known}`) : t('gtfs.routeTypeOther', { type })
}

export type MapTheme = 'light' | 'dark'

/** A colour in the two shades the basemaps need: dark enough on the light one, bright enough on the dark one. */
export type ThemedColor = Readonly<Record<MapTheme, string>>

/** One fixed map colour per basic route type, so a mode reads the same on every feed. */
export const ROUTE_TYPE_COLORS: Readonly<Record<number, ThemedColor>> = {
  0: { light: '#dc2626', dark: '#f87171' }, // tram
  1: { light: '#7c3aed', dark: '#a78bfa' }, // subway / metro
  2: { light: '#57534e', dark: '#d6d3d1' }, // rail
  3: { light: '#2563eb', dark: '#60a5fa' }, // bus
  4: { light: '#0e7490', dark: '#22d3ee' }, // ferry
  5: { light: '#c2410c', dark: '#fb923c' }, // cable tram
  6: { light: '#be185d', dark: '#f472b6' }, // aerial lift
  7: { light: '#854d0e', dark: '#facc15' }, // funicular
  11: { light: '#15803d', dark: '#4ade80' }, // trolleybus
  12: { light: '#a21caf', dark: '#e879f9' }, // monorail
}
export const OTHER_ROUTE_TYPE_COLOR: ThemedColor = { light: '#475569', dark: '#94a3b8' }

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

export function routeTypeColor(type: number | null | undefined, theme: MapTheme): string {
  const base = baseRouteType(type)
  return ((base == null ? null : ROUTE_TYPE_COLORS[base]) ?? OTHER_ROUTE_TYPE_COLOR)[theme]
}

export function hexColor(raw: string | null | undefined, fallback = '#64748b'): string {
  const value = raw?.replace('#', '').trim()
  if (!value || !/^(?:[\da-f]{3}|[\da-f]{6})$/i.test(value)) return fallback
  const expanded = value.length === 3 ? value.split('').map((c) => c + c).join('') : value
  return `#${expanded}`
}

/** What a colourless (black, grey or white) route turns into on the map where it would disappear. */
const INVERTED_NEUTRAL: ThemedColor = { light: '#1f2430', dark: '#eceef2' }

/**
 * A feed-published route colour, made readable on the given map. Dark colours are lifted on the
 * dark map and pale ones deepened on the light map, both keeping their hue; the rest stay as published.
 */
export function legibleRouteColor(hex: string, theme: MapTheme): string {
  const { hue, saturation, lightness } = hexToHsl(hex)
  const readable = theme === 'dark' ? lightness >= 0.42 : lightness <= 0.85
  if (readable) return hex
  // Pure white and black have no saturation; a near-grey tint is not worth keeping either.
  if (saturation < 0.15) return INVERTED_NEUTRAL[theme]
  return theme === 'dark'
    ? hslToHex(hue, saturation, 0.45 + lightness * 0.3)
    : hslToHex(hue, Math.min(saturation * 1.2, 1), 0.7)
}

/** Hue in degrees, saturation and lightness in 0–1. */
function hexToHsl(hex: string): { hue: number; saturation: number; lightness: number } {
  const [r, g, b] = hex.slice(1).match(/.{2}/g)!.map((part) => Number.parseInt(part, 16) / 255) as [number, number, number]
  const max = Math.max(r, g, b)
  const chroma = max - Math.min(r, g, b)
  const lightness = max - chroma / 2
  if (chroma === 0) return { hue: 0, saturation: 0, lightness }
  const sextant = max === r ? (g - b) / chroma : max === g ? (b - r) / chroma + 2 : (r - g) / chroma + 4
  return { hue: (sextant * 60 + 360) % 360, saturation: chroma / (1 - Math.abs(2 * lightness - 1)), lightness }
}

function hslToHex(hue: number, saturation: number, lightness: number): string {
  const amplitude = saturation * Math.min(lightness, 1 - lightness)
  const channel = (offset: number) => {
    const k = (offset + hue / 30) % 12
    const value = lightness - amplitude * Math.max(-1, Math.min(k - 3, 9 - k, 1))
    return Math.round(value * 255).toString(16).padStart(2, '0')
  }
  return `#${channel(0)}${channel(8)}${channel(4)}`
}

export function routeTextColor(routeColor: string, declared: string | null | undefined): string {
  const candidate = declared ? hexColor(declared) : null
  if (candidate && contrastRatio(routeColor, candidate) >= 4.5) return candidate
  const soft = relativeLuminance(routeColor) > 0.35 ? '#18181b' : '#fafafa'
  if (contrastRatio(routeColor, soft) >= 4.5) return soft
  // On a middling colour only one of pure black and white is readable, and one always is.
  return contrastRatio(routeColor, '#000000') >= 4.5 ? '#000000' : '#ffffff'
}

function relativeLuminance(hex: string): number {
  const channels = hex.slice(1).match(/.{2}/g)!.map((part) => Number.parseInt(part, 16) / 255)
  const linear = channels.map((channel) => channel <= 0.04045 ? channel / 12.92 : ((channel + 0.055) / 1.055) ** 2.4)
  return 0.2126 * linear[0]! + 0.7152 * linear[1]! + 0.0722 * linear[2]!
}

export function contrastRatio(a: string, b: string): number {
  const [lighter, darker] = [relativeLuminance(a), relativeLuminance(b)].sort((x, y) => y - x)
  return (lighter! + 0.05) / (darker! + 0.05)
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
