import { describe, expect, it } from 'vitest'
import {
  baseRouteType,
  contrastRatio,
  OTHER_ROUTE_TYPE_COLOR,
  ROUTE_TYPE_COLORS,
  routeTypeColor,
  routeTypeSwatches,
} from '../../app/utils/gtfs'

const t = (key: string) => key

describe('baseRouteType', () => {
  it('keeps basic types and maps extended families to them', () => {
    expect(baseRouteType(3)).toBe(3)
    expect(baseRouteType(11)).toBe(11)
    expect(baseRouteType(700)).toBe(3)
    expect(baseRouteType(715)).toBe(3)
    expect(baseRouteType(200)).toBe(3)
    expect(baseRouteType(800)).toBe(11)
    expect(baseRouteType(900)).toBe(0)
    expect(baseRouteType(401)).toBe(1)
    expect(baseRouteType(405)).toBe(12)
    expect(baseRouteType(109)).toBe(2)
    expect(baseRouteType(1200)).toBe(4)
    expect(baseRouteType(1300)).toBe(6)
    expect(baseRouteType(1400)).toBe(7)
  })

  it('has no basic type for air, taxi, unknown or missing values', () => {
    expect(baseRouteType(1100)).toBeNull()
    expect(baseRouteType(1500)).toBeNull()
    expect(baseRouteType(42)).toBeNull()
    expect(baseRouteType(null)).toBeNull()
  })
})

const themes = ['light', 'dark'] as const
// VersaTiles land and building fills, the surfaces route lines are drawn over.
const BASEMAP = { light: ['#f2edde', '#ebe0d4'], dark: ['#272725', '#342e27'] }

describe('routeTypeColor', () => {
  it('gives bus, tram and trolleybus their own colours, extended codes included', () => {
    for (const theme of themes) {
      expect(routeTypeColor(3, theme)).toBe(ROUTE_TYPE_COLORS[3]![theme])
      expect(routeTypeColor(704, theme)).toBe(ROUTE_TYPE_COLORS[3]![theme])
      expect(routeTypeColor(800, theme)).toBe(ROUTE_TYPE_COLORS[11]![theme])
      expect(new Set([0, 3, 11].map((type) => routeTypeColor(type, theme))).size).toBe(3)
    }
  })

  it('uses one colour per basic type and a neutral one for the rest', () => {
    for (const theme of themes) {
      const colors = Object.values(ROUTE_TYPE_COLORS).map((color) => color[theme])
      expect(new Set(colors).size).toBe(colors.length)
      expect(colors).not.toContain(OTHER_ROUTE_TYPE_COLOR[theme])
      expect(routeTypeColor(1500, theme)).toBe(OTHER_ROUTE_TYPE_COLOR[theme])
      expect(routeTypeColor(undefined, theme)).toBe(OTHER_ROUTE_TYPE_COLOR[theme])
    }
  })

  it('keeps every colour at 3:1 or more against its basemap', () => {
    for (const theme of themes) {
      for (const color of [...Object.values(ROUTE_TYPE_COLORS), OTHER_ROUTE_TYPE_COLOR]) {
        for (const surface of BASEMAP[theme]) {
          expect(contrastRatio(color[theme], surface), `${color[theme]} on ${surface}`).toBeGreaterThanOrEqual(3)
        }
      }
    }
  })
})

describe('routeTypeSwatches', () => {
  it('lists each colour once, in type order, with other types last', () => {
    expect(routeTypeSwatches([3, 700, 11, 0, 1500, 1100, null, 3], t, 'dark')).toEqual([
      { type: 0, label: 'gtfs.routeType.0', color: ROUTE_TYPE_COLORS[0]!.dark },
      { type: 3, label: 'gtfs.routeType.3', color: ROUTE_TYPE_COLORS[3]!.dark },
      { type: 11, label: 'gtfs.routeType.11', color: ROUTE_TYPE_COLORS[11]!.dark },
      { type: null, label: 'map.otherRouteTypes', color: OTHER_ROUTE_TYPE_COLOR.dark },
    ])
  })
})
