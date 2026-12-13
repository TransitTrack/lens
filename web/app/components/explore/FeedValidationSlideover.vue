<script setup lang="ts">
import type { Severity, ValidationFinding, ValidationSummary } from '~/api'
import { findingLinks, type FindingLink, type FindingLinkKind } from '~/utils/findingLinks'
import { useFeeds } from '~/composables/useFeeds'

/**
 * The validation report of one revision: the rules that fired at the chosen level (from the
 * revision's summary, which the error/warning counts come from), each expandable into the
 * analyzer's per-entity findings for that rule. The page fetches the findings only once the panel
 * opens.
 */
const props = defineProps<{
  revisionId: string
  summary: ValidationSummary
  findings: ValidationFinding[] | undefined
  findingsLoading?: boolean
  findingsError?: boolean
  /** Route id -> short (or long) name, so route links read as riders know them. */
  routeLabels?: Map<string, string>
}>()

const open = defineModel<boolean>('open', { default: false })
const severity = defineModel<Severity>('severity', { default: 'ERROR' })

const { t } = useI18n()
const { feedPath } = useFeeds()
const PREVIEW = 10

const findingsByRule = computed(() => {
  const byRule = new Map<string, ValidationFinding[]>()
  for (const f of props.findings ?? []) {
    const list = byRule.get(f.ruleId)
    if (list) list.push(f)
    else byRule.set(f.ruleId, [f])
  }
  return byRule
})

const levels: Severity[] = ['ERROR', 'WARNING', 'INFO']

// i18n-keys: explore.feed.validation.level.*
const tabs = computed(() =>
  levels.map((level) => ({
    value: level,
    label: t(`explore.feed.validation.level.${level}`),
    badge: props.summary.notices.filter((n) => n.severity === level).length || undefined,
  })),
)

const notices = computed(() =>
  props.summary.notices
    .filter((n) => n.severity === severity.value)
    .sort((a, b) => b.count - a.count || a.rule.localeCompare(b.rule)),
)

const expanded = reactive<Record<string, boolean>>({})
const showAll = reactive<Record<string, boolean>>({})

function ruleTitle(rule: string): string | undefined {
  return findingsByRule.value.get(rule)?.[0]?.title
}

function ruleFindings(rule: string): ValidationFinding[] {
  const list = findingsByRule.value.get(rule) ?? []
  return showAll[rule] ? list : list.slice(0, PREVIEW)
}

function levelColor(level: Severity): 'error' | 'warning' | 'info' {
  return level === 'ERROR' ? 'error' : level === 'WARNING' ? 'warning' : 'info'
}

const linkPage: Record<FindingLinkKind, string> = { route: 'routes', stop: 'stops', trip: 'trips' }
const linkIcon: Record<FindingLinkKind, string> = {
  route: 'i-lucide-route',
  stop: 'i-lucide-map-pin',
  trip: 'i-lucide-git-branch',
}

function linkTo(link: FindingLink): string {
  return feedPath(`/explore/${linkPage[link.kind]}/${encodeURIComponent(link.id)}`)
}

// i18n-keys: explore.feed.validation.link.*
function linkLabel(link: FindingLink): string {
  const name = link.kind === 'route' ? (props.routeLabels?.get(link.id) ?? link.id) : link.id
  const key = link.role === 'example' ? 'exampleTrip' : link.kind
  return t(`explore.feed.validation.link.${key}`, { name })
}

function where(finding: ValidationFinding): string | null {
  if (!finding.file) return null
  return finding.line == null
    ? finding.file
    : t('findings.location', { file: finding.file, line: finding.line })
}
</script>

<template>
  <USlideover
    v-model:open="open"
    :title="t('explore.feed.validation.title')"
    :description="t('explore.feed.validation.description', { id: revisionId })"
    :ui="{ content: 'sm:max-w-2xl', body: 'p-0 sm:p-0' }"
  >
    <template #body>
      <div class="sticky top-0 z-1 border-b border-default bg-default px-4 py-2">
        <UTabs v-model="severity" :items="tabs" :content="false" size="sm" variant="link" />
      </div>

      <p v-if="!notices.length" class="p-4 text-sm text-muted">
        {{ t('explore.feed.validation.empty') }}
      </p>

      <ul class="divide-y divide-default" data-testid="feed-validation-rules">
        <li v-for="notice in notices" :key="notice.rule">
          <button
            type="button"
            class="flex w-full items-start gap-3 px-4 py-3 text-left hover:bg-elevated/50 focus:outline-none focus-visible:bg-elevated/50"
            :aria-expanded="!!expanded[notice.rule]"
            @click="expanded[notice.rule] = !expanded[notice.rule]"
          >
            <UIcon
              name="i-lucide-chevron-right"
              class="mt-0.5 size-4 shrink-0 text-dimmed transition-transform"
              :class="{ 'rotate-90': expanded[notice.rule] }"
            />
            <div class="min-w-0 flex-1 space-y-1">
              <div class="flex flex-wrap items-center gap-2">
                <code class="text-xs text-muted">{{ notice.rule }}</code>
                <span v-if="ruleTitle(notice.rule)" class="text-sm font-medium text-highlighted">
                  {{ ruleTitle(notice.rule) }}
                </span>
                <UBadge :color="levelColor(notice.severity)" variant="subtle" size="sm" class="ml-auto">
                  {{ t('explore.feed.validation.occurrences', { count: notice.count }, notice.count) }}
                </UBadge>
              </div>
              <p class="text-xs text-muted">
                <span class="text-dimmed">{{ t('explore.feed.validation.example') }}:</span>
                {{ notice.sample }}
              </p>
            </div>
          </button>

          <div v-if="expanded[notice.rule]" class="border-t border-default bg-elevated/30 pl-11">
            <div v-if="findingsLoading" class="space-y-2 p-3 pl-0">
              <USkeleton v-for="i in 3" :key="i" class="h-12 w-full" />
            </div>
            <p v-else-if="findingsError" class="p-3 pl-0 text-xs text-error">
              {{ t('explore.feed.validation.findingsFailed') }}
            </p>
            <p v-else-if="!findingsByRule.get(notice.rule)?.length" class="p-3 pl-0 text-xs text-muted">
              {{ t('explore.feed.validation.noFindings') }}
            </p>
            <template v-else>
              <ul class="divide-y divide-default">
                <li
                  v-for="(finding, index) in ruleFindings(notice.rule)"
                  :key="`${finding.entityId ?? ''}:${finding.line ?? index}`"
                  class="space-y-1.5 py-3 pr-4"
                >
                  <div class="flex flex-wrap items-center gap-1.5 text-xs">
                    <span class="font-medium text-default">{{ finding.entityType }}</span>
                    <code v-if="finding.entityId" class="break-all text-muted">{{ finding.entityId }}</code>
                    <span v-if="where(finding)" class="ml-auto tabular-nums text-dimmed">{{ where(finding) }}</span>
                  </div>
                  <p class="text-sm text-muted">{{ finding.message }}</p>
                  <dl
                    v-if="finding.observedValue || finding.expectedValue"
                    class="grid grid-cols-[auto_1fr] gap-x-3 gap-y-0.5 text-xs"
                  >
                    <template v-if="finding.observedValue">
                      <dt class="text-dimmed">{{ t('findings.observed') }}</dt>
                      <dd class="tabular-nums text-highlighted">{{ finding.observedValue }}</dd>
                    </template>
                    <template v-if="finding.expectedValue">
                      <dt class="text-dimmed">{{ t('findings.expected') }}</dt>
                      <dd class="tabular-nums text-highlighted">{{ finding.expectedValue }}</dd>
                    </template>
                  </dl>
                  <div v-if="findingLinks(finding).length" class="flex flex-wrap gap-1.5 pt-0.5">
                    <UButton
                      v-for="link in findingLinks(finding)"
                      :key="`${link.kind}:${link.id}`"
                      :to="linkTo(link)"
                      :icon="linkIcon[link.kind]"
                      :label="linkLabel(link)"
                      :color="link.role === 'entity' ? 'primary' : 'neutral'"
                      variant="soft"
                      size="xs"
                      class="max-w-full"
                      :ui="{ label: 'truncate' }"
                      @click="open = false"
                    />
                  </div>
                  <p v-if="index === 0 && finding.remediation" class="text-xs text-muted">
                    <span class="font-semibold text-default">{{ t('findings.whatToDo') }}:</span>
                    {{ finding.remediation }}
                  </p>
                </li>
              </ul>
              <div v-if="(findingsByRule.get(notice.rule)?.length ?? 0) > PREVIEW" class="py-2 pr-4">
                <UButton
                  color="neutral"
                  variant="ghost"
                  size="xs"
                  block
                  :label="
                    showAll[notice.rule]
                      ? t('findings.showLess')
                      : t('findings.showAll', { count: findingsByRule.get(notice.rule)?.length ?? 0 })
                  "
                  @click="showAll[notice.rule] = !showAll[notice.rule]"
                />
              </div>
            </template>
          </div>
        </li>
      </ul>
    </template>
  </USlideover>
</template>
