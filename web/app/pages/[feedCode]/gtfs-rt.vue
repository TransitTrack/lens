<script setup lang="ts">
import { useQuery } from '@pinia/colada'
import { h, resolveComponent } from 'vue'
import type { TableColumn } from '@nuxt/ui'
import AppPage from '~/components/shell/AppPage.vue'
import PollControl from '~/components/shell/PollControl.vue'
import NoRealtimeState from '~/components/shell/NoRealtimeState.vue'
import { ApiError } from '~/api'
import { gtfsRtFeedQuery, gtfsRtFeedUrl } from '~/composables/api/queries/gtfsRt'
import { useFeeds } from '~/composables/useFeeds'
import { usePollControl } from '~/composables/usePollControl'
import { useUnits } from '~/composables/useUnits'
import {
  ageSec,
  epochSec,
  formatStartDate,
  rowMatches,
  tripUpdateRows,
  vehiclePositionRows,
  type GtfsRtEntity,
  type GtfsRtIssue,
  type GtfsRtKind,
  type TripUpdateRow,
  type VehiclePositionRow,
} from '~/utils/gtfsRt'

/**
 * Live service → GTFS-RT feeds: the TripUpdates and VehiclePositions this deployment publishes for the
 * selected feed, exactly as consumers (Google Maps, Transit) receive them, refreshed with the live poll.
 */

const { t, locale } = useI18n()
const { selectedAvlFeedCode } = useFeeds()
const { paused, intervalMs } = usePollControl()
const units = useUnits()
const UButton = resolveComponent('UButton')
const UBadge = resolveComponent('UBadge')

const kind = ref<GtfsRtKind>('trip-updates')
const search = ref('')
const onlyIssues = ref(false)

const {
  data: message,
  isLoading,
  error,
} = useQuery(() => ({
  ...gtfsRtFeedQuery({ feedCode: selectedAvlFeedCode.value ?? '', kind: kind.value }),
  enabled: !!selectedAvlFeedCode.value,
  autoRefetch: () => (paused.value ? false : intervalMs.value),
}))

// Ages tick between polls.
const now = useNow({ interval: 1000 })
const nowMs = computed(() => now.value.getTime())

const builtAt = computed(() => epochSec(message.value?.header?.timestamp))
const builtAtIso = computed(() => (builtAt.value ? new Date(builtAt.value * 1000).toISOString() : null))
const entities = computed(() => message.value?.entity ?? [])
const entityById = computed(() => new Map(entities.value.map((e) => [e.id, e])))

const tripRows = computed(() => tripUpdateRows(message.value))
const vehicleRows = computed(() => vehiclePositionRows(message.value, nowMs.value))
const allRows = computed<(TripUpdateRow | VehiclePositionRow)[]>(() =>
  kind.value === 'trip-updates' ? tripRows.value : vehicleRows.value,
)
const issueCount = computed(() => allRows.value.filter((r) => r.issues.length).length)
const visibleRows = computed(() =>
  allRows.value.filter((r) => rowMatches(r, search.value) && (!onlyIssues.value || r.issues.length)),
)

const tabs = computed(() => [
  { label: t('gtfsRt.tripUpdates'), value: 'trip-updates', icon: 'i-lucide-clock-arrow-up' },
  { label: t('gtfsRt.vehiclePositions'), value: 'vehicle-positions', icon: 'i-lucide-map-pin' },
])

/** Absolute feed URLs, as a consumer would configure them on this host. */
const origin = computed(() => (import.meta.client ? window.location.origin : ''))
const feedUrls = computed(() => {
  const code = selectedAvlFeedCode.value ?? ''
  return {
    pb: `${origin.value}${gtfsRtFeedUrl(code, kind.value)}`,
    text: gtfsRtFeedUrl(code, kind.value, 'text'),
    json: gtfsRtFeedUrl(code, kind.value, 'json'),
  }
})
const { copy, copied } = useClipboard()

const refused = computed(() => (error.value instanceof ApiError ? error.value : null))

function clock(epochSeconds: number | undefined): string {
  if (epochSeconds === undefined) return '—'
  return new Intl.DateTimeFormat(locale.value, { hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' })
    .format(new Date(epochSeconds * 1000))
}

/** "12 s ago" / "in 3 min", relative to now. */
function relative(epochSeconds: number | undefined): string {
  const age = ageSec(epochSeconds, nowMs.value)
  if (age === undefined) return ''
  const rtf = new Intl.RelativeTimeFormat(locale.value, { numeric: 'always', style: 'short' })
  const abs = Math.abs(age)
  return abs < 90 ? rtf.format(-age, 'second') : rtf.format(-Math.round(age / 60), 'minute')
}

// i18n-keys: gtfsRt.issue.*
function issueLabel(issue: GtfsRtIssue): string {
  switch (issue.kind) {
    case 'stale':
      return t('gtfsRt.issue.stale', { age: relative(nowMs.value / 1000 - issue.ageSec) })
    case 'timesGoBack':
    case 'departureBeforeArrival':
    case 'sequenceNotIncreasing':
      return t(`gtfsRt.issue.${issue.kind}`, { seq: issue.stopSequence ?? '?' })
    default:
      return t(`gtfsRt.issue.${issue.kind}`)
  }
}

const mono = (value: string | number | undefined) =>
  value === undefined || value === '' ? h('span', { class: 'text-dimmed' }, '—') : h('span', { class: 'font-mono text-xs' }, String(value))

function issuesCell(issues: GtfsRtIssue[]) {
  if (!issues.length) return h(UBadge, { color: 'success', variant: 'subtle', size: 'sm', label: t('gtfsRt.ok') })
  return h('div', { class: 'flex flex-wrap gap-1' }, issues.map((issue, i) =>
    h(UBadge, { key: i, color: 'warning', variant: 'subtle', size: 'sm', label: issueLabel(issue) })))
}

function expandCell(row: { getIsExpanded: () => boolean, toggleExpanded: () => void }) {
  return h(UButton, {
    color: 'neutral',
    variant: 'ghost',
    size: 'xs',
    square: true,
    icon: 'i-lucide-chevron-right',
    'aria-label': t('gtfsRt.details'),
    'aria-expanded': row.getIsExpanded(),
    class: ['transition-transform', row.getIsExpanded() && 'rotate-90'],
    onClick: () => row.toggleExpanded(),
  })
}

const tripColumns = computed<TableColumn<TripUpdateRow>[]>(() => [
  { id: 'expand', cell: ({ row }) => expandCell(row) },
  { accessorKey: 'tripId', header: t('gtfsRt.col.trip'), cell: ({ row }) => mono(row.original.tripId) },
  { accessorKey: 'routeId', header: t('gtfsRt.col.route'), cell: ({ row }) => mono(row.original.routeId) },
  { accessorKey: 'startDate', header: t('gtfsRt.col.startDate'), cell: ({ row }) => formatStartDate(row.original.startDate) ?? '—' },
  {
    accessorKey: 'vehicleId',
    header: t('gtfsRt.col.vehicle'),
    cell: ({ row }) => row.original.vehicleLabel ?? row.original.vehicleId ?? h('span', { class: 'text-dimmed' }, '—'),
  },
  { id: 'stops', header: t('gtfsRt.col.stops'), cell: ({ row }) => row.original.stopTimeUpdates.length },
  {
    id: 'next',
    header: t('gtfsRt.col.next'),
    cell: ({ row }) =>
      h('div', { class: 'tabular-nums' }, [
        h('div', clock(row.original.nextTime)),
        h('div', { class: 'text-xs text-muted' }, [row.original.nextStopId ? `${row.original.nextStopId} · ` : '', relative(row.original.nextTime)]),
      ]),
  },
  {
    id: 'timestamp',
    header: t('gtfsRt.col.timestamp'),
    cell: ({ row }) => h('span', { class: 'tabular-nums text-muted' }, relative(row.original.timestamp) || '—'),
  },
  { id: 'issues', header: t('gtfsRt.col.checks'), cell: ({ row }) => issuesCell(row.original.issues) },
])

const vehicleColumns = computed<TableColumn<VehiclePositionRow>[]>(() => [
  { id: 'expand', cell: ({ row }) => expandCell(row) },
  {
    accessorKey: 'vehicleId',
    header: t('gtfsRt.col.vehicle'),
    cell: ({ row }) =>
      h('div', [
        h('div', { class: 'font-medium text-highlighted' }, row.original.vehicleLabel ?? row.original.vehicleId ?? '—'),
        row.original.vehicleLabel && row.original.vehicleId
          ? h('div', { class: 'font-mono text-xs text-muted' }, row.original.vehicleId)
          : null,
      ]),
  },
  { accessorKey: 'tripId', header: t('gtfsRt.col.trip'), cell: ({ row }) => mono(row.original.tripId) },
  { accessorKey: 'routeId', header: t('gtfsRt.col.route'), cell: ({ row }) => mono(row.original.routeId) },
  {
    id: 'position',
    header: t('gtfsRt.col.position'),
    cell: ({ row }) =>
      row.original.lat === undefined || row.original.lon === undefined
        ? mono(undefined)
        : h('span', { class: 'font-mono text-xs tabular-nums' }, `${row.original.lat.toFixed(5)}, ${row.original.lon.toFixed(5)}`),
  },
  { id: 'speed', header: t('gtfsRt.col.speed'), cell: ({ row }) => (row.original.speedMps === undefined ? '—' : units.speed(row.original.speedMps)) },
  {
    id: 'stop',
    header: t('gtfsRt.col.stop'),
    cell: ({ row }) =>
      h('div', [
        mono(row.original.stopId),
        row.original.currentStatus ? h('div', { class: 'text-xs text-muted' }, row.original.currentStatus) : null,
      ]),
  },
  {
    id: 'timestamp',
    header: t('gtfsRt.col.timestamp'),
    cell: ({ row }) =>
      h('div', { class: 'tabular-nums' }, [
        h('div', clock(row.original.timestamp)),
        h('div', { class: 'text-xs text-muted' }, relative(row.original.timestamp)),
      ]),
  },
  { id: 'issues', header: t('gtfsRt.col.checks'), cell: ({ row }) => issuesCell(row.original.issues) },
])

const expanded = ref<Record<string, boolean>>({})
watch(kind, () => (expanded.value = {}))

const rawEntity = (id: string): GtfsRtEntity | undefined => entityById.value.get(id)
</script>

<template>
  <AppPage :title="$t('gtfsRt.title')" :description="$t('gtfsRt.description')">
    <template #actions>
      <PollControl :updated-at="builtAtIso" />
    </template>

    <NoRealtimeState v-if="!selectedAvlFeedCode" :what="$t('gtfsRt.noRealtime')" />

    <div v-else class="flex flex-col gap-4 py-4" data-testid="gtfs-rt-page">
      <UTabs v-model="kind" :items="tabs" :content="false" class="w-full sm:w-auto" />

      <!-- What consumers configure, and the message's header. -->
      <section class="app-section" data-testid="gtfs-rt-feed">
        <div class="app-section__header flex-wrap items-center">
          <div class="flex min-w-0 flex-1 items-center gap-2">
            <code class="min-w-0 truncate rounded-md bg-elevated px-2 py-1 font-mono text-xs text-highlighted">{{ feedUrls.pb }}</code>
            <UButton
              :icon="copied ? 'i-lucide-check' : 'i-lucide-copy'"
              color="neutral"
              variant="ghost"
              size="xs"
              square
              :aria-label="$t('gtfsRt.copyUrl')"
              @click="copy(feedUrls.pb)"
            />
          </div>
          <div class="flex flex-wrap gap-1.5">
            <UButton :to="feedUrls.pb" external target="_blank" color="neutral" variant="outline" size="xs" icon="i-lucide-download" :label="$t('gtfsRt.protobuf')" />
            <UButton :to="feedUrls.text" external target="_blank" color="neutral" variant="outline" size="xs" icon="i-lucide-file-text" :label="$t('gtfsRt.textFormat')" />
            <UButton :to="feedUrls.json" external target="_blank" color="neutral" variant="outline" size="xs" icon="i-lucide-braces" label="JSON" />
          </div>
        </div>

        <UAlert
          v-if="refused"
          :color="refused.status === 503 ? 'warning' : 'error'"
          variant="soft"
          :icon="refused.status === 503 ? 'i-lucide-shield-alert' : 'i-lucide-circle-x'"
          :title="refused.status === 503 ? $t('gtfsRt.withheld') : refused.status === 404 ? $t('gtfsRt.notPublished') : $t('gtfsRt.loadError')"
          :description="refused.message"
          class="m-4"
          data-testid="gtfs-rt-refused"
        />
        <UAlert
          v-else-if="error"
          color="error"
          variant="soft"
          icon="i-lucide-circle-x"
          :title="$t('gtfsRt.loadError')"
          :description="error.message"
          class="m-4"
        />
        <div v-else-if="isLoading && !message" class="grid gap-3 p-4 sm:grid-cols-4">
          <USkeleton v-for="i in 4" :key="i" class="h-12" />
        </div>
        <dl v-else class="grid gap-x-6 gap-y-3 px-[1.125rem] py-4 text-sm sm:grid-cols-2 lg:grid-cols-5" data-testid="gtfs-rt-header">
          <div>
            <dt class="text-xs text-muted">{{ $t('gtfsRt.header.built') }}</dt>
            <dd class="font-medium tabular-nums text-highlighted">{{ clock(builtAt) }} <span class="font-normal text-muted">· {{ relative(builtAt) }}</span></dd>
          </div>
          <div>
            <dt class="text-xs text-muted">{{ $t('gtfsRt.header.entities') }}</dt>
            <dd class="font-medium tabular-nums text-highlighted">{{ entities.length }}</dd>
          </div>
          <div>
            <dt class="text-xs text-muted">{{ $t('gtfsRt.header.withIssues') }}</dt>
            <dd class="font-medium tabular-nums" :class="issueCount ? 'text-warning' : 'text-highlighted'">{{ issueCount }}</dd>
          </div>
          <div>
            <dt class="text-xs text-muted">{{ $t('gtfsRt.header.version') }}</dt>
            <dd class="font-mono text-xs text-highlighted">{{ message?.header?.gtfsRealtimeVersion ?? '—' }}</dd>
          </div>
          <div>
            <dt class="text-xs text-muted">{{ $t('gtfsRt.header.incrementality') }}</dt>
            <dd class="font-mono text-xs text-highlighted">{{ message?.header?.incrementality ?? 'FULL_DATASET' }}</dd>
          </div>
        </dl>
      </section>

      <section v-if="message && !refused" class="app-section" data-testid="gtfs-rt-entities">
        <div class="app-section__header flex-wrap items-center">
          <UInput
            v-model="search"
            icon="i-lucide-search"
            size="md"
            class="w-full sm:w-80"
            :placeholder="$t('gtfsRt.searchPlaceholder')"
          />
          <div class="flex items-center gap-3">
            <USwitch v-model="onlyIssues" :label="$t('gtfsRt.onlyIssues')" />
            <span class="text-sm text-muted tabular-nums">{{ $t('gtfsRt.shown', { shown: visibleRows.length, total: allRows.length }) }}</span>
          </div>
        </div>

        <p v-if="!allRows.length" class="p-4 text-sm text-muted">{{ $t('gtfsRt.empty') }}</p>
        <UTable
          v-else-if="kind === 'trip-updates'"
          v-model:expanded="expanded"
          :data="(visibleRows as TripUpdateRow[])"
          :columns="tripColumns"
          :get-row-id="(row: TripUpdateRow) => row.id"
          :ui="{ td: 'py-2.5 align-top', th: 'py-3' }"
        >
          <template #expanded="{ row }">
            <div class="grid gap-4 lg:grid-cols-[minmax(0,3fr)_minmax(0,2fr)]">
              <table class="w-full text-sm" :aria-label="$t('gtfsRt.stopTimeUpdates')">
                <thead class="text-left text-xs text-muted">
                  <tr>
                    <th class="py-1 pe-3 font-medium">{{ $t('gtfsRt.col.sequence') }}</th>
                    <th class="py-1 pe-3 font-medium">{{ $t('gtfsRt.col.stop') }}</th>
                    <th class="py-1 pe-3 font-medium">{{ $t('gtfsRt.col.arrival') }}</th>
                    <th class="py-1 pe-3 font-medium">{{ $t('gtfsRt.col.departure') }}</th>
                    <th class="py-1 font-medium">{{ $t('gtfsRt.col.relationship') }}</th>
                  </tr>
                </thead>
                <tbody class="tabular-nums">
                  <tr v-for="(u, i) in row.original.stopTimeUpdates" :key="i" class="border-t border-default">
                    <td class="py-1 pe-3">{{ u.stopSequence ?? '—' }}</td>
                    <td class="py-1 pe-3 font-mono text-xs">{{ u.stopId ?? '—' }}</td>
                    <td class="py-1 pe-3">{{ clock(epochSec(u.arrival?.time)) }}<span v-if="u.arrival?.uncertainty" class="text-xs text-muted"> ±{{ u.arrival.uncertainty }}s</span></td>
                    <td class="py-1 pe-3">{{ clock(epochSec(u.departure?.time)) }}<span v-if="u.departure?.uncertainty" class="text-xs text-muted"> ±{{ u.departure.uncertainty }}s</span></td>
                    <td class="py-1 text-xs text-muted">{{ u.scheduleRelationship ?? 'SCHEDULED' }}</td>
                  </tr>
                </tbody>
              </table>
              <div>
                <div class="mb-1 text-xs font-medium text-muted">{{ $t('gtfsRt.rawEntity') }}</div>
                <pre class="max-h-80 overflow-auto rounded-lg bg-elevated p-3 font-mono text-xs">{{ JSON.stringify(rawEntity(row.original.id), null, 2) }}</pre>
              </div>
            </div>
          </template>
        </UTable>
        <UTable
          v-else
          v-model:expanded="expanded"
          :data="(visibleRows as VehiclePositionRow[])"
          :columns="vehicleColumns"
          :get-row-id="(row: VehiclePositionRow) => row.id"
          :ui="{ td: 'py-2.5 align-top', th: 'py-3' }"
        >
          <template #expanded="{ row }">
            <div class="text-xs font-medium text-muted">{{ $t('gtfsRt.rawEntity') }}</div>
            <pre class="mt-1 max-h-80 overflow-auto rounded-lg bg-elevated p-3 font-mono text-xs">{{ JSON.stringify(rawEntity(row.original.id), null, 2) }}</pre>
          </template>
        </UTable>
      </section>
    </div>
  </AppPage>
</template>
