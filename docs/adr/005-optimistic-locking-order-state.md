# ADR-005: Optimistic Locking for Order State Transitions

**Status**: Accepted
**Date**: 2026-11-28
**Deciders**: Parag Nirwan
**Technical Story**: #22

---

## Context
Saga state transitions (PENDING → FRAUD_CHECKED → STOCK_RESERVED → PAID → CONFIRMED) can race:
- Payment callback (PAID) vs Timeout job (CANCELLED)
- Fraud result (REJECTED) vs manual review (APPROVE)

Lost update = order stuck in wrong state.

## Decision
Add `@Version` (Long) to `Order` entity. All state transitions use optimistic locking:
- On conflict: `ObjectOptimisticLockingFailureException` → Spring Retry (3 attempts, exponential backoff)
- After retries exhausted: fail → event goes to DLT

## Consequences
### Positive
- Simple, standard JPA — no custom SQL
- Retry handles brief contention gracefully
- Consistent with stock optimistic strategy (same pattern)

### Negative
- Under high contention (rare for orders), retries add latency
- DLT for "impossible" races — needs monitoring

### Neutral
- Version column auto-managed by JPA

## Alternatives Considered
| Alternative | Why Rejected |
|-------------|--------------|
| Pessimistic locking (`SELECT FOR UPDATE`) | Overkill — order contention is low (one buyer per order). Adds DB lock contention. |
| State machine in DB (CHECK constraint + transition table) | Complex. Optimistic locking is simpler and sufficient. |
| No locking (last write wins) | **Data corruption** — payment succeeds but timeout cancels, or vice versa. Unacceptable. |

## Links
- Implementation: `services/order-service/src/.../Order.java` (`@Version`), `OrderSaga.java` (retry config)
- Related: ADR-001 (Saga), ADR-004 (Stock Locking)