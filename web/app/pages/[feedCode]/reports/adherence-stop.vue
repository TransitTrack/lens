<script setup lang="ts">
import { useQuery } from '@pinia/colada'
import { stopAdherenceQuery } from '~/composables/api/queries/avl'
import { stopsQuery } from '~/composables/api/queries/gtfs'
import type { StopPassage } from '~/api'
import { h } from 'vue'
import type { TableColumn } from '@nuxt/ui'
import AppPage from '~/components/shell/AppPage.vue'
import PollControl from '~/components/shell/PollControl.vue'
import NoRealtimeState from '~/components/shell/NoRealtimeState.vue'
import { useFeeds } from '~/composables/useFeeds'
import { useReportCoverage } from '~/composables/api/useReportCoverage'
import ReportCoverageStrip from '~/components/reports/ReportCoverageStrip.vue'
import DateRangeInput from '~/components/reports/DateRangeInput.vue'
import PassageSourceDetails from '~/components/reports/PassageSourceDetails.vue'
import PassageTiming from '~/components/reports/PassageTiming.vue'
import { adherenceBadge } from '~/utils/adherence'
import { isValidAdherenceRange } from '~/utils/adherenceReport'
import { formatHm } from '~/utils/tripFilters'

interface ReportFilters {
  stopId: string | null
  startDate: string
  endDate: string
}

function today(): string {
  // Machine format: 'en-CA' yields ISO yyyy-mm-dd for the API and date inputs, so it must not follow the UI locale.
  const parts = new Intl.DateTimeFormat('en-CA').formatToParts(new Date())
  const value = (type: Intl.DateTimeFormatPartTypes) =>
    parts.find((part) => part.type === type)?.value ?? ''
  return `${value('year')}-${value('month')}-${value('day')}`
}

const { t } = useI18n()
const { selectedFeedCode, selectedAvlFeedCode } = useFeeds()

const filters = reactive<ReportFilters>({
  stopId: null,
  startDate: today(),
  endDate: today(),
})
const submitted = ref<ReportFilters | null>(null)

// What data exists, so the filters can say so before a report is run.
const { stripProps, blocked, selectLatestIfEmpty } = useReportCoverage({ feedCode: selectedAvlFeedCode, startDate: toRef(filters, 'startDate'), endDate: toRef(filters, 'endDate') })
selectLatestIfEmpty((date) => {
  filters.startDate = date
  filters.endDate = date
})

// The filters panel starts open and collapses once a report has run, so the
// results get the room back; re-opening is still one click away via the
// accordion header.
const FILTERS_ACCORDION_VALUE = 'filters'
const filtersAccordionItems = computed(() => [
  { label: t('reports.filters.title'), value: FILTERS_ACCORDION_VALUE },
])
const openFilterAccordion = ref<string | undefined>(FILTERS_ACCORDION_VALUE)

const {
  data: stops,
  isLoading: stopsLoading,
  error: stopsError,
} = useQuery(() => ({
  ...stopsQuery({ feedCode: selectedFeedCode.value! }),
  enabled: !!selectedFeedCode.value,
}))

const stopItems = computed(() =>
  [...(stops.value ?? [])]
    .sort((a, b) =>
      (a.stopName ?? a.stopId).localeCompare(b.stopName ?? b.stopId, undefined, { numeric: true }),
    )
    .map((stop) => ({
      label: `${stop.stopName ?? stop.stopId} (${stop.stopCode ?? stop.stopId})`,
      value: stop.stopId,
    })),
)

const canRun = computed(
  () =>
    !!selectedAvlFeedCode.value &&
    !!filters.stopId &&
    isValidAdherenceRange(filters.startDate, filters.endDate)
    && !blocked.value,
)

function runReport() {
  if (!canRun.value || !filters.stopId) return
  submitted.value = { ...filters }
  openFilterAccordion.value = undefined
}

const {
  data: adherence,
  isLoading: adherenceLoading,
  error: adherenceError,
} = useQuery(() => ({
  ...stopAdherenceQuery({ feedCode: selectedAvlFeedCode.value!, stopId: submitted.value?.stopId ?? '', startDate: submitted.value?.startDate ?? '', endDate: submitted.value?.endDate ?? '' }),
  enabled: !!selectedAvlFeedCode.value && !!submitted.value,
}))

type ReportRow = StopPassage

const rows = computed<ReportRow[]>(() =>
  [...(adherence.value ?? [])].sort((a, b) => {
    if (a.serviceDate !== b.serviceDate) return a.serviceDate.localeCompare(b.serviceDate)
    return (a.scheduledSec ?? 0) - (b.scheduledSec ?? 0)
  }),
)

const UBadge = resolveComponent('UBadge')

const columns = computed<TableColumn<ReportRow>[]>(() => [
  { accessorKey: 'tripId', header: t('explore.col.trip') },
  { accessorKey: 'routeId', header: t('explore.col.route') },
  { accessorKey: 'serviceDate', header: t('reports.col.serviceDate') },
  {
    accessorKey: 'scheduledSec',
    header: t('reports.col.scheduledTime'),
    cell: ({ row }) => formatHm(row.original.scheduledSec),
  },
  {
    accessorKey: 'observedSec',
    header: t('reports.col.observedTime'),
    cell: ({ row }) => h(PassageTiming, { passage: row.original, kind: 'arrival' }),
  },
  {
    id: 'adherence',
    header: t('vehicles.field.adherence'),
    cell: ({ row }) => {
      // Here, `null` means "this stop was scheduled but never observed in the AVL data" (a
      // reporting gap), not "not on a scheduled trip" - `adherenceBadge`'s live-tracking
      // "Unscheduled" label would be misleading next to a real Scheduled-time value.
      if (row.original.adherenceSec == null) {
        return h(PassageTiming, { passage: row.original, kind: 'adherence' })
      }
      const badge = adherenceBadge(row.original.adherenceSec, t)
      return h(UBadge, { color: badge.color, variant: 'subtle' }, { default: () => badge.label })
    },
  },
  {
    id: 'source',
    header: t('passageSource.title'),
    cell: ({ row }) => h(PassageSourceDetails, { passage: row.original }),
  },
])
</script>

<template>
  <AppPage
    :title="$t('reports.stop.title')"
    :description="$t('reports.stop.description')"
  >
    <template #actions>
      <PollControl />
    </template>

    <NoRealtimeState v-if="!selectedAvlFeedCode" :what="$t('reports.noRealtime.adherence')" />

    <div v-else class="flex min-h-0 flex-1 flex-col gap-4 py-4">
      <div class="app-frame bg-elevated/20 px-4">
        <UAccordion
          v-model="openFilterAccordion"
          type="single"
          collapsible
          :items="filtersAccordionItems"
        >
          <template #trailing>
            <span v-if="stopsLoading" class="text-sm text-dimmed">{{ $t('reports.filters.loadingStops') }}</span>
            <UIcon
              name="i-lucide-chevron-down"
              class="shrink-0 size-5 ms-auto group-data-[state=open]:rotate-180 transition-transform duration-200 ease-out motion-reduce:transition-none"
            />
          </template>
          <template #body>
            <UAlert
              v-if="stopsError"
              color="error"
              variant="soft"
              icon="i-lucide-alert-triangle"
              :title="$t('reports.error.stops')"
              :description="stopsError.message"
            />

            <div v-else class="grid gap-3 md:grid-cols-[minmax(16rem,1fr)_auto] md:items-end">
              <label class="grid min-w-0 gap-1 text-sm font-medium text-muted">
                {{ $t('explore.col.stop') }}
                <USelectMenu
                  v-model="filters.stopId"
                  class="w-full"
                  data-testid="report-stop"
                  :items="stopItems"
                  value-key="value"
                  searchable
                  :placeholder="$t('reports.filters.selectStop')"
                  icon="i-lucide-map-pin"
                />
              </label>
              <label class="grid gap-1 text-sm font-medium text-muted">
                {{ $t('reports.filters.dateRange') }}
                <DateRangeInput
                  v-model:start="filters.startDate"
                  v-model:end="filters.endDate"
                  data-testid="report-date-range"
                />
              </label>
            </div>

            <ReportCoverageStrip
              v-bind="stripProps"
              v-model:start="filters.startDate"
              v-model:end="filters.endDate"
              class="mt-4"
            />

            <div class="mt-4 flex items-center justify-between gap-3">
              <p
                v-if="
                  filters.startDate &&
                  filters.endDate &&
                  !isValidAdherenceRange(filters.startDate, filters.endDate)
                "
                class="text-sm text-error"
              >
                {{ $t('reports.filters.endBeforeStart') }}
              </p>
              <div v-else />
              <UButton
                data-testid="report-run"
                icon="i-lucide-play"
                :disabled="!canRun"
                @click="runReport"
              >
                {{ $t('reports.filters.run') }}
              </UButton>
            </div>
          </template>
        </UAccordion>
      </div>

      <section v-if="submitted" class="min-h-0 app-frame">
        <UAlert
          v-if="adherenceError"
          color="error"
          variant="soft"
          icon="i-lucide-alert-triangle"
          :title="$t('reports.error.adherence')"
          :description="adherenceError.message"
          class="m-4"
        />
        <div v-else-if="adherenceLoading && !rows.length" class="flex flex-col gap-2 p-4">
          <USkeleton v-for="i in 8" :key="i" class="h-10 w-full" />
        </div>
        <p v-else-if="!rows.length" class="p-4 text-sm text-muted">
          {{ $t('reports.stop.empty') }}
        </p>
        <UTable v-else :data="rows" :columns="columns" :ui="{ td: 'py-4', th: 'py-3.5' }" />
        <p v-if="rows.length" class="p-4 text-xs text-dimmed">{{ $t('passageTiming.explanation') }}</p>
      </section>
    </div>
  </AppPage>
</template>
