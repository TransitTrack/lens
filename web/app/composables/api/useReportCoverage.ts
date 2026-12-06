import { useQuery } from '@pinia/colada'
import type { CoverageRoute, CoverageTrip } from '~/api'
import { avlReportCoverageQuery } from '~/composables/api/queries/avl'
import { addDays, eachDay, latestDayWithData, rangeCoverage } from '~/utils/reportCoverage'

/** Days shown in the availability strip; the AVL history is retained for far fewer. */
export const COVERAGE_WINDOW_DAYS = 30

/** Today as `YYYY-MM-DD` in the browser's zone ('en-CA' is ISO, independent of the UI locale). */
export function todayIso(): string {
  const parts = new Intl.DateTimeFormat('en-CA').formatToParts(new Date())
  const value = (type: Intl.DateTimeFormatPartTypes) => parts.find((p) => p.type === type)?.value ?? ''
  return `${value('year')}-${value('month')}-${value('day')}`
}

interface Options {
  /** AVL feed code (same as the GTFS feed's); coverage is off while it is empty. */
  feedCode: Ref<string | null | undefined>
  startDate: Ref<string>
  endDate: Ref<string>
  /** When set, the coverage also lists that route's trips. */
  routeId?: Ref<string | null | undefined>
  /** The chosen trip, to warn when it has no data (needs `routeId`, which scopes the trip list). */
  tripId?: Ref<string | null | undefined>
}

/**
 * What data exists, for report filters: a rolling window of per-day volumes (for the availability
 * strip) and the routes/trips that have data in the currently selected range. Every answer is
 * `undefined` / `'unknown'` until it loads or if the request fails, so a missing or older backend
 * never blocks running a report.
 */
export function useReportCoverage(o: Options) {
  const { t } = useI18n()

  const windowRange = computed(() => {
    const end = todayIso()
    return { start: addDays(end, -(COVERAGE_WINDOW_DAYS - 1)), end }
  })

  const windowQuery = useQuery(() => ({
    ...avlReportCoverageQuery({
      feedCode: o.feedCode.value!,
      startDate: windowRange.value.start,
      endDate: windowRange.value.end,
    }),
    enabled: !!o.feedCode.value,
  }))

  const rangeQuery = useQuery(() => ({
    ...avlReportCoverageQuery({
      feedCode: o.feedCode.value!,
      startDate: o.startDate.value,
      endDate: o.endDate.value,
      routeId: o.routeId?.value ?? undefined,
    }),
    enabled: !!o.feedCode.value && eachDay(o.startDate.value, o.endDate.value).length > 0,
  }))

  const windowDays = computed(() => windowQuery.data.value?.days)
  const range = computed(() => rangeCoverage(rangeQuery.data.value?.days, o.startDate.value, o.endDate.value))

  const routes = computed(
    () => new Map<string, CoverageRoute>((rangeQuery.data.value?.routes ?? []).map((r) => [r.routeId, r])),
  )
  const trips = computed(
    () => new Map<string, CoverageTrip>((rangeQuery.data.value?.trips ?? []).map((r) => [r.tripId, r])),
  )
  const loaded = computed(() => !!rangeQuery.data.value)

  /** `undefined` while unknown, so callers only block on a definite `false`. */
  function routeHasData(routeId: string | null | undefined): boolean | undefined {
    if (!routeId || !loaded.value) return undefined
    return routes.value.has(routeId)
  }
  function tripHasData(tripId: string | null | undefined): boolean | undefined {
    if (!tripId || !loaded.value || !o.routeId?.value) return undefined
    return trips.value.has(tripId)
  }

  /** Why the current selection cannot produce a report, or `null`; only set on a definite "no data". */
  const warning = computed(() => {
    if (routeHasData(o.routeId?.value) === false) return t('reports.coverage.noRoute')
    if (tripHasData(o.tripId?.value) === false) return t('reports.coverage.noTrip')
    return null
  })
  /** True only when the server said there is nothing to show; unknown/failed coverage never blocks. */
  const blocked = computed(() => range.value.status === 'none' || !!warning.value)

  const stripProps = computed(() => ({
    days: windowDays.value,
    windowStart: windowRange.value.start,
    windowEnd: windowRange.value.end,
    start: o.startDate.value,
    end: o.endDate.value,
    range: range.value,
    loading: rangeQuery.isLoading.value,
    warning: warning.value,
    routeCount: loaded.value ? routes.value.size : undefined,
    tripCount: loaded.value ? (rangeQuery.data.value?.days ?? []).reduce((n, d) => Math.max(n, d.tripCount), 0) : undefined,
  }))

  /**
   * On a fresh visit (no `startDate` in the URL) whose default day has no data, move the range to
   * the latest day that does, once, so the page opens on something instead of an empty report.
   */
  function selectLatestIfEmpty(set: (date: string) => void) {
    if (typeof useRoute().query.startDate === 'string') return
    // `immediate` runs the callback before `watch` returns, so `stop` may not exist yet: remember
    // that we are done and stop right after the watcher is created in that case.
    let done = false
    const watcher: { stop?: () => void } = {}
    watcher.stop = watch(
      () => [windowDays.value, range.value.status] as const,
      ([days, status]) => {
        if (done || !days || status === 'unknown') return
        done = true
        watcher.stop?.()
        if (status !== 'none') return
        const latest = latestDayWithData(days)
        if (latest) set(latest)
      },
      { immediate: true },
    )
    if (done) watcher.stop()
  }

  /** Dims entries without data, orders those with data first, and says how much data each has. */
  function annotateRoutes<T extends { value: string }>(items: T[]) {
    if (!loaded.value) return items
    const decorated = items.map((item) => {
      const hit = routes.value.get(item.value)
      return {
        ...item,
        description: hit
          ? t('reports.coverage.routeData', { trips: hit.tripCount, n: hit.matchCount })
          : t('reports.coverage.noData'),
        class: hit ? undefined : 'opacity-50',
        hasData: !!hit,
      }
    })
    return [...decorated.filter((i) => i.hasData), ...decorated.filter((i) => !i.hasData)]
  }
  function annotateTrips<T extends { value: string }>(items: T[]) {
    if (!loaded.value || !o.routeId?.value) return items
    const decorated = items.map((item) => {
      const hit = trips.value.get(item.value)
      return {
        ...item,
        description: hit ? t('reports.coverage.tripData', { n: hit.matchCount }, hit.matchCount) : t('reports.coverage.noData'),
        class: hit ? undefined : 'opacity-50',
        hasData: !!hit,
      }
    })
    return [...decorated.filter((i) => i.hasData), ...decorated.filter((i) => !i.hasData)]
  }

  return {
    stripProps,
    blocked,
    selectLatestIfEmpty,
    routeHasData,
    tripHasData,
    annotateRoutes,
    annotateTrips,
  }
}
