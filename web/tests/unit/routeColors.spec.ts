import { describe, expect, it } from 'vitest'
import { contrastRatio, routeTextColor } from '../../app/utils/gtfs'

describe('routeTextColor', () => {
  it('is readable on every colour, also where the feed says otherwise', () => {
    const steps = ['00', '33', '4d', '66', '89', '99', 'cc', 'ff']
    for (const r of steps) for (const g of steps) for (const b of steps) {
      const color = `#${r}${g}${b}`
      expect(contrastRatio(routeTextColor(color, '#ffffff'), color), color).toBeGreaterThanOrEqual(4.5)
    }
  })

  it('keeps the soft black and white where they do', () => {
    expect(routeTextColor('#00adef', null)).toBe('#18181b')
    expect(routeTextColor('#1d4ed8', null)).toBe('#fafafa')
  })
})
