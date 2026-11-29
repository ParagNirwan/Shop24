# Shop24

An event-driven e-commerce order platform on Spring Boot and Kafka, with an AI fraud reviewer and a React/TypeScript storefront and admin dashboard.

## Architecture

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

| Service | Port | Database | Responsibility |
|---------|------|----------|----------------|
| `gateway` | 8080 | — | Routing, JWT auth, rate limiting |
| `order-service` | 8081 | `order_db` | Create orders, run saga state machine |
| `inventory-service` | 8082 | `inventory_db` | Reserve / release stock |
| `payment-service` | 8083 | `payment_db` | Simulated payment provider |
| `fraud-service` | 8084 | `fraud_db` | Risk score + LLM explanation |
| `notification-service` | 8085 | `notification_db` | Order emails (MailHog) |

### Order Saga (Orchestrated)

```
PENDING → FRAUD_CHECKED → STOCK_RESERVED → PAID → CONFIRMED
              │                 │            │
              ▼                 ▼            ▼
          REJECTED       CANCELLED   CANCELLED (release stock)
```

- Orchestration (not choreography): single state machine, easy to debug
- Every step has a compensating action (release stock, refund payment)
- Timeout job cancels orders stuck in one state too long

### Kafka Topics

`order.commands`, `inventory.events`, `payment.events`, `fraud.events`, `order.events`, plus a `.DLT` topic for each.

## Tech Stack

- **Backend:** Java 21, Spring Boot 3.5, Spring Data JPA, Spring Kafka, Spring AI, Spring Retry, Flyway
- **Messaging:** Apache Kafka (KRaft mode, no ZooKeeper)
- **Data:** PostgreSQL (one database per service)
- **Frontend:** React 19, TypeScript, Vite, TanStack Query
- **Testing:** JUnit 5, Testcontainers (Postgres + Kafka), k6 for load tests
- **Observability:** OpenTelemetry, Grafana, Tempo, Prometheus
- **Infra:** Docker Compose (local + one small VM), GitHub Actions CI

## Quick Start

### Prerequisites

- Java 21
- Maven 3.9+
- Docker & Docker Compose
- Node.js 20+ (for frontend)

### 1. Start Infrastructure

```bash
docker compose -f infra/docker-compose.yml up -d
```

This starts:
- PostgreSQL (port 5432)
- Kafka (port 9092)
- MailHog (port 1025, UI on 8025)
- Grafana (port 3000)
- Prometheus (port 9090)
- Tempo (port 3200)

### 2. Build All Services

```bash
mvn clean install
```

### 3. Run Services (in separate terminals)

```bash
# Terminal 1: Gateway
mvn spring-boot:run -pl services/gateway

# Terminal 2: Order Service
mvn spring-boot:run -pl services/order-service

# Terminal 3: Inventory Service
mvn spring-boot:run -pl services/inventory-service

# Terminal 4: Payment Service
mvn spring-boot:run -pl services/payment-service

# Terminal 5: Fraud Service
mvn spring-boot:run -pl services/fraud-service

# Terminal 6: Notification Service
mvn spring-boot:run -pl services/notification-service
```

### 4. Run Frontend

```bash
cd frontend
npm install
npm run dev
```

### 5. Verify

- Gateway health: `curl http://localhost:8080/actuator/health`
- MailHog UI: `http://localhost:8025`
- Grafana: `http://localhost:3000` (admin/admin)

## Project Structure

```
Shop24/
├── pom.xml                          # Parent POM (multi-module)
├── libs/
│   └── events/                      # Shared event schemas (Java records + JSON Schema)
├── services/
│   ├── gateway/                     # Spring Cloud Gateway
│   ├── order-service/               # Saga orchestrator
│   ├── inventory-service/           # Stock management
│   ├── payment-service/             # Simulated payments
│   ├── fraud-service/               # AI fraud reviewer
│   └── notification-service/        # Email notifications
├── frontend/                        # React + TypeScript (storefront + admin)
├── load-tests/                      # k6 scripts
├── infra/                           # docker-compose, Grafana dashboards
└── docs/                            # ADRs, benchmarks.md, architecture diagram
```

## Key Engineering Features

### Transactional Outbox
- Business row + outbox row written in **one DB transaction**
- Polling relay publishes outbox rows to Kafka (`SELECT ... FOR UPDATE SKIP LOCKED`)
- Solves the dual-write problem

### Idempotent Consumers
- Every event carries an `eventId`
- Consumers record processed IDs in `processed_events` table (same transaction as side effect)
- Proven by test replaying same event 3 times → single side effect

### Concurrency: Stock Benchmark (Centrepiece)
Config flag `inventory.lock-strategy` switches between:
1. **Optimistic:** `@Version` + Spring Retry with backoff
2. **Pessimistic:** `SELECT ... FOR UPDATE`
3. **Atomic update:** `UPDATE stock SET qty = qty - :n WHERE id = :id AND qty >= :n`

**Benchmark scenarios (k6):**
- Low contention: 1,000 products, random buyers
- Flash sale: 1 product, 10 units, 500 concurrent buyers

**Measure:** throughput, p95 latency, retry count, failed requests, **overselling = must always be 0**

### Failure Handling
- Retries with exponential backoff → dead-letter topic
- Admin UI can view and replay DLT messages
- Failure injection: payment-service has configurable `failure-rate` and `latency-ms`

### Observability
- Single OpenTelemetry trace from HTTP request through every Kafka hop
- Grafana dashboard: orders/min, saga duration, consumer lag, DLT count, LLM latency

## AI: Fraud Service

**Design rule: the LLM is never on the critical path.**

1. Fast deterministic score (rules) decides synchronously: approve, reject, or send to review
2. For review orders, Spring AI produces structured JSON explanation (`riskLevel`, `reasons[]`, `suggestedAction`)
3. Timeout + fallback: if LLM is slow/down, order still goes to review queue with rule-based reasons only
4. Provider configurable: Ollama locally, cloud model in demo
5. Labelled test set (~50 synthetic orders) measures LLM agreement with rules

## Frontend

- **Storefront:** product list, cart, checkout, order status updating live via SSE
- **Admin dashboard:**
  - Order list with **saga timeline** per order (every state change with timestamps)
  - Fraud review queue with AI explanation, approve/reject
  - DLT viewer with replay
  - "Flash sale" button triggers contention scenario live

## Milestones

| # | Milestone | Done When |
|---|-----------|-----------|
| 1 | **Skeleton** – monorepo, Compose, CI, order + inventory services | `docker compose up` runs; CI green with Testcontainers |
| 2 | **Saga happy path** – order → reserve → pay → confirm, outbox relay | End-to-end test passes for one order |
| 3 | **Compensation & failures** – cancel paths, timeouts, retries, DLT, idempotency | Kill-a-service test leaves no inconsistent order |
| 4 | **Concurrency benchmark** – 3 strategies + k6 scenarios | `docs/benchmarks.md` published with numbers, 0 oversells |
| 5 | **Frontend** – storefront + admin with saga timeline and live updates | Full demo flow in browser |
| 6 | **AI fraud-service** – rule score, LLM explanation, fallback, eval set | Review queue shows validated explanations; eval result in README |
| 7 | **Observability & deploy** – OTel traces, Grafana, VM deploy, demo video | Public demo URL + 2-min video + architecture diagram in README |

## Development

### Run Tests

```bash
# All tests
mvn test

# Single service tests
mvn test -pl services/order-service

# Integration tests (require Testcontainers)
mvn verify -pl services/order-service
```

### Generate Event JSON Schemas

```bash
mvn compile -pl libs/events
# Schemas in libs/events/target/classes/schemas/
```

### Database Migrations

Flyway migrations in each service at `src/main/resources/db/migration/`.

```bash
# Run migrations manually
mvn flyway:migrate -pl services/order-service
```

## Documentation

- [Architecture Decision Records](docs/adr/)
- [Benchmarks](docs/benchmarks.md) (after Milestone 4)
- [API Specification](docs/api-spec.md) (planned)

## License

MIT