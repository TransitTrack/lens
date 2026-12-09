<script setup lang="ts">
import { useQuery } from '@pinia/colada'
import { allBlocksAdherenceQuery, allTripsAdherenceQuery } from '~/composables/api/queries/avl'
import { routesQuery } from '~/composables/api/queries/gtfs'
import type { TripAdherenceSummary } from '~/api'
import AppPage from '~/components/shell/AppPage.vue'
import PollControl from '~/components/shell/PollControl.vue'
import NoRealtimeState from '~/components/shell/NoRealtimeState.vue'
import { useFeeds } from '~/composables/useFeeds'
import { useReportCoverage } from '~/composables/api/useReportCoverage'
import ReportCoverageStrip from '~/components/reports/ReportCoverageStrip.vue'
import DateRangeInput from '~/components/reports/DateRangeInput.vue'
import { formatAdherence } from '~/utils/adherence'
import { isValidAdherenceRange } from '~/utils/adherenceReport'

interface ReportFilters {
  blockId: string | null
  startDate: string
  endDate: string
}

function today(): string {
  // Machine format: 'en-CA' yields ISO yyyy-mm-dd for the API and date inputs, so it must not follow the UI locale.
  const parts = new Intl.DateTimeFormat('en-CA').formatToParts(new Date())
  const value = (type: Intl.DateTimeFormatPartTypes) => parts.find((part) => part.type === type)?.value ?? ''
  return `${value('year')}-${value('month')}-${value('day')}`
}

const { t } = useI18n()
const { selectedFeedCode, selectedAvlFeedCode, feedPath } = useFeeds()

const route = useRoute()
function queryString(key: string): string | null {
  const v = route.query[key]
  return typeof v === 'string' ? v : null
}

const filters = reactive<ReportFilters>({
  blockId: queryString('blockId'),
  startDate: queryString('startDate') ?? today(),
  endDate: queryString('endDate') ?? today(),
})
const submitted = ref<ReportFilters | null>(null)

const { stripProps, blocked, selectLatestIfEmpty } = useReportCoverage({ feedCode: selectedAvlFeedCode, startDate: toRef(filters, 'startDate'), endDate: toRef(filters, 'endDate') })
selectLatestIfEmpty((date) => {
  filters.startDate = date
  filters.endDate = date
})

const FILTERS_ACCORDION_VALUE = 'filters'
const filtersAccordionItems = computed(() => [{ label: t('reports.filters.title'), value: FILTERS_ACCORDION_VALUE }])
const openFilterAccordion = ref<string | undefined>(FILTERS_ACCORDION_VALUE)

const { data: routes } = useQuery(() => ({
  ...routesQuery({ feedCode: selectedFeedCode.value! }),
  enabled: !!selectedFeedCode.value,
}))
const routeById = computed(() => new Map((routes.value ?? []).map((r) => [r.routeId, r])))
function routeName(routeId: string) {
  return routeById.value.get(routeId)?.routeShortName ?? routeId
}
function badgeStyle(routeId: string) {
  const r = routeById.value.get(routeId)
  return r?.routeColor ? { background: `#${r.routeColor}`, color: `#${r.routeTextColor || 'ffffff'}` } : undefined
}

const rangeValid = computed(() => isValidAdherenceRange(filters.startDate, filters.endDate))

// The blocks that actually have data in the chosen range: nothing to guess or search for.
const { data: blocksInRange, isLoading: blocksLoading, error: blocksError } = useQuery(() => ({
  ...allBlocksAdherenceQuery({ feedCode: selectedAvlFeedCode.value!, startDate: filters.startDate, endDate: filters.endDate }),
  enabled: !!selectedAvlFeedCode.value && rangeValid.value,
}))
const blockItems = computed(() =>
  [...(blocksInRange.value ?? [])]
    .sort((a, b) => a.blockId.localeCompare(b.blockId, undefined, { numeric: true }))
    .map((b) => ({
      label: b.blockId,
      value: b.blockId,
      description: t('reports.blocks.itemData', { trips: b.tripCount, pct: b.onTimePct.toFixed(0) }),
    })),
)
const blockMissing = computed(
  () => !!filters.blockId && !blocksLoading.value && !!blocksInRange.value && !blocksInRange.value.some((b) => b.blockId === filters.blockId),
)

const canRun = computed(
  () => !!selectedAvlFeedCode.value && !!filters.blockId && rangeValid.value && !blocked.value,
)

function runReport() {
  if (!canRun.value) return
  submitted.value = { ...filters }
  openFilterAccordion.value = undefined
}

if (filters.blockId) {
  if (canRun.value) runReport()
  else {
    const stopAutoRun = watch(canRun, (ok) => {
      if (!ok) return
      runReport()
      stopAutoRun()
    })
  }
}

const { data: trips, isLoading: tripsLoading, error: tripsError } = useQuery(() => ({
  ...allTripsAdherenceQuery({
    feedCode: selectedAvlFeedCode.value!,
    blockId: submitted.value?.blockId ?? undefined,
    startDate: submitted.value?.startDate ?? '',
    endDate: submitted.value?.endDate ?? '',
  }),
  enabled: !!selectedAvlFeedCode.value && !!submitted.value,
}))

type Tone = 'success' | 'warning' | 'error'
function tone(pct: number): Tone {
  return pct >= 80 ? 'success' : pct >= 50 ? 'warning' : 'error'
}

const rows = computed<TripAdherenceSummary[]>(() =>
  [...(trips.value ?? [])].sort(
    (a, b) => a.serviceDate.localeCompare(b.serviceDate) || a.tripId.localeCompare(b.tripId, undefined, { numeric: true }),
  ),
)

const totals = computed(() => {
  const all = trips.value ?? []
  const n = all.reduce((acc, r) => acc + r.sampleCount, 0)
  return {
    trips: all.length,
    samples: n,
    onTimePct: n ? all.reduce((acc, r) => acc + r.onTimePct * r.sampleCount, 0) / n : 0,
    meanSec: n ? all.reduce((acc, r) => acc + r.meanAdherenceSec * r.sampleCount, 0) / n : 0,
    routeIds: [...new Set(all.map((r) => r.routeId))].sort(),
  }
})

function tripLink(r: TripAdherenceSummary) {
  return {
    path: feedPath('/reports/adherence-trip'),
    query: { routeId: r.routeId, tripId: r.tripId, startDate: r.serviceDate, endDate: r.serviceDate },
  }
}
</script>

<template>
  <AppPage :title="$t('reports.block.title')" :description="$t('reports.block.description')">
    <template #actions>
      <PollControl />
    </template>

    <NoRealtimeState v-if="!selectedAvlFeedCode" :what="$t('reports.noRealtime.adherence')" />

    <div v-else class="flex min-h-0 flex-1 flex-col gap-4 py-4">
      <div class="app-frame bg-elevated/20 px-4">
        <UAccordion v-model="openFilterAccordion" type="single" collapsible :items="filtersAccordionItems">
          <template #trailing>
            <span v-if="blocksLoading" class="text-sm text-dimmed">{{ $t('reports.block.loadingBlocks') }}</span>
            <UIcon
              name="i-lucide-chevron-down"
              class="shrink-0 size-5 ms-auto group-data-[state=open]:rotate-180 transition-transform duration-200 ease-out motion-reduce:transition-none"
            />
          </template>
          <template #body>
            <UAlert
              v-if="blocksError"
              color="error"
              variant="soft"
              icon="i-lucide-alert-triangle"
              :title="$t('reports.error.adherence')"
              :description="blocksError.message"
            />
            <div v-else class="grid gap-3 md:grid-cols-[minmax(16rem,1fr)_auto] md:items-end">
              <label class="grid min-w-0 gap-1 text-sm font-medium text-muted">
                {{ $t('reports.filters.block') }}
                <USelectMenu
                  v-model="filters.blockId"
                  class="w-full"
                  data-testid="report-block"
                  :items="blockItems"
                  value-key="value"
                  searchable
                  :loading="blocksLoading"
                  :placeholder="blockItems.length || blocksLoading ? $t('reports.filters.selectBlock') : $t('reports.block.noneInRange')"
                  icon="i-lucide-layers"
                />
              </label>
              <label class="grid gap-1 text-sm font-medium text-muted">
                {{ $t('reports.filters.dateRange') }}
                <DateRangeInput v-model:start="filters.startDate" v-model:end="filters.endDate" data-testid="report-date-range" />
              </label>
            </div>
            <p v-if="blockMissing" class="mt-2 text-sm text-warning" data-testid="block-missing">
              {{ $t('reports.block.missing', { id: filters.blockId }) }}
            </p>

            <ReportCoverageStrip v-bind="stripProps" v-model:start="filters.startDate" v-model:end="filters.endDate" class="mt-4" />

            <div class="mt-4 flex items-center justify-between gap-3">
              <p v-if="filters.startDate && filters.endDate && !rangeValid" class="text-sm text-error">
                {{ $t('reports.filters.endBeforeStart') }}
              </p>
              <div v-else />
              <UButton data-testid="report-run" icon="i-lucide-play" :disabled="!canRun" @click="runReport">
                {{ $t('reports.filters.run') }}
              </UButton>
            </div>
          </template>
        </UAccordion>
      </div>

      <section v-if="submitted" class="min-h-0 app-frame">
        <UAlert
          v-if="tripsError"
          color="error"
          variant="soft"
          icon="i-lucide-alert-triangle"
          :title="$t('reports.error.adherence')"
          :description="tripsError.message"
          class="m-4"
        />
        <div v-else-if="tripsLoading && !trips" class="flex flex-col gap-2 p-4">
          <USkeleton v-for="i in 8" :key="i" class="h-10 w-full" />
        </div>
        <p v-else-if="!trips?.length" class="p-4 text-sm text-muted">{{ $t('reports.block.empty') }}</p>
        <div v-else class="flex flex-col gap-5 p-4 sm:p-5">
          <header class="flex flex-wrap items-center gap-3">
            <NuxtLink :to="{ path: feedPath('/reports/adherence-blocks'), query: { startDate: submitted.startDate, endDate: submitted.endDate } }" class="inline-flex items-center gap-1 text-sm text-primary hover:underline">
              <UIcon name="i-lucide-arrow-left" class="size-4" />{{ $t('reports.block.all') }}
            </NuxtLink>
            <UBadge color="neutral" variant="subtle" icon="i-lucide-layers" class="font-semibold">{{ $t('reports.route.block') }} {{ submitted.blockId }}</UBadge>
            <UBadge
              v-for="id in totals.routeIds"
              :key="id"
              :color="badgeStyle(id) ? undefined : 'primary'"
              :variant="badgeStyle(id) ? 'solid' : 'subtle'"
              :style="badgeStyle(id)"
              class="min-w-10 justify-center font-semibold"
            >{{ routeName(id) }}</UBadge>
            <span class="ml-auto text-sm text-muted">
              {{ submitted.startDate }}<template v-if="submitted.endDate !== submitted.startDate"> – {{ submitted.endDate }}</template>
            </span>
          </header>

          <dl class="grid grid-cols-2 gap-3 lg:grid-cols-4" data-testid="block-kpis">
            <div class="rounded-lg border border-default bg-elevated/30 p-3">
              <dt class="text-xs text-muted">{{ $t('reports.col.onTimePct') }}</dt>
              <dd
                class="text-3xl font-semibold tabular-nums"
                :class="{ 'text-success': tone(totals.onTimePct) === 'success', 'text-warning': tone(totals.onTimePct) === 'warning', 'text-error': tone(totals.onTimePct) === 'error' }"
              >{{ totals.onTimePct.toFixed(1) }}%</dd>
            </div>
            <div class="rounded-lg border border-default bg-elevated/30 p-3">
              <dt class="text-xs text-muted">{{ $t('reports.col.meanAdherence') }}</dt>
              <dd class="text-3xl font-semibold tabular-nums">{{ formatAdherence(Math.round(totals.meanSec), $t) }}</dd>
            </div>
            <div class="rounded-lg border border-default bg-elevated/30 p-3">
              <dt class="text-xs text-muted">{{ $t('reports.route.trips') }}</dt>
              <dd class="text-3xl font-semibold tabular-nums">{{ totals.trips }}</dd>
            </div>
            <div class="rounded-lg border border-default bg-elevated/30 p-3">
              <dt class="text-xs text-muted">{{ $t('reports.route.passages') }}</dt>
              <dd class="text-3xl font-semibold tabular-nums">{{ totals.samples }}</dd>
            </div>
          </dl>

          <table class="report-table w-full text-sm" data-testid="block-trips">
            <thead>
              <tr class="border-b border-default text-left text-muted">
                <th class="py-2">{{ $t('reports.col.serviceDate') }}</th>
                <th class="py-2">{{ $t('explore.col.trip') }}</th>
                <th class="py-2">{{ $t('explore.col.route') }}</th>
                <th class="w-1/3 py-2">{{ $t('reports.col.onTimePct') }}</th>
                <th class="py-2 text-right">{{ $t('reports.col.meanAdherence') }}</th>
                <th class="py-2 text-right">{{ $t('reports.col.sampleCount') }}</th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="r in rows"
                :key="`${r.tripId}|${r.serviceDate}`"
                class="cursor-pointer border-b border-default transition-colors hover:bg-elevated/40"
                @click="navigateTo(tripLink(r))"
              >
                <td class="py-2 tabular-nums text-muted">{{ r.serviceDate }}</td>
                <td class="py-2">
                  <NuxtLink :to="tripLink(r)" class="font-medium text-primary hover:underline" @click.stop>{{ r.tripId }}</NuxtLink>
                </td>
                <td class="py-2">
                  <UBadge
                    :color="badgeStyle(r.routeId) ? undefined : 'primary'"
                    :variant="badgeStyle(r.routeId) ? 'solid' : 'subtle'"
                    :style="badgeStyle(r.routeId)"
                    class="min-w-10 justify-center font-semibold"
                  >{{ routeName(r.routeId) }}</UBadge>
                </td>
                <td class="py-2 pr-6">
                  <div class="flex items-center gap-3">
                    <div class="h-2 flex-1 overflow-hidden rounded-full bg-elevated">
                      <div
                        class="h-full rounded-full"
                        :class="{ 'adh-bar-success': tone(r.onTimePct) === 'success', 'adh-bar-warning': tone(r.onTimePct) === 'warning', 'adh-bar-error': tone(r.onTimePct) === 'error' }"
                        :style="{ width: `${Math.max(2, r.onTimePct)}%` }"
                      />
                    </div>
                    <span class="w-14 text-right font-semibold tabular-nums">{{ r.onTimePct.toFixed(1) }}%</span>
                  </div>
                </td>
                <td class="py-2 text-right tabular-nums" :class="Math.abs(r.meanAdherenceSec) > 180 ? 'font-semibold text-warning' : ''">
                  {{ formatAdherence(Math.round(r.meanAdherenceSec), $t) }}
                </td>
                <td class="py-2 text-right tabular-nums text-muted">{{ r.sampleCount }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>
    </div>
  </AppPage>
</template>
