import { describe, expect, it } from 'vitest'
import { SIGNAL_LOST_AFTER_SEC, isSignalLost } from '~/utils/vehicleSignal'

describe('isSignalLost', () => {
  const now = Date.parse('2026-12-12T20:00:00Z')

  it('is false for a vehicle that reported recently', () => {
    expect(isSignalLost('2026-12-12T19:56:00Z', now)).toBe(false)
  })

  it('turns true once the vehicle has been silent for the threshold', () => {
    expect(SIGNAL_LOST_AFTER_SEC).toBe(300)
    expect(isSignalLost('2026-12-12T19:55:01Z', now)).toBe(false)
    expect(isSignalLost('2026-12-12T19:55:00Z', now)).toBe(true)
    expect(isSignalLost('2026-12-12T19:20:00Z', now)).toBe(true)
  })

  it('is false for an unparseable timestamp', () => {
    expect(isSignalLost('not a date', now)).toBe(false)
  })
})
