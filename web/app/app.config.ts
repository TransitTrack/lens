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
    input: { slots: { base: 'rounded-xl' }, defaultVariants: { size: 'xl' } },
    inputDate: { slots: { base: 'rounded-xl' }, defaultVariants: { size: 'xl' } },
    inputTime: { slots: { base: 'rounded-xl' }, defaultVariants: { size: 'xl' } },
    inputNumber: { slots: { base: 'rounded-xl' }, defaultVariants: { size: 'xl' } },
    inputMenu: { slots: { base: 'rounded-xl', content: 'rounded-xl' }, defaultVariants: { size: 'xl' } },
    inputTags: { slots: { base: 'rounded-xl' }, defaultVariants: { size: 'xl' } },
    select: { slots: { base: 'rounded-xl', content: 'rounded-xl' }, defaultVariants: { size: 'xl' } },
    selectMenu: { slots: { base: 'rounded-xl' }, defaultVariants: { size: 'xl' } },
    textarea: { slots: { base: 'rounded-xl' }, defaultVariants: { size: 'xl' } },
    formField: { defaultVariants: { size: 'xl' } },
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
