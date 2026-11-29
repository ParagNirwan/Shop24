**Goal**: Write k6 load tests for two scenarios and generate a benchmark report with real numbers.

## What You'll Learn
- k6 scripting for load testing
- Running benchmarks against different configurations
- Analyzing and presenting performance data

## Two Scenarios (from ADR-004)

### Scenario 1: Low Contention
- 1,000 products in database
- 100 virtual users (VUs)
- Each VU picks random product, places order
- Ramp: 0 → 100 VUs over 30s, sustain 60s
- Expected: All strategies perform similarly

### Scenario 2: Flash Sale (The Stress Test)
- 1 product, 10 units stock
- 500 VUs all hammering the same product
- Ramp: 0 → 500 VUs in 5s, sustain 30s
- Expected: Atomic UPDATE wins, Optimistic struggles

## Tasks

### 1. k6 Script Structure
```
load-tests/
├── package.json (optional, for k6 modules)
├── scenarios/
│   ├── low-contention.js
│   └── flash-sale.js
├── lib/
│   ├── helpers.js
│   └── test-data.js
└── run-benchmarks.sh
```

### 2. Shared Helpers (`load-tests/lib/helpers.js`)
```javascript
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';

// Custom metrics
export const ordersCreated = new Counter('orders_created');
export const orderErrors = new Rate('order_errors');
export const orderLatency = new Trend('order_latency');
export const oversellCount = new Counter('oversell_count');

export const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';  // Gateway

export function createOrder(productId, quantity = 1) {
    const payload = JSON.stringify({
        customerId: `customer-${__VU}-${__ITER}`,
        totalAmount: 99.99,
        items: [{ productId, quantity }]
    });
    
    const params = {
        headers: { 'Content-Type': 'application/json' },
        timeout: '30s'
    };
    
    const startTime = new Date();
    const res = http.post(`${BASE_URL}/api/orders`, payload, params);
    const latency = new Date() - startTime;
    
    orderLatency.add(latency);
    
    const success = check(res, {
        'status is 202': (r) => r.status === 202,
        'has orderId': (r) => r.json('orderId') !== undefined,
    });
    
    if (success) {
        ordersCreated.add(1);
        return res.json('orderId');
    } else {
        orderErrors.add(1);
        if (res.status === 409 || res.body.includes('insufficient')) {
            oversellCount.add(1);
        }
        return null;
    }
}

export function getOrderStatus(orderId) {
    const res = http.get(`${BASE_URL}/api/orders/${orderId}`);
    return res.status === 200 ? res.json() : null;
}
```

### 3. Low Contention Scenario (`load-tests/scenarios/low-contention.js`)
```javascript
import { createOrder, getOrderStatus, ordersCreated, orderErrors, orderLatency, oversellCount, BASE_URL } from '../lib/helpers.js';

export const options = {
    scenarios: {
        low_contention: {
            executor: 'ramping-vus',
            startVUs: 0,
            stages: [
                { duration: '30s', target: 100 },  // Ramp up
                { duration: '60s', target: 100 },  // Sustain
                { duration: '30s', target: 0 },    // Ramp down
            ],
            gracefulRampDown: '10s',
        },
    },
    thresholds: {
        'order_errors': ['rate<0.01'],  // <1% errors
        'order_latency': ['p(95)<500'], // p95 < 500ms
        'oversell_count': ['count==0'], // ZERO oversells
    },
};

const PRODUCT_IDS = Array.from({ length: 1000 }, (_, i) => `product-${i + 1}`);

export default function () {
    // Pick random product
    const productId = PRODUCT_IDS[Math.floor(Math.random() * PRODUCT_IDS.length)];
    
    const orderId = createOrder(productId, 1);
    
    if (orderId) {
        // Poll for completion (optional)
        for (let i = 0; i < 10; i++) {
            sleep(1);
            const order = getOrderStatus(orderId);
            if (order && ['CONFIRMED', 'REJECTED', 'CANCELLED'].includes(order.state)) {
                break;
            }
        }
    }
    
    sleep(Math.random() * 2);  // Think time
}

export function handleSummary(data) {
    return {
        'stdout': textSummary(data, { indent: ' ', enableColors: true }),
        'summary.json': JSON.stringify(data),
    };
}

function textSummary(data, options) {
    // Simple text summary
    return `Low Contention Test Complete\n${JSON.stringify(data.metrics, null, 2)}`;
}
```

### 4. Flash Sale Scenario (`load-tests/scenarios/flash-sale.js`)
```javascript
import { createOrder, getOrderStatus, ordersCreated, orderErrors, orderLatency, oversellCount, BASE_URL } from '../lib/helpers.js';

export const options = {
    scenarios: {
        flash_sale: {
            executor: 'ramping-vus',
            startVUs: 0,
            stages: [
                { duration: '5s', target: 500 },   // Ramp up FAST
                { duration: '30s', target: 500 },  // Sustain
                { duration: '10s', target: 0 },    // Ramp down
            ],
            gracefulRampDown: '5s',
        },
    },
    thresholds: {
        'order_errors': ['rate<0.5'],   // Expect many "out of stock" errors (not bugs)
        'order_latency': ['p(95)<2000'], // p95 < 2s under load
        'oversell_count': ['count==0'], // ZERO oversells - THIS IS CRITICAL
    },
};

const FLASH_PRODUCT_ID = 'flash-product-1';

export default function () {
    const orderId = createOrder(FLASH_PRODUCT_ID, 1);
    
    if (orderId) {
        for (let i = 0; i < 5; i++) {
            sleep(0.5);
            const order = getOrderStatus(orderId);
            if (order && ['CONFIRMED', 'REJECTED', 'CANCELLED'].includes(order.state)) {
                break;
            }
        }
    }
    
    sleep(0.1);  // Minimal think time - hammer the endpoint
}

export function handleSummary(data) {
    return {
        'stdout': textSummary(data, { indent: ' ', enableColors: true }),
        'summary.json': JSON.stringify(data),
    };
}
```

### 5. Run Benchmarks Script (`load-tests/run-benchmarks.sh`)
```bash
#!/bin/bash
set -e

STRATEGIES=("OPTIMISTIC" "PESSIMISTIC" "ATOMIC_UPDATE")
SCENARIOS=("low-contention" "flash-sale")
RESULTS_DIR="results/$(date +%Y%m%d-%H%M%S)"

mkdir -p "$RESULTS_DIR"

echo "=== Shop24 Concurrency Benchmarks ==="
echo "Results will be saved to: $RESULTS_DIR"
echo ""

for STRATEGY in "${STRATEGIES[@]}"; do
    echo "=========================================="
    echo "Testing strategy: $STRATEGY"
    echo "=========================================="
    
    # Update inventory-service config
    # This assumes you have a way to restart inventory-service with new config
    # Option 1: Restart container with env var
    # Option 2: Use Spring Cloud Config / ConfigMap
    
    for SCENARIO in "${SCENARIOS[@]}"; do
        echo ""
        echo "--- Running $SCENARIO with $STRATEGY ---"
        
        # Run k6 test
        k6 run \
            --out json="$RESULTS_DIR/${STRATEGY}-${SCENARIO}.json" \
            --env BASE_URL=http://localhost:8080 \
            "scenarios/${SCENARIO}.js" \
            2>&1 | tee "$RESULTS_DIR/${STRATEGY}-${SCENARIO}.log"
        
        echo "Completed: $STRATEGY - $SCENARIO"
        sleep 10  # Cool down between runs
    done
done

echo ""
echo "=== All benchmarks complete ==="
echo "Generating report..."

# Generate markdown report
./generate-report.sh "$RESULTS_DIR"
```

### 6. Generate Report (`load-tests/generate-report.sh`)
```bash
#!/bin/bash
RESULTS_DIR=$1
REPORT_FILE="docs/benchmarks.md"

cat > "$REPORT_FILE" << 'EOF'
# Concurrency Benchmarks

> Generated on $(date)

## Test Setup
- **Low Contention**: 1000 products, 100 VUs, 60s sustain
- **Flash Sale**: 1 product (10 units), 500 VUs, 30s sustain
- **Metric**: Throughput, p95 latency, error rate, **oversells (must be 0)**

## Results

| Strategy | Scenario | Throughput (req/s) | p50 Latency | p95 Latency | Errors | Oversells |
|----------|----------|-------------------|-------------|-------------|--------|-----------|
EOF

for STRATEGY in OPTIMISTIC PESSIMISTIC ATOMIC_UPDATE; do
    for SCENARIO in low-contention flash-sale; do
        FILE="$RESULTS_DIR/${STRATEGY}-${SCENARIO}.json"
        if [ -f "$FILE" ]; then
            # Extract metrics using jq
            THROUGHPUT=$(jq '.metrics.http_reqs.values.rate' "$FILE")
            P50=$(jq '.metrics.http_req_duration.values["p(50)"]' "$FILE")
            P95=$(jq '.metrics.http_req_duration.values["p(95)"]' "$FILE")
            ERRORS=$(jq '.metrics.http_req_failed.values.passes' "$FILE")
            OVERSELLS=$(jq '.metrics.oversell_count.values.count' "$FILE")
            
            echo "| $STRATEGY | $SCENARIO | $THROUGHPUT | ${P50}ms | ${P95}ms | $ERRORS | $OVERSELLS |" >> "$REPORT_FILE"
        fi
    done
done

cat >> "$REPORT_FILE" << 'EOF'

## Analysis

### Low Contention
All three strategies perform similarly because contention is low. Optimistic locking has minimal retries.

### Flash Sale
- **ATOMIC_UPDATE**: Highest throughput, zero retries, single SQL per attempt
- **PESSIMISTIC**: Serializes through DB row locks, moderate throughput
- **OPTIMISTIC**: High retry rate under contention, lowest throughput

## Conclusion
For flash sale scenarios, **ATOMIC_UPDATE** is the clear winner.
For general workloads with low contention, **OPTIMISTIC** is simpler and performs well.
EOF

echo "Report generated: $REPORT_FILE"
```

### 7. Test Data Setup (Run Before Benchmarks)
```java
// In a test class or Flyway migration
@Component
@RequiredArgsConstructor
public class BenchmarkDataLoader implements CommandLineRunner {
    
    private final ProductRepository productRepository;
    private final StockRepository stockRepository;
    
    @Override
    public void run(String... args) {
        if (args.length > 0 && args[0].equals("benchmark-data")) {
            loadLowContentionData();
            loadFlashSaleData();
        }
    }
    
    private void loadLowContentionData() {
        for (int i = 1; i <= 1000; i++) {
            String id = "product-" + i;
            if (!productRepository.existsById(id)) {
                var product = new Product(id, "Product " + i, "Desc", new BigDecimal("99.99"), true);
                productRepository.save(product);
                
                var stock = new Stock(id, 100, 0);  // 100 units each
                stockRepository.save(stock);
            }
        }
    }
    
    private void loadFlashSaleData() {
        String id = "flash-product-1";
        if (!productRepository.existsById(id)) {
            var product = new Product(id, "Flash Sale Item", "Limited", new BigDecimal("99.99"), true);
            productRepository.save(product);
            
            var stock = new Stock(id, 10, 0);  // Only 10 units!
            stockRepository.save(stock);
        }
    }
}
```

## Acceptance Criteria
- [ ] k6 scripts for both scenarios
- [ ] Scripts measure: throughput, p50/p95/p99 latency, error rate, oversells
- [ ] Threshold: oversells MUST be 0 (fails test if > 0)
- [ ] Run script tests all 3 strategies against both scenarios
- [ ] Generates `docs/benchmarks.md` with comparison table
- [ ] Report includes analysis of why each strategy wins/loses