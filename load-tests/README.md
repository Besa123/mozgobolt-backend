# Live workload test

An opt-in, end-to-end workload against a real local Ktor/Netty process and an isolated PostgreSQL database. It is
written in Kotlin (coroutines + `Flow`) and lives in the test source set (`src/test/kotlin/com/mozgobolt/loadtest`), so
it shares the project's ktlint/detekt gates, the wire DTOs, and the Kotlin seeder. It drives only public HTTP: login,
vendor telemetry, and the buyer nearby SSE stream.

## What it models

Fixture limits and profiles come from `workload.json`, which the seeder and runner both read.

- **Up to 300 trucks**, each a vendor with a consented active vehicle assignment. Trucks are seeded evenly across 20
  Hungarian regional centres; the default `city-skew` profile uses 100. Each drives a closed 9 km loop at 15–45 km/h
  through many H3 cells and in and out of viewers' radii. Uploads default to one point every 5 s, staggered across the
  interval, with one upload in flight per truck. A request can contain up to 100 points; profiles can send multiple
  requests per truck interval. Stress profiles can synchronize trucks so batches start together.
- **500 buyers** with a Zipf-skewed geography (Budapest gets about 28%; the smallest regions about 1%), scattered around
  their region centre with a Rayleigh distribution. This creates a few crowded H3 areas and many quiet ones.
- **Map-session churn.** A buyer opens the live map, watches for an exponentially distributed time (mean 60 s), closes
  it, and reopens it a moment later near the same spot. This continuously exercises subscription registration and
  cleanup in the hub, which long-lived static connections never do.
- **Proximity alerts do real work.** Every buyer favorites three trucks of their own region (Zipf-popular, so a few
  companies are watched by dozens of buyers) and saves two places near home. Without this, each telemetry batch finds no
  candidates and skips the most expensive part of ingestion.
- **Auth bursts** while everything else runs: 150 logins from distinct client addresses and 150 from one shared NAT
  address (which must allow exactly `authLimitPerMinute` and rate-limit the rest).
- `city-skew`: 100 trucks and all 500 buyers in the seeded regional distribution.
- `hotspot`: 200 trucks and 500 buyers moved into the Budapest area, stressing city-scale fan-out.
- `country-wide`: 200 trucks and 200 buyers selected round-robin across all regions; actors retain seeded locations.
- `single-cell`: 200 trucks loop within 100 m of one H3 resolution-7 cell centre, and all 200 viewers watch that same
  centre. Use `--viewers 500` to include the full buyer fixture.
- `peak-write-burst`: 300 trucks and 8 buyers synchronized inside one H3 cell. Its two requests per 5-second interval,
  each with 100 points, exercise 200 points per truck interval. With a 30-second run the validation estimate is
  390,000 points and 3.12 million point/viewer comparisons, within the runner's safety bounds. The small reader count
  isolates write pressure; use `hotspot` or `single-cell` to test larger fan-out. This is a saturation probe, not a
  CI latency target: inspect HTTP statuses, tick lag, and map convergence if the requested cadence is not sustained.

## What it checks

It is a correctness test first and a measurement second; there are no invented latency SLOs.

- every telemetry batch is accepted with HTTP 202 and every live connection succeeds;
- only batches scheduled within the run window are sent, and final-map checks wait for those HTTP requests to finish,
  then allow a 10 s live-event drain;
- static-session runs fail if the requested number of connections is not concurrently established; the report records
  the peak successfully connected stream count;
- the snapshot reports the requested center and the effective radius tier (5, 10, 15, or 25 km, rounded up);
  nearby membership uses the same four-decimal vendor pin as the public response, not the raw GPS fix;
- **map convergence:** after receiving a snapshot, each open map must show every vehicle whose last accepted position
  is in radius and no vehicle that is not. The final check also requires a valid snapshot and verifies that visible
  pins match their latest accepted positions, within public pin rounding. The SSE stream sends one `snapshot` frame containing
  `positions`, followed by `updates` frames containing `positions` and `offlineVehicleIds`; clients replace their map
  on `snapshot`, then apply each update batch. When a slow subscriber receives a `reconnect` frame, the load-test
  client closes that stream and reopens it for a fresh snapshot while preserving the map session. Static-session runs
  also require all requested streams to remain connected at the final check. Connections with identical centers and
  radii share their in-memory candidate filtering and snapshot state, while keeping independent SSE lifecycles and
  backpressure. This also covers enter/leave-radius transitions;
- the rate-limit contracts of the login bursts;
- `/health` and `/ready` throughout the run, not only before traffic starts.

It reports request latency percentiles, including `sse.connect` (response headers) and `sse.snapshot` (first valid
map snapshot, measured separately). It reports HTTP status counts and **delivery latency** (telemetry request sent → final batch
position seen on a viewer's stream; measured on one monotonic clock, so no clock-sync caveat), the live delivery ratio
for in-radius batch positions, peak concurrent SSE connections, reconnect counts, and **generator health**. The delivery
ratio is diagnostic rather than a no-loss guarantee: newer updates for one vehicle can intentionally coalesce older
pending positions. Final-map convergence is the correctness check for the latest state.
If the generator's own scheduler lag is high, the report warns that latencies are inflated by the load generator rather
than the server. It also warns when per-truck tick-lag p95 exceeds the configured upload interval, indicating the
single in-flight request per truck prevented the requested cadence.

## Two-node relay capacity run

The smaller `NearbyFanoutRealValkeyTest` regression opens 100 mixed-tier streams, reconnects half of them while
updates are in flight, then checks that a sharing withdrawal and later telemetry leave no stale pins.
Its `NEARBY_FANOUT` timings use Kotlin's monotonic clock and are diagnostic, not pass/fail latency limits.
It uses two independent tracking hubs behind Ktor's in-process test engine with real Valkey, not a deployment
capacity benchmark. Run it with `./gradlew test --tests '*NearbyFanoutRealValkeyTest' --rerun`.

The same runner can drive a two-process topology: `--base-url` is node A, `--node-b-url` is node B, and each
vehicle's successive telemetry requests alternate between both nodes. Viewers are distributed evenly across the
nodes. Its report requires telemetry posts and the requested static SSE connections on **each** node, and records
successful and peak connections per node. This exercises the shared database, competing history outbox workers, and
the cross-instance live relay rather than routing the whole fleet through one process.

Start a disposable Valkey alongside the PostgreSQL stack above:

```bash
docker run --rm --name mozgobolt-relay-loadtest-valkey \
  --memory=256m --memory-swap=256m \
  -p 127.0.0.1:56392:6379 \
  -d valkey/valkey:9.2.0-alpine
```

Build the application distribution once:

```bash
./gradlew --no-daemon installDist
```

In two terminals, start both app processes against the same disposable database and Valkey. Keep the JWT and password
secrets identical across nodes; `REDIS_URL` must be set on every node. The same shared Valkey backs both live-map/ping
relay and atomic, cluster-wide rate-limit buckets. With `REDIS_URL` blank, the relay and rate limits are process-local;
that configuration is for single-instance use only. `/ready` checks PostgreSQL and, when configured, Valkey; rate-limited
requests fail closed with HTTP 503 if the shared limiter is unavailable. It also checks the relay connections used for
cross-node live delivery. Metrics expose the Hikari pool gauges for sampling:

Production replicas must also use the same S3-compatible object store (`OBJECT_STORAGE_ENABLED=true`, same endpoint and
bucket); the default `LocalDiskImageStorage` is process-local, so an image uploaded on one instance is not available
from another. This live-map workload does not test image-storage convergence.

```bash
JAVA_TOOL_OPTIONS=-Duser.timezone=UTC \
ENVIRONMENT=local HOST=127.0.0.1 PORT=18080 \
DB_URL=jdbc:postgresql://127.0.0.1:55432/mozgobolt_loadtest DB_USER=loadtest DB_PASSWORD=loadtest \
JWT_SECRET=local-load-test-jwt-secret-not-for-deployment \
JWT_ISSUER=mozgobolt-loadtest JWT_AUDIENCE=mozgobolt-loadtest \
PASSWORD_PEPPER=local-load-test-only-pepper \
REDIS_URL=redis://127.0.0.1:56392 METRICS_ENABLED=true DB_POOL_SIZE=10 \
./build/install/mozgobolt/bin/mozgobolt
```

Use the same command in the second terminal with `PORT=18081`. Wait until both `/health` and `/ready` return HTTP 200.
Before the run, confirm that both app processes subscribed to the location relay:

```bash
docker exec mozgobolt-relay-loadtest-valkey valkey-cli PUBSUB NUMSUB \
  mozgobolt:vehicle-locations mozgobolt:vehicle-locations:v2
```

Both subscriber counts should be `2`. Before serving requests, each process waits for its legacy and versioned
location subscriptions and restores recent (five-minute), active, consented vehicle positions from one read-only
PostgreSQL repeatable-read snapshot. The snapshot includes both `vehicle_locations` rows and pending history-outbox
points, so reconciliation has no gap while a batch moves from staging to history. Each process then reconciles its
in-memory snapshot every 30 seconds. PostgreSQL reserves a per-assignment sequence for each accepted point; that
sequence orders live relays and snapshot recovery independently of the device's `recordedAt` clock. Freshness uses
the server-side receipt timestamp. The Redis subscriber applies bounded backpressure rather than dropping the oldest
relay message. The publisher coalesces each batch to the latest position per vehicle; its bounded queue can still
drop newest hints on overflow, counted by `mozgobolt_vehicle_tracking_live_map_relay_publish_dropped_total`. A missed
hint can leave a remote instance stale until periodic database reconciliation; Pub/Sub itself is volatile and does not
replay events.

Validated points are staged in PostgreSQL in the same transaction as their sequence reservation and idempotency
response. A background worker on each app instance drains rows with `FOR UPDATE SKIP LOCKED`; history inserts and
outbox deletion commit together, so a process restart or concurrent worker cannot lose or double-persist a point.
The daily retention purger applies the 30-day retention window with one PostgreSQL-clock cutoff to both history and
the staging outbox; active assignments are not purged. The live hub is still updated immediately after commit and does
not wait for the history worker. Vehicle-ping SSE and push are post-commit best-effort notifications: `vehicle_pings` stores
cooldown state, not the coarsened buyer location, so a missed ping cannot be replayed after a disconnect or process
crash. This is intentional for privacy; durable ping delivery would require a separate product decision on retaining
the notification payload.

Each process also has its own Hikari pool (default max 10). Budget the total as
`replica_count × DB_POOL_SIZE + migrations/other clients` under PostgreSQL's connection limit, leaving capacity for
administrative access; configure `DB_POOL_SIZE` per replica, not per deployment. Each exact-query group retains its
visible positions while active, and each SSE connection has an independent bounded pending-state map (512 distinct
vehicles) that is removed when the stream closes. The application does not impose a hard concurrent-SSE cap, so set
ingress limits from measured per-replica memory and connection capacity rather than assuming an arbitrary safe number.
Then run 20 single-cell vehicles and 200 static viewers, split 100/100:

```bash
./gradlew --no-daemon runLiveLoadTest --args="--profile single-cell --node-b-url http://127.0.0.1:18081 --trucks 20 --viewers 200 --duration-seconds 30 --truck-interval-seconds 1.2 --viewer-connect-ramp-up-seconds 0 --viewer-session-seconds 0 --synchronize-trucks true --login-burst false --report build/load-test/two-node-relay-report.json"
```

The JSON report includes connection successes and peak concurrent streams per node, telemetry POSTs per node, event
delivery ratio/latency, HTTP statuses, map-convergence failures, and load-generator scheduler lag.

While the run is active, sample the server-side pool and disposable database without changing the configured pool size:

```bash
for sample in $(seq 1 60); do
  date -u +%H:%M:%S
  for port in 18080 18081; do
    echo "node-port=$port"
    curl -fsS "http://127.0.0.1:$port/metrics" |
      grep -E '^hikaricp_connections_(active|idle|pending|max|min)'
  done
  docker exec mozgobolt-relay-loadtest-valkey valkey-cli PUBSUB NUMSUB \
    mozgobolt:vehicle-locations mozgobolt:vehicle-locations:v2
  sleep 1
done
docker exec mozgobolt-loadtest-postgres psql -U loadtest -d mozgobolt_loadtest -c \
  "select state, count(*) from pg_stat_activity where datname = 'mozgobolt_loadtest' group by state;"
docker exec mozgobolt-loadtest-postgres psql -U loadtest -d mozgobolt_loadtest -c \
  "select count(*) as pending_points, count(*) filter (where failed_at is not null) as permanently_failed_points
   from vehicle_location_history_outbox;"
```

Record app CPU/RSS with the platform process monitor (on macOS, `top -l 60 -s 1 -pid <app-pid> -stats pid,cpu,rsize`)
and JVM GC counters with `jstat -gc <app-pid> 1s 60` in parallel with the run. These resource samples are machine-specific;
compare them with a single-node run on the same host and workload, and do not treat a shared-host run as
deployment-capacity evidence. Stop only the named disposable Valkey/PostgreSQL containers afterward; they are launched
with `--rm`.

## Start the disposable stack

The Postgres container has no persistent volume and is bound to loopback. Do not point this harness at production or
a database containing real user data.

```bash
docker run --rm --name mozgobolt-loadtest-postgres \
  --memory=1280m --memory-swap=1280m \
  -e POSTGRES_DB=mozgobolt_loadtest \
  -e POSTGRES_USER=loadtest \
  -e POSTGRES_PASSWORD=loadtest \
  -p 127.0.0.1:55432:5432 \
  -d postgres:18-alpine
until docker exec mozgobolt-loadtest-postgres pg_isready -U loadtest -d mozgobolt_loadtest; do sleep 1; done
```

The local recipes cap PostgreSQL at **1,280 MiB** and Valkey at **256 MiB**, with swap disabled for both containers.
The current Docker VM exposes about 1.91 GiB, leaving headroom for its OS. These limits make database-side memory
pressure comparable between runs; the Ktor processes and load generator still run on the host, so other host work can
affect CPU scheduling and JVM memory. Record their RSS/GC data as described above rather than treating the container
limits as full-system isolation.

Seed it and write test-only credentials under ignored `build/` output:

```bash
JAVA_TOOL_OPTIONS=-Duser.timezone=UTC \
LOAD_TEST_DB_URL=jdbc:postgresql://127.0.0.1:55432/mozgobolt_loadtest \
LOAD_TEST_DB_USER=loadtest \
LOAD_TEST_DB_PASSWORD=loadtest \
PASSWORD_PEPPER=local-load-test-only-pepper \
JWT_SECRET=local-load-test-jwt-secret-not-for-deployment \
JWT_ISSUER=mozgobolt-loadtest \
JWT_AUDIENCE=mozgobolt-loadtest \
./gradlew --no-daemon seedLiveLoadTestData
```

The seeder refuses non-loopback hosts and databases other than `mozgobolt_loadtest`. It seeds 300 vendors/active
vehicles and 500 buyers, plus active access-token families so the measured login burst is exactly 150 logins rather
than setup noise. Seeded access tokens live 15 minutes: reseed (recreate the container) when they expire, and keep runs
under 10 minutes. To reseed, stop the container and start it again with the command above.

To keep multiple disposable runs separate, set `LOAD_TEST_ACCOUNTS_OUTPUT` to a unique CSV path under
`build/load-test/`; the seeder refuses paths outside that ignored build directory. The default remains
`build/load-test/users.csv`.

The current Exposed `timestamp()` mapping stores `Instant` values in PostgreSQL `TIMESTAMP WITHOUT TIME ZONE`. Keep the
seeder and app JVMs on the same timezone; these commands pin both to UTC so a host seeder can safely target the UTC
container runtime. `--no-daemon` avoids reusing a Gradle JVM started in another timezone. Do not mix a non-UTC host
seeder with a UTC app container.

## Run

In one terminal, start the real application against that database (local-only credentials):

```bash
JAVA_TOOL_OPTIONS=-Duser.timezone=UTC \
ENVIRONMENT=local HOST=127.0.0.1 PORT=18080 \
DB_URL=jdbc:postgresql://127.0.0.1:55432/mozgobolt_loadtest DB_USER=loadtest DB_PASSWORD=loadtest DB_POOL_SIZE=10 \
JWT_SECRET=local-load-test-jwt-secret-not-for-deployment \
JWT_ISSUER=mozgobolt-loadtest JWT_AUDIENCE=mozgobolt-loadtest \
PASSWORD_PEPPER=local-load-test-only-pepper \
./gradlew --no-daemon run
```

In another terminal:

```bash
./gradlew runLiveLoadTest # city-skew: 100 trucks, 500 buyers, 180 s
./gradlew runLiveLoadTest --args="--profile hotspot" # 200 trucks, 500 viewers, Budapest-area fan-out
./gradlew runLiveLoadTest --args="--profile country-wide --duration-seconds 60 --truck-interval-seconds 1.2 --viewer-connect-ramp-up-seconds 0 --viewer-session-seconds 0 --synchronize-trucks true --login-burst false"
./gradlew runLiveLoadTest --args="--profile single-cell --duration-seconds 30 --truck-interval-seconds 1.2 --viewer-connect-ramp-up-seconds 0 --viewer-session-seconds 0 --synchronize-trucks true --login-burst false"
./gradlew runLiveLoadTest --args="--profile peak-write-burst --node-b-url http://127.0.0.1:18081 --duration-seconds 30 --truck-interval-seconds 5 --points-per-batch 100 --viewer-connect-ramp-up-seconds 0 --viewer-session-seconds 0 --login-burst false"
./gradlew runLiveLoadTest --args="--profile single-cell --viewers 500 --duration-seconds 30 --truck-interval-seconds 5 --viewer-connect-ramp-up-seconds 0 --viewer-session-seconds 0 --synchronize-trucks true --login-burst false"
./gradlew runLiveLoadTest --args="--login-burst false"        # steady state without the auth burst
./gradlew runLiveLoadTest --args="--viewer-session-seconds 0" # no map churn: connections stay open
./gradlew runLiveLoadTest --args="--truck-interval-seconds 1.2 --duration-seconds 30 --viewers 200"
./gradlew runLiveLoadTest --args="--truck-interval-seconds 5 --points-per-batch 100 --duration-seconds 30 --viewers 20"
```

Options: `--profile`, `--trucks` (1–300), `--viewers` (1–500), `--duration-seconds` (30–600),
`--truck-interval-seconds`, `--points-per-batch` (1–100), `--synchronize-trucks true|false`,
`--viewer-connect-ramp-up-seconds` (0–60), `--radius-km`, `--viewer-session-seconds` (0 disables churn),
`--login-burst true|false`, `--seed`, `--base-url`, optional `--node-b-url`, `--accounts`, `--report`. The same seed
reproduces routes, regional selection, and viewer behaviour. Safety limits cap a run at 1,000,000 telemetry points and 4,000,000
point/viewer comparisons. The runner refuses non-loopback hosts because its synthetic `X-Forwarded-For` addresses (one
trusted local proxy hop) are only valid for the disposable stack.

The app keeps each vehicle's last position in memory for five minutes and silently drops a telemetry point that implies an
impossible speed from it (it still answers 202). Re-running the *same* profile is fine, but after a run with a *different*
profile, restart the app or wait five minutes: before measuring, the runner checks that every truck's first position is
visible on a live map and stops with an explanatory error otherwise.

The process exits non-zero if any functional check fails. The JSON report is written to
`build/load-test/live-workload-report.json`.

## Interpreting results

Review request/delivery percentiles, status counts, peak concurrent connections, live delivery ratio, and effective
`DB_POOL_SIZE` and
`PASSWORD_HASH_CONCURRENCY`. Record resource evidence during each run:

```bash
docker exec mozgobolt-loadtest-postgres psql -U loadtest -d mozgobolt_loadtest -c \
  "select state, count(*) from pg_stat_activity where datname = 'mozgobolt_loadtest' group by state;"
docker exec mozgobolt-loadtest-postgres psql -U loadtest -d mozgobolt_loadtest -At -c \
  "select xact_commit from pg_stat_database where datname = 'mozgobolt_loadtest';"   # diff before/after = transactions per request
```

For phase attribution, start the app with `METRICS_ENABLED=true` and compare these timer histogram deltas before and
after a run:

```bash
curl -fsS http://127.0.0.1:18080/metrics |
  grep -E '^mozgobolt_vehicle_tracking_(telemetry_(preparation|post_commit|proximity_alert_evaluation|proximity_alert_(candidate_lookup|candidate_partition|state_chunk|notification_dispatch)|history_batch_flush)_seconds_(bucket|count|sum)|telemetry_history_batch_flush_points_(bucket|count|sum)|live_map_publish_seconds_(count|sum)|telemetry_history_(outbox_points_staged|points_skipped|outbox_points_failed|points_persisted|batch_retries)_total)'
```

`preparation` covers assignment lookup, plausibility checks, H3 indexing, sequence reservation, and durable outbox
staging; `post_commit` covers live-map publication and alert handoff; `proximity_alert_evaluation` isolates the awaited
alert batch. Its subphase timers cover candidate lookup, per-chunk distance classification, state transactions
(including savepoints and commit), and post-commit device lookup/push work. Candidate lookup runs in its own read
transaction; distance classification happens before each state transaction. These timers use monotonic elapsed time
and add no user or vehicle labels. `outbox_points_staged` counts
accepted points; persisted, skipped, pending, and permanently failed counts are separate because live-delivery ratio
does not measure durable history.

Within a proximity state chunk, the first successfully released point savepoint acquires the assignment-row fence.
The transaction retains that lock while later points are processed, then persists the highest successful sequence
before commit. In a fully successful multi-point chunk this replaces one assignment sequence update per point with
an initial fence update and one final high-water update; a one-point chunk needs only the initial update. Failed
savepoints do not advance progress, and a rejected final update rolls back the chunk. Compare assignment-update
counts in `pg_stat_statements` alongside request and live-delivery percentiles.

Check the durable backlog after a run and allow the worker to drain before comparing persisted totals:

```bash
docker exec mozgobolt-loadtest-postgres psql -U loadtest -d mozgobolt_loadtest -c \
  "select count(*) as pending_points,
          count(*) filter (where failed_at is not null) as permanently_failed_points
   from vehicle_location_history_outbox;"
```

For SQL-level attribution, add `-c shared_preload_libraries=pg_stat_statements` to the disposable PostgreSQL command
above. After PostgreSQL starts, create the extension:

```bash
docker exec mozgobolt-loadtest-postgres psql -U loadtest -d mozgobolt_loadtest \
  -c 'CREATE EXTENSION IF NOT EXISTS pg_stat_statements;'
```

After seeding and immediately before the workload, clear the setup queries:

```bash
docker exec mozgobolt-loadtest-postgres psql -U loadtest -d mozgobolt_loadtest \
  -c 'SELECT pg_stat_statements_reset();'
```

After the run, inspect the normalized top statements:

```bash
docker exec mozgobolt-loadtest-postgres psql -U loadtest -d mozgobolt_loadtest -c \
  "SELECT calls, rows, round(total_exec_time::numeric, 2) AS total_ms,
          round(mean_exec_time::numeric, 3) AS mean_ms, query
   FROM pg_stat_statements
   WHERE dbid = (SELECT oid FROM pg_database WHERE datname = current_database())
   ORDER BY total_exec_time DESC LIMIT 20;"
```

`pg_stat_statements` measures server-side statement execution, not application connection checkout or transaction
commit latency; compare its call counts and timings with the application phase timers.

Also record app CPU/RSS and `docker stats mozgobolt-loadtest-postgres`. The nationwide profile uses 20 regional city
centres with short local loops; it is not a road-network simulation of long-haul routes between cities. A single local
run shares CPU between the generator, app, and PostgreSQL, so it is a reproducible stress baseline, not a
production-capacity claim; run the generator from a separate machine for deployment-capacity measurements.

## What it does not cover

Buyer REST traffic (listings, favorites, saved-location CRUD), vendor shift start/stop (`markOffline`), sustained
token refresh, and mixed map radii are not part of this workload. The optional two-node mode covers sustained location
relay fan-out for one local topology, while the separate real-Valkey regression test covers relay delivery/reconnect
correctness. Company/fleet sync fan-out and independent device cursors are covered by the Docker-gated
`SyncFanOutStressRealDatabaseTest` (64 company members, 12 concurrent shared mutations, and two cursor readers per
member). That test stresses correctness and recovery, not HTTP throughput or deployment capacity. Add other traffic
patterns when those paths need capacity evidence.
