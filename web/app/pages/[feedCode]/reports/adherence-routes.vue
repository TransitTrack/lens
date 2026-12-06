<script setup lang="ts">
import { useQuery } from '@pinia/colada'
import { allRoutesAdherenceQuery } from '~/composables/api/queries/avl'
import { routesQuery } from '~/composables/api/queries/gtfs'
import type { RouteAdherenceSummary } from '~/api'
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
const { selectedFeedCode, selectedAvlFeedCode, feedPath } = useFeeds()

const route = useRoute()
function queryString(key: string): string | null {
  const v = route.query[key]
  return typeof v === 'string' ? v : null
}

const filters = reactive<ReportFilters>({
  startDate: queryString('startDate') ?? today(),
  endDate: queryString('endDate') ?? today(),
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

const canRun = computed(
  () => !!selectedAvlFeedCode.value && isValidAdherenceRange(filters.startDate, filters.endDate)
    && !blocked.value,
)

function runReport() {
  if (!canRun.value) return
  submitted.value = { ...filters }
  openFilterAccordion.value = undefined
}

// This is the landing page of the adherence reports, so it runs on its own for today as soon as
// the AVL feed resolves; the filters stay available to change the range.
if (canRun.value) {
  runReport()
} else {
  const stopAutoRun = watch(canRun, (ok) => {
    if (!ok) return
    runReport()
    stopAutoRun()
  })
}

const {
  data: adherence,
  isLoading: adherenceLoading,
  error: adherenceError,
} = useQuery(() => ({
  ...allRoutesAdherenceQuery({ feedCode: selectedAvlFeedCode.value!, startDate: submitted.value?.startDate ?? '', endDate: submitted.value?.endDate ?? '' }),
  enabled: !!selectedAvlFeedCode.value && !!submitted.value,
}))

type ReportRow = RouteAdherenceSummary

// Names and colours come from the GTFS feed; the adherence summary only carries the short name.
const { data: routes } = useQuery(() => ({
  ...routesQuery({ feedCode: selectedFeedCode.value! }),
  enabled: !!selectedFeedCode.value,
}))
const routeById = computed(() => new Map((routes.value ?? []).map((r) => [r.routeId, r])))

type SortKey = 'route' | 'sampleCount' | 'meanAdherence' | 'onTimePct'
const sortKey = ref<SortKey>('onTimePct')
const sortAsc = ref(true) // worst on-time share first: that is what needs attention
const search = ref('')

function setSort(key: SortKey) {
  if (sortKey.value === key) sortAsc.value = !sortAsc.value
  else {
    sortKey.value = key
    sortAsc.value = key === 'route' || key === 'onTimePct'
  }
}

function routeName(r: ReportRow) {
  return r.routeShortName ?? r.routeId
}

const rows = computed<ReportRow[]>(() => {
  const q = search.value.trim().toLowerCase()
  const list = (adherence.value ?? []).filter((r) => {
    if (!q) return true
    const long = routeById.value.get(r.routeId)?.routeLongName ?? ''
    return `${routeName(r)} ${long}`.toLowerCase().includes(q)
  })
  const dir = sortAsc.value ? 1 : -1
  return list.sort((a, b) => {
    switch (sortKey.value) {
      case 'sampleCount':
        return (a.sampleCount - b.sampleCount) * dir
      case 'meanAdherence':
        return (Math.abs(a.meanAdherenceSec) - Math.abs(b.meanAdherenceSec)) * dir
      case 'onTimePct':
        return (a.onTimePct - b.onTimePct) * dir
      default:
        return routeName(a).localeCompare(routeName(b), undefined, { numeric: true }) * dir
    }
  })
})

// Network totals, weighted by how many passages each route contributed.
const totals = computed(() => {
  const all = adherence.value ?? []
  const n = all.reduce((acc, r) => acc + r.sampleCount, 0)
  return {
    routes: all.length,
    samples: n,
    onTimePct: n ? all.reduce((acc, r) => acc + r.onTimePct * r.sampleCount, 0) / n : 0,
    meanSec: n ? all.reduce((acc, r) => acc + r.meanAdherenceSec * r.sampleCount, 0) / n : 0,
    worst: [...all].filter((r) => r.sampleCount >= 10).sort((a, b) => a.onTimePct - b.onTimePct)[0],
  }
})

const maxSamples = computed(() => Math.max(1, ...(adherence.value ?? []).map((r) => r.sampleCount)))

function tone(pct: number): 'success' | 'warning' | 'error' {
  return pct >= 80 ? 'success' : pct >= 50 ? 'warning' : 'error'
}

function badgeStyle(r: ReportRow) {
  const route = routeById.value.get(r.routeId)
  return route?.routeColor
    ? { background: `#${route.routeColor}`, color: `#${route.routeTextColor || 'ffffff'}` }
    : undefined
}

function routeLink(r: ReportRow) {
  return {
    path: feedPath('/reports/adherence-route'),
    query: {
      routeId: r.routeId,
      startDate: submitted.value?.startDate,
      endDate: submitted.value?.endDate,
    },
  }
}

function sortIcon(key: SortKey) {
  if (sortKey.value !== key) return 'i-lucide-chevrons-up-down'
  return sortAsc.value ? 'i-lucide-arrow-up' : 'i-lucide-arrow-down'
}
</script>

<template>
  <AppPage
    :title="$t('reports.routes.title')"
    :description="$t('reports.routes.description')"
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
          <template #body>
            <div class="grid gap-3 md:grid-cols-[auto] md:items-end">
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
        <div v-else-if="adherenceLoading && !adherence" class="flex flex-col gap-2 p-4">
          <USkeleton v-for="i in 8" :key="i" class="h-10 w-full" />
        </div>
        <p v-else-if="!adherence?.length" class="p-4 text-sm text-muted">
          {{ $t('reports.routes.empty') }}
        </p>
        <div v-else class="flex flex-col gap-5 p-4 sm:p-5">
          <dl class="grid grid-cols-2 gap-3 lg:grid-cols-4" data-testid="network-kpis">
            <div class="rounded-lg border border-default bg-elevated/30 p-3">
              <dt class="text-xs text-muted">{{ $t('reports.routes.networkOnTime') }}</dt>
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
              <dt class="text-xs text-muted">{{ $t('reports.routes.routesCount') }}</dt>
              <dd class="text-3xl font-semibold tabular-nums">{{ totals.routes }}</dd>
              <p class="text-xs text-dimmed">{{ totals.samples }} {{ $t('reports.routes.passages') }}</p>
            </div>
            <div class="rounded-lg border border-default bg-elevated/30 p-3">
              <dt class="text-xs text-muted">{{ $t('reports.routes.needsAttention') }}</dt>
              <dd v-if="totals.worst" class="flex items-baseline gap-2">
                <NuxtLink :to="routeLink(totals.worst)" class="text-3xl font-semibold text-error hover:underline">{{ routeName(totals.worst) }}</NuxtLink>
                <span class="text-sm tabular-nums text-muted">{{ totals.worst.onTimePct.toFixed(1) }}%</span>
              </dd>
              <dd v-else class="text-3xl font-semibold text-dimmed">—</dd>
            </div>
          </dl>

          <div class="flex flex-wrap items-center justify-between gap-3">
            <UInput
              v-model="search"
              icon="i-lucide-search"
              :placeholder="$t('reports.routes.search')"
              class="w-full sm:w-80"
              data-testid="routes-search"
            />
            <p class="text-sm text-muted">{{ rows.length }} / {{ adherence.length }} {{ $t('reports.routes.routesCount').toLowerCase() }}</p>
          </div>

          <p v-if="!rows.length" class="text-sm text-muted">{{ $t('reports.routes.noMatch') }}</p>
          <table v-else class="report-table w-full text-sm">
            <thead>
              <tr class="border-b border-default text-left text-muted">
                <th v-for="col in ([['route', 'explore.col.route'], ['onTimePct', 'reports.col.onTimePct'], ['meanAdherence', 'reports.col.meanAdherence'], ['sampleCount', 'reports.col.sampleCount']] as const)" :key="col[0]" class="py-2" :class="col[0] === 'route' ? '' : col[0] === 'onTimePct' ? 'w-2/5' : 'text-right'">
                  <button type="button" class="inline-flex items-center gap-1 hover:text-default" @click="setSort(col[0])">
                    {{ $t(col[1]) }}<UIcon :name="sortIcon(col[0])" class="size-3.5" :class="sortKey === col[0] ? 'text-primary' : 'opacity-40'" />
                  </button>
                </th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="r in rows"
                :key="r.routeId"
                class="cursor-pointer border-b border-default transition-colors hover:bg-elevated/40"
                @click="navigateTo(routeLink(r))"
              >
                <td class="py-2.5">
                  <NuxtLink :to="routeLink(r)" class="flex items-center gap-3" @click.stop>
                    <UBadge
                      size="lg"
                      :color="badgeStyle(r) ? undefined : 'primary'"
                      :variant="badgeStyle(r) ? 'solid' : 'subtle'"
                      :style="badgeStyle(r)"
                      class="min-w-12 justify-center font-semibold"
                    >{{ routeName(r) }}</UBadge>
                    <span class="truncate text-muted">{{ routeById.get(r.routeId)?.routeLongName }}</span>
                  </NuxtLink>
                </td>
                <td class="py-2.5 pr-6">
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
                <td class="py-2.5 text-right tabular-nums" :class="Math.abs(r.meanAdherenceSec) > 180 ? 'font-semibold text-warning' : ''">
                  {{ formatAdherence(Math.round(r.meanAdherenceSec), $t) }}
                </td>
                <td class="py-2.5 text-right">
                  <div class="ml-auto flex w-28 items-center justify-end gap-2">
                    <div class="h-1.5 w-12 overflow-hidden rounded-full bg-elevated"><div class="h-full bg-primary/60" :style="{ width: `${(r.sampleCount / maxSamples) * 100}%` }" /></div>
                    <span class="w-10 tabular-nums text-muted">{{ r.sampleCount }}</span>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>
    </div>
  </AppPage>
</template>
