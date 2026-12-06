<script setup lang="ts">
import { useQuery } from '@pinia/colada'
import type { NavigationMenuItem } from '@nuxt/ui'
import UserMenu from '~/components/shell/UserMenu.vue'
import FeedSwitcher from '~/components/shell/FeedSwitcher.vue'
import NotificationsSlideover from '~/components/shell/NotificationsSlideover.vue'
import NotificationsButton from '~/components/shell/NotificationsButton.vue'
import { provideFeedContext, type FeedContext } from '~/composables/feedContext'
import { feedsQuery, feedQuery, revisionsQuery } from '~/composables/api/queries/gtfs'
import { avlFeedsQuery } from '~/composables/api/queries/avl'
import { activeRevision, annotateFeeds } from '~/utils/joins/feeds'
import { ApiError, type Revision } from '~/api'
import { useFeedAlerts } from '~/composables/useFeedAlerts'
import { isInProgressRevisionStatus } from '~/utils/feedStatus'
import { docSearchItems, type DocSearchSection } from '~/utils/docs'


const { t } = useI18n()
const route = useRoute()

const { data: gtfsFeeds } = useQuery(() => ({ ...feedsQuery, autoRefetch: 120_000 }))
const { data: avlFeedList, error: avlFeedsError } = useQuery(() => ({
  ...avlFeedsQuery,
  autoRefetch: 60_000,
}))

const feeds = computed(() => annotateFeeds(gtfsFeeds.value ?? [], avlFeedList.value ?? []))
const avlFeeds = computed(() => avlFeedList.value ?? [])
const selectedFeedCode = computed(() => {
  const p = route.params.feedCode
  return typeof p === 'string' && p ? p : null
})
const selectedFeed = computed(
  () => feeds.value.find((f) => f.code === selectedFeedCode.value) ?? null,
)
const selectedAvlFeedCode = computed(() => selectedFeed.value?.avlFeedCode ?? null)
/** true once feeds have loaded and the URL feed is not among them */
const feedIsUnknown = computed(
  () =>
    !!selectedFeedCode.value &&
    feeds.value.length > 0 &&
    !feeds.value.some((f) => f.code === selectedFeedCode.value),
)
function feedPath(sub = ''): string {
  return `/${selectedFeedCode.value ?? ''}${sub}`
}

const ctx: FeedContext = {
  feeds,
  selectedFeedCode,
  selectedFeed,
  selectedAvlFeedCode,
  feedIsUnknown,
  feedPath,
  avlFeeds,
  avlFeedsError,
}
provideFeedContext(ctx)
useFeedAlerts(avlFeeds, avlFeedsError)

// Readiness gates the UI until the selected feed has an active revision, so it polls (feed + every revision)
// only until then. Once settled the gate stays open for that feed code (latched): pages read the same cache
// entries, so a later failed page read must not block the app; switching feeds resets the latch.
// `enabled` stays constant: Pinia Colada keeps one set of options per entry (the last consumer to apply its
// options wins), and a disabled entry is skipped by invalidations, so polling stops through `autoRefetch` only.
const settledFeedCode = ref<string | null>(null)
watch(selectedFeedCode, () => {
  settledFeedCode.value = null
})
const readinessSettled = computed(
  () => !!selectedFeedCode.value && settledFeedCode.value === selectedFeedCode.value,
)
const {
  data: readinessFeedData,
  error: feedError,
  isLoading: feedLoading,
  isPlaceholderData: feedIsPlaceholder,
} = useQuery(() => ({
  ...feedQuery({ code: selectedFeedCode.value ?? '' }),
  enabled: !!selectedFeedCode.value,
  autoRefetch: readinessSettled.value ? false : 10_000,
}))
const {
  data: revisions,
  error: revisionsError,
  isLoading: revisionsLoading,
  isPlaceholderData: revisionsIsPlaceholder,
} = useQuery(() => ({
  ...revisionsQuery({ feedCode: selectedFeedCode.value ?? '' }),
  enabled: !!selectedFeedCode.value,
  // Decided from the response itself when the next tick is scheduled: the tick queued by the response that
  // settles readiness would otherwise still fire (a later `false` does not clear an already scheduled tick).
  autoRefetch: readinessSettled.value
    ? false
    : (state: { data?: Revision[] }) => (activeRevision(state.data ?? []) ? false : 10_000),
}))
// An unknown feed answers 404 on its revisions too (read in parallel with the feed): that is "unknown", not
// "preparing" — the feed read resolves to null and the unknown-feed redirect takes over.
const error = computed(() => {
  const revisionsFailure =
    revisionsError.value instanceof ApiError && revisionsError.value.status === 404
      ? null
      : revisionsError.value
  return feedError.value ?? revisionsFailure
})
const loading = computed(() => feedLoading.value || revisionsLoading.value)
// Placeholder data (the previous feed's) must never count as the selected feed's readiness.
const readinessFeed = computed(() => {
  const feed = readinessFeedData.value
  if (!feed || feedIsPlaceholder.value || !revisions.value || revisionsIsPlaceholder.value) {
    return null
  }
  return feed.code === selectedFeedCode.value ? feed : null
})
const readinessActive = computed(() =>
  readinessFeed.value ? activeRevision(revisions.value ?? []) : null,
)
watchEffect(() => {
  if (error.value == null && readinessActive.value) settledFeedCode.value = selectedFeedCode.value
})

const feedIsPreparing = computed(
  () =>
    error.value != null ||
    (!readinessActive.value &&
      !!readinessFeed.value &&
      (revisions.value ?? []).some((revision) => isInProgressRevisionStatus(revision.status))),
)
const feedIsLoading = computed(
  () => !!selectedFeedCode.value && loading.value && !readinessFeed.value,
)
const feedIsBlocked = computed(
  () => !readinessSettled.value && (feedIsLoading.value || feedIsPreparing.value),
)
const preparingFeedName = computed(
  () => readinessFeed.value?.name ?? selectedFeed.value?.name ?? t('nav.feedFallback'),
)

// If the URL points at a feed that doesn't exist, fall back to the first one.
watch(feedIsUnknown, (unknown) => {
  if (unknown && feeds.value[0]) {
    navigateTo(`/${feeds.value[0].code}`, { replace: true })
  }
})

const searchOpen = ref(false)

/** current route is `to` or a page nested under it (e.g. a detail page) */
function underPath(to: string): boolean {
  return route.path === to || route.path.startsWith(`${to}/`)
}

interface NavLeaf {
  labelKey: string
  icon: string
  path: string
}

// i18n-keys: nav.*
const REALTIME: NavLeaf[] = [
  {
    labelKey: 'nav.vehicles',
    icon: 'i-lucide-bus',
    path: '/vehicles',
  },
  {
    labelKey: 'nav.headway',
    icon: 'i-lucide-clock',
    path: '/headway',
  },
]

const REPORTS: NavLeaf[] = [
  {
    labelKey: 'nav.avlHistory',
    icon: 'i-lucide-clipboard-list',
    path: '/reports/avl',
  },
  {
    labelKey: 'nav.routeAdherenceSummary',
    icon: 'i-lucide-list-tree',
    path: '/reports/adherence-routes',
  },
  {
    labelKey: 'nav.adherenceByRoute',
    icon: 'i-lucide-route',
    path: '/reports/adherence-route',
  },
  {
    labelKey: 'nav.adherenceByTrip',
    icon: 'i-lucide-git-branch',
    path: '/reports/adherence-trip',
  },
  {
    labelKey: 'nav.tripAdherenceSummary',
    icon: 'i-lucide-table',
    path: '/reports/adherence-trips',
  },
  {
    labelKey: 'nav.blockAdherenceSummary',
    icon: 'i-lucide-layers',
    path: '/reports/adherence-blocks',
  },
  {
    labelKey: 'nav.adherenceByBlock',
    icon: 'i-lucide-layers-2',
    path: '/reports/adherence-block',
  },
  {
    labelKey: 'nav.adherenceByStop',
    icon: 'i-lucide-map-pin',
    path: '/reports/adherence-stop',
  },
]

const SCHEDULE: NavLeaf[] = [
  {
    labelKey: 'nav.feed',
    icon: 'i-lucide-file-text',
    path: '/explore/feed',
  },
  {
    labelKey: 'nav.routes',
    icon: 'i-lucide-route',
    path: '/explore/routes',
  },
  {
    labelKey: 'nav.stops',
    icon: 'i-lucide-map-pin',
    path: '/explore/stops',
  },
  {
    labelKey: 'nav.trips',
    icon: 'i-lucide-git-branch',
    path: '/explore/trips',
  },
  {
    labelKey: 'nav.blocks',
    icon: 'i-lucide-layers',
    path: '/explore/blocks',
  },
  {
    labelKey: 'nav.calendar',
    icon: 'i-lucide-calendar-days',
    path: '/explore/calendar',
  },
]

const WORK: NavLeaf[] = [
  { labelKey: 'nav.drafts', icon: 'i-lucide-file-pen-line', path: '/drafts' },
  { labelKey: 'nav.compareRevisions', icon: 'i-lucide-git-compare', path: '/compare' },
  { labelKey: 'nav.optimization', icon: 'i-lucide-sparkles', path: '/optimize' },
]

const DOCS: NavLeaf[] = [{ labelKey: 'nav.docs', icon: 'i-lucide-book-open', path: '/docs' }]

function toItems(leaves: NavLeaf[]): NavigationMenuItem[] {
  // A leaf nested under a sibling's path (/docs/live-config under /docs) takes
  // the highlight from that sibling.
  const isActive = (l: NavLeaf) =>
    underPath(feedPath(l.path)) &&
    !leaves.some((o) => o.path.startsWith(`${l.path}/`) && underPath(feedPath(o.path)))
  return leaves.map((l) => ({
    label: t(l.labelKey),
    icon: l.icon,
    to: feedPath(l.path),
    active: isActive(l),
    slot: 'leaf',
  }))
}

const primaryNav = computed<NavigationMenuItem[]>(() => [
  {
    label: t('nav.overview'),
    icon: 'i-lucide-home',
    to: feedPath(),
    active: route.path === feedPath(),
    slot: 'item',
  },
  {
    label: t('nav.liveService'),
    icon: 'i-lucide-radio',
    defaultOpen: REALTIME.some((l) => underPath(feedPath(l.path))),
    active: REALTIME.some((l) => underPath(feedPath(l.path))),
    children: toItems(REALTIME),
    slot: 'group',
  },
  {
    label: t('nav.gtfs'),
    icon: 'i-lucide-playing-cards-fan',
    defaultOpen: SCHEDULE.some((l) => underPath(feedPath(l.path))),
    active: SCHEDULE.some((l) => underPath(feedPath(l.path))),
    children: toItems(SCHEDULE),
    slot: 'group',
  },
  {
    label: t('nav.changes'),
    icon: 'i-lucide-file-pen-line',
    defaultOpen: WORK.some((l) => underPath(feedPath(l.path))),
    active: WORK.some((l) => underPath(feedPath(l.path))),
    children: toItems(WORK),
    slot: 'group',
  },
  {
    label: t('nav.reports'),
    icon: 'i-lucide-chart-no-axes-combined',
    defaultOpen: REPORTS.some((l) => underPath(feedPath(l.path))),
    active: REPORTS.some((l) => underPath(feedPath(l.path))),
    children: toItems(REPORTS),
    slot: 'group',
  },
])

const navigationItems = computed(() => (feedIsBlocked.value ? [] : primaryNav.value))

// Docs sit apart from the feed's pages, pinned to the bottom of the sidebar.
// The REST API reference (Scalar, /openapi) is feed-independent and has no app shell, so it
// opens in its own tab.
const docsNav = computed<NavigationMenuItem[]>(() =>
  feedIsBlocked.value
    ? []
    : [
        ...toItems(DOCS).map((item) => ({ ...item, slot: undefined })),
        { label: t('nav.apiReference'), icon: 'i-lucide-braces', to: '/openapi', target: '_blank' },
      ],
)

// Docs sections join ⌘K search. The index lives in the content collection's
// WASM SQLite, so it's only loaded the first time the palette opens.
const docSections = ref<DocSearchSection[]>([])
watch(searchOpen, async (open) => {
  if (!open || docSections.value.length) return
  try {
    docSections.value = await queryCollectionSearchSections('docs')
  } catch {
    // search still works for pages and feeds
  }
})
// `content` is searched for docs items only (others don't have the field)
const searchFuse = { fuseOptions: { keys: ['content'] } }

const groups = computed(() => [
  {
    id: 'links',
    label: t('nav.goTo'),
    items: feedIsBlocked.value
      ? []
      : [...primaryNav.value.flatMap((i) => i.children ?? [i]), ...docsNav.value],
  },
  {
    id: 'feeds',
    label: t('feedSwitcher.switchFeed'),
    items: feeds.value.map((f) => ({
      id: `feed-${f.code}`,
      label: f.name,
      suffix: f.code,
      icon: 'i-lucide-rss',
      to: `/${f.code}`,
    })),
  },
  {
    id: 'docs',
    label: t('nav.docs'),
    items: feedIsBlocked.value ? [] : docSearchItems(docSections.value, feedPath('/docs')),
    // only once something is typed — otherwise every docs section lists on open
    postFilter: (term: string, items: unknown[]) => (term ? items : []),
  },
])
</script>

<template>
  <UDashboardGroup>
    <UDashboardSidebar
      collapsed
      :ui="{
        header: 'h-auto! min-h-(--ui-header-height) shrink-0 flex items-center px-1.5 py-1.5',
      }"
    >
      <template #header>
        <NuxtLink
          :to="feedPath()"
          class="flex min-w-0 items-center gap-2.5 rounded-md px-1 py-1 transition-colors hover:bg-elevated mx-auto"
          :aria-label="$t('nav.overviewAria')"
        >
          <span
            class="flex size-8 shrink-0 items-center justify-center rounded-lg border border-primary/30 bg-primary/10 text-primary"
          >
            <UIcon name="i-lucide-route" class="size-4" />
          </span>
        </NuxtLink>
      </template>
      <template #default="{ collapsed }">
        <UNavigationMenu
          :items="navigationItems"
          orientation="vertical"
          :collapsed="collapsed"
          :tooltip="collapsed"
          :popover="collapsed"
          :highlight="true"
          :ui="{ link: 'py-2 font-medium' }"
        >
          <template #leaf="{ item: leafItem, active }">
            <UIcon
              v-if="(leafItem as NavigationMenuItem).icon"
              :name="(leafItem as NavigationMenuItem).icon as string"
              class="size-4 shrink-0"
              :class="active ? 'text-primary' : 'text-muted'"
            />
            <span
              class="min-w-0 flex-1 truncate text-sm"
              :class="active ? 'font-semibold text-primary' : 'text-default'"
            >
              {{ (leafItem as NavigationMenuItem).label }}
            </span>
          </template>

          <template #group-content="groupSlot">
            <ul class="min-w-56 max-h-100 space-y-1 overflow-y-auto px-1 py-1.5">
              <li
                v-for="child in (groupSlot.item as NavigationMenuItem).children"
                :key="child.label"
              >
                <NuxtLink
                  :to="child.to"
                  class="flex items-center gap-2 rounded-md px-2.5 py-2 hover:bg-primary/15"
                  :class="{ 'bg-elevated/60': child.active }"
                  @click="(groupSlot as { close?: () => void }).close?.()"
                >
                  <UIcon
                    v-if="child.icon"
                    :name="child.icon"
                    class="size-4 shrink-0"
                    :class="child.active ? 'text-primary' : 'text-muted'"
                  />
                  <span
                    class="min-w-0 flex-1 truncate text-sm"
                    :class="child.active ? 'font-semibold text-primary' : 'text-highlighted'"
                  >
                    {{ child.label }}
                  </span>
                </NuxtLink>
              </li>
            </ul>
          </template>
        </UNavigationMenu>

        <UNavigationMenu
          :items="docsNav"
          orientation="vertical"
          :collapsed="collapsed"
          :tooltip="collapsed"
          :highlight="true"
          class="mt-auto"
          :ui="{ link: 'py-2 font-medium' }"
        />
      </template>
    </UDashboardSidebar>

    <UDashboardPanel :ui="{ body: 'p-0 gap-0 sm:p-0 sm:gap-0' }">
      <template #header>
        <UDashboardNavbar
          toggle
          class="h-14 px-3 sm:px-5"
          :ui="{
            root: 'shadow bg-surface/5 backdrop-blur-sm',
            center: 'hidden min-w-0 flex-1 items-center justify-center px-6 lg:flex',
            title: 'min-w-0',
          }"
        >
          <template #title>
            <div class="w-64" />
          </template>

          <UButton
            color="primary"
            variant="subtle"
            size="lg"
            class="w-full max-w-lg mx-auto justify-start gap-2.5 text-left font-normal text-muted"
            :aria-label="$t('nav.searchAria')"
            @click="searchOpen = true"
          >
            <UIcon name="i-lucide-search" class="size-4 shrink-0" />
            <span class="flex-1 truncate">{{ $t('nav.searchPlaceholder') }}</span>
            <span class="flex shrink-0 items-center gap-1 text-dimmed">
              <UKbd value="meta" />
              <UKbd value="K" />
            </span>
          </UButton>

          <template #right>
            <FeedSwitcher class="hidden w-56 xl:flex" />
            <NotificationsButton />
            <UserMenu collapsed />
          </template>
        </UDashboardNavbar>
      </template>

      <template #body>
        <UContainer v-if="feedIsBlocked" class="flex flex-1 items-center justify-center py-6">
          <section class="w-full max-w-md space-y-3" aria-live="polite">
            <div class="flex items-center gap-2 text-sm font-medium text-muted">
              <UIcon name="i-lucide-loader-circle" class="size-4 animate-spin" />
              {{ $t('nav.preparingFeed', { name: preparingFeedName }) }}
            </div>
            <UProgress color="primary" />
            <p class="text-sm text-dimmed">
              <template v-if="feedIsPreparing">
                {{ $t('nav.preparingDataset') }}
              </template>
              <template v-else>{{ $t('nav.loadingFeedStatus') }}</template>
            </p>
          </section>
        </UContainer>
        <slot v-else-if="selectedFeedCode" />
      </template>
    </UDashboardPanel>

    <UDashboardSearch v-model:open="searchOpen" :groups="groups" :fuse="searchFuse" />
    <NotificationsSlideover />
  </UDashboardGroup>
</template>
