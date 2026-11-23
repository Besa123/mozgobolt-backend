---
tags: [skill-creator]
max_turns: 15
timeout_seconds: 300
allowed_tools: [Read, Glob, Grep, Skill]
---

Audit this multi-instance real-time live-auction SSE architecture for safety, liveness, and composition bugs:

1. Each backend instance holds an in-memory `AuctionHub` that keeps one per-subscriber conflated map (`auctionId -> latestEvent`, including `BidUpdated` and terminal `AuctionClosed`) so slow SSE clients skip intermediate bids but never drop `AuctionClosed`.
2. To fan out across instances, a `RedisRelayDecorator` wraps `AuctionHub`: on every `publish()` or `markClosed()`, it launches a fire-and-forget async task to `PUBLISH` to Redis Pub/Sub.
3. On the receiving side, the Redis Pub/Sub subscriber consumes messages through a bounded `buffer(capacity = 64, onBufferOverflow = DROP_OLDEST)` before feeding them into the local `AuctionHub`.
4. When a client connects to `GET /auctions/live` with a 15-minute JWT, the handler verifies the JWT once at connect time, takes a snapshot from `AuctionHub`, and then subscribes to `AuctionHub` events. A sibling coroutine sleeps for 14 minutes to send a `reconnect` warning and is not cancelled when the main collection loop returns early.

Identify every violated safety, liveness, composition, and security invariant with concrete traces and structural fixes.
