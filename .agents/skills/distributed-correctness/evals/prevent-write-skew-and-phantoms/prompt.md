---
tags: [skill-creator]
max_turns: 15
timeout_seconds: 300
allowed_tools: [Read, Glob, Grep, Skill]
---

We are implementing two PostgreSQL features on the default isolation level:

1. Conference room booking: before inserting a row into `bookings(id, room_id, start_at, end_at)`, the handler runs:
   `SELECT * FROM bookings WHERE room_id = $1 AND end_at > $2 AND start_at < $3 FOR UPDATE;`
   If it returns 0 rows, it inserts the new booking.
2. On-call roster: invariant is "at least one engineer must remain on call per team shift." When an engineer clicks "go off-call", the handler runs in `REPEATABLE READ`:
   `SELECT count(*) FROM on_call WHERE shift_id = $1 AND active = true;`
   If `count >= 2`, it executes `UPDATE on_call SET active = false WHERE shift_id = $1 AND engineer_id = $2;`.

Explain exactly why BOTH implementations fail under concurrency (with transaction interleavings) and design the strongest, most idiomatic PostgreSQL fixes for each.
