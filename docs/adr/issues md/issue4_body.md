**Goal**: Implement the transactional outbox pattern so events are never lost. This solves the "dual-write problem" (ADR-002).

## What You'll Learn
- Why dual-write (save to DB then send to Kafka) is dangerous
- How to write business data + event in ONE database transaction
- Building a polling relay that publishes outbox events to Kafka
- Using `SELECT ... FOR UPDATE SKIP LOCKED` for concurrent relay instances

## The Problem (Dual Write)
```java
// DANGEROUS - don't do this!
orderRepository.save(order);  // DB commits
kafkaTemplate.send("order.events", event);  // Kafka fails -> EVENT LOST!
```

## The Solution: Transactional Outbox

### 1. Outbox Table
```java
@Entity
@Table(name = "outbox")
public class OutboxEvent {
    @Id
    @GeneratedValue
    private Long id;
    
    private String aggregateType;  // "Order", "Payment", etc.
    private String aggregateId;    // Order ID
    private String eventType;      // "OrderCreated", "StateChanged"
    
    @Column(columnDefinition = "jsonb")
    private String payload;        // Full event JSON
    
    private Instant createdAt;
    private Instant publishedAt;   // Null = not yet published
    
    // Index for relay query
    @Index(name = "idx_outbox_unpublished", columnList = "publishedAt")
}
```

### 2. Outbox Service (Used by Saga)
```java
@Service
@RequiredArgsConstructor
@Transactional  // Same transaction as business logic!
public class OutboxService {
    
    private final OutboxRepository outboxRepository;
    private final ObjectMapper objectMapper;
    
    public void write(String eventType, String aggregateId, Object payload) {
        var event = new OutboxEvent();
        event.setAggregateType("Order");
        event.setAggregateId(aggregateId);
        event.setEventType(eventType);
        event.setPayload(objectMapper.writeValueAsString(payload));
        event.setCreatedAt(Instant.now());
        event.setPublishedAt(null);  // Not published yet
        
        outboxRepository.save(event);
    }
}
```

### 3. Polling Relay (Publishes to Kafka)
```java
@Component
@RequiredArgsConstructor
public class OutboxRelay {
    
    private final OutboxRepository outboxRepository;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;
    
    // Configurable via application.properties
    @Value("${outbox.poll-interval-ms:1000}")
    private long pollIntervalMs;
    
    @Value("${outbox.batch-size:100}")
    private int batchSize;
    
    @Scheduled(fixedDelayString = "${outbox.poll-interval-ms:1000}")
    @Transactional
    public void publishPendingEvents() {
        // FOR UPDATE SKIP LOCKED = multiple relay instances won't pick same rows
        List<OutboxEvent> events = outboxRepository
            .findTop100ByPublishedAtIsNullOrderByCreatedAtAsc();  // Limit = batchSize
        
        for (OutboxEvent event : events) {
            try {
                // Build Kafka message
                String key = event.getAggregateId();
                String value = event.getPayload();
                
                // Send to Kafka (topic based on event type)
                String topic = resolveTopic(event.getEventType());
                kafkaTemplate.send(topic, key, value).get(5, TimeUnit.SECONDS);
                
                // Mark as published
                event.setPublishedAt(Instant.now());
                outboxRepository.save(event);
                
            } catch (Exception e) {
                log.error("Failed to publish outbox event {}", event.getId(), e);
                // Don't rethrow - let next poll retry. Failed events stay unpublished.
            }
        }
    }
    
    private String resolveTopic(String eventType) {
        return switch (eventType) {
            case "OrderCreated", "OrderStateChanged" -> "order.events";
            case "ReserveStock", "ReleaseStock" -> "order.commands";
            case "ChargePayment", "RefundPayment" -> "order.commands";
            case "CheckFraud" -> "order.commands";
            default -> "order.events";
        };
    }
}
```

### 4. Repository Query (FOR UPDATE SKIP LOCKED)
```java
@Repository
public interface OutboxRepository extends JpaRepository<OutboxEvent, Long> {
    
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM OutboxEvent o WHERE o.publishedAt IS NULL ORDER BY o.createdAt ASC")
    List<OutboxEvent> findTop100ByPublishedAtIsNullOrderByCreatedAtAsc(
        Pageable pageable  // Limit via PageRequest.of(0, batchSize)
    );
}
```

### 5. Configuration (application.properties)
```properties
# Outbox Relay
outbox.poll-interval-ms=1000
outbox.batch-size=100

# Kafka Producer Reliability
spring.kafka.producer.acks=all
spring.kafka.producer.retries=3
spring.kafka.producer.enable-idempotence=true
spring.kafka.producer.max-in-flight-requests-per-connection=5
```

## Java 21 Features to Practice
- **Records** for outbox payload (if using structured events)
- **Pattern Matching** in `resolveTopic()` switch expression
- **Stream API**: `events.stream().map(this::toKafkaRecord).toList()`
- **Virtual Threads**: Relay runs on virtual threads if enabled

## Testing the Outbox
```java
@Test
@Transactional
void testOutboxWrittenAtomicallyWithOrder() {
    // Create order - should write order + outbox in same transaction
    Order order = orderSaga.createOrder(request);
    
    // Verify outbox row exists
    List<OutboxEvent> outbox = outboxRepository.findByAggregateId(order.getId());
    assertEquals(1, outbox.size());
    assertEquals("OrderCreated", outbox.get(0).getEventType());
    assertNull(outbox.get(0).getPublishedAt());  // Not yet published
}

@Test
void testRelayPublishesEvents() {
    // Insert outbox event directly
    outboxService.write("TestEvent", "order-123", new TestEvent("data"));
    
    // Run relay
    outboxRelay.publishPendingEvents();
    
    // Verify published
    OutboxEvent event = outboxRepository.findById(...).get();
    assertNotNull(event.getPublishedAt());
    
    // Verify Kafka received it (using Testcontainers Kafka)
    // ...
}
```

## Acceptance Criteria
- [ ] Outbox table with indexes
- [ ] OutboxService writes in same transaction as business logic
- [ ] OutboxRelay polls every 1 second (configurable)
- [ ] Relay uses FOR UPDATE SKIP LOCKED for multi-instance safety
- [ ] Events marked published_at after successful Kafka send
- [ ] Failed publishes retry on next poll (no exception thrown)
- [ ] Integration test: create order -> verify outbox -> verify Kafka receives event