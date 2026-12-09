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

function stubBackend(revisionStatus: () => string) {
  return stubFetch(({ url }) => {
    const { pathname } = new URL(url)
    if (pathname.endsWith('/feeds/feed-a/revisions')) return page([{ id: 1, feedCode: 'feed-a', status: revisionStatus() }])
    if (pathname.endsWith('/feeds/feed-a')) return json(feed)
    if (pathname.endsWith('/feeds')) return page([feed])
    return page([])
  })
}

function mountLayout(route: string) {
  useCookie('tt-demo-authenticated').value = 'true'
  return mountSuspended(
    { render: () => h(UApp, null, () => h(DefaultLayout, null, () => h('div', { class: 'page' }, 'page body'))) },
    { route },
  )
}

/** The rail's overview link: present once the feed's pages are browsable. */
const overviewLink = 'a[href="/feed-a"]'

describe('app shell', () => {
  it('renders page content inside the shell for the selected feed', async () => {
    stubBackend(() => 'ACTIVE')
    const wrapper = await mountLayout('/feed-a')
    await vi.waitFor(() => expect(wrapper.find('.page').text()).toBe('page body'))
    expect(wrapper.find(overviewLink).exists()).toBe(true)
    wrapper.unmount()
  })

  it('withholds page content while the selected feed is validating its first revision', async () => {
    let readinessRequests = 0
    stubBackend(() => (++readinessRequests === 1 ? 'VALIDATING' : 'ACTIVE'))

    const wrapper = await mountLayout('/feed-a/explore/routes')

    await vi.waitFor(() => {
      expect(wrapper.text()).toContain('Preparing Feed A')
    })

    expect(wrapper.find('.page').exists()).toBe(false)
    expect(wrapper.find(overviewLink).exists()).toBe(false)
    expect(wrapper.find('[aria-label="Switch feed"]').exists()).toBe(true)

    await vi.waitFor(
      () => {
        expect(readinessRequests).toBeGreaterThanOrEqual(2)
        expect(wrapper.find('.page').text()).toBe('page body')
        expect(wrapper.find(overviewLink).exists()).toBe(true)
      },
      { timeout: 15_000 },
    )
    wrapper.unmount()
  }, 20_000)
})
