# GTFS-Realtime export

TransitTrack publishes its matched vehicles and stop predictions as
GTFS-Realtime 2.0 feeds (`eu.transittrack.gtfsrt`), so rider apps such as
**Google Maps** and **Transit** can show live vehicles and predicted arrivals
for operators whose only real-time source is raw GPS (e.g. a Traccar fleet).

The feeds are built from `vehicle_state` (see [avl.md](avl.md)) and
`vehicle_prediction` (see [predictions.md](predictions.md)). Their `trip_id` /
`stop_id` values come from the feed's active GTFS revision, so they match the
static GTFS the consumer already has, as long as that is the same zip
TransitTrack imports.

---

## 1. Endpoints

`{feedCode}` is the `avl_feed.code` (in practice the same code as the GTFS feed).

| Method + path | Body |
| --- | --- |
| `GET /gtfs-rt/{feedCode}/trip-updates` | `FeedMessage` with `TripUpdate` entities |
| `GET /gtfs-rt/{feedCode}/vehicle-positions` | `FeedMessage` with `VehiclePosition` entities |

- Response: `Content-Type: application/x-protobuf`, the serialized `FeedMessage`.
- `?format=` picks another rendering of the same message, built fresh (bypassing the cache):
  - `text` (or the older `?debug=true`): protobuf text format, `Content-Type: text/plain`, for humans.
  - `json`: the canonical protobuf JSON mapping (`JsonFormat`: camelCase field names, 64-bit
    integers as strings), `Content-Type: application/json`. The web app's
    **Live service → GTFS-RT feeds** page reads this.
  - `pb` is the default protobuf; any other value is a `400` problem.
- The web app proxies `/gtfs-rt/` to the backend (Nuxt dev proxy and nginx), so the feed URLs also
  work on the web host.
- The endpoints are plain controllers outside the `/api/v1` OpenAPI contract
  and are unauthenticated, like the rest of the API.
- They exist only on the `API` role, and only when both
  `transittrack.avl.enabled=true` and `transittrack.gtfs-rt.enabled=true`
  (see [configuration.md](configuration.md#gtfs-realtime-export--transittrackgtfs-rt)).

Every message has a header with `gtfs_realtime_version = "2.0"`,
`incrementality = FULL_DATASET` and `timestamp` = build time (epoch seconds).
A feed with nothing live is a valid message: a header, no entities, HTTP 200.
Entities are sorted by `id`.

---

## 2. Liveness and freshness

"Fresh" means no older than `transittrack.predict.run.max-source-age-sec`
(default 600 s), the same bound the live boards use.

- **Live vehicle:** its `vehicle_state.reportTs` is fresh and it is not
  `stale`. The silent-vehicle sweeper flags a vehicle `stale` after
  `avl.match.silent-stale-cycles` poll intervals without reports.
- **Published prediction rows** (`vehicle_prediction`) must:
  - use the feed's designated algorithm, `predictionAlgorithms.first()`;
  - have no actual arrival or departure yet (upcoming stops only);
  - have at least one predicted time;
  - have a fresh `sourceReportTs`;
  - belong to a live **and matched** vehicle (unmatching does not delete a
    vehicle's prediction rows, so a fresh row alone is not enough);
  - belong to a trip of the active revision.

These rows include the trips a vehicle will run **next in its block**,
predicted before it starts them; they are published too. A vehicle on `T1`
whose block continues with `T4` yields two `TripUpdate`s, but only the `T1`
one carries a `VehicleDescriptor`: it is set only when the vehicle is currently
on that trip. A descriptor on a trip the vehicle is not yet on makes the
MobilityData validator raise E047 when the static GTFS has no `block_id`.

---

## 3. TripUpdates

One `TripUpdate` per (trip, service date). When two vehicles predict the same
trip, the vehicle currently on the trip wins, otherwise the one with the newest
`sourceReportTs` (the same rule as the live stop board).

| GTFS-RT field | Source |
| --- | --- |
| entity `id` | `"{trip_id}:{yyyyMMdd start_date}"`, stable across polls |
| `trip.trip_id` | GTFS `trips.trip_id` of the prediction's trip |
| `trip.route_id`, `trip.direction_id` | the same trip |
| `trip.start_date` | the row's `serviceDate`; when null, inferred from `sourceReportTs` in the agency timezone (a late-evening trip seen after midnight keeps the previous day) |
| `trip.schedule_relationship` | `SCHEDULED` |
| `vehicle.id`, `vehicle.label` | `vehicleId`, and `vehicle_state.vehicleLabel` when present; only set when the vehicle is currently on this trip (not for next-in-block trips) |
| `timestamp` | newest `sourceReportTs` among the trip's rows (epoch seconds), capped at build time (device clocks can run ahead) |
| `stop_time_update[]` | one per prediction row, ordered by `stopPathIndex` |
| `stop_time_update.stop_id` | the stop path's `stop_id` |
| `stop_time_update.stop_sequence` | the **trip's own** `stop_times.stop_sequence`: the k-th stop path with a given `stop_id` takes the k-th `stop_times` row of that trip with that `stop_id` (correct on loop routes); omitted when nothing matches |
| `arrival.time` / `departure.time` | predicted timestamps (epoch seconds), each only when present; clamped so times strictly increase between consecutive stops (each at least 1 s after the previous stop's last time; arrival == departure within one stop is allowed) |
| `arrival.uncertainty` / `departure.uncertainty` | `confidenceSec` when present |

`StopPath.stopSeq` is not used for `stop_sequence`: it is copied from the
first trip that built the pattern and may not match other trips' numbering.

---

## 4. VehiclePositions

One entity per live vehicle of the feed.

| GTFS-RT field | Source |
| --- | --- |
| entity `id` | `vehicleId` |
| `vehicle.id`, `vehicle.label` | `vehicleId`, and `vehicleLabel` when present |
| `position.latitude` / `longitude` | the reported `lat` / `lon` (raw, not snapped) |
| `position.bearing`, `position.speed` | `bearing`, `speedMps` (m/s) when present |
| `timestamp` | `reportTs` (epoch seconds), capped at build time |
| `occupancy_status` | `vehicle_state.occupancyStatus` when present (stored as the GTFS-RT enum number) |
| `trip` | only when the vehicle is `matched` on a trip of the active revision; built as for TripUpdates. `start_date` is the service date of the vehicle's predictions on that trip, else inferred from `reportTs` |
| `stop_id`, `current_stop_sequence` | from the stop path at the vehicle's `stopPathIndex`, with the trip's-own `stop_sequence` rule above |

A vehicle that is unmatched, or matched on a trip outside the active revision,
is published without a trip. That is valid GTFS-RT; consumers show it as a
vehicle only.

---

## 5. Frequency-based trips

Omitted for now. A trip with `Trip.frequencyBased == true` gets no
`TripUpdate`, and a vehicle on such a trip appears in VehiclePositions without
a trip. GTFS-RT requires `start_time` for these trips, which TransitTrack does
not have for raw-GPS feeds.

---

## 6. Revision guard and errors

IDs only match the consumer's static GTFS while the active revision is the
newest import of the upstream zip. The endpoints therefore refuse to serve
unless the GTFS feed's active revision is an `IMPORT` and no newer `IMPORT`
revision (ready, active or superseded) exists. This catches an old import
re-activated after the upstream zip has moved on. The short window between an
upstream zip change and the next re-import (`polling-cron`) cannot be detected.

| Condition | Response |
| --- | --- |
| Unknown `feedCode` | 404 |
| AVL feed disabled | 404 |
| AVL feed's GTFS feed missing | 404 |
| No active GTFS revision | 503 |
| Active revision is not an `IMPORT`, or a newer `IMPORT` exists | 503 |

Error bodies use the REST API's `Problem` JSON shape. A 503 lets a consumer
keep polling and recover when the condition clears, instead of ingesting
mismatched IDs.

---

## 7. Caching

Each pod caches the serialized bytes per (`feedCode`, feed kind) for
`transittrack.gtfs-rt.cache-ttl` (default `5s`). Errors are never cached, and
`?format=text|json` (and `?debug=true`) bypass the cache. Pods may serve slightly different snapshots
within the same few seconds. Trip, stop path and agency timezone lookups reuse
the AVL match read caches (`transittrack.cache`).

---

## 8. Publishing to Google Maps / Transit

Hand Google / Transit the two URLs:

```
https://<api-host>/gtfs-rt/<feedCode>/trip-updates
https://<api-host>/gtfs-rt/<feedCode>/vehicle-positions
```

Their static GTFS must be the **same zip** as `transittrack.feed.feeds[].url`;
otherwise the `trip_id` / `stop_id` values won't match and the real-time data
is dropped or mis-attached. Consumers typically poll every 15–30 s.

Use the API host, not the web frontend's: its nginx (`web/nginx.conf.template`)
does not proxy `/gtfs-rt/`, so its SPA fallback would answer `200` with
`index.html`.
