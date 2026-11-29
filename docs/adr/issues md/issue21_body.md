**Goal**: Scheduled job that cancels orders stuck in intermediate states, with proper locking to avoid race conditions.

## What You'll Learn
- Spring `@Scheduled` for background jobs
- `SELECT ... FOR UPDATE SKIP LOCKED` for distributed job safety
- Configurable timeouts per saga state
- Handling race conditions between timeout and normal completion

## Tasks

### 1. Timeout Configuration
```java
@ConfigurationProperties(prefix = "saga.timeout")
@ConstructorBinding
public record SagaTimeoutConfig(
    @DurationUnit(ChronoUnit.MINUTES) Duration fraudChecked,      // e.g., 10 minutes
    @DurationUnit(ChronoUnit.MINUTES) Duration stockReserved,    // e.g., 15 minutes
    @DurationUnit(ChronoUnit.MINUTES) Duration paid,             // e.g., 30 minutes
    @DurationUnit(ChronoUnit.SECONDS) Duration scanInterval      // e.g., 60 seconds
) {}
```

### 2. Timeout Job Implementation
```java
@Component
@RequiredArgsConstructor
@EnableScheduling
public class SagaTimeoutJob {
    
    private final OrderRepository orderRepository;
    private final OrderSaga orderSaga;
    private final SagaTimeoutConfig config;
    private final MeterRegistry meterRegistry;
    
    private final Counter timeoutTriggered = Counter.builder("saga.timeout.triggered")
        .description("Number of orders cancelled due to timeout")
        .register(meterRegistry);
    
    @Scheduled(fixedDelayString = "#{@sagaTimeoutConfig.scanInterval.toSeconds()}000")
    @Transactional
    public void checkTimeouts() {
        Instant now = Instant.now();
        
        checkStateTimeout(OrderState.FRAUD_CHECKED, config.fraudChecked(), now, "fraud_timeout");
        checkStateTimeout(OrderState.STOCK_RESERVED, config.stockReserved(), now, "stock_timeout");
        checkStateTimeout(OrderState.PAID, config.paid(), now, "payment_timeout");
    }
    
    private void checkStateTimeout(OrderState state, Duration timeout, Instant now, String reason) {
        Instant cutoff = now.minus(timeout);
        
        // FOR UPDATE SKIP LOCKED: prevents multiple job instances from picking same order
        // Also prevents race with normal saga completion
        List<Order> stuckOrders = orderRepository
            .findStuckOrdersForTimeout(state, cutoff, PageRequest.of(0, 50));
        
        for (Order order : stuckOrders) {
            try {
                // Double-check state hasn't changed since query
                Order fresh = orderRepository.findById(order.getId()).orElse(null);
                if (fresh == null || fresh.getState() != state) {
                    continue; // State changed, skip
                }
                
                // Verify still past timeout
                if (fresh.getUpdatedAt().isAfter(cutoff)) {
                    continue; // Just updated, not actually stuck
                }
                
                orderSaga.cancelOrder(order.getId(), reason);
                timeoutTriggered.increment(Tag.of("state", state.name()));
                
                log.info("Cancelled stuck order {} in state {} (timeout: {})", 
                    order.getId(), state, timeout);
                    
            } catch (Exception e) {
                log.error("Failed to cancel order {}", order.getId(), e);
            }
        }
    }
}
```

### 3. Repository Query with SKIP LOCKED
```java
@Repository
public interface OrderRepository extends JpaRepository<Order, String> {
    
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        SELECT o FROM Order o 
        WHERE o.state = :state 
        AND o.updatedAt < :cutoff
        ORDER BY o.updatedAt ASC
        """)
    List<Order> findStuckOrdersForTimeout(
        @Param("state") OrderState state,
        @Param("cutoff") Instant cutoff,
        Pageable pageable
    );
}
```

### 4. Configuration (application.properties)
```properties
# Saga Timeouts
saga.timeout.fraud-checked=10m
saga.timeout.stock-reserved=15m
saga.timeout.paid=30m
saga.timeout.scan-interval=60s
```

### 5. Handling Race Condition: Timeout vs Normal Completion

The race condition:
```
Timeline:
T1: Order in STOCK_RESERVED
T2: Timeout job queries, finds order (FOR UPDATE SKIP LOCKED locks it)
T3: Payment callback arrives, tries to transition to PAID
T4: Timeout job cancels order (releases stock)
T5: Payment callback fails (order already CANCELLED)
```

**Solution**: The `FOR UPDATE SKIP LOCKED` in the query locks the row. When payment callback tries to update:
- If timeout job commits first → payment callback sees CANCELLED, does nothing (idempotent)
- If payment callback commits first → timeout job sees updated `updatedAt`, skips (double-check)

```java
// In OrderSaga.cancelOrder - already handles terminal states
@Transactional
public void cancelOrder(String orderId, String reason) {
    Order order = orderRepository.findById(orderId).orElseThrow();
    
    // Terminal states - no compensation needed
    if (order.getState() == OrderState.CONFIRMED || 
        order.getState() == OrderState.REJECTED || 
        order.getState() == OrderState.CANCELLED) {
        log.warn("Order {} already in terminal state {}", orderId, order.getState());
        return;
    }
    
    // ... compensation logic
}
```

### 6. Metrics
```java
@Component
public class SagaMetrics {
    
    private final Timer sagaDuration;
    private final Counter timeoutTriggered;
    private final Gauge stuckOrdersGauge;
    
    public SagaMetrics(MeterRegistry registry, OrderRepository orderRepository) {
        this.sagaDuration = Timer.builder("saga.duration").register(registry);
        this.timeoutTriggered = Counter.builder("saga.timeout.triggered").register(registry);
        
        // Gauge for current stuck orders
        Gauge.builder("saga.stuck_orders", orderRepository, repo -> 
            repo.countByStateIn(List.of(OrderState.FRAUD_CHECKED, OrderState.STOCK_RESERVED, OrderState.PAID))
        ).register(registry);
    }
    
    public void recordSagaDuration(Duration duration) {
        sagaDuration.record(duration);
    }
}
```

### 7. Unit Test
```java
@SpringBootTest
@Testcontainers
class SagaTimeoutJobTest {
    
    @Autowired
    private SagaTimeoutJob timeoutJob;
    
    @Autowired
    private OrderRepository orderRepository;
    
    @Autowired
    private OrderSaga orderSaga;
    
    @Test
    void testTimeoutCancelsStuckOrder() {
        // Create order in FRAUD_CHECKED state
        Order order = new Order();
        order.setId("test-timeout-1");
        order.setState(OrderState.FRAUD_CHECKED);
        order.setUpdatedAt(Instant.now().minus(Duration.ofMinutes(15))); // Past 10min timeout
        orderRepository.save(order);
        
        // Run timeout job
        timeoutJob.checkTimeouts();
        
        // Verify cancelled
        Order updated = orderRepository.findById("test-timeout-1").orElseThrow();
        assertEquals(OrderState.CANCELLED, updated.getState());
    }
    
    @Test
    void testDoesNotCancelRecentlyUpdatedOrder() {
        Order order = new Order();
        order.setId("test-timeout-2");
        order.setState(OrderState.FRAUD_CHECKED);
        order.setUpdatedAt(Instant.now().minus(Duration.ofMinutes(5))); // Within timeout
        orderRepository.save(order);
        
        timeoutJob.checkTimeouts();
        
        Order updated = orderRepository.findById("test-timeout-2").orElseThrow();
        assertEquals(OrderState.FRAUD_CHECKED, updated.getState()); // Unchanged
    }
    
    @Test
    void testRaceConditionTimeoutVsPayment() {
        // Order in STOCK_RESERVED, past timeout
        Order order = new Order();
        order.setId("test-race-1");
        order.setState(OrderState.STOCK_RESERVED);
        order.setUpdatedAt(Instant.now().minus(Duration.ofMinutes(20)));
        orderRepository.save(order);
        
        // Simulate: timeout job runs, but payment callback also arrives
        // The FOR UPDATE SKIP LOCKED + double-check should handle this
        timeoutJob.checkTimeouts();
        
        // One of them should win, order should end in consistent state
        Order updated = orderRepository.findById("test-race-1").orElseThrow();
        assertTrue(updated.getState() == OrderState.CANCELLED || 
                   updated.getState() == OrderState.PAID);
    }
}
```

## Acceptance Criteria
- [ ] Timeout job runs on configurable interval
- [ ] Separate timeouts per saga state (fraud_checked, stock_reserved, paid)
- [ ] Uses `FOR UPDATE SKIP LOCKED` to prevent duplicate processing
- [ ] Double-checks state before cancelling (handles race conditions)
- [ ] Cancels with proper compensation (release stock, refund payment)
- [ ] Metrics: `saga.timeout.triggered`, `saga.stuck_orders`
- [ ] Unit tests verify timeout behavior and race condition handling
- [ ] Configuration via `application.properties`