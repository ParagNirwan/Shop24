**Goal**: Build the saga state machine that drives the entire order flow. This is the "brain" of the system.

## What You'll Learn
- State machine design (states, transitions, actions)
- Orchestration pattern (central coordinator)
- Spring Retry for transient failures
- Recording audit trail of every state change

## The Saga Flow (from ADR-001)
```
PENDING -> FRAUD_CHECKED -> STOCK_RESERVED -> PAID -> CONFIRMED
              |                |             |
              v                v             v
           REJECTED       CANCELLED      CANCELLED (release stock + refund)
```

## Tasks

### 1. Order Entity (Database)
```java
@Entity
@Table(name = "orders")
public class Order {
    @Id
    private String id;  // UUID
    
    private String customerId;
    private BigDecimal totalAmount;
    
    @Enumerated(EnumType.STRING)
    private OrderState state;  // PENDING, FRAUD_CHECKED, STOCK_RESERVED, PAID, CONFIRMED, REJECTED, CANCELLED
    
    @Version  // Optimistic locking (ADR-005)
    private Long version;
    
    private Instant createdAt;
    private Instant updatedAt;
    
    // Getters, setters, constructors
}

public enum OrderState {
    PENDING,
    FRAUD_CHECKED,
    STOCK_RESERVED,
    PAID,
    CONFIRMED,
    REJECTED,
    CANCELLED
}
```

### 2. Order Events Table (Audit Trail)
```java
@Entity
@Table(name = "order_events")
public class OrderEventEntity {
    @Id
    @GeneratedValue
    private Long id;
    
    private String orderId;
    private String eventType;  // e.g., "OrderCreated", "StateChanged"
    private String fromState;
    private String toState;
    private String trigger;  // What caused it: "fraud_result", "payment_callback", "timeout"
    private Instant timestamp;
    
    // JSON payload of the event
    @Column(columnDefinition = "jsonb")
    private String payload;
}
```

### 3. Saga State Machine (The Core Logic)
```java
@Service
@RequiredArgsConstructor
public class OrderSaga {
    
    private final OrderRepository orderRepository;
    private final OrderEventRepository eventRepository;
    private final KafkaTemplate<String, EventEnvelope<?>> kafkaTemplate;
    private final OutboxService outboxService;
    
    // Main entry point: start new order
    @Transactional
    public Order createOrder(CreateOrderRequest request) {
        Order order = new Order();
        order.setId(UUID.randomUUID().toString());
        order.setCustomerId(request.customerId());
        order.setTotalAmount(request.totalAmount());
        order.setState(OrderState.PENDING);
        order.setCreatedAt(Instant.now());
        order.setUpdatedAt(Instant.now());
        
        orderRepository.save(order);
        
        // Record event
        recordEvent(order.getId(), "OrderCreated", null, "PENDING", "create_order", request);
        
        // Write to outbox (ADR-002) - will be published by relay
        outboxService.write("OrderCreated", order.getId(), new OrderCreated(...));
        
        // Start saga: send fraud check command
        sendFraudCheck(order);
        
        return order;
    }
    
    // Handle fraud check result
    @Transactional
    public void handleFraudResult(FraudCheckCompleted event) {
        Order order = orderRepository.findById(event.orderId())
            .orElseThrow(() -> new OrderNotFoundException(event.orderId()));
        
        // Optimistic locking: version checked automatically by JPA
        if (event.decision() == FraudDecision.APPROVE) {
            transitionTo(order, OrderState.FRAUD_CHECKED, "fraud_result");
            sendReserveStock(order);
        } else if (event.decision() == FraudDecision.REJECT) {
            transitionTo(order, OrderState.REJECTED, "fraud_result");
            sendNotification(order, "REJECTED");
        } else { // REVIEW
            // Order stays in FRAUD_CHECKED, human reviews via admin UI
            // LLM explanation stored separately (ADR-006)
        }
    }
    
    // Handle stock reservation result
    @Transactional
    public void handleStockReserved(StockReserved event) {
        Order order = orderRepository.findById(event.orderId())
            .orElseThrow();
        
        transitionTo(order, OrderState.STOCK_RESERVED, "stock_result");
        sendChargePayment(order);
    }
    
    // Handle payment result
    @Transactional
    public void handlePaymentCompleted(PaymentCompleted event) {
        Order order = orderRepository.findById(event.orderId())
            .orElseThrow();
        
        transitionTo(order, OrderState.PAID, "payment_callback");
        // Payment done, now confirm order
        confirmOrder(order);
    }
    
    // Compensation: cancel order (release stock, refund payment)
    @Transactional
    public void cancelOrder(String orderId, String reason) {
        Order order = orderRepository.findById(orderId).orElseThrow();
        
        if (order.getState() == OrderState.STOCK_RESERVED) {
            // Need to release stock
            sendReleaseStock(order);
            transitionTo(order, OrderState.CANCELLED, "cancel_" + reason);
        } else if (order.getState() == OrderState.PAID) {
            // Need to release stock AND refund payment
            sendReleaseStock(order);
            sendRefundPayment(order);
            transitionTo(order, OrderState.CANCELLED, "cancel_" + reason);
        } else if (order.getState() == OrderState.FRAUD_CHECKED) {
            // No compensation needed
            transitionTo(order, OrderState.CANCELLED, "cancel_" + reason);
        }
        // CONFIRMED, REJECTED, CANCELLED are terminal - no action
    }
    
    private void transitionTo(Order order, OrderState newState, String trigger) {
        OrderState oldState = order.getState();
        order.setState(newState);
        order.setUpdatedAt(Instant.now());
        orderRepository.save(order);  // Version auto-incremented
        
        recordEvent(order.getId(), "StateChanged", oldState.name(), newState.name(), trigger, null);
        
        // Write state change to outbox for other services
        outboxService.write("OrderStateChanged", order.getId(), 
            new OrderStateChanged(order.getId(), oldState, newState, trigger));
    }
    
    private void recordEvent(String orderId, String eventType, String from, String to, String trigger, Object payload) {
        var event = new OrderEventEntity();
        event.setOrderId(orderId);
        event.setEventType(eventType);
        event.setFromState(from);
        event.setToState(to);
        event.setTrigger(trigger);
        event.setTimestamp(Instant.now());
        event.setPayload(objectMapper.writeValueAsString(payload));
        eventRepository.save(event);
    }
}
```

### 4. Kafka Consumers (Listen for Results)
```java
@Component
@RequiredArgsConstructor
public class OrderEventConsumers {
    
    private final OrderSaga orderSaga;
    
    @KafkaListener(topics = "fraud.events", groupId = "order-service")
    public void onFraudResult(EventEnvelope<FraudCheckCompleted> envelope) {
        // Idempotency check (ADR-003)
        if (processedEvents.contains(envelope.eventId())) return;
        
        orderSaga.handleFraudResult(envelope.payload());
        processedEvents.add(envelope.eventId());
    }
    
    @KafkaListener(topics = "inventory.events", groupId = "order-service")
    public void onStockReserved(EventEnvelope<StockReserved> envelope) {
        if (processedEvents.contains(envelope.eventId())) return;
        orderSaga.handleStockReserved(envelope.payload());
        processedEvents.add(envelope.eventId());
    }
    
    @KafkaListener(topics = "payment.events", groupId = "order-service")
    public void onPaymentCompleted(EventEnvelope<PaymentCompleted> envelope) {
        if (processedEvents.contains(envelope.eventId())) return;
        orderSaga.handlePaymentCompleted(envelope.payload());
        processedEvents.add(envelope.eventId());
    }
}
```

### 5. REST Endpoint
```java
@RestController
@RequestMapping("/api/orders")
@RequiredArgsConstructor
public class OrderController {
    
    private final OrderSaga orderSaga;
    private final OrderRepository orderRepository;
    
    @PostMapping
    public ResponseEntity<OrderResponse> createOrder(@Valid @RequestBody CreateOrderRequest request) {
        Order order = orderSaga.createOrder(request);
        return ResponseEntity.accepted().body(new OrderResponse(order.getId(), order.getState()));
    }
    
    @GetMapping("/{id}")
    public ResponseEntity<Order> getOrder(@PathVariable String id) {
        return orderRepository.findById(id)
            .map(ResponseEntity::ok)
            .orElse(ResponseEntity.notFound().build());
    }
}
```

## Java 21 Features to Practice
- **Records** for requests/responses: `public record CreateOrderRequest(String customerId, BigDecimal totalAmount, List<OrderItem> items) {}`
- **Pattern Matching** in switch (if using sealed interfaces): `switch (event) { case FraudCheckCompleted f -> ... }`
- **Stream API**: `items.stream().map(this::toCommandItem).toList()`
- **Virtual Threads**: Enable in `application.properties` for better throughput

## Acceptance Criteria
- [ ] Order entity with @Version for optimistic locking
- [ ] Saga state machine with all 7 states
- [ ] All transitions implemented (happy path + compensations)
- [ ] Audit trail in `order_events` table
- [ ] Kafka consumers for fraud, inventory, payment results
- [ ] REST endpoint to create order
- [ ] Integration test: create order -> verify reaches CONFIRMED state