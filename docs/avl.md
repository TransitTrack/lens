# AVL Ingestion & Trip Matching

This subsystem (`eu.transittrack.avl`) ingests **AVL** (Automatic Vehicle
Location) data from provider real-time feeds, matches each vehicle report to the
derived schedule model of a GTFS feed, and exposes live vehicle state over a
Spring GraphQL read API.

Schema migrations: `app/src/main/resources/db/changelog/0002-avl.yaml`.

Supported feed formats (`avl.format`): `GTFS_RT` (GTFS-Realtime `VehiclePosition`),
`STPT` (the STPT Timișoara JSON feed) and `TRACCAR` (a Traccar server's REST API,
see [§4.1](#41-traccar-feeds)). Out of scope — see [§8](#8-assumptions--deferred).

Matched vehicles and their predictions are published as GTFS-Realtime feeds — see [docs/gtfs-rt.md](gtfs-rt.md).

---

## 1. Overview

```mermaid
flowchart LR
    A["provider feed (GTFS-RT)"] -->|poll| B[("avl_report<br/>PENDING")]
    B -->|match| C[("vehicle_match<br/>append")]
    B -->|match| D[("vehicle_state<br/>upsert")]
    C --> E(["GraphQL"])
    D --> E
```

Each `avl_feed` is matched against the **active `gtfs_revision`** of the GTFS feed
it shares a `code` with (`gtfsFeedCode`), and carries an **assignment mode** that
selects the matching strategy:

| Mode | Behaviour |
| --- | --- |
| `TRUST_DESCRIPTOR` | take the feed's `trip_id` descriptor as ground truth; only project the point onto that trip's pattern |
| `DESCRIPTOR_THEN_INFER` | use the descriptor when present and plausible, otherwise fall back to inference |
| `FULL_INFERENCE` | ignore descriptors; score every candidate trip active on the inferred service date and pick the best |

---

## 2. Configuration

Tuning lives under `transittrack.avl`, which is **disabled by default**
(`enabled: false`) — nothing schedules, no beans that touch feeds are created.
Feed *definitions* live in the shared `transittrack.feed.feeds[]` list: a feed
gets an `avl_feed` row when it carries a nested `avl` block (see §3). The
`avl_feed` shares the feed's `code`; its `gtfsFeedCode` link is that same code.

```yaml
transittrack:
  feed:
    prune-config-feeds: false          # delete CONFIG feeds (gtfs_feed + avl_feed) no longer in config
    feeds:                             # see §3
      - code: mbta
        name: "MBTA"
        url: "https://cdn.mbta.com/realtime/gtfs.zip"
        avl:
          url: "https://cdn.mbta.com/realtime/VehiclePositions.pb"
          name: "MBTA VehiclePositions"     # optional; default "<feed name> vehicle positions"
          format: GTFS_RT                    # default GTFS_RT
          poll-interval-sec: 15              # default 15
          assignment-mode: FULL_INFERENCE    # default FULL_INFERENCE
          enabled: true                      # default true
          prediction-algorithm: SCHEDULE_ADHERENCE
          prediction-mode: SINGLE
          headers:                           # optional per-feed request headers
            x-api-key: "…"
  http:                                # shared outbound HTTP client (see docs/gtfs.md §7)
    connect-timeout-ms: 10000
    read-timeout-ms: 60000
    max-size-bytes: 524288000
    user-agent: "transittrack/0.0.1"
  avl:
    enabled: false
    retention:
      report-hours: 24
      match-hours: 72
      stale-vehicle-hours: 12
      sweep-cron: "0 0 * * * *"         # hourly
    match:
      backtrack-tolerance-m: 30.0       # allowed backward jump along the pattern
      max-deviation-m: 60.0             # max point-to-polyline distance for a match
      unmatch-after-failures: 3         # clear the last assignment after N consecutive misses
      trip-end-advance-grace-sec: 120
      layover-distance-m: 50.0          # off-route allowance at layover stops (alone bounds a trip's first and last stops)
      candidate-lead-sec: 600           # how long before a trip's start it becomes a candidate
      candidate-time-slack-sec: 1800    # how long after a trip's end it stays a candidate
      max-first-stop-lateness-sec: 600  # drop a trip once a vehicle still at its first stop is this late
      claim-max-age-sec: 300            # another vehicle's trip claim counts only if its last report is this recent
      takeover-margin-sec: 300          # take a held trip only if |adherence| + this <= the holder's
      max-early-sec: 1200               # drop scheduled trips the vehicle would be more than this early for
      max-late-sec: 3600                # drop scheduled trips the vehicle would be more than this late for
      match-interval-ms: 5000           # AvlMatchProcessor fixed delay
      claim-batch-size: 500
      reassign-hysteresis: 0.15         # score margin protecting the incumbent trip
      # release-descriptor-route-after-failures: 5  # let inference leave descRouteId after N misses (unset = never)
      score-weights:                    # FULL_INFERENCE MatchScorer weights (sum ~1.0)
        deviation: 0.4
        heading: 0.2
        schedule: 0.2
        continuity: 0.2
    traccar:
      device-refresh: 10m               # TRACCAR feeds: reuse /api/devices names this long (§4.1)
```

---

## 3. `avl_feed` table + `AvlFeedConfigSynchronizer`

Mirrors `gtfs_feed`. `AvlFeedConfigSynchronizer` is an `ApplicationRunner`
(registered only when `transittrack.avl.enabled = true`) that reconciles the
`transittrack.feed.feeds[]` entries carrying an `avl` block into the `avl_feed`
table at startup, with `source = CONFIG`. The row's `code` and `gtfsFeedCode`
are both the feed's own `code`:

| Situation | Effect |
| --- | --- |
| `code` not in DB | insert |
| existing `CONFIG` feed | update `name`, `url`, `format`, `pollIntervalSec`, `assignmentMode`, `predictionAlgorithm`, `predictionMode`, `enabled`, `headers` |
| existing `API` feed, same `code` | **startup fails** — ambiguous ownership |
| `CONFIG` feed in DB, absent from config (or its `avl` block removed) | left untouched unless `transittrack.feed.prune-config-feeds: true` |

There is currently no GraphQL mutation surface for `avl_feed` (deferred).

---

## 4. Ingest pipeline

`AvlPoller` (only when enabled) owns one `scheduleWithFixedDelay` task per
enabled `avl_feed`, plus a 60s reconciler that diffs the DB against the running
tasks — starting new/enabled feeds, cancelling disabled/removed ones, and
rescheduling a feed whose `pollIntervalSec` changed. Each task body re-reads its
feed row so config edits propagate without a restart.

Each tick calls `AvlIngestService.pollOnce(feed)`:

1. **Fetch** — `AvlFeedSource` (`HttpAvlFeedSource`, okhttp) GETs `feed.url` with
   the feed's configured headers, enforcing the shared `transittrack.http.*`
   timeouts and `max-size-bytes`; non-2xx or oversize throws `AvlFetchException` and is
   recorded in `last_poll_status`.
2. **Decode** — the `AvlFeedDecoder` registered for `feed.format`
   (`GtfsRealtimeVehiclePositionDecoder` for `GTFS_RT`, `StptVehiclePositionDecoder`
   for `STPT`, `TraccarVehiclePositionDecoder` for `TRACCAR`) parses the payload into
   normalized `AvlReport` values.
3. **Dedup** — reports whose `(vehicleId, ts)` already equals the latest stored
   row for that vehicle are dropped.
4. **Append** — survivors are batch-inserted as `avl_report` rows with
   `match_status = PENDING` (via `AvlWriter`, each method its own `REQUIRES_NEW`
   Exposed transaction). `last_poll_at` / `last_poll_status` /
   `last_poll_report_count` are updated on the feed.

No matching happens here.

### 4.1 Traccar feeds

For an operator whose GPS trackers report into [Traccar](https://www.traccar.org)
and who has no GTFS-RT feed. `avl.url` is the Traccar positions endpoint, which
returns the latest position of every device the credentials can see. Each feed
authenticates with its own Traccar user (`username` / `password` under
`transittrack.feed.feeds[].avl`):

```yaml
transittrack:
  feed:
    feeds:
      - code: op1
        # … GTFS feed settings …
        avl:
          format: TRACCAR
          url: https://traccar.example.com/api/positions   # no trailing slash
          assignment-mode: full_inference     # Traccar carries no trip/route descriptors
          username: operator1
          password: ${TRACCAR_OP1_PASSWORD}   # from the environment, not the file
```

`username` / `password` work for any `avl.format`: `AvlFeedConfigSynchronizer`
stores them as an `Authorization: Basic …` header in `avl_feed.headers` (sent
on every request for the feed — here both `/api/positions` and `/api/devices`).
Set both or neither, and not together with an `Authorization` entry in
`headers`; either mistake fails startup. A token works too, through `headers`
(`Authorization: "Bearer <token>"`) instead of `username` / `password`.

`TraccarVehiclePositionDecoder` maps each position:

| Traccar | `AvlReport` |
| --- | --- |
| `deviceId` | `vehicleId` |
| device `name` | `vehicleLabel` (`null` if unknown) |
| `fixTime` | `ts` |
| `latitude` / `longitude` | `lat` / `lon` |
| `course` | `bearing` |
| `speed` (knots) | `speedMps` |

Positions with `valid = false` or `outdated = true` are dropped, as is a position
whose `fixTime` doesn't parse (with a warning; offsets `+00:00`, `+0000` and `Z`
are accepted). Traccar returns the last known position of *every* device, so
positions older than `transittrack.avl.ingest.max-report-age-hours` (parked
vehicles, offline trackers) are dropped quietly in the decoder rather than
warned about and counted as stale on every poll.

Device names come from `TraccarDeviceDirectory`, which loads `…/api/devices`
(resolved next to `avl.url`, same headers) per feed and reuses the result for
`transittrack.avl.traccar.device-refresh` (default `10m`) — the device list
changes far less often than positions are polled. A failed load keeps the
previous names (or none) until the next interval and never fails the poll.

---

## 5. Match pipeline

`AvlMatchProcessor` (only when enabled) runs on the
`transittrack.avl.match.match-interval-ms` fixed delay; `processBatch()` is
public so tests drive it directly. Per batch:

1. **Claim** up to `claim-batch-size` `PENDING` rows and group by feed.
2. Per feed, open an `AvlMatchContext` — the GTFS feed's **active
   `gtfs_revision`**, `zone`, and cached schedule reads (trips, schedule times,
   service dates, block trips) plus a per-pattern polyline cache. If the GTFS
   feed has no active revision the rows are left `PENDING`.
3. Dispatch each report (oldest-first, so the sequential constraint sees a
   vehicle's history in order) to the `VehicleMatcher` for `feed.assignmentMode`:
   - **`SpatialMatcher`** projects the point onto the trip-pattern polyline,
     enforcing no-backward-jump (`backtrack-tolerance-m`) and block advance, and
     rejecting projections beyond `max-deviation-m`.
   - **`TemporalMatcher`** computes schedule adherence from the stop-path
     cumulative distances and the report's service-seconds.
   - **`MatchScorer`** (FULL_INFERENCE) combines deviation, heading, schedule and
     continuity (1.0 same trip, 0.5 next block trip, 0.3 another trip on the
     same route and direction) into a single score; `reassign-hysteresis`
     protects the incumbent trip against churn. A report naming its route
     (`descRouteId`) only competes among that route's trips, and fails rather
     than land on another route, unless
     `release-descriptor-route-after-failures` is set and reached.

     Inference also drops a scheduled trip the vehicle would be more than
     `max-early-sec` early or `max-late-sec` late for, and keeps each scheduled
     trip on one vehicle: a trip another vehicle holds (its state still carries
     the trip, even if `stale`, and its last report is within
     `claim-max-age-sec`) is offered only to a vehicle closer to schedule by at
     least `takeover-margin-sec`, which then takes it over. Claims are seeded
     from `vehicle_state` and updated after every report in the batch.
     A trip another vehicle has already served to its end stays closed the same
     way after that vehicle has moved on: a vehicle on no trip or another trip is
     put on it only if it is closer to schedule than the one that served it, by
     `takeover-margin-sec`. "Served to its end" means a recorded pass
     (`avl_stop_crossing`) of the trip's last or next-to-last stop, so it needs
     the prediction pipeline running; a trip its vehicle left earlier (a
     breakdown, a swap) stays open.
     Frequency-based and unscheduled trips are exempt from all of these, and
     `TRUST_DESCRIPTOR` feeds keep no claims.
   - **Route-only descriptors** (no trip id, no start time) leave every trip of
     the route and direction in play; `TRUST_DESCRIPTOR` then prefers the
     vehicle's previous trip, its block's next trip, then the trip nearest its
     schedule.
4. **Persist** — success writes an appended `vehicle_match` row and upserts
   `vehicle_state` (`matched = true`, trip / pattern / block / distance-along /
   adherence, `consecutive_failures = 0`); the `avl_report` becomes `MATCHED`.
5. **Failure** — the last assignment is kept but marked `stale`,
   `consecutive_failures` is incremented, and the trip/pattern/block fields are
   cleared once `consecutive_failures` reaches `match.unmatch-after-failures`
   (default 3); the `avl_report` becomes `UNMATCHED`.
   Exception: on an inferring feed, a scheduled trip another vehicle now holds
   (see step 3) is dropped at once, unless the report's own descriptor names
   that trip.

---

## 6. Retention

`AvlRetentionScheduler` runs on `retention.sweep-cron` (hourly):

| Table | Pruned when | Note |
| --- | --- | --- |
| `avl_report` | `created_at` older than `retention.report-hours` | cascades `vehicle_match` via `ON DELETE CASCADE` |
| `vehicle_match` | `created_at` older than `retention.match-hours` | orphan-by-age matches whose report is still retained |
| `vehicle_state` | `updated_at` older than `retention.stale-vehicle-hours` | |

---

## 7. GraphQL read API

```
avlFeeds: [AvlFeed!]!
vehicles(feedCode: String!, matchedOnly: Boolean = false): [Vehicle!]!
vehicle(feedCode: String!, vehicleId: String!): Vehicle
avlReports(feedCode: String!, vehicleId: String!, since: String, limit: Int = 200): [AvlReport!]!
```

`Vehicle` carries the flattened `vehicle_state` (`matched`, `stale`,
`scheduleAdherenceSec`, `position`, …) and resolves nested `trip` / `block` /
`pattern` / `currentStop` against the match's `revision_id` (i.e. the GTFS
revision the match was made under, not necessarily the feed's current active
one). A stale vehicle keeps its last-known `trip` until the assignment is
cleared.

```graphql
{
  vehicle(feedCode: "mbta-vp", vehicleId: "bus-1") {
    matched stale scheduleAdherenceSec
    position { lat lon }
    trip { tripId }
    pattern { patternKey }
  }
}
```

---

## 8. Assumptions & deferred

- **Service-day timezone** is `ZoneId.systemDefault()` — there is no per-feed
  timezone column yet. The service date of a descriptor-less report is the local
  date of its timestamp in that zone.
- Route + direction + start-time descriptor fallback (for feeds that give a
  partial descriptor without a `trip_id`) is deferred.
- Deferred entirely: GTFS-RT `TripUpdate` and `Alert` ingestion, `avl_feed` GraphQL
  mutations, push / streaming transports, multi-carriage occupancy, and
  travel-time learning.

See also: [docs/gtfs.md](gtfs.md), [docs/schedule.md](schedule.md).
