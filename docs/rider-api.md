# Rider API

The public, read-only API of the rider app, under `/rider/v1/{feedCode}`. Its contract is
[`api-contract/rider-openapi.yaml`](../api-contract/rider-openapi.yaml), served at `/rider/v1/openapi.yaml`.
It is separate from `/api/v1` because installed apps are updated late: within `v1`, fields may only be added.

An agency answers only when it is listed in `transittrack.rider.feeds`. Any other code is a `404`, so adding a
feed for dispatchers doesn't publish it.

| Path | Returns | Caching |
| --- | --- | --- |
| `/network` | Agency, time zone, lines, stops with their platforms | `ETag`, revalidate |
| `/geometry` | Shapes of the lines and stops in `/network`, gzipped GeoJSON | `ETag`, revalidate |
| `/routes/{routeId}` | Variants of a line with their stops | `ETag` |
| `/departures?stopIds=a,b` | Next departures of 1–30 platforms, with `&routeId=` those of one line | `no-store` |
| `/timetable?stopIds=a,b&day=0` | All departures of a day by line and destination: 0 is today, up to 6 days ahead | `no-store` |
| `/vehicles`, `/vehicles?routeIds=a,b` | Vehicles in service on all lines, or on 1–20 given ones | `no-store` |

All vehicles of STPT at 15:08 on a working day: 134, in 28 kB, or 6 kB compressed.

Errors are `application/problem+json`. A stop that is no longer in the timetable isn't an error: it is named in
`unknownStopIds` and the other stops are still answered.

## Stops

Riders know a stop by its name, while GTFS has one stop per platform. Platforms of one `parent_station` form a
stop. The others are grouped when they share a name and each is within 300 m of all the others in the group.

## Departures

Every trip's calls at a platform are merged with the live predictions of the agency's feed (its first
algorithm), using the services of yesterday, today and tomorrow:

- A prediction replaces the timetable row of its trip and position, and stays listed when the timetable time has
  passed. It disappears 90 s after its predicted time.
- A timetable row is left out once its time has passed, or when its vehicle was seen passing the stop or is
  already beyond it.
- At the first stop only reaching the second one proves the vehicle left: vehicles wait a little past the sign. A bus
  that leaves its terminus early therefore stays listed until its timetable time or the second stop.
- The time is the arrival, or the departure at the first stop of a trip. Last stops and stops without boarding
  aren't departures, and hidden lines are left out.
- The list covers 90 minutes. A line with nothing in that time gets its next departure within 24 hours.
- A trip defined by frequency has no clock time, so it is listed only while live.
- Without live data, riders get the timetable.

`/timetable` has the printed times only, from midnight to midnight in the agency's time zone, without live data and
without trips defined by frequency.

`live` tells the two kinds apart. Count down from `serverTime`, not from the phone's clock.

## Margins

`marginSec` is how much earlier than `expectedAt` to be at the stop. For a live departure it is the 10th percentile
of the feed's measured errors (`prediction_accuracy`, last 30 days) for that lead time, rounded up to 30 s and
refreshed daily. With fewer than 500 samples it is 3, 5 or 7 minutes, for under 5, under 15 and more minutes ahead.
Timetable departures get 2 minutes.

About 1 vehicle in 10 is therefore expected to come earlier than the margin allows, and more on days unlike the
measured ones. Computed from the earlier days and replayed on 2026-12-20 and 2026-12-29:

| Feed | Came earlier than the margin allows |
| --- | --- |
| `pks` | 2.5–6.0 % |
| `kombus` | 4.8–9.3 % |
| `stpt` | 5.3–7.2 % up to 3 minutes ahead, 12.5–13.9 % at 5–15 minutes, 15.0–17.8 % at 20–30 minutes |

## Load

The network, the line shapes and the timetable of a platform stay in memory until the revision changes. Live data is read once per agency and
reused for `live-cache-ttl`, whatever stops riders ask about, so the database load doesn't grow with the number of
riders.

## What may be public

Only `/rider/`. `/api/`, `/graphql`, `/graphiql`, `/gtfs-rt/` and `/actuator/` are for dispatchers and operators and
must not be reachable from the rider host. The API allows any origin to read (`GET`, no credentials) and has no rate
limit of its own: the public host adds one.

That host is an image of [lens-rider](https://github.com/TransitTrack/lens-rider), one per agency: see [deployment](deployment.md#8-rider-sites-optional).
