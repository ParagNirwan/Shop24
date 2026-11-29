**Goal**: Implement all 3 stock locking strategies behind a config flag. This is the centerpiece benchmark (ADR-004).

## What You'll Learn
- Three fundamentally different approaches to concurrent updates
- Config-driven strategy selection
- How to benchmark and compare them

## Tasks

### 1. Strategy Interface (Already in Issue #5)
```java
public interface StockReservationStrategy {
    boolean reserve(String productId, int quantity);
    void release(String productId, int quantity);
    String getName();
}
```

### 2. Strategy 1: Optimistic Locking (@Version + Spring Retry)
```java
@Service("optimisticStrategy")
@RequiredArgsConstructor
public class OptimisticLockingStrategy implements StockReservationStrategy {
    
    private final StockRepository stockRepository;
    private final ReservationRepository reservationRepository;
    
    @Override
    @Retryable(
        retryFor = ObjectOptimisticLockingFailureException.class,
        maxAttempts = 5,
        backoff = @Backoff(delay = 10, multiplier = 2, maxDelay = 100)
    )
    @Transactional
    public boolean reserve(String productId, int quantity) {
        Stock stock = stockRepository.findById(productId)
            .orElseThrow(() -> new ProductNotFoundException(productId));
        
        if (stock.getAvailable() < quantity) {
            return false;
        }
        
        stock.setReserved(stock.getReserved() + quantity);
        stockRepository.save(stock);  // Version checked here - throws if stale
        
        saveReservation(productId, quantity);
        return true;
    }
    
    @Override
    @Transactional
    public void release(String productId, int quantity) {
        Stock stock = stockRepository.findById(productId).orElseThrow();
        stock.setReserved(Math.max(0, stock.getReserved() - quantity));
        stockRepository.save(stock);
        markReservationReleased(productId, quantity);
    }
    
    @Override
    public String getName() { return "OPTIMISTIC"; }
}
```

### 3. Strategy 2: Pessimistic Locking (SELECT FOR UPDATE)
```java
@Service("pessimisticStrategy")
@RequiredArgsConstructor
public class PessimisticLockingStrategy implements StockReservationStrategy {
    
    private final EntityManager entityManager;
    private final ReservationRepository reservationRepository;
    
    @Override
    @Transactional
    public boolean reserve(String productId, int quantity) {
        // Lock row for entire transaction
        Stock stock = entityManager
            .createQuery("SELECT s FROM Stock s WHERE s.productId = :id", Stock.class)
            .setParameter("id", productId)
            .setLockMode(LockModeType.PESSIMISTIC_WRITE)
            .getSingleResult();
        
        if (stock.getAvailable() < quantity) {
            return false;
        }
        
        stock.setReserved(stock.getReserved() + quantity);
        // Managed entity - no explicit save needed
        
        saveReservation(productId, quantity);
        return true;
    }
    
    @Override
    @Transactional
    public void release(String productId, int quantity) {
        Stock stock = entityManager.find(Stock.class, productId, LockModeType.PESSIMISTIC_WRITE);
        stock.setReserved(Math.max(0, stock.getReserved() - quantity));
        markReservationReleased(productId, quantity);
    }
    
    @Override
    public String getName() { return "PESSIMISTIC"; }
}
```

### 4. Strategy 3: Atomic UPDATE (Single SQL, No Locks)
```java
@Service("atomicUpdateStrategy")
@RequiredArgsConstructor
public class AtomicUpdateStrategy implements StockReservationStrategy {
    
    private final JdbcTemplate jdbcTemplate;
    private final ReservationRepository reservationRepository;
    
    @Override
    @Transactional
    public boolean reserve(String productId, int quantity) {
        // Single atomic statement - checks AND updates
        int updated = jdbcTemplate.update(
            "UPDATE stock SET reserved = reserved + ? WHERE product_id = ? AND (quantity - reserved) >= ?",
            quantity, productId, quantity
        );
        
        if (updated == 0) {
            return false;
        }
        
        saveReservation(productId, quantity);
        return true;
    }
    
    @Override
    @Transactional
    public void release(String productId, int quantity) {
        jdbcTemplate.update(
            "UPDATE stock SET reserved = GREATEST(0, reserved - ?) WHERE product_id = ?",
            quantity, productId
        );
        markReservationReleased(productId, quantity);
    }
    
    @Override
    public String getName() { return "ATOMIC_UPDATE"; }
}
```

### 5. Strategy Factory (Config-Driven)
```java
@Component
@RequiredArgsConstructor
public class StockStrategyFactory {
    
    private final Map<String, StockReservationStrategy> strategies;
    
    @Value("${inventory.lock-strategy:ATOMIC_UPDATE}")
    private String configuredStrategy;
    
    @PostConstruct
    public void init() {
        log.info("Available stock strategies: {}", strategies.keySet());
        log.info("Using strategy: {}", configuredStrategy);
    }
    
    public StockReservationStrategy getStrategy() {
        String key = configuredStrategy.toUpperCase() + "Strategy";
        StockReservationStrategy strategy = strategies.get(key);
        if (strategy == null) {
            throw new IllegalStateException("Unknown strategy: " + configuredStrategy);
        }
        return strategy;
    }
}
```

### 6. Command Handler Uses Factory
```java
@Component
@RequiredArgsConstructor
public class InventoryCommandHandler {
    
    private final StockStrategyFactory strategyFactory;
    private final KafkaTemplate<String, EventEnvelope<?>> kafkaTemplate;
    private final ProcessedEventsRepository processedEvents;
    
    @KafkaListener(topics = "order.commands", groupId = "inventory-service")
    public void handleCommands(EventEnvelope<OrderCommand> envelope) {
        if (processedEvents.existsById(envelope.eventId())) return;
        
        var strategy = strategyFactory.getStrategy();
        log.info("Using stock strategy: {}", strategy.getName());
        
        if (envelope.payload() instanceof ReserveStockCommand cmd) {
            boolean allReserved = cmd.items().stream()
                .allMatch(item -> strategy.reserve(item.productId(), item.quantity()));
            
            if (allReserved) {
                publishEvent(new StockReserved(cmd.orderId(), cmd.items()));
            } else {
                // Rollback any partial reservations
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

### 7. Configuration (application.properties)
```properties
server.port=8082
spring.datasource.url=jdbc:postgresql://localhost:5432/inventory_db

# Stock Locking Strategy: OPTIMISTIC, PESSIMISTIC, ATOMIC_UPDATE
inventory.lock-strategy=ATOMIC_UPDATE
```

### 8. Unit Tests for Each Strategy
```java
@SpringBootTest
@Testcontainers
class StockStrategyTests {
    
    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");
    
    @Autowired
    private StockStrategyFactory strategyFactory;
    
    @Test
    void testOptimisticLocking() {
        // Set strategy to OPTIMISTIC
        // Run concurrent reservations
        // Verify no overselling
    }
    
    @Test
    void testPessimisticLocking() {
        // Set strategy to PESSIMISTIC
        // Run concurrent reservations
        // Verify no overselling
    }
    
    @Test
    void testAtomicUpdate() {
        // Set strategy to ATOMIC_UPDATE
        // Run concurrent reservations
        // Verify no overselling
    }
}
```

## Java 21 Features to Practice
- **Records** for commands/events
- **Sealed Interfaces** for OrderCommand
- **Pattern Matching** in handler
- **Stream API**: `items.stream().allMatch(...)`, `items.stream().map(...)`
- **Switch Expressions** not needed but available
- **Virtual Threads**: All strategies benefit

## Acceptance Criteria
- [ ] All 3 strategies implemented as Spring beans
- [ ] Config flag switches strategy at runtime (no code change)
- [ ] All strategies guarantee ZERO overselling
- [ ] Factory logs which strategy is active on startup
- [ ] Unit tests verify each strategy under concurrent load
- [ ] Integration test: full order flow with each strategy