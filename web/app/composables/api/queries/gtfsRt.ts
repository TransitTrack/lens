import { defineQueryOptions } from '@pinia/colada'
import { ApiError, type Problem } from '~/api'
import type { GtfsRtFeedMessage, GtfsRtKind } from '~/utils/gtfsRt'

/** Path of a published GTFS-RT feed (outside /api/v1, proxied by the web host): `format` absent is protobuf. */
export function gtfsRtFeedUrl(feedCode: string, kind: GtfsRtKind, format?: 'text' | 'json'): string {
  const path = `/gtfs-rt/${encodeURIComponent(feedCode)}/${kind}`
  return format ? `${path}?format=${format}` : path
}

/**
 * GET /gtfs-rt/{feedCode}/{kind}?format=json — the feed message consumers get, as protobuf JSON, built fresh.
 * A refused feed (404 unknown, 503 revision guard) rejects with an ApiError carrying the backend's Problem.
 */
export const gtfsRtFeedQuery = defineQueryOptions((p: { feedCode: string, kind: GtfsRtKind }) => ({
  key: ['gtfs-rt', p.feedCode, p.kind] as const,
  query: async ({ signal }): Promise<GtfsRtFeedMessage> => {
    const response = await fetch(gtfsRtFeedUrl(p.feedCode, p.kind, 'json'), { signal, headers: { Accept: 'application/json' } })
    const body: unknown = await response.json().catch(() => undefined)
    if (!response.ok) {
      const problem = body && typeof body === 'object' && 'title' in body ? (body as Problem) : undefined
      throw new ApiError(response.status, problem)
    }
    return body as GtfsRtFeedMessage
  },
}))
