<script setup lang="ts">
import { useQuery } from '@pinia/colada'
import { allBlocksAdherenceQuery } from '~/composables/api/queries/avl'
import { routesQuery } from '~/composables/api/queries/gtfs'
import type { BlockAdherenceSummary } from '~/api'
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
  routeId: string | null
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
  routeId: null,
  startDate: queryString('startDate') ?? today(),
  endDate: queryString('endDate') ?? today(),
})
const submitted = ref<ReportFilters | null>(null)

// What data exists, so the filters can say so before a report is run.
const { stripProps, blocked, selectLatestIfEmpty, annotateRoutes } = useReportCoverage({ feedCode: selectedAvlFeedCode, startDate: toRef(filters, 'startDate'), endDate: toRef(filters, 'endDate'), routeId: toRef(filters, 'routeId') })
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
  data: routes,
  isLoading: routesLoading,
  error: routesError,
} = useQuery(() => ({
  ...routesQuery({ feedCode: selectedFeedCode.value! }),
  enabled: !!selectedFeedCode.value,
}))

const routeItems = computed(() =>
  [...(routes.value ?? [])]
    .sort((a, b) =>
      (a.routeShortName ?? a.routeId).localeCompare(b.routeShortName ?? b.routeId, undefined, {
        numeric: true,
      }),
    )
    .map((r) => ({
      label: `${r.routeShortName ?? r.routeId} — ${r.routeLongName ?? ''}`,
      value: r.routeId,
    })),
)

const canRun = computed(
  () => !!selectedAvlFeedCode.value && isValidAdherenceRange(filters.startDate, filters.endDate)
    && !blocked.value,
)

function runReport() {
  if (!canRun.value) return
  submitted.value = { ...filters }
  openFilterAccordion.value = undefined
}

// Runs on its own for the chosen (default: today) range once the AVL feed resolves.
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
  ...allBlocksAdherenceQuery({ feedCode: selectedAvlFeedCode.value!, routeId: submitted.value?.routeId ?? undefined, startDate: submitted.value?.startDate ?? '', endDate: submitted.value?.endDate ?? '' }),
  enabled: !!selectedAvlFeedCode.value && !!submitted.value,
}))

type ReportRow = BlockAdherenceSummary

const routeById = computed(() => new Map((routes.value ?? []).map((r) => [r.routeId, r])))
function routeName(routeId: string) {
  return routeById.value.get(routeId)?.routeShortName ?? routeId
}

type SortKey = 'block' | 'route' | 'tripCount' | 'sampleCount' | 'meanAdherence' | 'onTimePct'
type Tone = 'success' | 'warning' | 'error'
const sortKey = ref<SortKey>('onTimePct')
const sortAsc = ref(true) // worst first: that is what needs attention
const search = ref('')
const toneFilter = ref<Tone | null>(null)
const PAGE = 50
const shown = ref(PAGE)

function tone(pct: number): Tone {
  return pct >= 80 ? 'success' : pct >= 50 ? 'warning' : 'error'
}

function setSort(key: SortKey) {
  if (sortKey.value === key) sortAsc.value = !sortAsc.value
  else {
    sortKey.value = key
    sortAsc.value = key !== 'sampleCount' && key !== 'tripCount'
  }
}
function sortIcon(key: SortKey) {
  if (sortKey.value !== key) return 'i-lucide-chevrons-up-down'
  return sortAsc.value ? 'i-lucide-arrow-up' : 'i-lucide-arrow-down'
}
watch([search, toneFilter, sortKey, sortAsc, submitted], () => {
  shown.value = PAGE
})

const toneCounts = computed(() => {
  const c = { success: 0, warning: 0, error: 0 }
  for (const r of adherence.value ?? []) c[tone(r.onTimePct)]++
  return c
})

const filtered = computed<ReportRow[]>(() => {
  const q = search.value.trim().toLowerCase()
  const dir = sortAsc.value ? 1 : -1
  return (adherence.value ?? [])
    .filter((r) => (toneFilter.value ? tone(r.onTimePct) === toneFilter.value : true))
    .filter((r) => !q || `${r.blockId} ${r.routeIds.map(routeName).join(' ')}`.toLowerCase().includes(q))
    .sort((a, b) => {
      switch (sortKey.value) {
        case 'route':
          return routeName(a.routeIds[0] ?? '').localeCompare(routeName(b.routeIds[0] ?? ''), undefined, { numeric: true }) * dir
        case 'tripCount':
          return (a.tripCount - b.tripCount) * dir
        case 'sampleCount':
          return (a.sampleCount - b.sampleCount) * dir
        case 'meanAdherence':
          return (Math.abs(a.meanAdherenceSec) - Math.abs(b.meanAdherenceSec)) * dir
        case 'onTimePct':
          return (a.onTimePct - b.onTimePct) * dir
        default:
          return a.blockId.localeCompare(b.blockId, undefined, { numeric: true }) * dir
      }
    })
})
const rows = computed(() => filtered.value.slice(0, shown.value))

const totals = computed(() => {
  const all = adherence.value ?? []
  const n = all.reduce((acc, r) => acc + r.sampleCount, 0)
  return {
    blocks: all.length,
    samples: n,
    onTimePct: n ? all.reduce((acc, r) => acc + r.onTimePct * r.sampleCount, 0) / n : 0,
    meanSec: n ? all.reduce((acc, r) => acc + r.meanAdherenceSec * r.sampleCount, 0) / n : 0,
  }
})

function blockLink(r: ReportRow) {
  return {
    path: feedPath('/reports/adherence-block'),
    query: {
      blockId: r.blockId,
      startDate: submitted.value?.startDate,
      endDate: submitted.value?.endDate,
    },
  }
}

function badgeStyle(routeId: string) {
  const route = routeById.value.get(routeId)
  return route?.routeColor
    ? { background: `#${route.routeColor}`, color: `#${route.routeTextColor || 'ffffff'}` }
    : undefined
}

const toneChips = computed(() => [
  { key: 'error' as const, label: t('reports.trips.poor'), dot: 'bg-error' },
  { key: 'warning' as const, label: t('reports.trips.fair'), dot: 'bg-warning' },
  { key: 'success' as const, label: t('reports.trips.good'), dot: 'bg-success' },
])
</script>

<!-- i18n-keys: reports.col.sampleCount, reports.blocks.routes -->
<template>
  <AppPage
    :title="$t('reports.blocks.title')"
    :description="$t('reports.blocks.description')"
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
            <span v-if="routesLoading" class="text-sm text-dimmed">{{ $t('reports.filters.loadingRoutes') }}</span>
            <UIcon
              name="i-lucide-chevron-down"
              class="shrink-0 size-5 ms-auto group-data-[state=open]:rotate-180 transition-transform duration-200 ease-out motion-reduce:transition-none"
            />
          </template>
          <template #body>
            <UAlert
              v-if="routesError"
              color="error"
              variant="soft"
              icon="i-lucide-alert-triangle"
              :title="$t('reports.error.routes')"
              :description="routesError.message"
            />

            <div v-else class="grid gap-3 md:grid-cols-[minmax(16rem,1fr)_auto] md:items-end">
              <label class="grid min-w-0 gap-1 text-sm font-medium text-muted">
                {{ $t('reports.filters.routeOptional') }}
                <USelectMenu
                  v-model="filters.routeId"
                  class="w-full"
                  data-testid="report-route"
                  :items="annotateRoutes(routeItems)"
                  value-key="value"
                  searchable
                  clear
                  :placeholder="$t('reports.filters.allRoutes')"
                  icon="i-lucide-route"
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
        <div v-else-if="adherenceLoading && !adherence" class="flex flex-col gap-2 p-4">
          <USkeleton v-for="i in 8" :key="i" class="h-10 w-full" />
        </div>
        <p v-else-if="!adherence?.length" class="p-4 text-sm text-muted">
          {{ $t('reports.routes.empty') }}
        </p>
        <div v-else class="flex flex-col gap-5 p-4 sm:p-5">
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
              <dt class="text-xs text-muted">{{ $t('reports.route.blocks') }}</dt>
              <dd class="text-3xl font-semibold tabular-nums">{{ totals.blocks }}</dd>
            </div>
            <div class="rounded-lg border border-default bg-elevated/30 p-3">
              <dt class="text-xs text-muted">{{ $t('reports.route.passages') }}</dt>
              <dd class="text-3xl font-semibold tabular-nums">{{ totals.samples }}</dd>
            </div>
          </dl>

          <div class="flex flex-wrap items-center justify-between gap-3">
            <div class="flex flex-wrap items-center gap-2">
              <UInput
                v-model="search"
                icon="i-lucide-search"
                :placeholder="$t('reports.blocks.search')"
                class="w-full sm:w-72"
                data-testid="blocks-search"
              />
              <UButton
                v-for="chip in toneChips"
                :key="chip.key"
                size="sm"
                :variant="toneFilter === chip.key ? 'solid' : 'outline'"
                color="neutral"
                :data-testid="`tone-${chip.key}`"
                @click="toneFilter = toneFilter === chip.key ? null : chip.key"
              >
                <span class="size-2 rounded-full" :class="chip.dot" />
                {{ chip.label }} · {{ toneCounts[chip.key] }}
              </UButton>
            </div>
            <p class="text-sm text-muted">{{ filtered.length }} / {{ adherence.length }} {{ $t('reports.route.blocks').toLowerCase() }}</p>
          </div>

          <p v-if="!filtered.length" class="text-sm text-muted">{{ $t('reports.blocks.noMatch') }}</p>
          <template v-else>
            <table class="report-table w-full text-sm">
              <thead>
                <tr class="border-b border-default text-left text-muted">
                  <th
                    v-for="col in ([['block', 'reports.route.block'], ['route', 'reports.blocks.routes'], ['tripCount', 'reports.route.trips'], ['onTimePct', 'reports.col.onTimePct'], ['meanAdherence', 'reports.col.meanAdherence'], ['sampleCount', 'reports.col.sampleCount']] as const)"
                    :key="col[0]"
                    class="py-2"
                    :class="col[0] === 'onTimePct' ? 'w-1/3' : col[0] === 'tripCount' ? 'pr-6 text-right' : col[0] === 'meanAdherence' || col[0] === 'sampleCount' ? 'text-right' : ''"
                  >
                    <button type="button" class="inline-flex items-center gap-1 hover:text-default" @click="setSort(col[0])">
                      {{ $t(col[1]) }}<UIcon :name="sortIcon(col[0])" class="size-3.5" :class="sortKey === col[0] ? 'text-primary' : 'opacity-40'" />
                    </button>
                  </th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="r in rows"
                  :key="r.blockId"
                  class="cursor-pointer border-b border-default transition-colors hover:bg-elevated/40"
                  @click="navigateTo(blockLink(r))"
                >
                  <td class="py-2">
                    <NuxtLink :to="blockLink(r)" class="font-medium text-primary hover:underline" @click.stop>{{ r.blockId }}</NuxtLink>
                  </td>
                  <td class="py-2">
                    <div class="flex flex-wrap gap-1">
                      <UBadge
                        v-for="id in r.routeIds.slice(0, 4)"
                        :key="id"
                        :color="badgeStyle(id) ? undefined : 'primary'"
                        :variant="badgeStyle(id) ? 'solid' : 'subtle'"
                        :style="badgeStyle(id)"
                        class="min-w-10 justify-center font-semibold"
                      >{{ routeName(id) }}</UBadge>
                      <span v-if="r.routeIds.length > 4" class="text-xs text-muted">+{{ r.routeIds.length - 4 }}</span>
                    </div>
                  </td>
                  <td class="py-2 pr-6 text-right tabular-nums">{{ r.tripCount }}</td>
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
            <div v-if="filtered.length > rows.length" class="flex justify-center">
              <UButton variant="outline" color="neutral" data-testid="show-more" @click="shown += PAGE">
                {{ $t('reports.blocks.showMore', { n: filtered.length - rows.length }) }}
              </UButton>
            </div>
          </template>
        </div>
      </section>
    </div>
  </AppPage>
</template>
