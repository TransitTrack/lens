import { CalendarDate } from '@internationalized/date'

const ISO = /^(\d{4})-(\d{2})-(\d{2})$/

/** `YYYY-MM-DD` to a `CalendarDate`; `undefined` for empty, malformed or impossible dates (e.g. 2026-02-31). */
export function toCalendarDate(iso: string | null | undefined): CalendarDate | undefined {
  const m = ISO.exec(iso ?? '')
  if (!m) return undefined
  const [y, mo, d] = [Number(m[1]), Number(m[2]), Number(m[3])]
  const date = new CalendarDate(y, mo, d)
  return date.year === y && date.month === mo && date.day === d ? date : undefined
}
