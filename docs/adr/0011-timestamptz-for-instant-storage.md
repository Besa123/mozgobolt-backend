# ADR 0011: TIMESTAMPTZ and InstantTimestamptzColumnType for instant storage

**Status:** Accepted (supersedes [ADR 0010](0010-utc-policy-for-timestamp-storage.md))

## Context

`exposed-java-time`'s `timestamp()` builder maps `java.time.Instant` to PostgreSQL `TIMESTAMP WITHOUT TIME ZONE`,
converting instants through `TimeZone.currentSystemDefault()` on write and reading `java.sql.Timestamp` on the JDBC
boundary. That couples persisted timestamps to the JVM default timezone (ADR 0010) and leaves PostgreSQL unable to
preserve instant semantics across session timezones or DST transitions, even though `TIMESTAMP` and `TIMESTAMPTZ`
occupy the same 8 bytes on disk.

During the PostgreSQL 18 clean-slate schema reset (`V1__init_schema.sql`), all instant columns were converted to
`TIMESTAMPTZ`.

## Decision

Store all instant columns in PostgreSQL as `TIMESTAMPTZ` (`TIMESTAMP WITH TIME ZONE`), and map `java.time.Instant` in
Exposed through the shared `InstantTimestamptzColumnType` and `Table.timestamptz(name)` builder in
`com.mozgobolt.core.database` (`src/main/kotlin/core/database/InstantTimestamptzColumnType.kt`).

- Writes bind `OffsetDateTime.ofInstant(value, ZoneOffset.UTC)` directly as `TIMESTAMPTZ`.
- Reads request `OffsetDateTime::class.java` via `RowApi.getObject` and convert to `Instant`, with fallback parsing for
  `ZonedDateTime`, `Instant`, `java.sql.Timestamp`, and text representations.
- `PostgresDatabaseClock` uses `InstantTimestamptzColumnType` immediately; feature `Table` definitions adopt
  `timestamptz(...)` incrementally alongside their per-feature vertical slices.

## Consequences

- `Instant` round-trips are invariant to both PostgreSQL session `TimeZone` (`America/New_York`, `Asia/Tokyo`, `UTC`)
  and JVM default timezone, verified by `SchemaV1RealDatabaseTest`.
- Domain models keep `java.time.Instant` without leaking `OffsetDateTime` into feature boundaries.
- Legacy SQL expressions written against naive `TIMESTAMP` (such as `AT TIME ZONE 'UTC'` when writing `TIMESTAMPTZ` or
  formatting `to_char` without UTC projection) must be cleaned up when migrating each feature slice.
