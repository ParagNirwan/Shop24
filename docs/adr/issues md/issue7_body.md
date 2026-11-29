**Goal**: Send order confirmation/cancellation emails via MailHog (local SMTP server). Simple but complete.

## What You'll Learn
- Consuming Kafka events
- Sending emails with Spring Mail
- MailHog for local development
- Template-based emails

## Tasks

### 1. Dependencies (in notification-service/pom.xml)
```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-mail</artifactId>
</dependency>
<dependency>
    <groupId>org.thymeleaf</groupId>
    <artifactId>thymeleaf-spring6</artifactId>
</dependency>
```

### 2. Configuration (application.properties)
```properties
server.port=8086
spring.datasource.url=jdbc:postgresql://localhost:5432/notification_db

# MailHog (local SMTP)
spring.mail.host=localhost
spring.mail.port=1025
spring.mail.username=
spring.mail.password=
spring.mail.properties.mail.smtp.auth=false
spring.mail.properties.mail.smtp.starttls.enable=false

# Thymeleaf for email templates
spring.thymeleaf.enabled=true
spring.thymeleaf.prefix=classpath:/templates/
spring.thymeleaf.suffix=.html
```

### 3. Email Service
```java
@Service
@RequiredArgsConstructor
public class EmailService {
    
    private final JavaMailSender mailSender;
    private final SpringTemplateEngine templateEngine;
    
    public void sendOrderConfirmation(String toEmail, String orderId, BigDecimal total, List<OrderItem> items) {
        var context = new Context();
        context.setVariable("orderId", orderId);
        context.setVariable("total", total);
        context.setVariable("items", items);
        context.setVariable("year", Year.now().getValue());
        
        String html = templateEngine.process("order-confirmation", context);
        
        var message = new MimeMessageHelper(mailSender.createMimeMessage(), true);
        message.setTo(toEmail);
        message.setSubject("Order Confirmed - " + orderId);
        message.setText(html, true);  // true = HTML
        mailSender.send(message.getMimeMessage());
    }
    
    public void sendOrderCancellation(String toEmail, String orderId, String reason) {
        var context = new Context();
        context.setVariable("orderId", orderId);
        context.setVariable("reason", reason);
        
        String html = templateEngine.process("order-cancellation", context);
        
        var message = new MimeMessageHelper(mailSender.createMimeMessage(), true);
        message.setTo(toEmail);
        message.setSubject("Order Cancelled - " + orderId);
        message.setText(html, true);
        mailSender.send(message.getMimeMessage());
    }
    
    public void sendFraudRejection(String toEmail, String orderId, String reason) {
        // Similar pattern
    }
}
```

### 4. Email Templates (src/main/resources/templates/)

**order-confirmation.html**
```html
<!DOCTYPE html>
<html>
<head>
    <meta charset="UTF-8">
    <style>
        body { font-family: Arial, sans-serif; line-height: 1.6; color: #333; }
        .container { max-width: 600px; margin: 0 auto; padding: 20px; }
        .header { background: #2c3e50; color: white; padding: 20px; text-align: center; }
        .content { padding: 20px; background: #f9f9f9; }
        .item { display: flex; justify-content: space-between; padding: 10px; border-bottom: 1px solid #eee; }
        .total { font-weight: bold; font-size: 1.2em; text-align: right; padding: 20px; }
        .footer { text-align: center; padding: 20px; color: #666; font-size: 0.9em; }
    </style>
</head>
<body>
    <div class="container">
        <div class="header">
            <h1>Order Confirmed!</h1>
        </div>
        <div class="content">
            <p>Thank you for your order!</p>
            <p><strong>Order ID:</strong> <span th:text="${orderId}"></span></p>
            <p><strong>Date:</strong> <span th:text="${#dates.format(#dates.createNow(), 'yyyy-MM-dd')}"></span></p>
            
            <h3>Items</h3>
            <div th:each="item : ${items}" class="item">
                <span th:text="${item.productId} + ' x ' + ${item.quantity}"></span>
                <span th:text="${item.price}"></span>
            </div>
            
            <div class="total">
                Total: <span th:text="${total}"></span>
            </div>
        </div>
        <div class="footer">
            <p>Shop24 - Your Order Platform</p>
        </div>
    </div>
</body>
</html>
```

### 5. Kafka Event Consumer
```java
@Component
@RequiredArgsConstructor
public class NotificationEventConsumer {
    
    private final EmailService emailService;
    private final ProcessedEventsRepository processedEvents;
    
    @KafkaListener(topics = "order.events", groupId = "notification-service")
    public void handleOrderEvents(EventEnvelope<OrderEvent> envelope) {
        if (processedEvents.existsById(envelope.eventId())) return;
        
        var event = envelope.payload();
        
        if (event instanceof OrderConfirmed confirmed) {
            // Get customer email from order service (or include in event)
            String customerEmail = getCustomerEmail(confirmed.orderId());
            emailService.sendOrderConfirmation(customerEmail, confirmed.orderId(), confirmed.totalAmount(), confirmed.items());
        }
        else if (event instanceof OrderCancelled cancelled) {
            String customerEmail = getCustomerEmail(cancelled.orderId());
            emailService.sendOrderCancellation(customerEmail, cancelled.orderId(), cancelled.reason());
        }
        else if (event instanceof OrderRejected rejected) {
            String customerEmail = getCustomerEmail(rejected.orderId());
            emailService.sendFraudRejection(customerEmail, rejected.orderId(), rejected.reason());
        }
        
        processedEvents.save(new ProcessedEvent(envelope.eventId(), Instant.now()));
    }
    
    private String getCustomerEmail(String orderId) {
        // In real app: call order-service or include email in event
        // For demo: return test email
        return "customer@example.com";
    }
}
```

### 5. Test with MailHog
1. Start MailHog: `docker compose -f infra/docker-compose.yml up -d mailhog`
2. Open UI: http://localhost:8025
3. Trigger order creation
4. Check MailHog UI for received email

## Java 21 Features to Practice
- **Records** for events
- **Pattern Matching** in consumer
- **Stream API** not heavily used here
- **Virtual Threads**: Email sending is I/O bound, benefits from virtual threads

## Acceptance Criteria
- [ ] Email service sends HTML emails via MailHog
- [ ] Templates for confirmation, cancellation, fraud rejection
- [ ] Kafka consumer for order.events topic
- [ ] Idempotent consumer (processed_events table)
- [ ] Emails visible in MailHog UI at http://localhost:8025
- [ ] Integration test: place order -> verify email received