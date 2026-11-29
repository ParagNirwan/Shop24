# ADR-003: Hybrid Idempotency — Natural + Processed Events Table

**Status**: Accepted
**Date**: 2026-11-28
**Deciders**: Parag Nirwan
**Technical Story**: #9

---

## Context
Kafka provides *at-least-once* delivery. Consumers may process the same event multiple times (retries, rebalances, restarts). Need *exactly-once* semantics for business operations.

## Decision
**Hybrid approach** — use the right tool per operation:

| Operation | Pattern | Why |
|-----------|---------|-----|
| Stock reservation | **Natural idempotency** — atomic `UPDATE stock SET qty = qty - :n WHERE id = :id AND qty >= :n` | Single SQL, no lock, no retry, check row count = 1 |
| Payment, Fraud check, Notification | **Processed events table** — `processed_events(event_id PK, processed_at)` checked + inserted in SAME transaction as business logic | External calls (payment provider, LLM) can't be made naturally idempotent |

## Consequences
### Positive
- Learns both patterns — valuable interview breadth
- Stock path is lock-free, high throughput (Strategy 3)
- Explicit deduplication where needed

### Negative
- Two patterns to maintain, test, explain
- `processed_events` table grows — needs cleanup strategy (later)

### Neutral
- Every event carries `eventId` (UUID) — required for both patterns

## Alternatives Considered
| Alternative | Why Rejected |
|-------------|--------------|
| Processed events table for everything | Works but overkill for stock — adds DB write + lock contention on hot path. Atomic UPDATE is simpler and faster. |
| Natural idempotency for everything | Payment/fraud/notification involve external side effects (charge card, call LLM, send email). Can't easily make "charge card" idempotent without provider support. |
| Kafka exactly-once semantics (transactions) | Couples business logic to Kafka. Complex setup. Doesn't solve external side effects. |

## Links
- Implementation: `services/inventory-service` (atomic UPDATE), `services/payment-service` (processed_events)
- Related: ADR-002 (Outbox), ADR-004 (Locking Strategies)