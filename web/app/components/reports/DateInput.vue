<script setup lang="ts">
import type { DateValue } from '@internationalized/date'
import { toCalendarDate } from '~/utils/isoDate'

/** One date as a `YYYY-MM-DD` string, edited in a Nuxt UI `UInputDate` with a calendar popover. */
const value = defineModel<string>({ required: true })

const input = useTemplateRef('input')
const model = ref<DateValue | undefined>(toCalendarDate(value.value))

watch(value, (v) => {
  if (model.value?.toString() !== v) model.value = toCalendarDate(v)
})
watch(model, (v) => {
  if (v && v.toString() !== value.value) value.value = v.toString()
})
</script>

<template>
  <UInputDate ref="input" v-model="model" class="w-full sm:w-52">
    <template #trailing>
      <UPopover :reference="input?.inputsRef?.[0]?.$el">
        <UButton
          color="neutral"
          variant="link"
          size="sm"
          icon="i-lucide-calendar"
          :aria-label="$t('reports.filters.pickDates')"
          class="px-0"
          data-testid="date-picker"
        />
        <template #content>
          <UCalendar v-model="model" class="p-2" />
        </template>
      </UPopover>
    </template>
  </UInputDate>
</template>
