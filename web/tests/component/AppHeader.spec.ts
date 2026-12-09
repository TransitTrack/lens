import { afterEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { h } from 'vue'
import { UApp } from '#components'
import DefaultLayout from '../../app/layouts/default.vue'
import { json, page, stubFetch } from '../helpers/stubFetch'

const feed = { code: 'feed-a', name: 'Feed A', description: null, enabled: true, source: 'REMOTE' }

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('default layout header', () => {
  it('renders the primary nav groups and an expandable sidebar', async () => {
    useCookie('tt-demo-authenticated').value = 'true'
    useCookie('dashboard-sidebar-main').value = null
    stubFetch(({ url }) => {
      const { pathname } = new URL(url)
      if (pathname.endsWith('/feeds/feed-a/revisions')) return page([{ id: 1, feedCode: 'feed-a', status: 'ACTIVE' }])
      if (pathname.endsWith('/feeds/feed-a')) return json(feed)
      if (pathname.endsWith('/feeds')) return page([feed])
      return page([])
    })
    const wrapper = await mountSuspended(
      { render: () => h(UApp, null, () => h(DefaultLayout, null, () => h('div', 'page body'))) },
      { route: '/feed-a' },
    )
    await vi.waitFor(() => expect(wrapper.text()).toContain('page body'))
    // the overview link resolves against the selected feed
    expect(wrapper.find('a[href="/feed-a"]').exists()).toBe(true)
    // the rail starts collapsed and can be expanded
    await wrapper.find('button[aria-label="Expand sidebar"]').trigger('click')
    for (const group of ['Live service', 'Reports', 'GTFS', 'Changes']) {
      expect(wrapper.text()).toContain(group)
    }
    wrapper.unmount()
  })
})
