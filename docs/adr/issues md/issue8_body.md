**Goal**: Implement all saga compensation paths so orders always end in a consistent state, even when things fail.

## What You'll Learn
- Compensating transactions (rollback logic for distributed systems)
- Timeout handling for stuck orders
- Spring Retry with exponential backoff
- Dead Letter Topics (DLT) for failed messages

## The Compensation Paths (from ADR-001)

```
PENDING -> FRAUD_CHECKED -> STOCK_RESERVED -> PAID -> CONFIRMED
              |                |             |
              v                v             v
           REJECTED       CANCELLED      CANCELLED
                            (release      (release stock
                             stock)        + refund)
```

## Tasks

### 1. Compensation Logic in OrderSaga (already started in Issue #3)
```java
// In OrderSaga.java
@Transactional
public void cancelOrder(String orderId, String reason) {
    Order order = orderRepository.findById(orderId).orElseThrow();
    
    switch (order.getState()) {
        case FRAUD_CHECKED -> {
            // No external compensation needed
            transitionTo(order, OrderState.CANCELLED, "cancel_" + reason);
        }
        case STOCK_RESERVED -> {
            // Compensate: release stock
            sendReleaseStock(order);
            transitionTo(order, OrderState.CANCELLED, "cancel_" + reason);
        }
        case PAID -> {
            // Compensate: release stock AND refund payment
            sendReleaseStock(order);
            sendRefundPayment(order);
            transitionTo(order, OrderState.CANCELLED, "cancel_" + reason);
        }
        case CONFIRMED, REJECTED, CANCELLED -> {
            // Terminal states - already done
            log.warn("Order {} already in terminal state {}", orderId, order.getState());
        }
    }
}
```

### 2. Send Compensation Commands
```java
private void sendReleaseStock(Order order) {
    var items = order.getItems().stream()
        .map(i -> new OrderItem(i.getProductId(), i.getQuantity()))
        .toList();
    
    var cmd = new ReleaseStockCommand(order.getId(), items);
    var envelope = EventEnvelope.of("ReleaseStock", "order-service", cmd);
    outboxService.write("ReleaseStock", order.getId(), cmd);
    // Relay will publish to order.commands -> inventory-service
}

private void sendRefundPayment(Order order) {
    var cmd = new RefundPaymentCommand(order.getId(), order.getTotalAmount());
    var envelope = EventEnvelope.of("RefundPayment", "order-service", cmd);
    outboxService.write("RefundPayment", order.getId(), cmd);
}
```

### 3. Timeout Job (Cancel Stuck Orders)
```java
@Component
@RequiredArgsConstructor
public class SagaTimeoutJob {
    
    private final OrderRepository orderRepository;
    private final OrderSaga orderSaga;
    
    // Configurable timeouts per state
    @Value("${saga.timeout.fraud-checked-minutes:10}")
    private int fraudCheckedTimeout;
    
    @Value("${saga.timeout.stock-reserved-minutes:15}")
    private int stockReservedTimeout;
    
    @Value("${saga.timeout.paid-minutes:30}")
    private int paidTimeout;
    
    @Scheduled(fixedDelay = 60000)  // Run every minute
    @Transactional
    public void checkTimeouts() {
        Instant now = Instant.now();
        
        // Find orders stuck in each state
        checkStateTimeout(OrderState.FRAUD_CHECKED, fraudCheckedTimeout, now, "fraud_timeout");
        checkStateTimeout(OrderState.STOCK_RESERVED, stockReservedTimeout, now, "stock_timeout");
        checkStateTimeout(OrderState.PAID, paidTimeout, now, "payment_timeout");
    }
    
    private void checkStateTimeout(OrderState state, int timeoutMinutes, Instant now, String reason) {
        Instant cutoff = now.minus(Duration.ofMinutes(timeoutMinutes));
        
        // Use FOR UPDATE SKIP LOCKED to avoid competing with other instances
        List<Order> stuckOrders = orderRepository
            .findByStateAndUpdatedAtBefore(state, cutoff, PageRequest.of(0, 100));
        
        for (Order order : stuckOrders) {
            try {
                orderSaga.cancelOrder(order.getId(), reason);
                log.info("Cancelled stuck order {} in state {}", order.getId(), state);
            } catch (Exception e) {
                log.error("Failed to cancel order {}", order.getId(), e);
            }
        }
    }
}
```

### 4. Repository Query with SKIP LOCKED
```java
@Repository
public interface OrderRepository extends JpaRepository<Order, String> {
    
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM Order o WHERE o.state = :state AND o.updatedAt < :cutoff")
    List<Order> findByStateAndUpdatedAtBefore(
        @Param("state") OrderState state,
        @Param("cutoff") Instant cutoff,
        Pageable pageable
    );
}
```

### 5. Spring Retry Configuration
```java
// In any service that calls Kafka or DB
@Configuration
@EnableRetry
public class RetryConfig {
    
    @Bean
    public RetryTemplate retryTemplate() {
        return RetryTemplate.builder()
            .maxAttempts(3)
            .exponentialBackoff(100, 2, 1000)  // 100ms, 200ms, 400ms...
            .retryOn(Exception.class)
            .build();
    }
}

// Usage on methods:
@Retryable(retryFor = {OptimisticLockingFailureException.class, TransientDataAccessException.class})
@Transactional
public void someMethod() { ... }
```

### 6. Dead Letter Topic (DLT) Configuration
```java
@Configuration
@RequiredArgsConstructor
public class KafkaDltConfig {
    
    private final KafkaTemplate<String, EventEnvelope<?>> kafkaTemplate;
    
    // Error handler for @KafkaListener
    @Bean
    public KafkaListenerErrorHandler dltErrorHandler() {
        return (message, exception) -> {
            // Send to DLT topic
            String originalTopic = message.getHeaders().get(KafkaHeaders.RECEIVED_TOPIC, String.class);
            String dltTopic = originalTopic + ".DLT";
            
            // Add error info to headers
            var headers = new RecordHeaders(message.getHeaders());
            headers.add("x-exception-message", exception.getMessage().getBytes());
            headers.add("x-exception-class", exception.getClass().getName().getBytes());
            headers.add("x-failed-at", Instant.now().toString().getBytes());
            headers.add("x-retry-count", String.valueOf(getRetryCount(message)).getBytes());
            
            // Create new record with same payload but DLT topic
            var dltRecord = new ConsumerRecord<>(
                dltTopic, message.partition(), message.offset(),
                message.key(), message.value(), headers
            );
            
            kafkaTemplate.send(dltRecord);
            
            // Return null = don't rethrow, message considered handled
            return null;
        };
    }
    
    private int getRetryCount(Message<?> message) {
        return message.getHeaders().get(KafkaHeaders.DELIVERY_ATTEMPT, Integer.class) ?? 1;
    }
}
```

### 7. DLT Topic Naming Convention
| Original Topic | DLT Topic |
|---|---|
| order.commands | order.commands.DLT |
| inventory.events | inventory.events.DLT |
| payment.events | payment.events.DLT |
| fraud.events | fraud.events.DLT |
| order.events | order.events.DLT |

### 8. Configuration (application.properties)
```properties
# Saga Timeouts
saga.timeout.fraud-checked-minutes=10
saga.timeout.stock-reserved-minutes=15
saga.timeout.paid-minutes=30

# Retry
spring.retry.max-attempts=3
spring.retry.backoff.initial-interval=100ms
spring.retry.backoff.multiplier=2.0
spring.retry.backoff.max-interval=1000ms

# Kafka DLT
spring.kafka.listener.ack-mode=RECORD
```

## Java 21 Features to Practice
- **Records** for commands
- **Pattern Matching** in switch expressions
- **Stream API** for list transformations
- **Virtual Threads**: Timeout job runs on virtual threads

## Acceptance Criteria
- [ ] All compensation paths implemented (fraud_checked, stock_reserved, paid)
- [ ] Timeout job runs every minute, cancels stuck orders
- [ ] SKIP LOCKED prevents multiple job instances from picking same order
- [ ] Spring Retry with exponential backoff on transient failures
- [ ] DLT topics created for each main topic
- [ ] Failed messages go to DLT with error headers
- [ ] Integration test: kill inventory-service mid-saga -> order ends CANCELLED with stock released