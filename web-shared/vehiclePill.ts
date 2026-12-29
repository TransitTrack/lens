import { routeTextColor, type MapTheme, type ThemedColor } from './routeColors'

/** What the fleet map says about a vehicle besides its position. */
export type MapVehicleState = 'noSignal' | 'stale' | 'stopped' | 'matched' | 'unmatched'

/** A vehicle's marker: its route number on the route's colour, with an optional state badge. */
export interface VehiclePill {
  label: string
  background: string
  text: string
  /** outline that separates the pill from the lines and pills under it */
  ring: string
  /** colour of the dot on the pill's top-right corner */
  badge: string | null
}

const RING: ThemedColor = { light: '#ffffff', dark: '#1c1d22' }
/** Fill for a vehicle whose route is unknown, or whose position is too old to trust. */
export const NEUTRAL_PILL_COLOR: ThemedColor = { light: '#4b5563', dark: '#6b7280' }
export const STATE_BADGE_COLORS: Partial<Record<MapVehicleState, string>> = {
  stale: '#f59e0b',
  stopped: '#ef4444',
}
/** Vehicles that report late, or not at all, step back behind the live ones. */
export const STATE_OPACITY: Readonly<Record<MapVehicleState, number>> = {
  noSignal: 0.5,
  stale: 0.72,
  stopped: 1,
  matched: 1,
  unmatched: 1,
}

interface PillRoute {
  routeShortName: string | null
  routeTextColor: string | null
}

export function vehiclePill(vehicle: {
  state: MapVehicleState
  route: PillRoute | null | undefined
  /** the route's line colour on this map */
  color: string
  theme: MapTheme
}): VehiclePill {
  const { state, route, color, theme } = vehicle
  const background = route && state !== 'noSignal' ? color : NEUTRAL_PILL_COLOR[theme]
  return {
    label: route?.routeShortName || '?',
    background,
    text: routeTextColor(background, route?.routeTextColor),
    ring: RING[theme],
    badge: STATE_BADGE_COLORS[state] ?? null,
  }
}

/** Rendering scale of the images; pass it as `pixelRatio` when adding them to the map. */
export const PILL_PIXEL_RATIO = 3
const HEIGHT = 24
const RADIUS = HEIGHT / 2
const PADDING_X = 6
const RING_WIDTH = 2
/** Room around the pill for its ring, badge and shadow, the same on every side so it stays centred. */
const MARGIN = 10

const ARROW_WIDTH = 12
const ARROW_HEIGHT = 8

export function pillFont(family: string): string {
  return `700 11px ${family}`
}

/** Pill width for a label [textWidth] px wide; a short label gets a circle. */
export function pillWidth(textWidth: number): number {
  return Math.max(HEIGHT, Math.ceil(textWidth) + PADDING_X * 2)
}

/** Distance from the pill's centre to the centre of an arrow sitting on its edge towards [bearing]. */
export function headingDistance(width: number, bearing: number): number {
  const angle = (bearing * Math.PI) / 180
  const sin = Math.abs(Math.sin(angle))
  const cos = Math.abs(Math.cos(angle))
  // The pill is a rectangle capped by two half circles whose centres are `half` from the middle.
  const half = width / 2 - RADIUS
  const leavesThroughFlatSide = RADIUS * sin <= half * cos
  const edge = leavesThroughFlatSide
    ? RADIUS / cos
    : half * sin + Math.sqrt(RADIUS ** 2 - (half * cos) ** 2)
  return edge + RING_WIDTH / 2 + ARROW_HEIGHT / 2
}

function scaledCanvas(width: number, height: number) {
  const canvas = document.createElement('canvas')
  canvas.width = Math.round(width * PILL_PIXEL_RATIO)
  canvas.height = Math.round(height * PILL_PIXEL_RATIO)
  const ctx = canvas.getContext('2d')!
  ctx.scale(PILL_PIXEL_RATIO, PILL_PIXEL_RATIO)
  return { ctx, image: () => ctx.getImageData(0, 0, canvas.width, canvas.height) }
}

export function measurePillLabel(label: string, font: string): number {
  const ctx = document.createElement('canvas').getContext('2d')!
  ctx.font = font
  return ctx.measureText(label).width
}

export function drawPill(pill: VehiclePill, width: number, font: string): ImageData {
  const { ctx, image } = scaledCanvas(width + MARGIN * 2, HEIGHT + MARGIN * 2)
  const cx = width / 2 + MARGIN
  const cy = RADIUS + MARGIN
  const half = width / 2 - RADIUS

  const fillStadium = (radius: number, color: string) => {
    ctx.beginPath()
    ctx.arc(cx - half, cy, radius, Math.PI / 2, (Math.PI * 3) / 2)
    ctx.arc(cx + half, cy, radius, -Math.PI / 2, Math.PI / 2)
    ctx.closePath()
    ctx.fillStyle = color
    ctx.fill()
  }

  // Canvas shadows ignore the scale, so they are given in device pixels.
  ctx.shadowColor = 'rgba(0,0,0,0.28)'
  ctx.shadowBlur = 5 * PILL_PIXEL_RATIO
  ctx.shadowOffsetY = 2 * PILL_PIXEL_RATIO
  fillStadium(RADIUS + RING_WIDTH, pill.ring)
  ctx.shadowColor = 'transparent'
  fillStadium(RADIUS, pill.background)

  ctx.font = font
  ctx.textAlign = 'center'
  ctx.textBaseline = 'middle'
  ctx.fillStyle = pill.text
  ctx.fillText(pill.label, cx, cy + 0.5)

  if (pill.badge) {
    const dot = (radius: number, color: string) => {
      ctx.beginPath()
      ctx.arc(cx + width / 2 - 2, cy - RADIUS + 2, radius, 0, Math.PI * 2)
      ctx.fillStyle = color
      ctx.fill()
    }
    dot(4 + RING_WIDTH, pill.ring)
    dot(4, pill.badge)
  }
  return image()
}

/** The direction arrow, pointing up; the map turns it to the vehicle's bearing. */
export function drawHeading(color: string, ring: string): ImageData {
  const margin = 2
  const { ctx, image } = scaledCanvas(ARROW_WIDTH + margin * 2, ARROW_HEIGHT + margin * 2)
  ctx.beginPath()
  ctx.moveTo(margin + ARROW_WIDTH / 2, margin)
  ctx.lineTo(margin + ARROW_WIDTH, margin + ARROW_HEIGHT)
  ctx.lineTo(margin, margin + ARROW_HEIGHT)
  ctx.closePath()
  ctx.lineWidth = 2
  ctx.strokeStyle = ring
  ctx.stroke()
  ctx.fillStyle = color
  ctx.fill()
  return image()
}
