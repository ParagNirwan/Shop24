# Shop24 – Project Plan

An event-driven e-commerce order platform on Spring Boot and Kafka, with an AI fraud reviewer and a React/TypeScript storefront and admin dashboard.

## 1. Why this project

Docket already shows RAG, documents, hybrid search and GKE. Shop24 has to show what Docket does not: **distributed systems, concurrency, failure handling and measured performance**. Every feature below exists to produce a CV bullet or an interview story backed by numbers.

| Gap on the CV today | How Shop24 closes it |
|---|---|
| No Kafka / messaging | Kafka between all services, retries, dead-letter topics |
| No distributed transactions | Orchestrated saga + transactional outbox |
| No concurrency evidence | 3 stock-locking strategies, load-tested and compared |
| "No production experience" | Failure injection, tracing, dashboards, published benchmarks |

## 2. Tech stack

- **Backend:** Java 21, Spring Boot 3.5, Spring Data JPA, Spring Kafka, Spring AI, Spring Retry, Flyway
- **Messaging:** Apache Kafka (KRaft mode, no ZooKeeper)
- **Data:** PostgreSQL, one database per service
- **Frontend:** React 19, TypeScript, Vite, TanStack Query
- **Testing:** JUnit 5, Testcontainers (Postgres + Kafka), k6 for load tests
- **Observability:** OpenTelemetry, Grafana, Tempo, Prometheus
- **Infra:** Docker Compose (local + one small VM), GitHub Actions CI

## 3. Architecture

```
React storefront / admin
        │ REST + SSE
        ▼
   API Gateway (Spring Cloud Gateway, JWT)
        │
        ▼
  order-service  ── saga orchestrator ──┐
        │ outbox → Kafka                 │
        ▼                                ▼
inventory-service   payment-service   fraud-service (AI)
        │                │                 │
        └──── Kafka events ────────────────┘
                         ▼
              notification-service
```

### Services

| Service | Responsibility | Owns |
|---|---|---|
| `order-service` | Create orders, run the saga state machine | `orders`, `order_events`, `outbox` |
| `inventory-service` | Reserve / release stock | `products`, `stock`, `reservations` |
| `payment-service` | Simulated payment provider with configurable failure rate and latency | `payments` |
| `fraud-service` | Risk score + LLM explanation, review queue | `fraud_checks` |
| `notification-service` | Order emails (MailHog locally) | – |
| `gateway` | Routing, JWT auth, rate limiting | – |

### Order saga (orchestrated)

```
PENDING → FRAUD_CHECKED → STOCK_RESERVED → PAID → CONFIRMED
              │                 │            │
              ▼                 ▼            ▼
          REJECTED       CANCELLED   CANCELLED (release stock)
```

- Orchestration rather than choreography: the whole flow is in one state machine, so it's easy to explain and debug.
- Every step has a compensating action (release stock, refund payment).
- A timeout job cancels orders stuck in one state too long.

### Kafka topics

`order.commands`, `inventory.events`, `payment.events`, `fraud.events`, `order.events`, plus a `.DLT` topic for each.

## 4. Key engineering features

### 4.1 Transactional outbox
- The business row and the outbox row are written in **one DB transaction**; a relay publishes outbox rows to Kafka.
- Phase 1: a polling relay using `SELECT ... FOR UPDATE SKIP LOCKED`. Optional later: Debezium CDC.
- Interview point: why not just call `kafkaTemplate.send()` after `save()`? (the dual-write problem).

### 4.2 Idempotent consumers
- Every event carries an `eventId`; consumers record processed IDs in a `processed_events` table in the same transaction as their side effect.
- Proven by a test that replays the same event 3 times and asserts a single side effect.

### 4.3 Concurrency: the stock benchmark (centrepiece)
A config flag `inventory.lock-strategy` switches between:
1. **Optimistic:** `@Version` on `Stock` + Spring Retry with backoff
2. **Pessimistic:** `SELECT ... FOR UPDATE`
3. **Atomic update:** `UPDATE stock SET qty = qty - :n WHERE id = :id AND qty >= :n`

**Benchmark scenarios (k6):**
- Low contention: 1,000 products, random buyers
- Flash sale: 1 product, 10 units, 500 concurrent buyers

**Measure:** throughput, p95 latency, retry count, failed requests, and **overselling = must always be 0**.
Results go into `docs/benchmarks.md` with charts. Optimistic locking also protects **order state changes** (e.g. "payment succeeded" racing with "timeout cancel").

### 4.4 Failure handling
- Retries with exponential backoff, then a dead-letter topic; admin UI can view and replay DLT messages.
- Failure injection: payment-service has configurable `failure-rate` and `latency-ms`; test killing a service mid-saga and show the order still ends in a consistent state.

### 4.5 Observability
- A single OpenTelemetry trace from the HTTP request through every Kafka hop.
- Grafana dashboard: orders/min, saga duration, consumer lag, DLT count, LLM latency.

## 5. AI: fraud-service

**Design rule: the LLM is never on the critical path.**

1. A **fast deterministic score** (rules: order value vs. history, new account, many orders in a short window, mismatched addresses) decides synchronously: approve, reject or send to review.
2. For orders sent to review, **Spring AI** produces a structured JSON explanation (`riskLevel`, `reasons[]`, `suggestedAction`), validated against a schema.
3. Timeout + fallback: if the LLM is slow or down, the order still goes to the review queue with the rule-based reasons only.
4. Provider is configurable: Ollama locally, a cloud model in the demo.
5. A small labelled test set (~50 synthetic orders) measures how often the LLM explanation agrees with the rules, and the result is reported in the README.

Interview point: why the LLM explains decisions but doesn't make them (latency, cost, determinism, auditability).

## 6. Frontend (React + TypeScript)

- **Storefront:** product list, cart, checkout, order status updating live via SSE.
- **Admin dashboard:**
  - Order list with a **saga timeline** per order (every state change with timestamps)
  - Fraud review queue with the AI explanation, approve/reject
  - DLT viewer with replay
  - "Flash sale" button that triggers the contention scenario live in a demo

## 7. Milestones

| # | Milestone | Done when |
|---|---|---|
| 1 | **Skeleton** – monorepo, Compose (Postgres, Kafka), CI, order + inventory services | `docker compose up` runs; CI green with Testcontainers |
| 2 | **Saga happy path** – order → reserve → pay → confirm, outbox relay | End-to-end test passes for one order |
| 3 | **Compensation & failures** – cancel paths, timeouts, retries, DLT, idempotency | Kill-a-service test leaves no inconsistent order |
| 4 | **Concurrency benchmark** – 3 strategies + k6 scenarios | `docs/benchmarks.md` published with numbers, 0 oversells |
| 5 | **Frontend** – storefront + admin with saga timeline and live updates | Full demo flow in the browser |
| 6 | **AI fraud-service** – rule score, LLM explanation, fallback, eval set | Review queue shows validated explanations; eval result in README |
| 7 | **Observability & deploy** – OTel traces, Grafana, VM deploy, demo video | Public demo URL + 2-min video + architecture diagram in README |

Push after every milestone so the commit history shows steady progress.

## 8. Repo layout

```
Shop24/
├── services/
│   ├── gateway/
│   ├── order-service/
│   ├── inventory-service/
│   ├── payment-service/
│   ├── fraud-service/
│   └── notification-service/
├── libs/events/          # shared event schemas (records + JSON schema)
├── frontend/             # React + TS (storefront + admin)
├── load-tests/           # k6 scripts
├── infra/                # docker-compose, Grafana dashboards
└── docs/                 # ADRs, benchmarks.md, architecture diagram
```

Write short ADRs for the big decisions: orchestration vs choreography, outbox vs dual write, locking strategy, LLM off the critical path.

## 9. Out of scope (on purpose)

- Real payment provider, real shipping, product search, recommendations
- Kubernetes (Docket already shows GKE; Compose keeps attention on the distributed-systems logic)
- Multi-region, event sourcing

## 10. CV bullets (fill in real numbers only after measuring)

- Built an event-driven order platform with Java 21, Spring Boot and Kafka across 5 services, using an orchestrated saga with compensating transactions and a transactional outbox.
- Benchmarked optimistic, pessimistic and atomic-update stock reservation under a 500-user flash sale with k6; atomic update reached **X×** the throughput of optimistic locking with zero overselling.
- Made Kafka consumers idempotent and added retries with dead-letter topics; failure-injection tests show orders stay consistent when a service crashes mid-saga.
- Added an AI fraud reviewer with Spring AI that returns schema-validated explanations, kept off the critical path with timeout fallback; agreement with rule decisions **Y%** on a labelled test set.
- Traced requests end-to-end across Kafka with OpenTelemetry and Grafana; React 19 + TypeScript admin shows live saga timelines via SSE.

## 11. Interview questions to be ready for

- Why can `@Version` not prevent a race between two services?
- What happens if the outbox relay publishes twice? (at-least-once delivery → idempotent consumers)
- Orchestration vs choreography: when would you switch?
- How do you handle a message that always fails? (DLT, alerting, replay)
- Why did optimistic locking lose the flash-sale benchmark, and when would it win?
- Why isn't the LLM allowed to reject orders on its own?
