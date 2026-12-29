import { describe, expect, it } from 'vitest'
import { legibleRouteColor } from '../../app/utils/gtfs'

describe('legibleRouteColor', () => {
  it('keeps a published colour that already reads on the map', () => {
    expect(legibleRouteColor('#00adef', 'dark')).toBe('#00adef')
    expect(legibleRouteColor('#00adef', 'light')).toBe('#00adef')
    expect(legibleRouteColor('#a2238e', 'light')).toBe('#a2238e')
    expect(legibleRouteColor('#000000', 'light')).toBe('#000000')
    expect(legibleRouteColor('#ffffff', 'dark')).toBe('#ffffff')
  })

  it('lifts dark colours on the dark map, keeping their hue', () => {
    expect(legibleRouteColor('#a2238e', 'dark')).toBe('#d849c1')
    expect(legibleRouteColor('#203d4d', 'dark')).toBe('#5092b6')
    expect(legibleRouteColor('#121407', 'dark')).toBe('#9eb03e')
  })

  it('deepens pale colours on the light map, keeping their hue', () => {
    expect(legibleRouteColor('#c0caf9', 'light')).toBe('#6781fe')
  })

  it('inverts colourless routes instead of turning them muddy grey', () => {
    expect(legibleRouteColor('#000000', 'dark')).toBe('#eceef2')
    expect(legibleRouteColor('#333333', 'dark')).toBe('#eceef2')
    expect(legibleRouteColor('#ffffff', 'light')).toBe('#1f2430')
  })
})
