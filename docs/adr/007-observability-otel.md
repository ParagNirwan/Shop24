# ADR-007: OpenTelemetry + W3C Tracecontext for End-to-End Tracing

**Status**: Accepted
**Date**: 2026-11-28
**Deciders**: Parag Nirwan
**Technical Story**: #17

---

## Context
Request flows: Frontend → Gateway → Order → (Kafka) → Inventory/Payment/Fraud/Notification. Need single trace across all hops for debugging and "production experience" CV story.

## Decision
**OpenTelemetry Java Agent** (zero-code instrumentation):
- Attaches to each service JVM: `-javaagent:otel-agent.jar`
- Auto-instruments: Spring MVC, Spring Kafka, JDBC, HTTP client
- **W3C Tracecontext** propagation via Kafka headers (`traceparent`, `tracestate`)
- Exporters: **Tempo** (traces), **Prometheus** (metrics), **Loki** (logs)
- Grafana dashboards provisioned as code

## Consequences
### Positive
- Zero code changes for instrumentation
- Single trace from HTTP request through every Kafka hop
- Industry standard — transfers to any job
- Dashboards as code = reproducible

### Negative
- Agent config via env vars / properties (learning curve)
- Tempo/Prometheus/Loki stack adds infra complexity

### Neutral
- Custom spans for business logic (saga transitions) added manually where valuable

## Alternatives Considered
| Alternative | Why Rejected |
|-------------|--------------|
| Custom correlation IDs (X-Correlation-ID) | Manual propagation everywhere. Error-prone. No standard tooling. |
| Micrometer + Zipkin only | Metrics only, no distributed traces. Zipkin less standard than OTel. |
| Logs only (grep) | Not observability — it's debugging. Doesn't scale. |

## Links
- Implementation: `docker-compose.yml` (OTel collector, Tempo, Prometheus, Grafana), service `Dockerfile` (agent)
- Dashboards: `infra/grafana/dashboards/`
- Related: ADR-001 (Saga — traces show full flow), ADR-002 (Outbox — relay publishes)