# ADR-004: Three Stock Locking Strategies — Configurable, Benchmarked

**Status**: Accepted
**Date**: 2026-11-28
**Deciders**: Parag Nirwan
**Technical Story**: #10, #11

---

## Context
Stock reservation is the hottest path. Under flash sale (1 product, 10 units, 500 concurrent buyers), locking strategy determines throughput and correctness (zero overselling).

## Decision
Implement **three strategies** behind config flag `inventory.lock-strategy`:

| Strategy | Mechanism | Best For |
|----------|-----------|----------|
| **OPTIMISTIC** | `@Version` on `Stock` entity + Spring Retry with exponential backoff on `ObjectOptimisticLockingFailureException` | Low contention, many products, few buyers per product |
| **PESSIMISTIC** | `SELECT ... FOR UPDATE` (JPA `@Lock(PESSIMISTIC_WRITE)`) — locks row in DB transaction | Medium contention, need strong consistency |
| **ATOMIC_UPDATE** | Single SQL: `UPDATE stock SET qty = qty - :n WHERE id = :id AND qty >= :n` — check row count = 1 | **Flash sale** — highest throughput, zero lock contention, naturally idempotent |

All three **guarantee zero overselling** (verified by k6 tests).

## Consequences
### Positive
- Centerpiece benchmark: real numbers for CV ("atomic update reached X× throughput of optimistic")
- Teaches when each strategy wins/loses
- Config flag = no code change to switch

### Negative
- Three implementations to maintain, test
- Benchmark infrastructure (k6, scenarios) required

### Neutral
- Optimistic locking also used for **order state transitions** (ADR-005)

## Alternatives Considered
| Alternative | Why Rejected |
|-------------|--------------|
| Only optimistic locking | Loses badly under flash sale (high retry rate, low throughput). Misses the benchmark story. |
| Only atomic update | Works but doesn't teach the tradeoffs. Interviewers ask "when would you use optimistic?" |
| Distributed lock (Redis, ZooKeeper) | Adds infrastructure. DB-based strategies sufficient for this scale. |

## Links
- Implementation: `services/inventory-service/src/.../StockReservationStrategy.java` + 3 implementations
- Benchmarks: `load-tests/`, `docs/benchmarks.md`
- Related: ADR-003 (Idempotency), ADR-005 (Order State Locking)