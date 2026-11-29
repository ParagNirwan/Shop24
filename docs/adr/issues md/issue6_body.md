**Goal**: Build a simulated payment service with configurable failure rate and latency. This lets you test saga compensation paths.

## What You'll Learn
- Simulating external service behavior
- Configurable fault injection for testing
- Idempotent payment processing
- Saga compensation (refunds)

## Tasks

### 1. Payment Entity
```java
@Entity
@Table(name = "payments")
public class Payment {
    @Id
    private String id;  // UUID
    
    private String orderId;
    private BigDecimal amount;
    private String currency = "USD";
    
    @Enumerated(EnumType.STRING)
    private PaymentStatus status;  // PENDING, AUTHORIZED, FAILED, REFUNDED
    
    private String providerReference;  // Mock provider ID
    private String failureReason;
    
    private Instant createdAt;
    private Instant authorizedAt;
    private Instant refundedAt;
    
    @Version
    private Long version;
}

public enum PaymentStatus {
    PENDING, AUTHORIZED, FAILED, REFUNDED
}
```

### 2. Payment Service (Core Logic)
```java
@Service
@RequiredArgsConstructor
public class PaymentService {
    
    private final PaymentRepository paymentRepository;
    private final KafkaTemplate<String, EventEnvelope<?>> kafkaTemplate;
    private final ProcessedEventsRepository processedEvents;
    
    // Configurable failure injection
    @Value("${payment.failure-rate:0.0}")
    private double failureRate;
    
    @Value("${payment.latency-ms:100}")
    private int baseLatencyMs;
    
    @Value("${payment.latency-variance-ms:50}")
    private int latencyVarianceMs;
    
    @Transactional
    public Payment chargePayment(ChargePaymentCommand cmd) {
        // Simulate latency
        simulateLatency();
        
        // Simulate random failure
        if (Math.random() < failureRate) {
            return failPayment(cmd.orderId(), cmd.amount(), "Simulated payment failure");
        }
        
        // Success
        var payment = new Payment();
        payment.setId(UUID.randomUUID().toString());
        payment.setOrderId(cmd.orderId());
        payment.setAmount(cmd.amount());
        payment.setCurrency(cmd.currency());
        payment.setStatus(PaymentStatus.AUTHORIZED);
        payment.setProviderReference("mock_" + UUID.randomUUID());
        payment.setCreatedAt(Instant.now());
        payment.setAuthorizedAt(Instant.now());
        
        paymentRepository.save(payment);
        
        // Publish event
        publishEvent(new PaymentCompleted(payment.getId(), cmd.orderId(), cmd.amount()));
        
        return payment;
    }
    
    @Transactional
    public Payment refundPayment(String orderId, BigDecimal amount) {
        var payment = paymentRepository.findByOrderIdAndStatus(orderId, PaymentStatus.AUTHORIZED)
            .orElseThrow(() -> new PaymentNotFoundException(orderId));
        
        payment.setStatus(PaymentStatus.REFUNDED);
        payment.setRefundedAt(Instant.now());
        paymentRepository.save(payment);
        
        publishEvent(new RefundIssued(payment.getId(), orderId, amount));
        
        return payment;
    }
    
    private Payment failPayment(String orderId, BigDecimal amount, String reason) {
        var payment = new Payment();
        payment.setId(UUID.randomUUID().toString());
        payment.setOrderId(orderId);
        payment.setAmount(amount);
        payment.setStatus(PaymentStatus.FAILED);
        payment.setFailureReason(reason);
        payment.setCreatedAt(Instant.now());
        paymentRepository.save(payment);
        
        publishEvent(new PaymentFailed(orderId, amount, reason));
        return payment;
    }
    
    private void simulateLatency() {
        int latency = baseLatencyMs + (int) (Math.random() * latencyVarianceMs * 2) - latencyVarianceMs;
        try {
            Thread.sleep(Math.max(0, latency));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
    
    private void publishEvent(Object event) {
        var envelope = EventEnvelope.of(
            event.getClass().getSimpleName(),
            "payment-service",
            event
        );
        kafkaTemplate.send("payment.events", envelope.eventId(), envelope);
    }
}
```

### 3. Kafka Command Handler
```java
@Component
@RequiredArgsConstructor
public class PaymentCommandHandler {
    
    private final PaymentService paymentService;
    private final ProcessedEventsRepository processedEvents;
    
    @KafkaListener(topics = "order.commands", groupId = "payment-service")
    public void handleCommands(EventEnvelope<OrderCommand> envelope) {
        if (processedEvents.existsById(envelope.eventId())) return;
        
        if (envelope.payload() instanceof ChargePaymentCommand cmd) {
            paymentService.chargePayment(cmd);
        } else if (envelope.payload() instanceof RefundPaymentCommand cmd) {
            paymentService.refundPayment(cmd.orderId(), cmd.amount());
        }
        
        processedEvents.save(new ProcessedEvent(envelope.eventId(), Instant.now()));
    }
}
```

### 4. Configuration (application.properties)
```properties
server.port=8083
spring.datasource.url=jdbc:postgresql://localhost:5432/payment_db

# Failure Injection - change these to test different scenarios
payment.failure-rate=0.0      # 0.0 = never fail, 0.1 = 10% fail, 1.0 = always fail
payment.latency-ms=100        # Base latency in ms
payment.latency-variance-ms=50  # Random variance +/- this amount

# For testing saga compensation, set failure-rate=1.0 to force failures
```

### 5. Testing Different Scenarios
```java
@Test
void testSuccessfulPayment() {
    // Default config: failure-rate=0.0
    var payment = paymentService.chargePayment(new ChargePaymentCommand("order-1", BigDecimal.TEN, "USD", "pm_1"));
    assertEquals(PaymentStatus.AUTHORIZED, payment.getStatus());
}

@Test
void testFailedPayment() {
    // Temporarily set failure-rate=1.0
    // Or use @TestPropertySource
    var payment = paymentService.chargePayment(new ChargePaymentCommand("order-2", BigDecimal.TEN, "USD", "pm_1"));
    assertEquals(PaymentStatus.FAILED, payment.getStatus());
}

@Test
void testRefund() {
    var payment = paymentService.chargePayment(new ChargePaymentCommand("order-3", BigDecimal.TEN, "USD", "pm_1"));
    var refunded = paymentService.refundPayment("order-3", BigDecimal.TEN);
    assertEquals(PaymentStatus.REFUNDED, refunded.getStatus());
}
```

## Java 21 Features to Practice
- **Records** for commands/events
- **Pattern Matching** in handler
- **Stream API** not needed much here but available
- **Virtual Threads**: Payment service benefits from virtual threads for high concurrency

## Acceptance Criteria
- [ ] Payment entity with status lifecycle
- [ ] ChargePayment with configurable failure rate
- [ ] Configurable latency simulation
- [ ] RefundPayment for saga compensation
- [ ] Events published to payment.events (PaymentCompleted, PaymentFailed, RefundIssued)
- [ ] Idempotent consumer (processed_events table)
- [ ] Unit tests for success, failure, refund
- [ ] Integration test: order saga with payment failure triggers compensation