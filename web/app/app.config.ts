export default defineAppConfig({
  ui: {
    navigationMenu: {
      compoundVariants: [
        {
          orientation: 'vertical',
          collapsed: true,
          class: {
            link: 'flex-col my-2',
            // linkLabel: 'block text-[10px]/3 text-center',
          },
        },
      ],
    },
    // Every text-entry control one step above Nuxt UI's `md` default (40 px with 16 px text, instead
    // of 32 px with 14 px) and more rounded (`rounded-xl` instead of `rounded-md`), so fields are
    // comfortable to read and hit. Set per component here, not per usage; a field that truly needs
    // to be dense can still pass an explicit `size`.
    input: { slots: { base: 'rounded-lg' }, defaultVariants: { size: 'lg' } },
    inputDate: { slots: { base: 'rounded-lg' }, defaultVariants: { size: 'lg' } },
    inputTime: { slots: { base: 'rounded-lg' }, defaultVariants: { size: 'lg' } },
    inputNumber: { slots: { base: 'rounded-lg' }, defaultVariants: { size: 'lg' } },
    inputMenu: { slots: { base: 'rounded-lg', content: 'rounded-xl' }, defaultVariants: { size: 'lg' } },
    inputTags: { slots: { base: 'rounded-lg' }, defaultVariants: { size: 'xl' } },
    select: { slots: { base: 'rounded-lg', content: 'rounded-lg' }, defaultVariants: { size: 'lg' } },
    selectMenu: { slots: { base: 'rounded-lg' }, defaultVariants: { size: 'lg' } },
    textarea: { slots: { base: 'rounded-lg' }, defaultVariants: { size: 'lg' } },
    formField: { defaultVariants: { size: 'lg' } },
    colors: {
      primary: 'blue',
      neutral: 'zinc',
    },
    alert: {
      slots: {
        // `overflow-hidden` on a flex row with a wrapping multi-line
        // description collapses the alert to single-line height in
        // Chromium (the description renders but is clipped/invisible).
        root: 'overflow-visible',
      },
    },
  },
  /** Measurement system for speeds and distances shown in the UI. */
  units: 'metric' as 'metric' | 'imperial',
})
