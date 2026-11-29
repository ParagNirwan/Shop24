**Goal**: Build inventory service that reserves and releases stock. This is where you'll implement the 3 locking strategies (ADR-004).

## What You'll Learn
- JPA entity mapping for products and stock
- Three ways to handle concurrent stock updates
- Config-driven strategy selection
- Atomic SQL for the fastest path

## Tasks

### 1. Entities
```java
@Entity
@Table(name = "products")
public class Product {
    @Id
    private String id;
    private String name;
    private String description;
    private BigDecimal price;
    private boolean active;
}

@Entity
@Table(name = "stock")
public class Stock {
    @Id
    private String productId;  // Same as product ID
    
    private int quantity;      // Available quantity
    private int reserved;      // Currently reserved
    
    @Version  // For optimistic locking strategy
    private Long version;
    
    // Available = quantity - reserved
    public int getAvailable() { return quantity - reserved; }
}

@Entity
@Table(name = "reservations")
public class Reservation {
    @Id
    @GeneratedValue
    private Long id;
    
    private String orderId;
    private String productId;
    private int quantity;
    private Instant createdAt;
    private Instant releasedAt;  // Null = active
}
```

### 2. Locking Strategy Interface
```java
public interface StockReservationStrategy {
    // Returns true if reservation succeeded
    boolean reserve(String productId, int quantity);
    
    void release(String productId, int quantity);
    
    String getName();  // "OPTIMISTIC", "PESSIMISTIC", "ATOMIC_UPDATE"
}
```

### 3. Strategy 1: Optimistic Locking (@Version + Retry)
```java
@Service
@RequiredArgsConstructor
public class OptimisticLockingStrategy implements StockReservationStrategy {
    
    private final StockRepository stockRepository;
    private final ReservationRepository reservationRepository;
    
    @Override
    @Retryable(
        retryFor = ObjectOptimisticLockingFailureException.class,
        maxAttempts = 3,
        backoff = @Backoff(delay = 50, multiplier = 2)
    )
    @Transactional
    public boolean reserve(String productId, int quantity) {
        Stock stock = stockRepository.findById(productId)
            .orElseThrow(() -> new ProductNotFoundException(productId));
        
        if (stock.getAvailable() < quantity) {
            return false;  // Not enough stock
        }
        
        stock.setReserved(stock.getReserved() + quantity);
        stockRepository.save(stock);  // Version checked here
        
        // Record reservation
        var reservation = new Reservation();
        reservation.setOrderId(currentOrderId);  // From context
        reservation.setProductId(productId);
        reservation.setQuantity(quantity);
        reservation.setCreatedAt(Instant.now());
        reservationRepository.save(reservation);
        
        return true;
    }
    
    @Override
    @Transactional
    public void release(String productId, int quantity) {
        Stock stock = stockRepository.findById(productId).orElseThrow();
        stock.setReserved(Math.max(0, stock.getReserved() - quantity));
        stockRepository.save(stock);
        
        // Mark reservation as released
        reservationRepository.findByOrderIdAndProductIdAndReleasedAtIsNull(...)
            .ifPresent(r -> { r.setReleasedAt(Instant.now()); reservationRepository.save(r); });
    }
    
    @Override
    public String getName() { return "OPTIMISTIC"; }
}
```

### 4. Strategy 2: Pessimistic Locking (SELECT FOR UPDATE)
```java
@Service
@RequiredArgsConstructor
public class PessimisticLockingStrategy implements StockReservationStrategy {
    
    private final EntityManager entityManager;
    private final ReservationRepository reservationRepository;
    
    @Override
    @Transactional
    public boolean reserve(String productId, int quantity) {
        // Lock the row for the entire transaction
        Stock stock = entityManager
            .createQuery("SELECT s FROM Stock s WHERE s.productId = :id", Stock.class)
            .setParameter("id", productId)
            .setLockMode(LockModeType.PESSIMISTIC_WRITE)
            .getSingleResult();
        
        if (stock.getAvailable() < quantity) {
            return false;
        }
        
        stock.setReserved(stock.getReserved() + quantity);
        // No explicit save needed - managed entity
        
        // Record reservation...
        return true;
    }
    
    @Override
    @Transactional
    public void release(String productId, int quantity) {
        Stock stock = entityManager.find(Stock.class, productId, LockModeType.PESSIMISTIC_WRITE);
        stock.setReserved(Math.max(0, stock.getReserved() - quantity));
        // Record release...
    }
    
    @Override
    public String getName() { return "PESSIMISTIC"; }
}
```

### 5. Strategy 3: Atomic UPDATE (Single SQL, No Locks)
```java
@Service
@RequiredArgsConstructor
public class AtomicUpdateStrategy implements StockReservationStrategy {
    
    private final JdbcTemplate jdbcTemplate;
    private final ReservationRepository reservationRepository;
    
    @Override
    @Transactional
    public boolean reserve(String productId, int quantity) {
        // Single atomic UPDATE - checks availability AND reserves in one statement
        int updated = jdbcTemplate.update(
            "UPDATE stock SET reserved = reserved + ? WHERE product_id = ? AND (quantity - reserved) >= ?",
            quantity, productId, quantity
        );
        
        if (updated == 0) {
            return false;  // Not enough stock or product doesn't exist
        }
        
        // Record reservation...
        return true;
    }
    
    @Override
    @Transactional
    public void release(String productId, int quantity) {
        jdbcTemplate.update(
            "UPDATE stock SET reserved = GREATEST(0, reserved - ?) WHERE product_id = ?",
            quantity, productId
        );
        // Record release...
    }
    
    @Override
    public String getName() { return "ATOMIC_UPDATE"; }
}
```

### 6. Strategy Factory (Config-Driven)
```java
@Component
@RequiredArgsConstructor
public class StockStrategyFactory {
    
    private final Map<String, StockReservationStrategy> strategies;
    
    @Value("${inventory.lock-strategy:ATOMIC_UPDATE}")
    private String configuredStrategy;
    
    public StockReservationStrategy getStrategy() {
        return strategies.get(configuredStrategy.toUpperCase());
    }
}
```

### 7. Kafka Command Handlers
```java
@Component
@RequiredArgsConstructor
public class InventoryCommandHandler {
    
    private final StockStrategyFactory strategyFactory;
    private final KafkaTemplate<String, EventEnvelope<?>> kafkaTemplate;
    private final ProcessedEventsRepository processedEvents;  // ADR-003
    
    @KafkaListener(topics = "order.commands", groupId = "inventory-service")
    public void handleCommands(EventEnvelope<OrderCommand> envelope) {
        // Idempotency check
        if (processedEvents.existsById(envelope.eventId())) return;
        
        var strategy = strategyFactory.getStrategy();
        
        if (envelope.payload() instanceof ReserveStockCommand cmd) {
            boolean success = cmd.items().stream()
                .allMatch(item -> strategy.reserve(item.productId(), item.quantity()));
            
            if (success) {
                publishEvent(new StockReserved(cmd.orderId(), cmd.items()));
            } else {
                // Release any partially reserved
                cmd.items().forEach(item -> strategy.release(item.productId(), item.quantity()));
                publishEvent(new ReservationFailed(cmd.orderId(), ...));
            }
        }
        
        else if (envelope.payload() instanceof ReleaseStockCommand cmd) {
            cmd.items().forEach(item -> strategy.release(item.productId(), item.quantity()));
            publishEvent(new StockReleased(cmd.orderId(), cmd.items()));
        }
        
        processedEvents.save(new ProcessedEvent(envelope.eventId(), Instant.now()));
    }
}
```

### 8. Configuration (application.properties)
```properties
# Inventory Service
server.port=8082
spring.datasource.url=jdbc:postgresql://localhost:5432/inventory_db

# Locking Strategy: OPTIMISTIC, PESSIMISTIC, ATOMIC_UPDATE
inventory.lock-strategy=ATOMIC_UPDATE
```

## Java 21 Features to Practice
- **Records** for commands/events
- **Sealed Interfaces** for OrderCommand hierarchy
- **Pattern Matching** in Kafka handler: `if (cmd instanceof ReserveStockCommand r) { ... }`
- **Stream API**: `items.stream().allMatch(...)`, `items.stream().map(...)`
- **Switch Expressions** in strategy factory

## Acceptance Criteria
- [ ] All 3 strategies implemented and tested
- [ ] Config flag switches strategy at runtime
- [ ] All strategies guarantee ZERO overselling
- [ ] Kafka command handlers for ReserveStock and ReleaseStock
- [ ] Events published to inventory.events topic
- [ ] Unit tests for each strategy under contention
- [ ] Integration test: reserve -> release works correctly