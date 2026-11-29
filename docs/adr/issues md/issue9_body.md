**Goal**: Make every Kafka consumer idempotent so duplicate messages don't cause duplicate side effects.

## What You'll Learn
- Why Kafka gives "at-least-once" delivery
- Two patterns: natural idempotency + processed_events table
- Same-transaction deduplication (critical!)

## The Problem
Kafka can deliver the same message multiple times:
- Consumer crashes after processing but before committing offset
- Rebalance causes re-processing
- Producer retries

Without idempotency: double stock reservation, double payment charge.

## Tasks

### 1. Processed Events Table (for non-naturally-idempotent operations)
```java
@Entity
@Table(name = "processed_events", 
    uniqueConstraints = @UniqueConstraint(name = "uk_event_id", columnNames = "event_id"))
public class ProcessedEvent {
    @Id
    private String eventId;  // Kafka eventId from envelope
    
    private String consumerGroup;  // e.g., "payment-service"
    private Instant processedAt;
    
    // Constructor, getters
}
```

### 2. Repository
```java
@Repository
public interface ProcessedEventsRepository extends JpaRepository<ProcessedEvent, String> {
    boolean existsById(String eventId);
    
    @Modifying
    @Query("DELETE FROM ProcessedEvent WHERE processedAt < :cutoff")
    int deleteOldEvents(@Param("cutoff") Instant cutoff);
}
```

### 3. Base Consumer Class (Reusable)
```java
public abstract class IdempotentConsumer<T> {
    
    private final ProcessedEventsRepository processedEvents;
    private final String consumerGroup;
    
    protected IdempotentConsumer(ProcessedEventsRepository processedEvents, String consumerGroup) {
        this.processedEvents = processedEvents;
        this.consumerGroup = consumerGroup;
    }
    
    @Transactional
    public void consume(EventEnvelope<T> envelope, Consumer<T> handler) {
        String eventId = envelope.eventId();
        
        // CHECK: Already processed?
        if (processedEvents.existsById(eventId)) {
            log.debug("Duplicate event ignored: {}", eventId);
            return;  // Already handled, skip
        }
        
        // PROCESS: Run business logic
        handler.accept(envelope.payload());
        
        // RECORD: Save eventId in SAME TRANSACTION as business logic
        // This is the KEY - if business logic fails, eventId not saved = will retry
        // If business logic succeeds but save fails = rare, but will retry = duplicate processing
        // The unique constraint on eventId prevents double-insert
        processedEvents.save(new ProcessedEvent(eventId, consumerGroup, Instant.now()));
    }
}
```

### 4. Usage in Payment Service
```java
@Component
@RequiredArgsConstructor
public class PaymentCommandHandler extends IdempotentConsumer<OrderCommand> {
    
    private final PaymentService paymentService;
    private final ProcessedEventsRepository processedEvents;
    
    public PaymentCommandHandler(ProcessedEventsRepository processedEvents) {
        super(processedEvents, "payment-service");
    }
    
    @KafkaListener(topics = "order.commands", groupId = "payment-service")
    public void handleCommands(EventEnvelope<OrderCommand> envelope) {
        consume(envelope, cmd -> {
            if (cmd instanceof ChargePaymentCommand c) {
                paymentService.chargePayment(c);
            } else if (cmd instanceof RefundPaymentCommand c) {
                paymentService.refundPayment(c.orderId(), c.amount());
            }
        });
    }
}
```

### 5. Usage in Fraud Service
```java
@Component
@RequiredArgsConstructor
public class FraudCommandHandler extends IdempotentConsumer<OrderCommand> {
    
    private final FraudService fraudService;
    private final ProcessedEventsRepository processedEvents;
    
    public FraudCommandHandler(ProcessedEventsRepository processedEvents) {
        super(processedEvents, "fraud-service");
    }
    
    @KafkaListener(topics = "order.commands", groupId = "fraud-service")
    public void handleCommands(EventEnvelope<OrderCommand> envelope) {
        consume(envelope, cmd -> {
            if (cmd instanceof CheckFraudCommand c) {
                fraudService.checkFraud(c);
            }
        });
    }
}
```

### 6. Natural Idempotency (Inventory - Already in Issue #5)
```java
// In AtomicUpdateStrategy - naturally idempotent!
@Override
@Transactional
public boolean reserve(String productId, int quantity) {
    int updated = jdbcTemplate.update(
        "UPDATE stock SET reserved = reserved + ? WHERE product_id = ? AND (quantity - reserved) >= ?",
        quantity, productId, quantity
    );
    // Running this twice with same params:
    // 1st time: reserved increases, returns 1
    // 2nd time: condition (quantity - reserved) >= quantity fails, returns 0
    // Result: NO double reservation!
    return updated > 0;
}
```

### 7. Cleanup Job (Prevent Table Growth)
```java
@Component
@RequiredArgsConstructor
public class ProcessedEventsCleanupJob {
    
    private final ProcessedEventsRepository processedEvents;
    
    @Value("${processed-events.retention-days:30}")
    private int retentionDays;
    
    @Scheduled(cron = "0 0 3 * * ?")  // Daily at 3 AM
    @Transactional
    public void cleanup() {
        Instant cutoff = Instant.now().minus(Duration.ofDays(retentionDays));
        int deleted = processedEvents.deleteOldEvents(cutoff);
        log.info("Cleaned up {} old processed events", deleted);
    }
}
```

### 8. Configuration (application.properties)
```properties
# Processed Events
processed-events.retention-days=30

# For services using processed_events table, add to each service's application.properties
```

## The Critical Rule: Same Transaction!
```
WRONG:
  processBusinessLogic();  // Commits transaction
  processedEvents.save(eventId);  // Separate transaction - if this fails, duplicate!

RIGHT (in IdempotentConsumer.consume()):
  @Transactional
  public void consume(...) {
      handler.accept(payload);  // Business logic
      processedEvents.save(eventId);  // SAME transaction
  }
```

## Java 21 Features to Practice
- **Records** for ProcessedEvent
- **Pattern Matching** in handlers
- **Stream API** not heavily used
- **Virtual Threads**: Consumers benefit from virtual threads

## Acceptance Criteria
- [ ] processed_events table with unique constraint on eventId
- [ ] Base IdempotentConsumer class
- [ ] Payment, Fraud, Notification services use it
- [ ] Inventory uses natural idempotency (atomic UPDATE)
- [ ] Test: publish same event 3 times -> side effect happens ONCE
- [ ] Cleanup job removes old entries
- [ ] Integration test with Testcontainers Kafka