# Configuration Reference

Every application-specific setting lives under the `transittrack.*` namespace
in `app/src/main/resources/application.yaml`, backed by `@ConfigurationProperties`
classes (`eu.transittrack.*Properties`). Standard Spring Boot mechanisms apply
throughout: environment variables (`TRANSITTRACK_AVL_ENABLED=true`), a mounted
`application.yaml`/`application-*.yaml`, or `-D`/`--` JVM args all override the
shipped defaults, and `SPRING_PROFILES_ACTIVE` layers additional
`application-<profile>.yaml` files on top (see
[docs/deployment.md](deployment.md) for the `role-*` profiles specifically).

This reference lists every property, its default, and what it controls.
Subsystem docs ([gtfs.md](gtfs.md), [schedule.md](schedule.md),
[avl.md](avl.md), [predictions.md](predictions.md)) cover the *behavior* each
setting tunes in depth; this page is the flat lookup table. To see the values a
running backend actually resolved, and whether each came from a file, an
environment variable or the code default, open **Docs → Live configuration** in
the web dashboard (backed by the read-only `/actuator/configprops` endpoint).

---

## 1. Feed definitions — `transittrack.feed`

The single source of truth for which transit feeds this instance tracks. Each
entry seeds a `gtfs_feed` row, and an optional nested `avl` block also seeds a
paired `avl_feed` row (see [avl.md §3](avl.md#3-avl_feed-table--avlfeedconfigsynchronizer)).

```yaml
transittrack:
  feed:
    prune-config-feeds: false   # delete CONFIG-sourced feeds no longer listed here
    feeds:
      - code: mbta                          # required, stable identifier
        name: "MBTA"                        # required, display name
        url: "https://cdn.mbta.com/gtfs.zip"
        enabled: true                       # default true
        auto-activate: true                 # default from gtfs.ingest.auto-activate
        polling-cron: "0 * * * * *"         # optional; per-feed re-ingest schedule (see gtfs.md)
        avl:                                # optional; omit for schedule-only feeds
          url: "https://cdn.mbta.com/VehiclePositions.pb"
          name: "MBTA VehiclePositions"      # default "<feed name> vehicle positions"
          format: GTFS_RT                    # GTFS_RT | STPT | TRACCAR — default GTFS_RT
          poll-interval-sec: 15              # default 15
          assignment-mode: FULL_INFERENCE    # TRUST_DESCRIPTOR | DESCRIPTOR_THEN_INFER | FULL_INFERENCE
          enabled: true                      # default true
          prediction-algorithms: [ KALMAN, SCHEDULE_ADHERENCE ] # first is the designated read/UI default
          headers:                           # optional outbound request headers
            x-api-key: "…"
          username: operator1                # optional HTTP Basic auth (e.g. Traccar); set with password,
          password: ${OP_PASSWORD}           # not together with an Authorization header
```

A feed can also be registered/edited at runtime through the GraphQL mutation
surface (`source = API` rows) — see [gtfs.md](gtfs.md). `prune-config-feeds`
only ever affects `source = CONFIG` rows.

---

## 2. Shared outbound HTTP client — `transittrack.http`

Used by every feed download (GTFS zips and AVL polls alike).

| Property | Default | Meaning |
| --- | --- | --- |
| `connect-timeout-ms` | `10000` | TCP connect timeout |
| `read-timeout-ms` | `60000` | Socket read timeout |
| `max-size-bytes` | `524288000` (500 MB) | Hard cap on a downloaded response body |
| `user-agent` | `transittrack/0.0.1` | `User-Agent` header sent on every request |

---

## 3. GTFS Schedule ingestion — `transittrack.gtfs`

Full behavior: [docs/gtfs.md](gtfs.md).

| Property | Default | Meaning |
| --- | --- | --- |
| `ingest.auto-activate` | `true` | Activate a revision automatically once validation succeeds |
| `ingest.strict-validation` | `false` | Fail ingestion when gtfs-analyzer rates the feed not publishable (R1) |
| `ingest.batch-size` | `1000` | JDBC batch size for bulk entity inserts |
| `ingest.temp-dir` | `/tmp` | Scratch directory for downloaded/extracted feed files |
| `retention.keep-revisions-per-feed` | `5` | Superseded revisions kept per feed before pruning |
| `polling.enabled` | `true` | Enable `GtfsIngestScheduler`'s sweep entirely |
| `polling.sweep-cron` | `0 */15 * * * *` (every 15 min) | How often the sweep checks feeds against their own `polling-cron` |
| `title-sanitizing.enabled` | `false` | Strip agency-supplied HTML/formatting from route/trip names |

`polling.sweep-cron` and a feed's own `polling-cron` are independent: the
sweep only wakes up this often to *check* whether each feed's own schedule
says it's due — see [gtfs.md](gtfs.md) for the two-cron design.

---

## 4. Derived schedule model — `transittrack.schedule`

Full behavior: [docs/schedule.md](schedule.md).

| Property | Default | Meaning |
| --- | --- | --- |
| `enabled` | `true` | Run schedule derivation as part of ingestion; `false` skips it entirely |
| `layover-threshold-sec` | `60` | Minimum gap between consecutive trips to count as a layover, not overlap |
| `stop-projection-max-deviation-m` | `100` | Max distance a stop may be projected off its pattern before being flagged |
| `inferred-blocks.enabled` | `true` | Infer vehicle blocks for trips with no GTFS `block_id` |
| `inferred-blocks.allow-deadhead` | `false` | Allow inferred blocks to bridge trips with a non-adjacent stop pair |
| `inferred-blocks.max-deadhead-gap-sec` | `1800` | Max time gap allowed when bridging (only used if `allow-deadhead: true`) |
| `optimize.executor.queue-capacity` | `50` | Bounded queue size for the schedule-optimization background executor |
| `optimize.materiality-sec` | `30` | Minimum schedule-time change an optimization recommendation must produce to be surfaced |
| `optimize.retention.results-retention-days` | `90` | Age-based prune of `schedule_optimization_run` rows |
| `optimize.retention.sweep-cron` | `0 30 3 * * *` (daily, 03:30) | Prune schedule (`OptimizationRetentionScheduler`) |

### Draft editing — `transittrack.draft`

| Property | Default | Meaning |
| --- | --- | --- |
| `editor-lease-minutes` | `15` | How long a draft's editor claim lasts before it can be taken over |

### Export — `transittrack.export`

| Property | Default | Meaning |
| --- | --- | --- |
| `temp-sweep-cron` | `0 */5 * * * *` (every 5 min) | Reaps abandoned export spool files |
| `temp-file-max-age-minutes` | `15` | Age threshold for a spool file to count as abandoned |

---

## 5. AVL ingestion & matching — `transittrack.avl`

Full behavior: [docs/avl.md](avl.md). **Disabled by default** in the
framework sense — but note the shipped `application.yaml` sets
`avl.enabled: true` for the bundled example feeds; set it to `false`
explicitly if you don't want any AVL beans created at all.

| Property | Default | Meaning |
| --- | --- | --- |
| `enabled` | `true` | Master switch — `false` means no `AvlPoller`/`AvlMatchProcessor`/related beans exist |
| `retention.report-hours` | `24` | Age-based prune of `avl_report` (cascades `vehicle_match`) |
| `retention.match-hours` | `72` | Age-based prune of orphan-by-age `vehicle_match` rows |
| `retention.stale-vehicle-hours` | `12` | Age-based prune of `vehicle_state` by `updated_at` |
| `retention.sweep-cron` | `0 0 * * * *` (hourly) | `AvlRetentionScheduler` cadence |
| `match.backtrack-tolerance-m` | `30.0` | Allowed backward jump along the pattern before rejecting a match |
| `match.max-deviation-m` | `60.0` | Max point-to-polyline distance accepted as a match |
| `match.unmatch-after-failures` | `5` | Consecutive-miss threshold before clearing a vehicle's assignment |
| `match.trip-end-advance-grace-sec` | `120` | Grace window past a trip's scheduled end during which a vehicle standing at its terminus still counts as on it; after that `TRUST_DESCRIPTOR` advances to the next block trip and `FULL_INFERENCE` drops the finished trip (the arrival itself matches however late) |
| `match.layover-distance-m` | `50.0` | Off-route allowance at layover stops: `max(1.5x the distance from the previous stop, this)` mid-pattern; alone bounds a trip's first and last stops, so a vehicle parked near a terminus isn't taken for one at it |
| `match.candidate-lead-sec` | `600` | How long before a trip's scheduled start it becomes a candidate (`FULL_INFERENCE`) |
| `match.candidate-time-slack-sec` | `1800` | How long after a trip's scheduled end it stays a candidate (`FULL_INFERENCE`) |
| `match.max-first-stop-lateness-sec` | `600` | A vehicle still at a trip's first stop this long after its departure is dropped from that trip (`FULL_INFERENCE`) |
| `match.claim-max-age-sec` | `300` | Another vehicle's claim on a trip counts only if its last report is within this many seconds of the challenger's (inference, one vehicle per trip) |
| `match.takeover-margin-sec` | `300` | A vehicle takes a scheduled trip another vehicle holds only if its absolute adherence plus this margin is at most the holder's (inference, one vehicle per trip) |
| `match.takeover-confirmations` | `3` | Consecutive eligible positions required before taking a trip from another vehicle |
| `match.switch-confirmations` | `3` | Consecutive eligible positions required before an inference switches a recently assigned vehicle to another trip. Counted alongside takeover confirmations; while either is pending the vehicle keeps its current trip if that is still eligible. Moving on to the next trip of the block, or off a finished trip, needs none |
| `match.confirmation-max-gap-sec` | `180` | Maximum interval between consecutive transition observations; a gap or change of candidate resets the count |
| `match.max-progress-speed-mps` | `45.0` | Maximum plausible along-route progress per second for recent consecutive observations |
| `match.progress-tolerance-m` | `100.0` | Distance allowance for GPS and projection noise in progress checks |
| `match.max-early-sec` | `1200` | Drop a scheduled trip the vehicle would be more than this early for; frequency-based and unscheduled trips are exempt (`FULL_INFERENCE`) |
| `match.max-late-sec` | `3600` | Drop a scheduled trip the vehicle would be more than this late for; frequency-based and unscheduled trips are exempt (`FULL_INFERENCE`) |
| `match.match-interval-ms` | `5000` | `AvlMatchProcessor` per-feed fixed delay |
| `match.claim-batch-size` | `500` | Max `PENDING` `avl_report` rows claimed per feed per cycle |
| `match.reassign-hysteresis` | `0.15` | Score margin protecting the incumbent trip from churn (`FULL_INFERENCE`) |
| `match.release-descriptor-route-after-failures` | unset | Full inference only considers the trips of the route a report's descriptor names (`descRouteId`); set this to consider every route once a vehicle has failed this many consecutive times. Unset never releases the descriptor route |
| `match.score-weights.*` | `deviation 0.4, heading 0.2, schedule 0.2, continuity 0.2` | `FULL_INFERENCE` scorer weights (should sum to ~1.0) |
| `match.silent-stale-cycles` | `3` | Poll-interval multiples of silence before flagging a vehicle `stale` |
| `match.silent-unmatch-cycles` | `5` | Poll-interval multiples of silence before clearing the assignment |
| `match.silent-unmatch-min-sec` | `60` | Floor applied to both silence thresholds above |
| `traccar.device-refresh` | `10m` | How long a `TRACCAR` feed's device names (`/api/devices`) are reused before being reloaded; independent of the position poll |

Transition evidence is held in the feed processor's bounded in-memory cache across batches;
restarts or a transfer of feed ownership reset it, so a transition must be confirmed again.
Confirmed assignments and pending transitions are logged at INFO. Enable DEBUG for
`eu.transittrack.avl.match.FullInferenceMatcher` to inspect candidate scores, rejections and
confirmation counts, and `eu.transittrack.avl.match.AvlMatchProcessor` for outcomes in every
assignment mode. Logs describe newly processed positions, not decisions made before logging.

Per-feed AVL settings (`format`, `poll-interval-sec`, `assignment-mode`, …)
are set in `transittrack.feed.feeds[].avl` — see §1.

### GTFS-Realtime export — `transittrack.gtfs-rt`

Full behavior: [docs/gtfs-rt.md](gtfs-rt.md). The `/gtfs-rt/*` endpoints exist
only on the `API` role and only when `transittrack.avl.enabled` is also `true`.

| Property | Default | Meaning |
| --- | --- | --- |
| `enabled` | `true` | Master switch for the TripUpdates / VehiclePositions endpoints |
| `cache-ttl` | `5s` | Per-pod Caffeine TTL of the serialized feed per (feed, kind); `?debug=true` bypasses it |

---

## 6. Prediction generation — `transittrack.predict`

Full behavior: [docs/predictions.md](predictions.md).

| Property | Default | Meaning |
| --- | --- | --- |
| `enabled` | `true` | Master switch — `false` means no `PredictionProcessor`/related beans exist |
| `run.interval-ms` | `5000` | `PredictionProcessor` per-feed fixed delay (independent of `avl.match.match-interval-ms`) |
| `run.claim-batch-size` | `500` | Max `PENDING` `vehicle_match` rows claimed per feed per cycle |
| `run.prediction-min-change-sec` | `10` | An open `vehicle_prediction` row whose predicted times moved less than this is not rewritten |
| `run.prediction-refresh-sec` | `120` | Refresh unchanged rows with newer source evidence; must be in `[0, run.max-source-age-sec)` |
| `run.max-source-age-sec` | `600` | Old GPS reports still support learning, but cannot create live forecasts; live boards use this same source-age bound |
| `learn.max-plausible-travel-time-sec` | `1800` | Upper bound on a travel-time observation before it's discarded as noise |
| `learn.max-reliable-report-gap-sec` | `120` | Largest GPS interval trusted for accuracy labels; learning requires reliable intervals at both endpoints |
| `learn.kalman-measurement-noise-sec2` | `400.0` | Kalman filter measurement noise variance |
| `learn.kalman-initial-variance-sec2` | `3600.0` | Kalman filter initial state variance |
| `learn.kalman-process-noise-sec2` | `25.0` | Drift variance added per learned sample |
| `learn.kalman-variance-growth-sec2-per-hour` | `400.0` | Additional uncertainty as source evidence ages, in both forecasting and filter updates |
| `learn.history-window` | `50` | Maximum effective historical-average sample window |
| `learn.history-prior-samples` | `5` | Weight of the schedule seed before enough observations arrive |
| `learn.outlier-min-deviation-sec` | `60.0` | Absolute floor on clipping distance from the learned estimate |
| `learn.outlier-max-relative-deviation` | `1.0` | Relative clipping distance; the larger of this and the absolute floor is used |
| `learn.min-bucket-samples` | `10` | Samples needed before trusting a bucket instead of its coarser roll-up |
| `accuracy.horizons-sec` | `[60, 180, 300, 600, 900, 1200, 1800]` | Upper bounds on actual lead from issuance to crossing; algorithms share cohorts |
| `accuracy.sample-interval-sec` | `60` | Fixed source-report sampling slots, independent of predicted ETAs |
| `retention.prediction-hours` | `6` | Age-based prune of `vehicle_prediction` |
| `retention.accuracy-days` | `30` | Age-based prune of `prediction_accuracy` |
| `retention.raw-crossing-days` | `90` | Age-based prune of raw `avl_stop_crossing` history |
| `retention.sweep-cron` | `0 15 * * * *` (hourly, minute 15) | `PredictionRetentionScheduler` cadence |

Per-feed `prediction-algorithms` is set in `transittrack.feed.feeds[].avl` —
see §1. The configuration-class master-switch default is `false`; the table
above reflects the shipped `application.yaml`, which explicitly enables it.

### Rider API — `transittrack.rider`

What is served publicly at `/rider/v1`; see [rider-api.md](rider-api.md).

| Property | Default | Meaning |
| --- | --- | --- |
| `feeds.<code>.min-app-version` | `1.0.0` | Oldest app version that still works. **Listing a feed here publishes it**; a feed that isn't listed answers `404` |
| `live-cache-ttl` | `5s` | How long an agency's live data is reused between requests |

---

## 7. Read cache — `transittrack.cache`

| Property | Default | Meaning |
| --- | --- | --- |
| `ttl` | `60m` | Caffeine TTL for the AVL match read cache (heap-only; see `eu.transittrack.avl.match.cache.AvlCaches`) |
| `max-entries` | `20000` | Caffeine max size |

---

## 8. Observability — `transittrack.observability`

| Property | Default | Meaning |
| --- | --- | --- |
| `gauge-refresh-ms` | `30000` | How often `TransitTrackMetricsGaugeRefresher` recomputes DB-derived queue-depth gauges outside Prometheus's own scrape thread |

Metrics are exposed at `/actuator/prometheus` (see
`management.metrics.*` in `application.yaml` for histogram/tag configuration).
See the top-level [README](../README.md#monitoring) for the bundled
Prometheus/Grafana stack.

---

## 9. Deployment roles — `SPRING_PROFILES_ACTIVE`

Not a `transittrack.*` property — this is a plain Spring profile. Setting one
or more `role-*` profiles restricts which background components run in this
process; setting none runs everything (monolith mode, the default for local
dev). Full detail, including per-role scaling guidance and the ShedLock
coordination this relies on: **[docs/deployment.md](deployment.md#3-roles)**.

| Profile | Restricts to |
| --- | --- |
| `role-api` | GraphQL/web layer only — no background schedulers (they're always loaded, but this is the role meant to receive traffic) |
| `role-ingester` | `GtfsIngestScheduler` |
| `role-feed-processor` | `AvlPoller`, `AvlMatchProcessor`, plus all cluster-singleton housekeeping jobs |
| `role-predictor` | `PredictionProcessor` |

---

## 10. Infrastructure — Spring/Exposed/Liquibase/logging

Standard Spring Boot properties, listed here because they're commonly
overridden per environment:

| Property | Default | Meaning |
| --- | --- | --- |
| `spring.datasource.url` | `jdbc:postgresql://${POSTGRES_PORT_5432_TCP_ADDR:localhost}:${POSTGRES_PORT_5432_TCP_PORT:5432}/explorer` | JDBC URL — override directly, or via the two `POSTGRES_PORT_5432_TCP_*` env vars (Docker-links style) |
| `spring.datasource.username` | `postgres` | DB username |
| `spring.datasource.password` | `${POSTGRES_PASSWORD:password}` | DB password — set via `POSTGRES_PASSWORD` env var |
| `spring.liquibase.enabled` | `true` | Run migrations on startup |
| `spring.exposed.generate-ddl` | `false` | Never auto-generates schema — Liquibase owns it (`SchemaDriftTest` checks the Exposed tables match it) |
| `management.endpoints.web.exposure.include` | `health,info,prometheus,configprops` | Which actuator endpoints are reachable over HTTP |
| `management.endpoint.configprops.show-values` | `always` | Shows resolved values for the web dashboard's Docs → Live configuration page; `ActuatorConfiguration` still masks credential-named keys and feed request headers whole, and redacts keys/passwords inside URLs |
| `logging.level.eu.transittrack` | `debug` | Application log level — turn down for production (`info` or `warn`) |
| `logging.level.root` | `warn` | Framework/library log level |

---

## 11. ShedLock — the `shedlock` table

Not application-configurable — it's infrastructure the app manages itself.
`SchedulerLockConfig` wires an `ExposedLockProvider` against the same
`Database`, backed by the `shedlock` table (migration
`0009-shedlock.yaml`). Every cluster-singleton scheduled job carries its own
`@SchedulerLock(lockAtMostFor, lockAtLeastFor)`, and the per-feed processors
(`AvlPoller`, `AvlMatchProcessor`, `PredictionProcessor`) coordinate through
`FeedLockCoordinator` on top of the same provider. See
[docs/deployment.md](deployment.md#4-coordination) for what this buys you when
running more than one replica of a role.
