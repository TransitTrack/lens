<script setup lang="ts">
import type { DateValue } from '@internationalized/date'
import { toCalendarDate } from '~/utils/isoDate'

/**
 * A date range as `YYYY-MM-DD` strings, edited in a Nuxt UI `UInputDate` with a calendar popover.
 * Both ends are only written back once the range is complete, so a half-typed or half-picked
 * range never reaches the report filters.
 */
const start = defineModel<string>('start', { required: true })
const end = defineModel<string>('end', { required: true })

interface Range {
  start: DateValue | undefined
  end: DateValue | undefined
}

const input = useTemplateRef('input')
const model = ref<Range | undefined>(rangeOf(start.value, end.value))

function rangeOf(s: string, e: string): Range | undefined {
  const a = toCalendarDate(s)
  const b = toCalendarDate(e)
  return a && b ? { start: a, end: b } : undefined
}

watch([start, end], ([s, e]) => {
  const next = rangeOf(s, e)
  if (next && (model.value?.start?.toString() !== s || model.value?.end?.toString() !== e)) model.value = next
})

watch(model, (value) => {
  if (!value?.start || !value.end) return
  const s = value.start.toString()
  const e = value.end.toString()
  if (s !== start.value) start.value = s
  if (e !== end.value) end.value = e
})
</script>

<template>
  <UInputDate ref="input" v-model="model" range class="w-full sm:w-96">
    <template #trailing>
      <UPopover :reference="input?.inputsRef?.[0]?.$el">
        <UButton
          color="neutral"
          variant="link"
          size="sm"
          icon="i-lucide-calendar"
          :aria-label="$t('reports.filters.pickDates')"
          class="px-0"
          data-testid="date-range-picker"
        />
        <template #content>
          <UCalendar v-model="model" range :number-of-months="2" class="p-2" />
        </template>
      </UPopover>
    </template>
  </UInputDate>
</template>
