**Goal**: Build deterministic fraud rule engine that runs synchronously (<10ms) and decides APPROVE/REJECT/REVIEW.

## What You'll Learn
- Rule engine design with configurable weights
- Fast synchronous processing
- Feature engineering for fraud detection

## Tasks

### 1. Fraud Check Entity
```java
@Entity
@Table(name = "fraud_checks")
public class FraudCheck {
    @Id
    private String orderId;
    
    private String customerId;
    private BigDecimal amount;
    
    @Enumerated(EnumType.STRING)
    private FraudDecision decision;  // APPROVE, REJECT, REVIEW
    
    private String riskLevel;  // LOW, MEDIUM, HIGH
    
    @Column(columnDefinition = "jsonb")
    private String ruleReasons;  // JSON array of triggered rules
    
    @Column(columnDefinition = "jsonb")
    private String llmExplanation;  // From ADR-006
    
    private Instant createdAt;
    private Instant reviewedAt;
    private String reviewedBy;
}

public enum FraudDecision {
    APPROVE, REJECT, REVIEW
}
```

### 2. Rule Engine Configuration
```java
@ConfigurationProperties(prefix = "fraud.rules")
@ConstructorBinding
public record FraudRuleConfig(
    // Order value rules
    BigDecimal highValueThreshold,           // e.g., 1000
    double highValueWeight,                  // e.g., 0.3
    
    // Account age rules
    int newAccountDaysThreshold,             // e.g., 30
    double newAccountWeight,                 // e.g., 0.2
    
    // Velocity rules
    int velocityWindowHours,                 // e.g., 24
    int velocityMaxOrders,                   // e.g., 5
    double velocityWeight,                   // e.g., 0.25
    
    // Address mismatch
    double addressMismatchWeight,            // e.g., 0.15
    
    // Email reputation
    double disposableEmailWeight,            // e.g., 0.1
    
    // Decision thresholds
    double approveThreshold,                 // e.g., 0.3
    double rejectThreshold                   // e.g., 0.7
) {}
```

### 3. Rule Engine Implementation
```java
@Service
@RequiredArgsConstructor
public class FraudRuleEngine {
    
    private final FraudRuleConfig config;
    private final CustomerRepository customerRepository;
    private final OrderRepository orderRepository;
    
    // Must complete in <10ms
    public FraudResult checkFraud(CheckFraudCommand cmd) {
        var startTime = System.nanoTime();
        
        List<String> triggeredRules = new ArrayList<>();
        double score = 0.0;
        
        // Rule 1: High order value
        if (cmd.amount().compareTo(config.highValueThreshold()) > 0) {
            score += config.highValueWeight();
            triggeredRules.add("HIGH_VALUE_ORDER");
        }
        
        // Rule 2: New account
        var customer = customerRepository.findById(cmd.customerId());
        if (customer.isPresent()) {
            long accountAgeDays = Duration.between(customer.get().getCreatedAt(), Instant.now()).toDays();
            if (accountAgeDays < config.newAccountDaysThreshold()) {
                score += config.newAccountWeight();
                triggeredRules.add("NEW_ACCOUNT");
            }
        } else {
            // Unknown customer = treat as new
            score += config.newAccountWeight();
            triggeredRules.add("UNKNOWN_CUSTOMER");
        }
        
        // Rule 3: Velocity (orders in time window)
        Instant windowStart = Instant.now().minus(Duration.ofHours(config.velocityWindowHours()));
        long recentOrders = orderRepository.countByCustomerIdAndCreatedAtAfter(cmd.customerId(), windowStart);
        if (recentOrders >= config.velocityMaxOrders()) {
            score += config.velocityWeight();
            triggeredRules.add("HIGH_VELOCITY");
        }
        
        // Rule 4: Address mismatch
        if (!cmd.shippingAddress().equalsIgnoreCase(cmd.billingAddress())) {
            score += config.addressMismatchWeight();
            triggeredRules.add("ADDRESS_MISMATCH");
        }
        
        // Rule 5: Disposable email
        if (isDisposableEmail(cmd.email())) {
            score += config.disposableEmailWeight();
            triggeredRules.add("DISPOSABLE_EMAIL");
        }
        
        // Normalize score (0-1)
        double maxPossibleScore = config.highValueWeight() + config.newAccountWeight() 
            + config.velocityWeight() + config.addressMismatchWeight() + config.disposableEmailWeight();
        double normalizedScore = Math.min(1.0, score / maxPossibleScore);
        
        // Determine decision
        FraudDecision decision;
        String riskLevel;
        
        if (normalizedScore <= config.approveThreshold()) {
            decision = FraudDecision.APPROVE;
            riskLevel = "LOW";
        } else if (normalizedScore >= config.rejectThreshold()) {
            decision = FraudDecision.REJECT;
            riskLevel = "HIGH";
        } else {
            decision = FraudDecision.REVIEW;
            riskLevel = "MEDIUM";
        }
        
        long elapsedMs = (System.nanoTime() - startTime) / 1_000_000;
        
        return new FraudResult(
            cmd.orderId(),
            decision,
            riskLevel,
            normalizedScore,
            triggeredRules,
            elapsedMs
        );
    }
    
    private boolean isDisposableEmail(String email) {
        String domain = email.substring(email.lastIndexOf('@') + 1).toLowerCase();
        Set<String> disposableDomains = Set.of(
            "tempmail.com", "10minutemail.com", "guerrillamail.com",
            "mailinator.com", "throwawaymail.com", "fakeinbox.com"
        );
        return disposableDomains.contains(domain);
    }
}
```

### 4. Result Record
```java
public record FraudResult(
    String orderId,
    FraudDecision decision,
    String riskLevel,
    double score,
    List<String> triggeredRules,
    long elapsedMs
) {}
```

### 5. Fraud Service (Orchestrates Rules + LLM)
```java
@Service
@RequiredArgsConstructor
public class FraudService {
    
    private final FraudRuleEngine ruleEngine;
    private final FraudLlmExplainer llmExplainer;  // ADR-006
    private final FraudCheckRepository fraudCheckRepository;
    private final KafkaTemplate<String, EventEnvelope<?>> kafkaTemplate;
    
    @Transactional
    public void checkFraud(CheckFraudCommand cmd) {
        // 1. Run deterministic rules (sync, <10ms)
        FraudResult result = ruleEngine.checkFraud(cmd);
        
        // 2. Save fraud check
        var check = new FraudCheck();
        check.setOrderId(cmd.orderId());
        check.setCustomerId(cmd.customerId());
        check.setAmount(cmd.amount());
        check.setDecision(result.decision());
        check.setRiskLevel(result.riskLevel());
        check.setRuleReasons(objectMapper.writeValueAsString(result.triggeredRules()));
        check.setCreatedAt(Instant.now());
        fraudCheckRepository.save(check);
        
        // 3. If REVIEW, trigger LLM explanation async
        if (result.decision() == FraudDecision.REVIEW) {
            CompletableFuture.runAsync(() -> {
                llmExplainer.generateExplanation(cmd, result.triggeredRules())
                    .ifPresent(explanation -> {
                        check.setLlmExplanation(objectMapper.writeValueAsString(explanation));
                        fraudCheckRepository.save(check);
                    });
            });
        }
        
        // 4. Publish result to Kafka (saga continues)
        var event = new FraudCheckCompleted(
            cmd.orderId(),
            result.decision(),
            result.riskLevel(),
            result.triggeredRules()
        );
        
        var envelope = EventEnvelope.of("FraudCheckCompleted", "fraud-service", event);
        kafkaTemplate.send("fraud.events", envelope.eventId(), envelope);
    }
}
```

### 6. Configuration (application.properties)
```properties
server.port=8084
spring.datasource.url=jdbc:postgresql://localhost:5432/fraud_db

# Fraud Rules
fraud.rules.high-value-threshold=1000
fraud.rules.high-value-weight=0.3
fraud.rules.new-account-days-threshold=30
fraud.rules.new-account-weight=0.2
fraud.rules.velocity-window-hours=24
fraud.rules.velocity-max-orders=5
fraud.rules.velocity-weight=0.25
fraud.rules.address-mismatch-weight=0.15
fraud.rules.disposable-email-weight=0.1
fraud.rules.approve-threshold=0.3
fraud.rules.reject-threshold=0.7
```

### 7. Unit Tests
```java
@SpringBootTest
class FraudRuleEngineTest {
    
    @Autowired
    private FraudRuleEngine ruleEngine;
    
    @Test
    void testApprove_LowValueEstablishedCustomer() {
        // Setup: customer > 30 days old, order $50, matching addresses
        var cmd = new CheckFraudCommand("order-1", "cust-old", BigDecimal.valueOf(50), 
            "123 Main St", "123 Main St", "user@gmail.com");
        
        var result = ruleEngine.checkFraud(cmd);
        
        assertEquals(FraudDecision.APPROVE, result.decision());
        assertEquals("LOW", result.riskLevel());
        assertTrue(result.elapsedMs() < 10);  // <10ms!
    }
    
    @Test
    void testReject_HighValueNewAccountVelocity() {
        // Setup: new customer, order $2000, 10 orders in 24h, mismatch, disposable email
        var cmd = new CheckFraudCommand("order-2", "cust-new", BigDecimal.valueOf(2000),
            "123 Main St", "456 Other St", "user@tempmail.com");
        
        var result = ruleEngine.checkFraud(cmd);
        
        assertEquals(FraudDecision.REJECT, result.decision());
        assertEquals("HIGH", result.riskLevel());
    }
    
    @Test
    void testReview_Borderline() {
        // Setup: medium value, new account but low velocity
        var cmd = new CheckFraudCommand("order-3", "cust-new", BigDecimal.valueOf(500),
            "123 Main St", "123 Main St", "user@gmail.com");
        
        var result = ruleEngine.checkFraud(cmd);
        
        assertEquals(FraudDecision.REVIEW, result.decision());
        assertEquals("MEDIUM", result.riskLevel());
    }
    
    @Test
    void testPerformance() {
        // Run 1000 checks, all should be <10ms
        for (int i = 0; i < 1000; i++) {
            var cmd = new CheckFraudCommand(...);
            var result = ruleEngine.checkFraud(cmd);
            assertTrue(result.elapsedMs() < 10, "Check " + i + " took " + result.elapsedMs() + "ms");
        }
    }
}
```

## Java 21 Features to Practice
- **Records** for config, commands, results
- **Pattern Matching** not heavily used here
- **Stream API**: `triggeredRules.stream().collect(...)`
- **Virtual Threads**: Fraud service benefits from virtual threads

## Acceptance Criteria
- [ ] Rule engine completes in <10ms (tested)
- [ ] 5+ rules implemented with configurable weights
- [ ] Decision thresholds configurable
- [ ] Outputs: decision, riskLevel, triggeredRules, score
- [ ] Saves to fraud_checks table
- [ ] Publishes FraudCheckCompleted event to fraud.events
- [ ] Triggers LLM explanation for REVIEW (async)
- [ ] Unit tests for each rule and decision boundary