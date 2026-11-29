# ADR-002: Transactional Outbox for Reliable Event Publishing

**Status**: Accepted
**Date**: 2026-11-28
**Deciders**: Parag Nirwan
**Technical Story**: #4

---

## Context
When `order-service` creates an order, it must also publish `OrderCreated` event to Kafka. Two operations — DB write + Kafka publish — must succeed or fail together. Dual-write (save then send) risks inconsistency: DB commits, Kafka fails → event lost.

## Decision
Use **transactional outbox**: Same DB transaction writes the business row (order) + an outbox row (event payload). A separate **polling relay** reads unpublished outbox rows (`SELECT ... FOR UPDATE SKIP LOCKED`), publishes to Kafka, marks `published_at`.

## Consequences
### Positive
- Atomicity: order + event in one transaction — no lost events
- Relay is simple, reusable across services
- No external dependencies (Debezium) for Phase 1

### Negative
- Eventual consistency: small delay (poll interval) before event appears in Kafka
- Relay adds operational component to monitor

### Neutral
- Outbox table per service (or shared)

## Alternatives Considered
| Alternative | Why Rejected |
|-------------|--------------|
| Dual write (`save()` then `kafkaTemplate.send()`) | **The dual-write problem**: DB commits, Kafka fails → order exists but no event published. Inconsistency is silent and hard to detect. |
| CDC (Debezium) | Adds operational complexity (connector, schema registry). Overkill for Phase 1. Can migrate later. |
| Kafka Transactions | Requires transactional producer + idempotent consumer. More complex, couples business logic to Kafka. |

## Links
- Implementation: `services/order-service/src/.../OutboxRelay.java`, `outbox` table migration
- Related: ADR-001 (Saga), ADR-003 (Idempotency)