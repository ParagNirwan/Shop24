**Goal**: End-to-end distributed tracing, metrics, and dashboards. Deploy to VM with public demo URL.

## What You'll Learn
- OpenTelemetry Java Agent (zero-code instrumentation)
- W3C Tracecontext propagation through Kafka
- Grafana dashboards as code
- Single VM deployment with Docker Compose

## Tasks

### 1. OpenTelemetry Java Agent Setup
```dockerfile
# In each service Dockerfile
FROM eclipse-temurin:21-jre

# Download OTel agent
ADD https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/latest/download/opentelemetry-javaagent.jar /otel/opentelemetry-javaagent.jar

ENV JAVA_TOOL_OPTIONS="-javaagent:/otel/opentelemetry-javaagent.jar"
ENV OTEL_EXPORTER_OTLP_ENDPOINT=http://otel-collector:4317
ENV OTEL_SERVICE_NAME=order-service
ENV OTEL_RESOURCE_ATTRIBUTES=service.name=order-service,deployment.environment=production
ENV OTEL_PROPAGATORS=tracecontext,baggage
ENV OTEL_TRACES_SAMPLER=always_on
```

### 2. Docker Compose with Observability Stack
```yaml
# infra/docker-compose.observability.yml
version: '3.8'

services:
  # ... existing services ...

  otel-collector:
    image: otel/opentelemetry-collector-contrib:0.110.0
    command: ["--config=/etc/otel-collector-config.yaml"]
    volumes:
      - ./otel-collector-config.yaml:/etc/otel-collector-config.yaml
    ports:
      - "4317:4317"  # OTLP gRPC
      - "4318:4318"  # OTLP HTTP
      - "8888:8888"  # Prometheus metrics
    depends_on: [tempo, prometheus]

  tempo:
    image: grafana/tempo:2.5.0
    command: ["-config.file=/etc/tempo.yaml"]
    volumes:
      - ./tempo.yaml:/etc/tempo.yaml
      - tempo_data:/var/tempo
    ports:
      - "3200:3200"  # Tempo HTTP
      - "9096:9096"  # Tempo gRPC

  prometheus:
    image: prom/prometheus:v2.52.0
    command:
      - "--config.file=/etc/prometheus/prometheus.yml"
      - "--storage.tsdb.path=/prometheus"
    volumes:
      - ./prometheus.yml:/etc/prometheus/prometheus.yml
      - prometheus_data:/prometheus
    ports:
      - "9090:9090"

  grafana:
    image: grafana/grafana:10.3.0
    environment:
      - GF_SECURITY_ADMIN_USER=admin
      - GF_SECURITY_ADMIN_PASSWORD=admin
      - GF_USERS_ALLOW_SIGN_UP=false
    volumes:
      - ./grafana/dashboards:/etc/grafana/provisioning/dashboards
      - ./grafana/datasources:/etc/grafana/provisioning/datasources
      - grafana_data:/var/lib/grafana
    ports:
      - "3000:3000"
    depends_on: [prometheus, tempo]

  loki:
    image: grafana/loki:2.9.0
    command: ["-config.file=/etc/loki/local-config.yaml"]
    ports:
      - "3100:3100"

volumes:
  tempo_data:
  prometheus_data:
  grafana_data:
```

### 3. OTel Collector Config (`infra/otel-collector-config.yaml`)
```yaml
receivers:
  otlp:
    protocols:
      grpc:
      http:

processors:
  batch:
    timeout: 1s
    send_batch_size: 1024
  memory_limiter:
    check_interval: 1s
    limit_mib: 512

exporters:
  otlp/tempo:
    endpoint: tempo:4317
    tls:
      insecure: true
  prometheus:
    endpoint: "0.0.0.0:8888"

service:
  pipelines:
    traces:
      receivers: [otlp]
      processors: [memory_limiter, batch]
      exporters: [otlp/tempo]
    metrics:
      receivers: [otlp]
      processors: [memory_limiter, batch]
      exporters: [prometheus]
```

### 4. Tempo Config (`infra/tempo.yaml`)
```yaml
server:
  http_listen_port: 3200
  grpc_listen_port: 9096

distributor:
  receivers:
    otlp:
      protocols:
        grpc:
        http:

ingester:
  trace_idle_period: 10s
  max_block_bytes: 1_000_000
  max_block_duration: 5m

compactor:
  compaction:
    block_retention: 1h

storage:
  trace:
    backend: local
    local:
      path: /var/tempo
```

### 5. Prometheus Config (`infra/prometheus.yml`)
```yaml
global:
  scrape_interval: 15s

scrape_configs:
  - job_name: 'otel-collector'
    static_configs:
      - targets: ['otel-collector:8888']
  
  - job_name: 'gateway'
    static_configs:
      - targets: ['gateway:8080']
    metrics_path: '/actuator/prometheus'
  
  - job_name: 'order-service'
    static_configs:
      - targets: ['order-service:8081']
    metrics_path: '/actuator/prometheus'
  
  # ... repeat for each service

  - job_name: 'kafka'
    static_configs:
      - targets: ['kafka:9092']
```

### 6. Grafana Datasources (`infra/grafana/datasources/datasources.yaml`)
```yaml
apiVersion: 1

datasources:
  - name: Prometheus
    type: prometheus
    url: http://prometheus:9090
    access: proxy
    isDefault: true
    editable: false

  - name: Tempo
    type: tempo
    url: http://tempo:3200
    access: proxy
    editable: false
```

### 7. Grafana Dashboards (`infra/grafana/dashboards/`)
```yaml
# dashboards/dashboard-provider.yaml
apiVersion: 1

providers:
  - name: 'Shop24'
    folder: 'Shop24'
    type: file
    options:
      path: /etc/grafana/provisioning/dashboards
```

**Dashboard 1: Orders Overview** (`orders-overview.json`)
```json
{
  "title": "Shop24 - Orders Overview",
  "panels": [
    {
      "title": "Orders per Minute",
      "type": "graph",
      "targets": [{"expr": "rate(http_server_requests_seconds_count{uri=\"/api/orders\"}[1m])"}]
    },
    {
      "title": "Saga Duration (p50, p95, p99)",
      "type": "graph",
      "targets": [
        {"expr": "histogram_quantile(0.50, rate(saga_duration_seconds_bucket[5m]))", "legendFormat": "p50"},
        {"expr": "histogram_quantile(0.95, rate(saga_duration_seconds_bucket[5m]))", "legendFormat": "p95"},
        {"expr": "histogram_quantile(0.99, rate(saga_duration_seconds_bucket[5m]))", "legendFormat": "p99"}
      ]
    },
    {
      "title": "Orders by State",
      "type": "piechart",
      "targets": [{"expr": "orders_by_state"}]
    }
  ]
}
```

**Dashboard 2: Kafka & Consumers** (`kafka-consumers.json`)
```json
{
  "title": "Shop24 - Kafka Consumers",
  "panels": [
    {
      "title": "Consumer Lag per Topic",
      "type": "graph",
      "targets": [{"expr": "kafka_consumergroup_lag", "legendFormat": "{{topic}}"}]
    },
    {
      "title": "DLT Count per Topic",
      "type": "stat",
      "targets": [{"expr": "kafka_topic_partition_current_offset{topic=~\".*\\.DLT\"}"}]
    },
    {
      "title": "Messages In/Out per Second",
      "type": "graph",
      "targets": [
        {"expr": "rate(kafka_server_brokertopicmetrics_messagesinpersec_total[1m])", "legendFormat": "In"},
        {"expr": "rate(kafka_server_brokertopicmetrics_bytesoutpersec_total[1m])", "legendFormat": "Out"}
      ]
    }
  ]
}
```

**Dashboard 3: LLM Metrics** (`llm-metrics.json`)
```json
{
  "title": "Shop24 - LLM Fraud Explanation",
  "panels": [
    {
      "title": "LLM Latency (p50, p95)",
      "type": "graph",
      "targets": [
        {"expr": "histogram_quantile(0.50, rate(llm_duration_seconds_bucket[5m]))", "legendFormat": "p50"},
        {"expr": "histogram_quantile(0.95, rate(llm_duration_seconds_bucket[5m]))", "legendFormat": "p95"}
      ]
    },
    {
      "title": "LLM Fallback Rate",
      "type": "graph",
      "targets": [{"expr": "rate(llm_fallback_total[5m])"}]
    },
    {
      "title": "LLM Agreement with Rules",
      "type": "stat",
      "targets": [{"expr": "llm_agreement_rate"}]
    }
  ]
}
```

### 8. Custom Metrics in Services
```java
@Component
public class SagaMetrics {
    
    private final MeterRegistry meterRegistry;
    private final Timer sagaDuration;
    private final Counter ordersCreated;
    private final Counter ordersConfirmed;
    private final Counter ordersCancelled;
    private final Counter dltMessages;
    
    public SagaMetrics(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
        this.sagaDuration = Timer.builder("saga.duration")
            .description("Saga completion duration")
            .register(meterRegistry);
        this.ordersCreated = Counter.builder("orders.created").register(meterRegistry);
        this.ordersConfirmed = Counter.builder("orders.confirmed").register(meterRegistry);
        this.ordersCancelled = Counter.builder("orders.cancelled").register(meterRegistry);
        this.dltMessages = Counter.builder("kafka.dlt.messages").register(meterRegistry);
    }
    
    public void recordSagaDuration(Duration duration) {
        sagaDuration.record(duration);
    }
    
    public void incrementCreated() { ordersCreated.increment(); }
    public void incrementConfirmed() { ordersConfirmed.increment(); }
    public void incrementCancelled() { ordersCancelled.increment(); }
    public void incrementDlt() { dltMessages.increment(); }
}
```

### 9. VM Deployment (Single VM)
```bash
# On VM (Ubuntu 22.04)
# 1. Install Docker & Docker Compose
curl -fsSL https://get.docker.com | sh
sudo usermod -aG docker $USER

# 2. Clone repo
git clone https://github.com/ParagNirwan/Shop24.git
cd Shop24

# 3. Create production env file
cat > .env.prod << EOF
SPRING_PROFILES_ACTIVE=prod
POSTGRES_PASSWORD=changeme
OPENAI_API_KEY=your-key
EOF

# 4. Deploy with observability
docker compose -f infra/docker-compose.yml -f infra/docker-compose.observability.yml --env-file .env.prod up -d

# 5. Set up Caddy for HTTPS (auto Let's Encrypt)
# Caddyfile:
# shop24.yourdomain.com {
#     reverse_proxy localhost:8080
# }
```

### 10. Demo Video Script (2 minutes)
```
0:00-0:15  Intro: "Shop24 - Event-driven order platform with Kafka, Saga, AI fraud review"
0:15-0:45  Place order -> Watch saga timeline live in admin (PENDING -> CONFIRMED)
0:45-1:15  Show fraud review queue with AI explanation
1:15-1:45  Trigger flash sale -> Show benchmark results (atomic update wins)
1:45-2:00  Show Grafana dashboards (traces, metrics, DLT)
```

## Acceptance Criteria
- [ ] OTel Java agent on all services
- [ ] Single trace from frontend → gateway → all services via Kafka
- [ ] Grafana dashboards: Orders/min, Saga duration, Consumer lag, DLT count, LLM latency
- [ ] Prometheus scraping all services
- [ ] Loki collecting logs
- [ ] VM deployed with HTTPS
- [ ] Public demo URL works
- [ ] 2-minute demo video recorded and linked in README
- [ ] Architecture diagram in README (Mermaid)