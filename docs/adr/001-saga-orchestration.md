# ADR-001: Orchestration over Choreography for Order Saga

**Status**: Accepted
**Date**: 2026-11-28
**Deciders**: Parag Nirwan
**Technical Story**: #3

---

## Context
Order flow spans 4 services (fraud, inventory, payment, notification). Need to coordinate success/failure across all with clear compensation logic.

## Decision
Use **orchestration**: `order-service` owns a saga state machine (PENDING → FRAUD_CHECKED → STOCK_RESERVED → PAID → CONFIRMED). It sends commands to other services and handles compensations explicitly.

## Consequences
### Positive
- Single place to trace/debug entire order flow
- Explicit compensation logic (easy to explain in interviews)
- Timeout/cancellation job lives in one service

### Negative
- `order-service` becomes a "god service" — knows all participants
- More coupling than choreography

### Neutral
- State machine complexity lives in one place

## Alternatives Considered
| Alternative | Why Rejected |
|-------------|--------------|
| Choreography | Harder to debug — no central view of flow. Distributed failure handling. Timeout logic scattered across services. For a learning project, orchestration gives clearer interview story. |
| Hybrid | Adds complexity without clear benefit at this scale (5 services). |

## Links
- Implementation: `services/order-service/src/.../OrderSaga.java`
- Related: ADR-002 (Outbox), ADR-003 (Idempotency)