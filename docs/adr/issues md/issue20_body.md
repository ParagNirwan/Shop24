**Goal**: Shared Testcontainers infrastructure so every service can write integration tests with real Postgres + Kafka.

## What You'll Learn
- Testcontainers for Postgres and Kafka (KRaft mode)
- Shared container reuse across test classes
- Spring Boot test configuration with dynamic properties
- Test data utilities

## Tasks

### 1. Test Support Module (Optional: shared test utilities)
```
Shop24/
├── testing-support/           # Optional separate module
│   ├── pom.xml
│   └── src/
│       ├── main/
│       │   └── java/
│       │       └── com/shop24/testing/
│       │           ├── containers/
│       │           │   ├── PostgresContainer.java
│       │           │   └── KafkaContainer.java
│       │           ├── config/
│       │           │   └── TestContainersConfig.java
│       │           └── fixture/
│       │               ├── OrderTestFixture.java
│       │               ├── ProductTestFixture.java
│       │               └── CustomerTestFixture.java
│       └── test/
```

### 2. Shared Containers (JUnit 5 Extension)
```java
// testing-support/src/main/java/com/shop24/testing/containers/SharedContainersExtension.java
public class SharedContainersExtension implements BeforeAllCallback, AfterAllCallback {
    
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16")
        .withDatabaseName("test")
        .withUsername("postgres")
        .withPassword("postgres")
        .withReuse(true);  // Reuse across test classes!
    
    private static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.7.0")
        .withEnv("KAFKA_NODE_ID", "1")
        .withEnv("KAFKA_LISTENER_SECURITY_PROTOCOL_MAP", "CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT")
        .withEnv("KAFKA_LISTENERS", "PLAINTEXT://0.0.0.0:9092,CONTROLLER://0.0.0.0:9093")
        .withEnv("KAFKA_ADVERTISED_LISTENERS", "PLAINTEXT://localhost:9092")
        .withEnv("KAFKA_CONTROLLER_QUORUM_VOTERS", "1@localhost:9093")
        .withEnv("KAFKA_CONTROLLER_LISTENER_NAMES", "CONTROLLER")
        .withEnv("KAFKA_PROCESS_ROLES", "broker,controller")
        .withEnv("KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR", "1")
        .withEnv("KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR", "1")
        .withEnv("KAFKA_TRANSACTION_STATE_LOG_MIN_ISR", "1")
        .withEnv("KAFKA_LOG_DIRS", "/var/lib/kafka/data")
        .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "true")
        .withReuse(true);
    
    @Override
    public void beforeAll(ExtensionContext context) {
        POSTGRES.start();
        KAFKA.start();
    }
    
    @Override
    public void afterAll(ExtensionContext context) {
        // Don't stop - let JVM shutdown handle it (reuse=true)
    }
    
    public static String getPostgresJdbcUrl() {
        return POSTGRES.getJdbcUrl();
    }
    
    public static String getKafkaBootstrapServers() {
        return KAFKA.getBootstrapServers();
    }
}
```

### 3. Base Test Class for Services
```java
// In each service: src/test/java/com/shop24/<service>/IntegrationTestBase.java
@SpringBootTest
@Testcontainers
@RegisterExtension
static SharedContainersExtension containers = new SharedContainersExtension();

@DynamicPropertySource
static void datasourceProps(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", SharedContainersExtension::getPostgresJdbcUrl);
    registry.add("spring.datasource.username", () -> "postgres");
    registry.add("spring.datasource.password", () -> "postgres");
    registry.add("spring.kafka.bootstrap-servers", SharedContainersExtension::getKafkaBootstrapServers);
    registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    registry.add("spring.flyway.enabled", () -> "true");
}

@Autowired
protected TestEntityManager entityManager;

@Autowired
protected KafkaTemplate<String, String> kafkaTemplate;

// Helper to publish event and wait
protected <T> void publishEvent(String topic, String key, T payload) {
    var envelope = EventEnvelope.of(payload.getClass().getSimpleName(), "test", payload);
    kafkaTemplate.send(topic, key, envelope).join();
}

// Helper to consume event
protected <T> T consumeEvent(String topic, String groupId, Class<T> type, Duration timeout) {
    // Use KafkaConsumer directly or @KafkaListener with CountDownLatch
}
```

### 4. Test Fixtures (Reusable Test Data)
```java
public class OrderTestFixture {
    
    public static CreateOrderRequest validOrder() {
        return new CreateOrderRequest(
            "customer-123",
            new BigDecimal("99.99"),
            List.of(new OrderItem("product-1", 2))
        );
    }
    
    public static CreateOrderRequest highValueOrder() {
        return new CreateOrderRequest(
            "customer-new",
            new BigDecimal("2000.00"),
            List.of(new OrderItem("product-1", 1))
        );
    }
}

public class ProductTestFixture {
    
    public static Product product(String id, int stock) {
        var product = new Product();
        product.setId(id);
        product.setName("Test Product " + id);
        product.setPrice(new BigDecimal("99.99"));
        product.setActive(true);
        return product;
    }
    
    public static Stock stock(String productId, int quantity) {
        var stock = new Stock();
        stock.setProductId(productId);
        stock.setQuantity(quantity);
        stock.setReserved(0);
        return stock;
    }
}
```

### 5. Integration Test Example (Order Service)
```java
@SpringBootTest
@RegisterExtension
static SharedContainersExtension containers = new SharedContainersExtension();

@DynamicPropertySource
static void props(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", SharedContainersExtension::getPostgresJdbcUrl);
    registry.add("spring.kafka.bootstrap-servers", SharedContainersExtension::getKafkaBootstrapServers);
}

@Autowired
private OrderSaga orderSaga;

@Autowired
private OrderRepository orderRepository;

@Autowired
private KafkaTemplate<String, EventEnvelope<?>> kafkaTemplate;

@Test
void testHappyPathOrderFlow() {
    // 1. Create order
    var request = OrderTestFixture.validOrder();
    Order order = orderSaga.createOrder(request);
    
    assertEquals(OrderState.PENDING, order.getState());
    
    // 2. Simulate fraud check result (APPROVE)
    var fraudEvent = new FraudCheckCompleted(order.getId(), FraudDecision.APPROVE, "LOW", List.of());
    publishEvent("fraud.events", order.getId(), fraudEvent);
    
    // 3. Wait for stock reservation
    await().atMost(10, SECONDS).untilAsserted(() -> {
        Order updated = orderRepository.findById(order.getId()).orElseThrow();
        assertEquals(OrderState.STOCK_RESERVED, updated.getState());
    });
    
    // 4. Simulate payment success
    var paymentEvent = new PaymentCompleted(order.getId(), "pay-123", request.totalAmount());
    publishEvent("payment.events", order.getId(), paymentEvent);
    
    // 5. Verify confirmed
    await().atMost(10, SECONDS).untilAsserted(() -> {
        Order updated = orderRepository.findById(order.getId()).orElseThrow();
        assertEquals(OrderState.CONFIRMED, updated.getState());
    });
}

@Test
void testIdempotentConsumer() {
    // Publish same event 3 times
    var event = new FraudCheckCompleted("order-1", FraudDecision.APPROVE, "LOW", List.of());
    var envelope = EventEnvelope.of("FraudCheckCompleted", "fraud-service", event);
    
    for (int i = 0; i < 3; i++) {
        kafkaTemplate.send("fraud.events", envelope.eventId(), envelope).join();
    }
    
    // Verify only one fraud check created
    await().atMost(5, SECONDS).untilAsserted(() -> {
        long count = fraudCheckRepository.countByOrderId("order-1");
        assertEquals(1, count);
    });
}
```

### 6. Maven Surefire/Failsafe Config
```xml
<!-- In each service pom.xml -->
<plugin>
    <groupId>org.apache.maven.plugins</groupId>
    <artifactId>maven-surefire-plugin</artifactId>
    <configuration>
        <groups>unit</groups>
        <excludedGroups>integration</excludedGroups>
    </configuration>
</plugin>
<plugin>
    <groupId>org.apache.maven.plugins</groupId>
    <artifactId>maven-failsafe-plugin</artifactId>
    <configuration>
        <groups>integration</groups>
    </configuration>
    <executions>
        <execution>
            <goals><goal>integration-test</goal><goal>verify</goal></goals>
        </execution>
    </executions>
</plugin>
```

### 7. Test Tags
```java
// Unit tests
@Tag("unit")
class OrderServiceUnitTest { ... }

// Integration tests
@Tag("integration")
class OrderSagaIntegrationTest { ... }
```

### 8. CI Integration
```yaml
# In .github/workflows/ci.yml
- name: Run Unit Tests
  run: mvn test -B -Dgroups=unit

- name: Run Integration Tests
  run: mvn verify -B -Dgroups=integration
  env:
    SPRING_DATASOURCE_URL: ${{ job.services.postgres.ports[5432] }}
    SPRING_KAFKA_BOOTSTRAP_SERVERS: ${{ job.services.kafka.ports[9092] }}
```

## Java 21 Features to Practice
- **Records** for test fixtures
- **Pattern Matching** not heavily used
- **Stream API** for test data generation
- **Virtual Threads**: Tests run faster with virtual threads

## Acceptance Criteria
- [ ] Shared Postgres + Kafka containers with `reuse=true`
- [ ] Base test class with `@DynamicPropertySource` for all services
- [ ] Test fixtures for orders, products, customers
- [ ] Integration test: happy path order flow
- [ ] Integration test: idempotent consumer (3x same event = 1 side effect)
- [ ] Tests run in CI with Testcontainers
- [ ] Unit tests separated from integration tests (surefire/failsafe)