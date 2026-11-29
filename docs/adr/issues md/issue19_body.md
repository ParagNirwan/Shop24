**Goal**: GitHub Actions CI/CD pipeline for build, test, benchmark, and deploy.

## What You'll Learn
- GitHub Actions workflow syntax
- Maven caching for fast builds
- Testcontainers in CI
- Deployment to VM via SSH

## Tasks

### 1. CI Workflow (`.github/workflows/ci.yml`)
```yaml
name: CI

on:
  push:
    branches: [main]
  pull_request:
    branches: [main]

env:
  MAVEN_OPTS: "-Dmaven.repo.local=${{ github.workspace }}/.m2/repository"

jobs:
  build-and-test:
    runs-on: ubuntu-latest
    timeout-minutes: 30
    
    services:
      postgres:
        image: postgres:16
        env:
          POSTGRES_USER: postgres
          POSTGRES_PASSWORD: postgres
          POSTGRES_DB: test_db
        ports:
          - 5432:5432
        options: >-
          --health-cmd "pg_isready -U postgres"
          --health-interval 10s
          --health-timeout 5s
          --health-retries 5

      kafka:
        image: apache/kafka:3.7.0
        env:
          KAFKA_NODE_ID: 1
          KAFKA_LISTENER_SECURITY_PROTOCOL_MAP: CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT
          KAFKA_LISTENERS: PLAINTEXT://0.0.0.0:9092,CONTROLLER://0.0.0.0:9093
          KAFKA_ADVERTISED_LISTENERS: PLAINTEXT://localhost:9092
          KAFKA_CONTROLLER_QUORUM_VOTERS: 1@localhost:9093
          KAFKA_CONTROLLER_LISTENER_NAMES: CONTROLLER
          KAFKA_PROCESS_ROLES: broker,controller
          KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR: 1
          KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR: 1
          KAFKA_TRANSACTION_STATE_LOG_MIN_ISR: 1
          KAFKA_LOG_DIRS: /var/lib/kafka/data
          KAFKA_AUTO_CREATE_TOPICS_ENABLE: "true"
        ports:
          - 9092:9092
        options: >-
          --health-cmd "kafka-broker-api-versions --bootstrap-server localhost:9092"
          --health-interval 10s
          --health-timeout 5s
          --health-retries 5

    steps:
      - name: Checkout
        uses: actions/checkout@v4
      
      - name: Set up JDK 21
        uses: actions/setup-java@v4
        with:
          java-version: '21'
          distribution: 'temurin'
          cache: maven
      
      - name: Cache Maven dependencies
        uses: actions/cache@v4
        with:
          path: ~/.m2/repository
          key: ${{ runner.os }}-maven-${{ hashFiles('**/pom.xml') }}
          restore-keys: |
            ${{ runner.os }}-maven-
      
      - name: Build with Maven
        run: mvn clean install -B -DskipTests
      
      - name: Run Unit Tests
        run: mvn test -B -Dtest=*UnitTest
        env:
          SPRING_DATASOURCE_URL: jdbc:postgresql://localhost:5432/test_db
          SPRING_KAFKA_BOOTSTRAP_SERVERS: localhost:9092
      
      - name: Run Integration Tests
        run: mvn test -B -Dtest=*IntegrationTest
        env:
          SPRING_DATASOURCE_URL: jdbc:postgresql://localhost:5432/test_db
          SPRING_KAFKA_BOOTSTRAP_SERVERS: localhost:9092
      
      - name: Frontend Type Check & Lint
        working-directory: frontend/storefront
        run: |
          npm ci
          npm run typecheck
          npm run lint
      
      - name: Frontend Build
        working-directory: frontend/storefront
        run: npm run build
```

### 2. Benchmark Workflow (`.github/workflows/benchmark.yml`)
```yaml
name: Benchmark

on:
  workflow_dispatch:
    inputs:
      strategy:
        description: 'Locking strategy to test'
        required: true
        type: choice
        options:
          - OPTIMISTIC
          - PESSIMISTIC
          - ATOMIC_UPDATE
      scenario:
        description: 'Scenario to run'
        required: true
        type: choice
        options:
          - low-contention
          - flash-sale

jobs:
  benchmark:
    runs-on: ubuntu-latest
    timeout-minutes: 60
    
    steps:
      - name: Checkout
        uses: actions/checkout@v4
      
      - name: Set up JDK 21
        uses: actions/setup-java@v4
        with:
          java-version: '21'
          distribution: 'temurin'
          cache: maven
      
      - name: Start Infrastructure
        run: |
          docker compose -f infra/docker-compose.yml up -d
          sleep 30  # Wait for services
      
      - name: Build Services
        run: mvn clean install -B -DskipTests -pl services/inventory-service,services/order-service,services/payment-service,services/fraud-service,services/gateway
      
      - name: Deploy Test Stack
        run: |
          # Start services with test config
          cd services/inventory-service
          SPRING_PROFILES_ACTIVE=test INVENTORY_LOCK_STRATEGY=${{ github.event.inputs.strategy }} mvn spring-boot:run &
          # ... start other services
          sleep 60
      
      - name: Load Test Data
        run: |
          # Run benchmark data loader
          java -jar services/inventory-service/target/inventory-service.jar benchmark-data
      
      - name: Run k6 Benchmark
        uses: grafana/k6-action@v0.2.0
        with:
          filename: load-tests/scenarios/${{ github.event.inputs.scenario }}.js
          env: BASE_URL=http://localhost:8080
        env:
          K6_OUT: json=benchmark-results.json
      
      - name: Upload Results
        uses: actions/upload-artifact@v4
        with:
          name: benchmark-${{ github.event.inputs.strategy }}-${{ github.event.inputs.scenario }}
          path: benchmark-results.json
      
      - name: Generate Report
        run: |
          # Parse results and create markdown
          ./load-tests/generate-report.sh
      
      - name: Upload Report
        uses: actions/upload-artifact@v4
        with:
          name: benchmarks-report
          path: docs/benchmarks.md
```

### 3. Deploy Workflow (`.github/workflows/deploy.yml`)
```yaml
name: Deploy

on:
  push:
    branches: [main]
  workflow_dispatch:

jobs:
  build-and-push:
    runs-on: ubuntu-latest
    outputs:
      image-tag: ${{ steps.meta.outputs.tags }}
    steps:
      - name: Checkout
        uses: actions/checkout@v4
      
      - name: Set up Docker Buildx
        uses: docker/setup-buildx-action@v3
      
      - name: Login to GHCR
        uses: docker/login-action@v3
        with:
          registry: ghcr.io
          username: ${{ github.actor }}
          password: ${{ secrets.GITHUB_TOKEN }}
      
      - name: Extract metadata
        id: meta
        uses: docker/metadata-action@v5
        with:
          images: ghcr.io/${{ github.repository }}/order-service
          tags: |
            type=ref,event=branch
            type=sha
      
      - name: Build and push order-service
        uses: docker/build-push-action@v5
        with:
          context: services/order-service
          push: true
          tags: ${{ steps.meta.outputs.tags }}
          cache-from: type=gha
          cache-to: type=gha,mode=max
      
      # Repeat for each service...

  deploy:
    needs: build-and-push
    runs-on: ubuntu-latest
    if: github.ref == 'refs/heads/main'
    environment: production
    steps:
      - name: Checkout
        uses: actions/checkout@v4
      
      - name: Deploy to VM
        uses: appleboy/ssh-action@v1
        with:
          host: ${{ secrets.VM_HOST }}
          username: ${{ secrets.VM_USER }}
          key: ${{ secrets.VM_SSH_KEY }}
          script: |
            cd /opt/shop24
            docker compose -f infra/docker-compose.yml -f infra/docker-compose.observability.yml pull
            docker compose -f infra/docker-compose.yml -f infra/docker-compose.observability.yml up -d
            docker image prune -f
```

### 4. Dependabot (`.github/dependabot.yml`)
```yaml
version: 2
updates:
  - package-ecosystem: "maven"
    directory: "/"
    schedule:
      interval: "weekly"
      day: "monday"
      time: "06:00"
    open-pull-requests-limit: 10
    labels:
      - "dependencies"
      - "maven"
    groups:
      spring-boot:
        patterns:
          - "org.springframework.boot*"
        update-types:
          - "minor"
          - "patch"
      testing:
        patterns:
          - "org.testcontainers*"
          - "org.junit*"
        update-types:
          - "minor"
          - "patch"

  - package-ecosystem: "npm"
    directory: "/frontend/storefront"
    schedule:
      interval: "weekly"
      day: "monday"
      time: "06:00"
    open-pull-requests-limit: 10
    labels:
      - "dependencies"
      - "npm"
```

### 5. Required Secrets (GitHub Repository Settings)
```
VM_HOST: your-vm-ip
VM_USER: ubuntu
VM_SSH_KEY: private-key-for-vm
OPENAI_API_KEY: sk-... (for fraud LLM)
GITHUB_TOKEN: (auto-provided)
```

## Acceptance Criteria
- [ ] CI runs on every PR and push to main
- [ ] Maven dependencies cached
- [ ] Testcontainers Postgres + Kafka work in CI
- [ ] Unit + integration tests run
- [ ] Frontend typecheck + lint + build
- [ ] Benchmark workflow runs manually with strategy/scenario inputs
- [ ] Benchmark results uploaded as artifacts
- [ ] Deploy workflow builds Docker images, pushes to GHCR
- [ ] Deploy workflow SSHes to VM and runs docker compose
- [ ] Dependabot creates weekly PRs for Maven + npm updates