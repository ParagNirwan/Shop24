**Goal**: Apply optimistic locking to order state transitions to prevent lost updates when payment callback races with timeout cancellation.

## What You'll Learn
- `@Version` for optimistic locking on entities
- Spring Retry for handling optimistic locking failures
- Race condition between concurrent state transitions
- Why optimistic locking works for order state (low contention per order)

## Tasks

### 1. Order Entity with @Version
```java
@Entity
@Table(name = "orders")
public class Order {
    @Id
    private String id;
    
    private String customerId;
    private BigDecimal totalAmount;
    
    @Enumerated(EnumType.STRING)
    private OrderState state;
    
    @Version  // This is the key - JPA manages this automatically
    private Long version;
    
    private Instant createdAt;
    private Instant updatedAt;
    
    // Getters, setters, constructors
}
```

### 2. State Transition with Retry
```java
@Service
@RequiredArgsConstructor
public class OrderSaga {
    
    private final OrderRepository orderRepository;
    private final OrderEventRepository eventRepository;
    private final OutboxService outboxService;
    
    // All state transitions use this pattern
    @Transactional
    @Retryable(
        retryFor = ObjectOptimisticLockingFailureException.class,
        maxAttempts = 3,
        backoff = @Backoff(delay = 50, multiplier = 2, maxDelay = 200)
    )
    protected void transitionTo(Order order, OrderState newState, String trigger) {
        OrderState oldState = order.getState();
        
        // Validate transition is legal
        validateTransition(oldState, newState);
        
        order.setState(newState);
        order.setUpdatedAt(Instant.now());
        // version is auto-incremented by JPA on save
        
        orderRepository.saveAndFlush(order);  // flush to trigger version check
        
        recordEvent(order.getId(), "StateChanged", oldState.name(), newState.name(), trigger, null);
        outboxService.write("OrderStateChanged", order.getId(), 
            new OrderStateChanged(order.getId(), oldState, newState, trigger));
    }
    
    private void validateTransition(OrderState from, OrderState to) {
        Map<OrderState, Set<OrderState>> validTransitions = Map.of(
            OrderState.PENDING, Set.of(OrderState.FRAUD_CHECKED, OrderState.REJECTED, OrderState.CANCELLED),
            OrderState.FRAUD_CHECKED, Set.of(OrderState.STOCK_RESERVED, OrderState.REJECTED, OrderState.CANCELLED),
            OrderState.STOCK_RESERVED, Set.of(OrderState.PAID, OrderState.CANCELLED),
            OrderState.PAID, Set.of(OrderState.CONFIRMED, OrderState.CANCELLED),
            OrderState.CONFIRMED, Set.of(),
            OrderState.REJECTED, Set.of(),
            OrderState.CANCELLED, Set.of()
        );
        
        if (!validTransitions.getOrDefault(from, Set.of()).contains(to)) {
            throw new IllegalStateException("Invalid transition: " + from + " -> " + to);
        }
    }
}
```

### 3. Race Condition: Payment Callback vs Timeout

**Scenario**:
```
Order in STOCK_RESERVED

Thread A (Payment Callback):
  1. Loads order (version=5)
  2. Calls transitionTo(PAID) -> saves, version becomes 6

Thread B (Timeout Job):
  1. Loads order (version=5) - BEFORE Thread A saves
  2. Calls cancelOrder -> tries to transitionTo(CANCELLED)
  3. save() throws ObjectOptimisticLockingFailureException (version mismatch)
  4. Spring Retry retries (max 3 times)
  5. On retry: loads order (version=6), sees state=PAID (terminal)
  6. Returns without cancelling
```

This is the **correct behavior** - payment wins, timeout gracefully backs off.

### 4. Retry Configuration
```java
@Configuration
@EnableRetry
public class RetryConfig {
    
    @Bean
    public RetryTemplate sagaRetryTemplate() {
        return RetryTemplate.builder()
            .maxAttempts(3)
            .exponentialBackoff(50, 2, 200)  // 50ms, 100ms, 200ms
            .retryOn(ObjectOptimisticLockingFailureException.class)
            .build();
    }
}
```

### 5. Alternative: Pessimistic Locking for High-Contention State

If you want stricter serialization for a specific transition:

```java
@Transactional
@Lock(LockModeType.PESSIMISTIC_WRITE)
public void transitionToPaidWithLock(String orderId) {
    Order order = orderRepository.findById(orderId).orElseThrow();
    // Row locked until transaction commits
    transitionTo(order, OrderState.PAID, "payment_callback");
}
```

But for order state, **optimistic locking is preferred** because:
- One order = one buyer = naturally low contention
- Retries are fast (microseconds)
- No database lock contention

### 6. Test: Race Condition
```java
@SpringBootTest
@Testcontainers
class OrderStateOptimisticLockingTest {
    
    @Autowired
    private OrderSaga orderSaga;
    
    @Autowired
    private OrderRepository orderRepository;
    
    @Test
    void testPaymentCallbackRacesWithTimeout() throws InterruptedException {
        // Create order in STOCK_RESERVED
        Order order = new Order();
        order.setId("race-test-1");
        order.setState(OrderState.STOCK_RESERVED);
        order.setVersion(0L);
        orderRepository.save(order);
        
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch paymentDone = new CountDownLatch(1);
        AtomicReference<Exception> paymentError = new AtomicReference<>();
        AtomicReference<Exception> timeoutError = new AtomicReference<>();
        
        // Thread A: Payment callback
        Thread paymentThread = new Thread(() -> {
            try {
                startLatch.await(); // Wait for both threads ready
                orderSaga.handlePaymentCompleted(
                    new PaymentCompleted("race-test-1", "pay-1", BigDecimal.TEN)
                );
            } catch (Exception e) {
                paymentError.set(e);
            } finally {
                paymentDone.countDown();
            }
        });
        
        // Thread B: Timeout cancellation
        Thread timeoutThread = new Thread(() -> {
            try {
                startLatch.await();
                orderSaga.cancelOrder("race-test-1", "timeout");
            } catch (Exception e) {
                timeoutError.set(e);
            }
        });
        
        paymentThread.start();
        timeoutThread.start();
        
        startLatch.countDown(); // Release both
        
        paymentDone.await(5, TimeUnit.SECONDS);
        timeoutThread.join(5000);
        
        // Verify order ends in consistent state
        Order finalOrder = orderRepository.findById("race-test-1").orElseThrow();
        assertTrue(finalOrder.getState() == OrderState.PAID || 
                   finalOrder.getState() == OrderState.CANCELLED);
        
        // No exceptions should escape
        assertNull(paymentError.get());
        assertNull(timeoutError.get());
    }
    
    @Test
    void testConcurrentFraudResults() {
        // Two fraud results for same order (should not happen but test idempotency)
        Order order = new Order();
        order.setId("race-test-2");
        order.setState(OrderState.PENDING);
        orderRepository.save(order);
        
        // First fraud result: APPROVE
        orderSaga.handleFraudResult(new FraudCheckCompleted("race-test-2", FraudDecision.APPROVE, "LOW", List.of()));
        
        // Second fraud result: REJECT (duplicate/late)
        // Should be ignored due to idempotency OR fail gracefully
        assertDoesNotThrow(() -> 
            orderSaga.handleFraudResult(new FraudCheckCompleted("race-test-2", FraudDecision.REJECT, "HIGH", List.of()))
        );
        
        Order finalOrder = orderRepository.findById("race-test-2").orElseThrow();
        // Should remain in valid state
        assertTrue(finalOrder.getState() == OrderState.FRAUD_CHECKED || 
                   finalOrder.getState() == OrderState.REJECTED);
    }
}
```

### 7. Configuration
```properties
# Retry for optimistic locking
spring.retry.max-attempts=3
spring.retry.backoff.initial-interval=50ms
spring.retry.backoff.multiplier=2.0
spring.retry.backoff.max-interval=200ms
```

## Java 21 Features to Practice
- **Records** for events
- **Pattern Matching** in transition validation
- **Stream API** not heavily used
- **Virtual Threads**: Retry runs on virtual threads

## Acceptance Criteria
- [ ] `@Version` field on Order entity
- [ ] All state transitions use `transitionTo()` with retry
- [ ] Spring Retry configured for `ObjectOptimisticLockingFailureException`
- [ ] Max 3 retries with exponential backoff
- [ ] Race condition test: payment vs timeout
- [ ] Race condition test: concurrent fraud results
- [ ] Invalid transitions rejected
- [ ] After retries exhausted, exception propagates → DLT